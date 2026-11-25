package water.convert;

import java.text.Normalizer;

/**
 * The last step of every conversion: one canonical shape for the text. Unicode NFC; Unix line
 * breaks; no control or invisible formatting characters (zero-width spaces, text-direction
 * overrides, soft hyphens); typographic ligatures spelled out; no-break spaces as spaces; no
 * runs of spaces; at most one blank line between paragraphs.
 */
final class Tidy {
    private Tidy() {}

    static String markdown(String raw) {
        String s = Normalizer.normalize(raw, Normalizer.Form.NFC);
        StringBuilder out = new StringBuilder(s.length());
        int blankRun = 0;
        StringBuilder line = new StringBuilder();
        for (int i = 0; i <= s.length(); ) {
            int cp = i < s.length() ? s.codePointAt(i) : '\n';
            i += i < s.length() ? Character.charCount(cp) : 1;
            if (cp == '\r') continue;
            if (cp == '\n') {
                String l = line.toString().strip();
                line.setLength(0);
                if (l.isEmpty()) { blankRun++; continue; }
                if (out.length() > 0) out.append(blankRun > 0 ? "\n\n" : "\n");
                out.append(l);
                blankRun = 0;
                continue;
            }
            String expanded = LIGATURES.indexOf(cp) >= 0 ? LIGATURE_TEXT[LIGATURES.indexOf(cp)] : null;
            if (expanded != null) { line.append(expanded); continue; }
            if (cp == '\t' || cp == 0xA0 || cp == 0x2007 || cp == 0x202F || Character.getType(cp) == Character.SPACE_SEPARATOR) cp = ' ';
            if (cp == ' ' && (line.length() == 0 || line.charAt(line.length() - 1) == ' ')) continue;
            if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT || cp == 0xFFFD
                    || Character.getType(cp) == Character.UNASSIGNED || Character.getType(cp) == Character.PRIVATE_USE
                    || Character.getType(cp) == Character.SURROGATE) continue;
            line.appendCodePoint(cp);
        }
        return out.toString();
    }

    /** One line of at most {@code max} code points, for messages. */
    static String oneLine(String s, int max) {
        return markdown(s).replace('\n', ' ').codePoints().limit(max)
                .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    private static final String LIGATURES = "\ufb00\ufb01\ufb02\ufb03\ufb04\ufb05\ufb06";
    private static final String[] LIGATURE_TEXT = {"ff", "fi", "fl", "ffi", "ffl", "st", "st"};
}
