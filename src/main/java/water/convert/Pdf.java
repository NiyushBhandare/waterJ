package water.convert;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * The objects of a PDF file, and its pages.
 *
 * <p>The file is read by scanning it from start to end for {@code N G obj} definitions instead
 * of trusting its cross-reference table. That table is often wrong in real files, and an attacker
 * controls it; a scan finds every object either way, and later definitions (incremental updates)
 * replace earlier ones. Compressed object streams are unpacked after the scan.
 *
 * <p>Objects use plain Java types: {@link Long} and {@link Double} for numbers, {@link Boolean},
 * {@link Name}, {@link Str} (raw bytes), {@code List<?>} for arrays, {@code Map<?, ?>} keyed by
 * name for dictionaries, {@link Ref}, {@link Stream} and {@link #NULL}.
 *
 * <p>Everything is bounded: object count, nesting depth, decompressed size and page count.
 */
final class Pdf {

    static final int MAX_OBJECTS = 1_000_000;
    static final int MAX_PAGES = 10_000;
    static final long MAX_DECODED_BYTES = 256L << 20;      // all streams together
    static final int MAX_STREAM_BYTES = 32 << 20;          // any one stream: keeps memory bounded too
    static final int MAX_DEPTH = 64;

    record Name(String value) {}
    record Ref(int num, int gen) {}
    record Str(byte[] bytes) {}
    record Keyword(String value) {}
    record Stream(Map<?, ?> dict, byte[] raw) {}
    record Page(Map<?, ?> dict, Map<?, ?> resources) {}

    static final Object NULL = new Object() { @Override public String toString() { return "null"; } };
    static final Object EOF = new Object() { @Override public String toString() { return "EOF"; } };

    /** Malformed syntax at one spot. The scan skips past it; it never escapes this package. */
    static final class Malformed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        Malformed(String message) { super(message, null, false, false); }
    }

    private final byte[] bytes;
    private final Map<Integer, Object> objects = new HashMap<>();
    private final Map<Object, Object> trailer = new HashMap<>();
    private long decoded;

    private Pdf(byte[] bytes) { this.bytes = bytes; }

    static Pdf read(byte[] bytes) throws Converter.Unsupported {
        Pdf pdf = new Pdf(bytes);
        pdf.scan();
        pdf.unpackObjectStreams();
        if (!(pdf.trailer.get("Root") instanceof Ref)) {           // PDF 1.5+: the trailer lives in the XRef stream
            for (Object o : pdf.objects.values())
                if (o instanceof Stream s && isName(s.dict().get("Type"), "XRef") && s.dict().get("Root") != null) pdf.trailer.putAll(s.dict());
        }
        if (pdf.trailer.get("Encrypt") != null && pdf.resolve(pdf.trailer.get("Encrypt")) != NULL)
            throw new Converter.Unsupported("a password-protected PDF: open it, save a copy without the password, and add that");
        return pdf;
    }

    // ---- reading the file ----

    private void scan() throws Converter.Unsupported {
        Lexer lx = new Lexer(bytes, 0, bytes.length, true);
        Object prev2 = null, prev1 = null;
        while (true) {
            int before = lx.pos;
            Object t;
            try {
                t = lx.next();
            } catch (Malformed e) {
                lx.pos = Math.max(before + 1, lx.pos);
                prev1 = prev2 = null;
                continue;
            }
            if (t == EOF) break;
            if (t instanceof Keyword k) {
                switch (k.value()) {
                    case "obj" -> {
                        if (prev2 instanceof Long num && prev1 instanceof Long && num >= 0 && num < Integer.MAX_VALUE) {
                            readObject(lx, num.intValue());
                            t = null;
                        }
                    }
                    case "trailer" -> {
                        try {
                            if (lx.next() instanceof Map<?, ?> m) trailer.putAll(m);
                        } catch (Malformed ignored) { }
                    }
                    case "stream" -> lx.pos = skipStream(lx.pos, null);       // a stream outside any object: skip its bytes
                    default -> { }
                }
            }
            prev2 = prev1;
            prev1 = t;
        }
    }

    private void readObject(Lexer lx, int num) throws Converter.Unsupported {
        Object body;
        try {
            body = lx.next();
        } catch (Malformed e) {
            return;
        }
        if (body == EOF) return;
        int save = lx.pos;
        Object after;
        try {
            after = lx.next();
        } catch (Malformed e) {
            after = null;
        }
        if (body instanceof Map<?, ?> dict && after instanceof Keyword k && k.value().equals("stream")) {
            int start = dataStart(lx.pos);
            int end = streamEnd(start, dict.get("Length"));
            body = new Stream(dict, java.util.Arrays.copyOfRange(bytes, start, end));
            lx.pos = skipStream(lx.pos, dict.get("Length"));
        } else {
            lx.pos = save;                  // let the scan see whatever follows ("endobj", usually)
        }
        if (objects.size() >= MAX_OBJECTS && !objects.containsKey(num)) throw new Converter.Unsupported("a PDF with more than a million objects");
        objects.put(num, body);
    }

    private int dataStart(int afterKeyword) {
        int p = afterKeyword;
        if (p < bytes.length && bytes[p] == '\r') p++;
        if (p < bytes.length && bytes[p] == '\n') p++;
        return p;
    }

    /** Where the stream's data ends: its /Length if that checks out, otherwise just before "endstream". */
    private int streamEnd(int start, Object length) {
        if (length instanceof Long len && len >= 0 && start + len <= bytes.length) {
            int p = (int) (start + len);
            int q = p;
            while (q < bytes.length && q < p + 4 && Lexer.isWhite(bytes[q] & 0xff)) q++;
            if (Converter.indexOf(java.util.Arrays.copyOfRange(bytes, q, Math.min(bytes.length, q + 9)), ENDSTREAM, 1) == 0) return p;
        }
        int found = find(ENDSTREAM, start);
        if (found < 0) return bytes.length;
        int end = found;
        if (end > start && bytes[end - 1] == '\n') end--;
        if (end > start && bytes[end - 1] == '\r') end--;
        return end;
    }

    private int skipStream(int afterKeyword, Object length) {
        int start = dataStart(afterKeyword);
        int end = streamEnd(start, length);
        int found = find(ENDSTREAM, end);
        return found < 0 ? bytes.length : found + ENDSTREAM.length;
    }

    private int find(byte[] needle, int from) {
        outer:
        for (int i = from; i <= bytes.length - needle.length; i++) {
            if (bytes[i] != needle[0]) continue;
            for (int j = 1; j < needle.length; j++) if (bytes[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }

    private static final byte[] ENDSTREAM = "endstream".getBytes(StandardCharsets.US_ASCII);

    /** PDF 1.5 packs small objects into compressed "object streams". */
    private void unpackObjectStreams() throws Converter.Unsupported {
        for (Object o : new ArrayList<>(objects.values())) {
            if (!(o instanceof Stream s) || !isName(s.dict().get("Type"), "ObjStm")) continue;
            byte[] data = decode(s);
            if (data == null) continue;
            int n = intOf(s.dict().get("N"), 0), first = intOf(s.dict().get("First"), -1);
            if (n <= 0 || first < 0 || first > data.length) continue;
            Lexer header = new Lexer(data, 0, first, false);
            try {
                for (int i = 0; i < n; i++) {
                    if (!(header.next() instanceof Long num) || !(header.next() instanceof Long off)) break;
                    if (num < 0 || num >= Integer.MAX_VALUE || off < 0 || first + off >= data.length) continue;
                    if (objects.containsKey(num.intValue())) continue;      // a direct definition wins
                    if (objects.size() >= MAX_OBJECTS) throw new Converter.Unsupported("a PDF with more than a million objects");
                    try {
                        objects.put(num.intValue(), new Lexer(data, (int) (first + off), data.length, true).next());
                    } catch (Malformed ignored) { }
                }
            } catch (Malformed ignored) { }
        }
    }

    // ---- objects ----

    Object resolve(Object o) {
        for (int i = 0; i < 32 && o instanceof Ref r; i++) o = objects.getOrDefault(r.num(), NULL);
        return o instanceof Ref ? NULL : o == null ? NULL : o;
    }

    /** The dictionary an object is (or a stream's dictionary), or an empty one. */
    Map<?, ?> dict(Object o) {
        o = resolve(o);
        if (o instanceof Stream s) return s.dict();
        return o instanceof Map<?, ?> m ? m : Map.of();
    }

    List<?> array(Object o) {
        o = resolve(o);
        return o instanceof List<?> l ? l : List.of();
    }

    double number(Object o, double fallback) {
        o = resolve(o);
        return o instanceof Long l ? l : o instanceof Double d && Double.isFinite(d) ? d : fallback;
    }

    static int intOf(Object o, int fallback) {
        return o instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? l.intValue() : fallback;
    }

    static boolean isName(Object o, String value) {
        return o instanceof Name n && n.value().equals(value);
    }

    String name(Object o) {
        o = resolve(o);
        return o instanceof Name n ? n.value() : null;
    }

    // ---- pages ----

    List<Page> pages() {
        List<Page> out = new ArrayList<>();
        Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        walk(dict(trailer.get("Root")).get("Pages"), null, 0, seen, out);
        if (out.isEmpty()) {                    // a broken page tree: take every page object, in number order
            for (Object o : new TreeMap<>(objects).values()) {
                if (out.size() >= MAX_PAGES) break;
                Map<?, ?> d = dict(o);
                if (isName(d.get("Type"), "Page")) out.add(new Page(d, dict(d.get("Resources"))));
            }
        }
        return out;
    }

    private void walk(Object node, Object inheritedResources, int depth, Set<Object> seen, List<Page> out) {
        Object o = resolve(node);
        if (depth > MAX_DEPTH || out.size() >= MAX_PAGES || o == NULL || !seen.add(o)) return;
        Map<?, ?> d = dict(o);
        Object resources = d.get("Resources") != null ? d.get("Resources") : inheritedResources;
        List<?> kids = array(d.get("Kids"));
        if (!kids.isEmpty() && !isName(d.get("Type"), "Page")) {
            for (Object kid : kids) walk(kid, resources, depth + 1, seen, out);
        } else if (isName(d.get("Type"), "Page") || d.get("Contents") != null) {
            out.add(new Page(d, dict(resources)));
        }
    }

    /** A page's content streams, decoded and joined. */
    byte[] contents(Page page) throws Converter.Unsupported {
        Object c = resolve(page.dict().get("Contents"));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<?> parts = c instanceof List<?> l ? l : List.of(c);
        for (Object part : parts) {
            if (resolve(part) instanceof Stream s) {
                byte[] data = decode(s);
                if (data != null) { out.writeBytes(data); out.write('\n'); }
            }
        }
        return out.toByteArray();
    }

    // ---- filters ----

    /** The stream's data with its filters undone, or null if a filter is one we do not read. */
    byte[] decode(Stream s) throws Converter.Unsupported {
        Object f = resolve(s.dict().get("Filter"));
        List<?> filters = f instanceof List<?> l ? l : f == NULL ? List.of() : List.of(f);
        byte[] data = s.raw();
        for (Object filter : filters) {
            String name = name(filter);
            if (name == null) return null;
            data = switch (name) {
                case "FlateDecode", "Fl" -> inflate(data);
                case "ASCIIHexDecode", "AHx" -> asciiHex(data);
                case "ASCII85Decode", "A85" -> ascii85(data);
                case "LZWDecode", "LZW" -> lzw(data);
                default -> null;               // images (DCT, JPX, CCITT, JBIG2) and the like hold no text
            };
            if (data == null) return null;
            decoded += data.length;
            if (decoded > MAX_DECODED_BYTES) throw new Converter.Unsupported("a PDF that expands to more than " + (MAX_DECODED_BYTES >> 20) + " MB");
        }
        return data;
    }

    private byte[] inflate(byte[] in) throws Converter.Unsupported {
        byte[] out = inflate(in, false);
        return out.length > 0 || in.length == 0 ? out : inflate(in, true);       // some writers omit the zlib header
    }

    private byte[] inflate(byte[] in, boolean raw) throws Converter.Unsupported {
        Inflater inf = new Inflater(raw);
        try {
            inf.setInput(in);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(in.length * 4 + 64, 1 << 20));
            byte[] buf = new byte[65536];
            while (!inf.finished()) {
                int n;
                try {
                    n = inf.inflate(buf);
                } catch (DataFormatException e) {
                    break;                    // damaged data: keep what came out before the damage
                }
                if (n == 0) break;            // needs input it will never get, or a dictionary
                out.write(buf, 0, n);
                if (out.size() > MAX_STREAM_BYTES || decoded + out.size() > MAX_DECODED_BYTES)
                    throw new Converter.Unsupported("a PDF with data that expands beyond " + (MAX_STREAM_BYTES >> 20) + " MB");
            }
            return out.toByteArray();
        } finally {
            inf.end();
        }
    }

    static byte[] asciiHex(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length / 2 + 1);
        int hi = -1;
        for (byte b : in) {
            if (b == '>') break;
            int d = Character.digit(b, 16);
            if (d < 0) continue;
            if (hi < 0) hi = d;
            else { out.write(hi * 16 + d); hi = -1; }
        }
        if (hi >= 0) out.write(hi * 16);
        return out.toByteArray();
    }

    static byte[] ascii85(byte[] in) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length);
        long group = 0;
        int count = 0;
        for (int i = 0; i < in.length; i++) {
            int c = in[i] & 0xff;
            if (c == '~') break;
            if (Lexer.isWhite(c)) continue;
            if (c == 'z' && count == 0) { out.writeBytes(new byte[4]); continue; }
            if (c < '!' || c > 'u') continue;
            group = group * 85 + (c - '!');
            if (++count == 5) {
                for (int k = 3; k >= 0; k--) out.write((int) (group >> (8 * k)) & 0xff);
                group = 0;
                count = 0;
            }
        }
        if (count > 1) {                      // a final partial group, padded with 'u'
            for (int k = count; k < 5; k++) group = group * 85 + 84;
            for (int k = 3; k >= 5 - count; k--) out.write((int) (group >> (8 * k)) & 0xff);
        }
        return out.toByteArray();
    }

    /** LZW as PDF uses it: 9 to 12-bit codes, 256 = clear, 257 = end, early change. */
    byte[] lzw(byte[] in) throws Converter.Unsupported {
        ByteArrayOutputStream out = new ByteArrayOutputStream(in.length * 2);
        List<byte[]> table = new ArrayList<>();
        int width = 9, buffer = 0, bits = 0;
        byte[] previous = null;
        for (int i = 0; i < 258; i++) table.add(i < 256 ? new byte[] {(byte) i} : new byte[0]);
        for (byte b : in) {
            buffer = (buffer << 8) | (b & 0xff);
            bits += 8;
            while (bits >= width) {
                int code = (buffer >> (bits - width)) & ((1 << width) - 1);
                bits -= width;
                if (code == 256) {
                    while (table.size() > 258) table.remove(table.size() - 1);
                    width = 9;
                    previous = null;
                    continue;
                }
                if (code == 257) return out.toByteArray();
                byte[] entry;
                if (code < table.size()) entry = table.get(code);
                else if (code == table.size() && previous != null) {
                    entry = java.util.Arrays.copyOf(previous, previous.length + 1);
                    entry[previous.length] = previous[0];
                } else return out.toByteArray();                    // damaged: stop cleanly
                out.writeBytes(entry);
                if (out.size() > MAX_STREAM_BYTES || decoded + out.size() > MAX_DECODED_BYTES)
                    throw new Converter.Unsupported("a PDF with data that expands beyond " + (MAX_STREAM_BYTES >> 20) + " MB");
                if (previous != null && table.size() < 4096) {
                    byte[] added = java.util.Arrays.copyOf(previous, previous.length + 1);
                    added[previous.length] = entry[0];
                    table.add(added);
                }
                previous = entry;
                if (table.size() + 1 >= (1 << width) && width < 12) width++;
            }
        }
        return out.toByteArray();
    }

    // ---- syntax ----

    /** Turns PDF syntax into objects. Used for the file itself, object streams, content streams and CMaps. */
    static final class Lexer {
        final byte[] b;
        int pos;
        final int end;
        private final boolean refs;          // read "12 0 R" as a reference (not in content streams)

        Lexer(byte[] b, int pos, int end, boolean refs) {
            this.b = b;
            this.pos = pos;
            this.end = Math.min(end, b.length);
            this.refs = refs;
        }

        static boolean isWhite(int c) { return c == 0 || c == 9 || c == 10 || c == 12 || c == 13 || c == 32; }

        static boolean isDelimiter(int c) {
            return c == '(' || c == ')' || c == '<' || c == '>' || c == '[' || c == ']' || c == '{' || c == '}' || c == '/' || c == '%';
        }

        private boolean regular(int p) { return p < end && !isWhite(b[p] & 0xff) && !isDelimiter(b[p] & 0xff); }

        void skipSpace() {
            while (pos < end) {
                int c = b[pos] & 0xff;
                if (isWhite(c)) pos++;
                else if (c == '%') { while (pos < end && b[pos] != '\n' && b[pos] != '\r') pos++; }
                else break;
            }
        }

        Object next() { return next(0); }

        private Object next(int depth) {
            if (depth > MAX_DEPTH) throw new Malformed("nested too deeply");
            skipSpace();
            if (pos >= end) return EOF;
            int c = b[pos] & 0xff;
            switch (c) {
                case '/' -> { return name(); }
                case '(' -> { return literal(); }
                case '[' -> {
                    pos++;
                    List<Object> list = new ArrayList<>();
                    while (true) {
                        skipSpace();
                        if (pos >= end) return list;
                        if (b[pos] == ']') { pos++; return list; }
                        int at = pos;
                        Object o = next(depth + 1);
                        if (o == EOF) return list;
                        // No array holds an operator or keyword. Meeting one means the array was never
                        // closed: end it here, so a stray "[" cannot swallow the rest of a page.
                        if (o instanceof Keyword) { pos = at; return list; }
                        list.add(o);
                    }
                }
                case '<' -> {
                    if (pos + 1 < end && b[pos + 1] == '<') {
                        pos += 2;
                        Map<Object, Object> d = new LinkedHashMap<>();
                        while (true) {
                            skipSpace();
                            if (pos >= end) return d;
                            if (b[pos] == '>' && pos + 1 < end && b[pos + 1] == '>') { pos += 2; return d; }
                            int keyAt = pos;
                            Object k = next(depth + 1);
                            if (k == EOF) return d;
                            if (k instanceof Keyword) { pos = keyAt; return d; }
                            if (!(k instanceof Name key)) continue;
                            skipSpace();
                            if (pos + 1 < end && b[pos] == '>' && b[pos + 1] == '>') { d.put(key.value(), NULL); continue; }
                            int at = pos;
                            Object v = next(depth + 1);
                            if (v == EOF) return d;
                            if (v instanceof Keyword) { pos = at; return d; }       // never closed: same as arrays
                            d.put(key.value(), v);
                        }
                    }
                    return hex();
                }
                case ')', '>', ']', '{', '}' -> {
                    pos++;
                    return new Keyword(String.valueOf((char) c));
                }
                default -> {
                    if ((c >= '0' && c <= '9') || c == '+' || c == '-' || c == '.') return number();
                    int start = pos;
                    while (regular(pos)) pos++;
                    if (pos == start) { pos++; return new Keyword(String.valueOf((char) c)); }
                    String word = new String(b, start, pos - start, StandardCharsets.ISO_8859_1);
                    return switch (word) {
                        case "true" -> Boolean.TRUE;
                        case "false" -> Boolean.FALSE;
                        case "null" -> NULL;
                        default -> new Keyword(word);
                    };
                }
            }
        }

        private Object number() {
            int start = pos;
            while (pos < end && ((b[pos] >= '0' && b[pos] <= '9') || b[pos] == '.' || b[pos] == '-' || b[pos] == '+')) pos++;
            String s = new String(b, start, pos - start, StandardCharsets.ISO_8859_1);
            Object value;
            try {
                value = s.indexOf('.') >= 0 ? (Object) Double.parseDouble(s) : (Object) Long.parseLong(s);
            } catch (NumberFormatException e) {
                value = s.length() > 18 && s.chars().allMatch(Character::isDigit) ? (Object) Double.parseDouble(s) : (Object) 0L;
            }
            if (refs && value instanceof Long num && num >= 0) {        // "12 0 R"?
                int save = pos;
                skipSpace();
                int g = pos;
                while (pos < end && b[pos] >= '0' && b[pos] <= '9' && pos - g < 10) pos++;
                if (pos > g && !regular(pos)) {
                    int gen = Integer.parseInt(new String(b, g, pos - g, StandardCharsets.ISO_8859_1));
                    skipSpace();
                    if (pos < end && b[pos] == 'R' && !regular(pos + 1) && num < Integer.MAX_VALUE) {
                        pos++;
                        return new Ref(num.intValue(), gen);
                    }
                }
                pos = save;
            }
            return value;
        }

        private Name name() {
            pos++;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            while (regular(pos)) {
                int c = b[pos++] & 0xff;
                if (c == '#' && pos + 1 < end && Character.digit(b[pos], 16) >= 0 && Character.digit(b[pos + 1], 16) >= 0) {
                    out.write(Character.digit(b[pos], 16) * 16 + Character.digit(b[pos + 1], 16));
                    pos += 2;
                } else out.write(c);
            }
            return new Name(out.toString(StandardCharsets.ISO_8859_1));
        }

        private Str literal() {
            pos++;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int depth = 1;
            while (pos < end) {
                int c = b[pos++] & 0xff;
                if (c == '\\') {
                    if (pos >= end) break;
                    int e = b[pos++] & 0xff;
                    switch (e) {
                        case 'n' -> out.write('\n');
                        case 'r' -> out.write('\r');
                        case 't' -> out.write('\t');
                        case 'b' -> out.write('\b');
                        case 'f' -> out.write('\f');
                        case '\r' -> { if (pos < end && b[pos] == '\n') pos++; }
                        case '\n' -> { }
                        default -> {
                            if (e >= '0' && e <= '7') {
                                int v = e - '0';
                                for (int k = 0; k < 2 && pos < end && b[pos] >= '0' && b[pos] <= '7'; k++) v = v * 8 + (b[pos++] - '0');
                                out.write(v & 0xff);
                            } else out.write(e);
                        }
                    }
                } else if (c == '(') {
                    depth++;
                    out.write(c);
                } else if (c == ')') {
                    if (--depth == 0) break;
                    out.write(c);
                } else out.write(c);
            }
            return new Str(out.toByteArray());
        }

        private Str hex() {
            pos++;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int hi = -1;
            while (pos < end && b[pos] != '>') {
                int d = Character.digit(b[pos++], 16);
                if (d < 0) continue;
                if (hi < 0) hi = d;
                else { out.write(hi * 16 + d); hi = -1; }
            }
            if (hi >= 0) out.write(hi * 16);
            if (pos < end) pos++;
            return new Str(out.toByteArray());
        }

        /** After "BI": skips the inline image's parameters and binary data, up to and including "EI". */
        void skipInlineImage() {
            while (true) {
                Object t;
                try {
                    t = next();
                } catch (Malformed e) {
                    pos++;
                    continue;
                }
                if (t == EOF) return;
                if (t instanceof Keyword k && k.value().equals("ID")) break;
            }
            pos++;                                  // the single white-space byte after ID
            for (; pos + 2 < end; pos++) {
                if (isWhite(b[pos] & 0xff) && b[pos + 1] == 'E' && b[pos + 2] == 'I' && (pos + 3 >= end || isWhite(b[pos + 3] & 0xff))) {
                    pos += 3;
                    return;
                }
            }
            pos = end;
        }
    }
}
