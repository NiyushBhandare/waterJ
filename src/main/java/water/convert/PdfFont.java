package water.convert;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * How one PDF font turns the bytes of a text string into characters and widths.
 *
 * <p>The reliable route is the font's ToUnicode map, which most modern writers include. Without
 * it, a simple font's encoding (a base encoding plus a Differences list of glyph names) usually
 * suffices. A composite font without ToUnicode stores glyph numbers that cannot be turned back
 * into text; those characters are counted as undecodable rather than guessed.
 */
final class PdfFont {

    /** One character code: its text (null if unknown), width in 1/1000 em, and whether it is the single-byte space. */
    record Glyph(String text, double width, boolean space) {}

    static final int MAX_MAPPINGS = 200_000;

    private final boolean composite;
    private final List<int[]> codespace = new ArrayList<>();      // {length, low, high}
    private final Map<Long, String> toUnicode = new HashMap<>();  // (length << 32 | code) -> text
    private final String[] simple;                                // byte -> text, for simple fonts
    private final double[] widths = new double[256];              // simple fonts
    private final Map<Integer, Double> cidWidths = new HashMap<>();
    private final List<double[]> cidRanges = new ArrayList<>();   // {first, last, width}
    private final double defaultWidth;
    private final double scale;                                   // Type3 fonts measure in their own units

    PdfFont(Pdf pdf, Map<?, ?> font) throws Converter.Unsupported {
        String subtype = pdf.name(font.get("Subtype"));
        composite = "Type0".equals(subtype);
        Object tu = pdf.resolve(font.get("ToUnicode"));
        if (tu instanceof Pdf.Stream s) {
            byte[] cmap = pdf.decode(s);
            if (cmap != null) readCMap(cmap);
        }
        double fontScale = 1;
        if ("Type3".equals(subtype)) {
            List<?> m = pdf.array(font.get("FontMatrix"));
            if (!m.isEmpty()) fontScale = Math.abs(pdf.number(m.get(0), 0.001)) * 1000;
        }
        scale = fontScale == 0 ? 1 : fontScale;

        if (composite) {
            simple = null;
            List<?> descendants = pdf.array(font.get("DescendantFonts"));
            Map<?, ?> cid = descendants.isEmpty() ? Map.of() : pdf.dict(descendants.get(0));
            defaultWidth = pdf.number(cid.get("DW"), 1000);
            readW(pdf, pdf.array(cid.get("W")));
            Object enc = pdf.resolve(font.get("Encoding"));
            if (enc instanceof Pdf.Stream s && codespace.isEmpty()) {          // an embedded CMap: its code lengths
                byte[] cmap = pdf.decode(s);
                if (cmap != null) readCodespace(cmap);
            }
        } else {
            Map<?, ?> descriptor = pdf.dict(font.get("FontDescriptor"));
            defaultWidth = pdf.number(descriptor.get("MissingWidth"), 0) > 0 ? pdf.number(descriptor.get("MissingWidth"), 500) : 500;
            java.util.Arrays.fill(widths, defaultWidth);
            int first = (int) pdf.number(font.get("FirstChar"), 0);
            List<?> w = pdf.array(font.get("Widths"));
            for (int i = 0; i < w.size() && first + i < 256; i++) if (first + i >= 0) widths[first + i] = pdf.number(w.get(i), defaultWidth);
            simple = simpleEncoding(pdf, font);
        }
    }

    /** A font for text shown before any font was chosen, or with a font that cannot be found. */
    PdfFont() {
        composite = false;
        simple = Glyphs.WIN_ANSI;
        defaultWidth = 500;
        scale = 1;
        java.util.Arrays.fill(widths, 500);
    }

    void decode(byte[] s, List<Glyph> out) {
        out.clear();
        int i = 0;
        while (i < s.length) {
            int len = codeLength(s, i);
            long code = 0;
            for (int k = 0; k < len; k++) code = (code << 8) | (s[i + k] & 0xff);
            i += len;
            String text = toUnicode.get(((long) len << 32) | code);
            double w;
            if (composite) {
                Double cw = cidWidths.get((int) code);
                if (cw == null) {
                    cw = defaultWidth;
                    for (double[] r : cidRanges) if (code >= r[0] && code <= r[1]) { cw = r[2]; break; }
                }
                w = cw;
            } else {
                w = widths[(int) code & 0xff];
                if (text == null) text = simple[(int) code & 0xff];
            }
            out.add(new Glyph(text, w * scale, !composite && code == 32));
        }
    }

    private int codeLength(byte[] s, int at) {
        if (!composite) return 1;                       // simple fonts: always one byte per code
        for (int len = 1; len <= 4 && at + len <= s.length; len++) {
            for (int[] range : codespace) {
                if (range[0] != len) continue;
                long code = 0;
                for (int k = 0; k < len; k++) code = (code << 8) | (s[at + k] & 0xff);
                if (code >= (range[1] & 0xffffffffL) && code <= (range[2] & 0xffffffffL)) return len;
            }
        }
        return Math.min(2, s.length - at);
    }

    // ---- simple fonts ----

    private static String[] simpleEncoding(Pdf pdf, Map<?, ?> font) {
        Object enc = pdf.resolve(font.get("Encoding"));
        String[] base;
        List<?> differences = List.of();
        if (enc instanceof Pdf.Name n) base = Glyphs.encoding(n.value());
        else if (enc instanceof Map<?, ?> d) {
            base = Glyphs.encoding(pdf.name(d.get("BaseEncoding")));
            differences = pdf.array(d.get("Differences"));
        } else base = Glyphs.encoding("TrueType".equals(pdf.name(font.get("Subtype"))) ? "WinAnsiEncoding" : null);
        String[] table = base.clone();
        int code = 0;
        for (Object o : differences) {
            Object v = pdf.resolve(o);
            if (v instanceof Long l) code = (int) Math.max(0, Math.min(255, l));
            else if (v instanceof Pdf.Name g && code < 256) table[code++] = Glyphs.unicode(g.value());
        }
        return table;
    }

    // ---- composite fonts ----

    /** /W: [c [w1 w2 ...]] lists widths from c on; [first last w] gives one width to a range. */
    private void readW(Pdf pdf, List<?> w) {
        for (int i = 0; i < w.size(); ) {
            Object a = pdf.resolve(w.get(i));
            Object b = i + 1 < w.size() ? pdf.resolve(w.get(i + 1)) : null;
            if (!(a instanceof Long first)) { i++; continue; }
            if (b instanceof List<?> list) {
                for (int k = 0; k < list.size() && cidWidths.size() < MAX_MAPPINGS; k++) cidWidths.put((int) (first + k), pdf.number(list.get(k), defaultWidth));
                i += 2;
            } else if (b instanceof Long last && i + 2 < w.size()) {
                cidRanges.add(new double[] {first, last, pdf.number(w.get(i + 2), defaultWidth)});
                i += 3;
            } else i++;
        }
    }

    // ---- CMaps ----

    private void readCodespace(byte[] cmap) {
        Pdf.Lexer lx = new Pdf.Lexer(cmap, 0, cmap.length, false);
        List<Object> pending = new ArrayList<>();
        boolean in = false;
        for (Object t; (t = safeNext(lx)) != Pdf.EOF; ) {
            if (t instanceof Pdf.Keyword k) {
                if (k.value().equals("begincodespacerange")) { in = true; pending.clear(); }
                else if (k.value().equals("endcodespacerange")) {
                    for (int i = 0; i + 1 < pending.size(); i += 2) addCodespace(pending.get(i), pending.get(i + 1));
                    in = false;
                }
            } else if (in) pending.add(t);
        }
    }

    private void readCMap(byte[] cmap) {
        Pdf.Lexer lx = new Pdf.Lexer(cmap, 0, cmap.length, false);
        List<Object> pending = new ArrayList<>();
        String section = null;
        for (Object t; (t = safeNext(lx)) != Pdf.EOF; ) {
            if (!(t instanceof Pdf.Keyword k)) {
                if (section != null && pending.size() < 30_000) pending.add(t);
                continue;
            }
            switch (k.value()) {
                case "begincodespacerange", "beginbfchar", "beginbfrange" -> { section = k.value(); pending.clear(); }
                case "endcodespacerange" -> {
                    for (int i = 0; i + 1 < pending.size(); i += 2) addCodespace(pending.get(i), pending.get(i + 1));
                    section = null;
                }
                case "endbfchar" -> {
                    for (int i = 0; i + 1 < pending.size(); i += 2) {
                        if (pending.get(i) instanceof Pdf.Str src) put(src.bytes(), target(pending.get(i + 1)));
                    }
                    section = null;
                }
                case "endbfrange" -> {
                    for (int i = 0; i + 2 < pending.size(); i += 3) {
                        if (pending.get(i) instanceof Pdf.Str lo && pending.get(i + 1) instanceof Pdf.Str hi) range(lo.bytes(), hi.bytes(), pending.get(i + 2));
                    }
                    section = null;
                }
                default -> { }
            }
        }
    }

    private void addCodespace(Object lo, Object hi) {
        if (lo instanceof Pdf.Str l && hi instanceof Pdf.Str h && l.bytes().length == h.bytes().length && l.bytes().length >= 1 && l.bytes().length <= 4) {
            codespace.add(new int[] {l.bytes().length, (int) value(l.bytes()), (int) value(h.bytes())});
        }
    }

    private void range(byte[] lo, byte[] hi, Object dst) {
        if (lo.length != hi.length || lo.length == 0 || lo.length > 4) return;
        long from = value(lo), to = value(hi);
        if (to < from || to - from > 65_535) return;
        for (long code = from; code <= to && toUnicode.size() < MAX_MAPPINGS; code++) {
            String text;
            if (dst instanceof List<?> list) {
                int k = (int) (code - from);
                text = k < list.size() ? target(list.get(k)) : null;
            } else if (dst instanceof Pdf.Str s && s.bytes().length >= 2) {
                byte[] t = s.bytes().clone();                    // increment the last UTF-16 unit
                int last = ((t[t.length - 2] & 0xff) << 8 | (t[t.length - 1] & 0xff)) + (int) (code - from);
                t[t.length - 2] = (byte) (last >> 8);
                t[t.length - 1] = (byte) last;
                text = Glyphs.utf16(t);
            } else text = target(dst);
            if (text != null) toUnicode.put(((long) lo.length << 32) | code, text);
        }
    }

    private void put(byte[] src, String text) {
        if (text == null || src.length == 0 || src.length > 4 || toUnicode.size() >= MAX_MAPPINGS) return;
        toUnicode.put(((long) src.length << 32) | value(src), text);
    }

    private static String target(Object o) {
        if (o instanceof Pdf.Str s) return Glyphs.utf16(s.bytes());
        if (o instanceof Pdf.Name n) return Glyphs.unicode(n.value());
        return null;
    }

    private static long value(byte[] b) {
        long v = 0;
        for (byte x : b) v = (v << 8) | (x & 0xff);
        return v;
    }

    private static Object safeNext(Pdf.Lexer lx) {
        while (true) {
            int before = lx.pos;
            try {
                return lx.next();
            } catch (Pdf.Malformed e) {
                lx.pos = Math.max(before + 1, lx.pos);
            }
        }
    }

    boolean decodable() { return !composite || !toUnicode.isEmpty(); }
}
