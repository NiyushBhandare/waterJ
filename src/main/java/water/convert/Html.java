package water.convert;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Web pages (and the chapters inside EPUB books) to Markdown. A forgiving, single-pass scanner,
 * not a full HTML parser: real pages are rarely valid, and all we need is the readable text with
 * its block structure. Scripts, styles, navigation and forms are dropped; headings, paragraphs,
 * list items, tables and preformatted text keep their shape. Linear time, no recursion.
 */
final class Html {
    private Html() {}

    /** Elements whose content is never text: everything up to the closing tag is skipped verbatim. */
    private static final Set<String> RAW = Set.of("script", "style", "textarea", "title", "xmp", "noscript", "template", "iframe");

    /** Containers whose text is page furniture, not content. */
    private static final Set<String> IGNORED = Set.of("head", "nav", "svg", "math", "select", "button", "object", "canvas", "form");

    private static final Set<String> BLOCKS = Set.of("p", "div", "section", "article", "header", "footer", "main", "aside",
            "blockquote", "figure", "figcaption", "dl", "dt", "dd", "hr", "address", "details", "summary", "center",
            "ul", "ol", "table", "thead", "tbody", "tfoot", "caption", "body", "html", "fieldset", "legend");

    private static final java.util.regex.Pattern HIDDEN_TAG_ATTR = java.util.regex.Pattern.compile(
            "(?i)(?:\\bhidden\\b|display\\s*:\\s*none|visibility\\s*:\\s*hidden|opacity\\s*:\\s*0(?:\\.0+)?\\b"
            + "|font-size\\s*:\\s*0(?:px|pt|em|rem)?\\b|color\\s*:\\s*(?:white|#fff(?:fff)?|transparent)\\b)");

    static String markdown(String html) {
        return markdown(html, null);
    }

    static String markdown(String html, List<String> notes) {
        Md md = new Md();
        StringBuilder cur = new StringBuilder();
        int[] heading = {0};
        boolean[] item = {false};
        List<String> cells = null;
        int ignored = 0, pre = 0, hiddenDepth = 0, hiddenRuns = 0;
        int n = html.length(), i = 0;

        while (i < n) {
            char c = html.charAt(i);
            if (c != '<') {
                int next = html.indexOf('<', i);
                if (next < 0) next = n;
                if (ignored == 0) {
                    String decoded = decode(html.substring(i, next));
                    if (hiddenDepth > 0 && !decoded.isBlank()) hiddenRuns++;
                    appendText(cur, decoded, pre > 0);
                }
                i = next;
                continue;
            }
            if (html.startsWith("<!--", i)) { i = after(html, "-->", i + 4); continue; }
            if (i + 1 < n && (html.charAt(i + 1) == '!' || html.charAt(i + 1) == '?')) { i = after(html, ">", i + 2); continue; }
            boolean end = i + 1 < n && html.charAt(i + 1) == '/';
            int j = i + (end ? 2 : 1), nameStart = j;
            while (j < n && (Character.isLetterOrDigit(html.charAt(j)) || html.charAt(j) == '-' || html.charAt(j) == ':')) j++;
            if (j == nameStart) {                       // a lone "<" in the text
                if (ignored == 0) appendText(cur, "<", pre > 0);
                i++;
                continue;
            }
            String name = html.substring(nameStart, j).toLowerCase(Locale.ROOT);
            int close = tagEnd(html, j);
            boolean selfClosing = close > 1 && html.charAt(close - 2) == '/';
            String attrs = html.substring(j, Math.max(j, close - 1));
            i = close;

            if (!end && RAW.contains(name)) {           // skip to </name>, whatever is inside
                int stop = indexOfIgnoreCase(html, "</" + name, i);
                i = stop < 0 ? n : after(html, ">", stop);
                continue;
            }
            if (IGNORED.contains(name)) {
                if (!end && !selfClosing) ignored++;
                else if (end && ignored > 0) ignored--;
                continue;
            }
            if (name.equals("body") && !end) ignored = 0;         // a page that never closed its head
            if (ignored > 0) continue;

            if (!end && !selfClosing && !attrs.isEmpty() && HIDDEN_TAG_ATTR.matcher(attrs).find()) {
                hiddenDepth++;
            } else if (end && hiddenDepth > 0) {
                hiddenDepth--;
            }

            if (cells != null && (name.equals("td") || name.equals("th")) && !end) {
                cells.add(cur.toString());
                cur.setLength(0);
                continue;
            }
            if (name.equals("tr")) {
                if (cells != null) {
                    endRow(md, cells, cur);
                    cells = null;
                }
                if (!end) {
                    flush(md, cur, heading, item);
                    cells = new ArrayList<>();
                }
                continue;
            }
            if (cells != null) {                         // block tags inside a cell just separate words
                if (name.equals("br") || BLOCKS.contains(name) || name.equals("li") || isHeading(name)) appendText(cur, " ", false);
                if (name.equals("table") && end) {       // a table that never closed its last row
                    endRow(md, cells, cur);
                    cells = null;
                    md.endGroup();
                }
                continue;
            }
            switch (name) {
                case "br" -> cur.append('\n');
                case "li" -> {
                    flush(md, cur, heading, item);
                    item[0] = !end;
                }
                case "pre" -> {
                    if (!end) { flush(md, cur, heading, item); pre++; }
                    else if (pre > 0) { md.code(cur.toString()); cur.setLength(0); pre--; }
                }
                default -> {
                    if (isHeading(name)) {
                        flush(md, cur, heading, item);
                        heading[0] = end ? 0 : name.charAt(1) - '0';
                    } else if (BLOCKS.contains(name)) {
                        flush(md, cur, heading, item);
                        if (name.equals("ul") || name.equals("ol")) {
                            item[0] = false;              // an item left open ends with its list
                            md.endGroup();
                        }
                    }
                }
            }
        }
        if (cells != null) endRow(md, cells, cur);
        flush(md, cur, heading, item);
        if (notes != null && hiddenRuns > 0) {
            notes.add("Hidden-text warning: " + hiddenRuns + " visually hidden HTML text block(s) (display:none / opacity:0 / hidden / white)");
        }
        return md.text();
    }

    /** Every cell starts at a td/th tag, so whatever came before the first one is not a cell. */
    private static void endRow(Md md, List<String> cells, StringBuilder cur) {
        cells.add(cur.toString());
        cur.setLength(0);
        if (!cells.isEmpty()) cells.remove(0);
        md.row(cells);
    }

    private static boolean isHeading(String name) {
        return name.length() == 2 && name.charAt(0) == 'h' && name.charAt(1) >= '1' && name.charAt(1) <= '6';
    }

    private static void flush(Md md, StringBuilder cur, int[] heading, boolean[] item) {
        String t = cur.toString();
        cur.setLength(0);
        if (t.isBlank()) return;
        if (heading[0] > 0) md.heading(heading[0], t);
        else if (item[0]) md.item(t);
        else { md.endGroup(); md.paragraph(t); }
    }

    private static void appendText(StringBuilder cur, String text, boolean pre) {
        if (pre) { cur.append(text); return; }
        for (int k = 0; k < text.length(); k++) {
            char ch = text.charAt(k);
            if (Character.isWhitespace(ch)) {
                if (cur.length() > 0 && cur.charAt(cur.length() - 1) != ' ' && cur.charAt(cur.length() - 1) != '\n') cur.append(' ');
            } else cur.append(ch);
        }
    }

    /** The position just past the tag's closing '>', skipping quoted attribute values. */
    private static int tagEnd(String s, int from) {
        char quote = 0;
        for (int k = from; k < s.length(); k++) {
            char ch = s.charAt(k);
            if (quote != 0) { if (ch == quote) quote = 0; }
            else if (ch == '"' || ch == '\'') quote = ch;
            else if (ch == '>') return k + 1;
        }
        return s.length();
    }

    private static int after(String s, String marker, int from) {
        int k = s.indexOf(marker, from);
        return k < 0 ? s.length() : k + marker.length();
    }

    private static int indexOfIgnoreCase(String s, String needle, int from) {
        for (int k = from; k <= s.length() - needle.length(); k++) if (s.regionMatches(true, k, needle, 0, needle.length())) return k;
        return -1;
    }

    // ---- character references ----

    /** Replaces &name; &#123; and &#x1F; references. Unknown names are left as written. */
    static String decode(String s) {
        int amp = s.indexOf('&');
        if (amp < 0) return s;
        StringBuilder out = new StringBuilder(s.length());
        int i = 0;
        while (amp >= 0) {
            out.append(s, i, amp);
            int semi = s.indexOf(';', amp);
            String ref = semi > amp && semi - amp <= 32 ? s.substring(amp + 1, semi) : null;
            String rep = ref == null ? null : reference(ref);
            if (rep == null) { out.append('&'); i = amp + 1; }
            else { out.append(rep); i = semi + 1; }
            amp = s.indexOf('&', i);
        }
        return out.append(s, i, s.length()).toString();
    }

    private static String reference(String ref) {
        if (ref.startsWith("#")) {
            try {
                int cp = ref.length() > 1 && (ref.charAt(1) == 'x' || ref.charAt(1) == 'X')
                        ? Integer.parseInt(ref.substring(2), 16) : Integer.parseInt(ref.substring(1));
                return Character.isValidCodePoint(cp) && cp != 0 ? new String(Character.toChars(cp)) : "\ufffd";
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return ENTITIES.get(ref);
    }

    private static final Map<String, String> ENTITIES = new HashMap<>();
    static {
        String[] pairs = {"amp", "&", "lt", "<", "gt", ">", "quot", "\"", "apos", "'", "nbsp", " ", "ensp", " ", "emsp", " ",
            "thinsp", " ", "mdash", "\u2014", "ndash", "\u2013", "hellip", "\u2026", "lsquo", "\u2018", "rsquo", "\u2019",
            "ldquo", "\u201c", "rdquo", "\u201d", "sbquo", "\u201a", "bdquo", "\u201e", "laquo", "\u00ab", "raquo", "\u00bb",
            "bull", "\u2022", "middot", "\u00b7", "copy", "\u00a9", "reg", "\u00ae", "trade", "\u2122", "deg", "\u00b0",
            "plusmn", "\u00b1", "times", "\u00d7", "divide", "\u00f7", "minus", "\u2212", "euro", "\u20ac", "pound", "\u00a3",
            "yen", "\u00a5", "cent", "\u00a2", "sect", "\u00a7", "para", "\u00b6", "dagger", "\u2020", "Dagger", "\u2021",
            "rarr", "\u2192", "larr", "\u2190", "uarr", "\u2191", "darr", "\u2193", "harr", "\u2194", "le", "\u2264", "ge", "\u2265",
            "ne", "\u2260", "asymp", "\u2248", "infin", "\u221e", "frac12", "\u00bd", "frac14", "\u00bc", "frac34", "\u00be",
            "szlig", "\u00df", "aelig", "\u00e6", "AElig", "\u00c6", "oelig", "\u0153", "OElig", "\u0152", "oslash", "\u00f8",
            "Oslash", "\u00d8", "eth", "\u00f0", "thorn", "\u00fe", "iexcl", "\u00a1", "iquest", "\u00bf", "shy", "\u00ad",
            "zwj", "", "zwnj", "", "lrm", "", "rlm", ""};
        for (int k = 0; k < pairs.length; k += 2) ENTITIES.put(pairs[k], pairs[k + 1]);
        // Accented letters follow one pattern: &eacute; &Uuml; &ccedil; &aring; &ntilde; ...
        String[][] marks = {{"acute", "\u0301"}, {"grave", "\u0300"}, {"circ", "\u0302"}, {"uml", "\u0308"}, {"tilde", "\u0303"},
            {"cedil", "\u0327"}, {"ring", "\u030a"}};
        for (char base : "aeiouycnAEIOUYCN".toCharArray()) {
            for (String[] m : marks) {
                String composed = java.text.Normalizer.normalize(base + m[1], java.text.Normalizer.Form.NFC);
                if (composed.length() == 1) ENTITIES.put(base + m[0], composed);
            }
        }
    }
}
