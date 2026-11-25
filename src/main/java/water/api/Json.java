package water.api;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A zero-dependency JSON writer and strictly bounded JSON parser.
 *
 * <p>Writer handles null, strings, enums, numbers, booleans, int/long/double arrays, collections,
 * maps and records, escaping {@code < > &} and U+2028/U+2029 so responses stay inert in HTML.
 *
 * <p>Parser ({@link #parse(String, int, int)}) is strict RFC 8259 with hard caps on input bytes,
 * nesting depth, and container size (no stack overflow, no OOM, no silent trailing garbage).
 */
public final class Json {

    public static final int DEFAULT_MAX_DEPTH = 32;
    public static final int DEFAULT_MAX_BYTES = 2 << 20;      // 2 MiB
    public static final int MAX_CONTAINER_ITEMS = 100_000;

    /** Thrown when JSON input is malformed or exceeds size/depth limits. */
    public static final class ParseException extends IllegalArgumentException {
        private static final long serialVersionUID = 1L;
        public ParseException(String message) { super(message); }
    }

    private Json() {}

    public static Object parse(String text) {
        return parse(text, DEFAULT_MAX_DEPTH, DEFAULT_MAX_BYTES);
    }

    /**
     * Parses strict RFC 8259 JSON into Java primitives: {@code null}, {@code Boolean},
     * {@code Long} or {@code Double}, {@code String}, {@code List<Object>}, and
     * {@code Map<String, Object>} (insertion-ordered).
     */
    public static Object parse(String text, int maxDepth, int maxBytes) {
        if (text == null) throw new ParseException("JSON input is null");
        if (maxDepth < 1 || maxDepth > 512) throw new IllegalArgumentException("maxDepth must be in 1..512");
        if (maxBytes < 1) throw new IllegalArgumentException("maxBytes must be positive");
        if (text.length() > maxBytes || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > maxBytes) {
            throw new ParseException("JSON input exceeds " + maxBytes + " bytes");
        }
        Parser p = new Parser(text, maxDepth);
        p.skipWs();
        Object value = p.readValue(0);
        p.skipWs();
        if (p.pos != p.len) throw new ParseException("unexpected trailing content at position " + p.pos);
        return value;
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> asObject(Object value) {
        if (value instanceof Map<?, ?> m) return (Map<String, Object>) m;
        throw new ParseException("expected JSON object");
    }

    @SuppressWarnings("unchecked")
    public static List<Object> asArray(Object value) {
        if (value instanceof List<?> l) return (List<Object>) l;
        throw new ParseException("expected JSON array");
    }

    public static String asString(Object value, String fallback) {
        return value instanceof String s ? s : fallback;
    }

    public static long asLong(Object value, long fallback) {
        return value instanceof Number n ? n.longValue() : fallback;
    }

    public static double asDouble(Object value, double fallback) {
        return value instanceof Number n ? n.doubleValue() : fallback;
    }

    public static boolean asBoolean(Object value, boolean fallback) {
        return value instanceof Boolean b ? b : fallback;
    }

    private static final class Parser {
        final String s;
        final int len;
        final int maxDepth;
        int pos;
        int totalItems;

        Parser(String s, int maxDepth) {
            this.s = s;
            this.len = s.length();
            this.maxDepth = maxDepth;
        }

        void skipWs() {
            while (pos < len) {
                char c = s.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\n' || c == '\r') pos++;
                else break;
            }
        }

        Object readValue(int depth) {
            if (depth > maxDepth) throw new ParseException("JSON nesting exceeds depth " + maxDepth);
            if (pos >= len) throw new ParseException("unexpected end of JSON");
            char c = s.charAt(pos);
            return switch (c) {
                case '{' -> readObject(depth + 1);
                case '[' -> readArray(depth + 1);
                case '"' -> readString();
                case 't' -> readLiteral("true", Boolean.TRUE);
                case 'f' -> readLiteral("false", Boolean.FALSE);
                case 'n' -> readLiteral("null", null);
                default -> {
                    if (c == '-' || (c >= '0' && c <= '9')) yield readNumber();
                    throw new ParseException("unexpected character '" + c + "' at position " + pos);
                }
            };
        }

        private Map<String, Object> readObject(int depth) {
            if (depth > maxDepth) throw new ParseException("JSON nesting exceeds depth " + maxDepth);
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < len && s.charAt(pos) == '}') { pos++; return map; }
            while (true) {
                skipWs();
                if (pos >= len || s.charAt(pos) != '"') throw new ParseException("expected object key at position " + pos);
                String key = readString();
                skipWs();
                if (pos >= len || s.charAt(pos) != ':') throw new ParseException("expected ':' at position " + pos);
                pos++;
                skipWs();
                if (++totalItems > MAX_CONTAINER_ITEMS) throw new ParseException("JSON exceeds max item count");
                map.put(key, readValue(depth));
                skipWs();
                if (pos >= len) throw new ParseException("unterminated JSON object");
                char next = s.charAt(pos++);
                if (next == '}') return map;
                if (next != ',') throw new ParseException("expected ',' or '}' at position " + (pos - 1));
            }
        }

        private List<Object> readArray(int depth) {
            if (depth > maxDepth) throw new ParseException("JSON nesting exceeds depth " + maxDepth);
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < len && s.charAt(pos) == ']') { pos++; return list; }
            while (true) {
                skipWs();
                if (++totalItems > MAX_CONTAINER_ITEMS) throw new ParseException("JSON exceeds max item count");
                list.add(readValue(depth));
                skipWs();
                if (pos >= len) throw new ParseException("unterminated JSON array");
                char next = s.charAt(pos++);
                if (next == ']') return list;
                if (next != ',') throw new ParseException("expected ',' or ']' at position " + (pos - 1));
            }
        }

        private String readString() {
            pos++; // '"'
            StringBuilder out = new StringBuilder();
            while (pos < len) {
                char c = s.charAt(pos++);
                if (c == '"') return out.toString();
                if (c < 0x20) throw new ParseException("unescaped control character in string at position " + (pos - 1));
                if (c != '\\') { out.append(c); continue; }
                if (pos >= len) throw new ParseException("unterminated escape sequence");
                char esc = s.charAt(pos++);
                switch (esc) {
                    case '"', '\\', '/' -> out.append(esc);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (pos + 4 > len) throw new ParseException("truncated \\u escape");
                        int code = 0;
                        for (int i = 0; i < 4; i++) {
                            int digit = Character.digit(s.charAt(pos + i), 16);
                            if (digit < 0) throw new ParseException("invalid hex digit in \\u escape");
                            code = (code << 4) | digit;
                        }
                        pos += 4;
                        out.append((char) code);
                    }
                    default -> throw new ParseException("invalid escape '\\" + esc + "'");
                }
            }
            throw new ParseException("unterminated JSON string");
        }

        private Object readLiteral(String lit, Object result) {
            if (!s.startsWith(lit, pos)) throw new ParseException("expected " + lit + " at position " + pos);
            pos += lit.length();
            return result;
        }

        private Number readNumber() {
            int start = pos;
            if (s.charAt(pos) == '-') pos++;
            if (pos >= len) throw new ParseException("invalid number at " + start);
            char first = s.charAt(pos);
            if (first == '0') {
                pos++;
            } else if (first >= '1' && first <= '9') {
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
            } else {
                throw new ParseException("invalid number at " + start);
            }
            boolean floating = false;
            if (pos < len && s.charAt(pos) == '.') {
                floating = true;
                pos++;
                int fracStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == fracStart) throw new ParseException("missing fractional digits at " + start);
            }
            if (pos < len && (s.charAt(pos) == 'e' || s.charAt(pos) == 'E')) {
                floating = true;
                pos++;
                if (pos < len && (s.charAt(pos) == '+' || s.charAt(pos) == '-')) pos++;
                int expStart = pos;
                while (pos < len && s.charAt(pos) >= '0' && s.charAt(pos) <= '9') pos++;
                if (pos == expStart) throw new ParseException("missing exponent digits at " + start);
            }
            String token = s.substring(start, pos);
            try {
                if (!floating) {
                    try { return Long.parseLong(token); } catch (NumberFormatException overflow) { /* fall through to double */ }
                }
                double d = Double.parseDouble(token);
                if (!Double.isFinite(d)) throw new ParseException("number out of range: " + token);
                return d;
            } catch (NumberFormatException e) {
                throw new ParseException("invalid number: " + token);
            }
        }
    }

    public static String write(Object value) {
        StringBuilder out = new StringBuilder(256);
        append(out, value);
        return out.toString();
    }

    private static void append(StringBuilder out, Object v) {
        if (v == null) {
            out.append("null");
        } else if (v instanceof CharSequence s) {
            string(out, s);
        } else if (v instanceof Enum<?> e) {
            string(out, e.name());
        } else if (v instanceof Double || v instanceof Float) {
            double d = ((Number) v).doubleValue();
            out.append(Double.isFinite(d) ? Double.toString(d) : "null");      // JSON has no NaN/Infinity
        } else if (v instanceof Number || v instanceof Boolean) {
            out.append(v);
        } else if (v instanceof int[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) { if (i > 0) out.append(','); out.append(a[i]); }
            out.append(']');
        } else if (v instanceof long[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) { if (i > 0) out.append(','); out.append(a[i]); }
            out.append(']');
        } else if (v instanceof double[] a) {
            out.append('[');
            for (int i = 0; i < a.length; i++) { if (i > 0) out.append(','); append(out, a[i]); }
            out.append(']');
        } else if (v instanceof Collection<?> c) {
            out.append('[');
            boolean first = true;
            for (Object item : c) { if (!first) out.append(','); first = false; append(out, item); }
            out.append(']');
        } else if (v instanceof Map<?, ?> m) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (!first) out.append(',');
                first = false;
                string(out, String.valueOf(e.getKey()));
                out.append(':');
                append(out, e.getValue());
            }
            out.append('}');
        } else if (v instanceof Record r) {
            out.append('{');
            RecordComponent[] parts = r.getClass().getRecordComponents();
            for (int i = 0; i < parts.length; i++) {
                if (i > 0) out.append(',');
                string(out, parts[i].getName());
                out.append(':');
                try {
                    append(out, parts[i].getAccessor().invoke(r));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("cannot read " + parts[i], e);
                }
            }
            out.append('}');
        } else {
            throw new IllegalArgumentException("not JSON-serialisable: " + v.getClass().getName());
        }
    }

    private static void string(StringBuilder out, CharSequence s) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    boolean loneSurrogate = Character.isSurrogate(c) && !partOfPair(s, i);
                    if (c < 0x20 || c == '<' || c == '>' || c == '&' || c == 0x7f || c == 0x2028 || c == 0x2029 || loneSurrogate) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    private static boolean partOfPair(CharSequence s, int i) {
        char c = s.charAt(i);
        if (Character.isHighSurrogate(c)) return i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1));
        return i > 0 && Character.isHighSurrogate(s.charAt(i - 1));
    }
}
