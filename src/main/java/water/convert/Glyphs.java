package water.convert;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Glyph names to Unicode (the part of the Adobe Glyph List real fonts use), and the byte
 * encodings simple PDF fonts are built on. Accented letters are not listed one by one: their
 * names follow a pattern ("eacute", "Ccedilla", "zcaron") that is derived from the Unicode
 * character names of Latin-1 and Latin Extended-A.
 */
final class Glyphs {
    private Glyphs() {}

    private static final Map<String, String> NAMES = new HashMap<>();

    static {
        String[] pairs = {
            "space", " ", "exclam", "!", "quotedbl", "\"", "numbersign", "#", "dollar", "$", "percent", "%", "ampersand", "&",
            "quotesingle", "'", "parenleft", "(", "parenright", ")", "asterisk", "*", "plus", "+", "comma", ",", "hyphen", "-",
            "period", ".", "slash", "/", "zero", "0", "one", "1", "two", "2", "three", "3", "four", "4", "five", "5", "six", "6",
            "seven", "7", "eight", "8", "nine", "9", "colon", ":", "semicolon", ";", "less", "<", "equal", "=", "greater", ">",
            "question", "?", "at", "@", "bracketleft", "[", "backslash", "\\", "bracketright", "]", "asciicircum", "^",
            "underscore", "_", "grave", "`", "braceleft", "{", "bar", "|", "braceright", "}", "asciitilde", "~",
            "quoteleft", "\u2018", "quoteright", "\u2019", "quotedblleft", "\u201c", "quotedblright", "\u201d",
            "quotesinglbase", "\u201a", "quotedblbase", "\u201e", "guillemotleft", "\u00ab", "guillemotright", "\u00bb",
            "guilsinglleft", "\u2039", "guilsinglright", "\u203a", "endash", "\u2013", "emdash", "\u2014", "bullet", "\u2022",
            "ellipsis", "\u2026", "dagger", "\u2020", "daggerdbl", "\u2021", "trademark", "\u2122", "copyright", "\u00a9",
            "registered", "\u00ae", "degree", "\u00b0", "section", "\u00a7", "paragraph", "\u00b6", "periodcentered", "\u00b7",
            "minus", "\u2212", "multiply", "\u00d7", "divide", "\u00f7", "plusminus", "\u00b1", "logicalnot", "\u00ac",
            "fi", "fi", "fl", "fl", "ff", "ff", "ffi", "ffi", "ffl", "ffl", "germandbls", "\u00df", "AE", "\u00c6", "ae", "\u00e6",
            "OE", "\u0152", "oe", "\u0153", "Oslash", "\u00d8", "oslash", "\u00f8", "Lslash", "\u0141", "lslash", "\u0142",
            "dotlessi", "\u0131", "Eth", "\u00d0", "eth", "\u00f0", "Thorn", "\u00de", "thorn", "\u00fe",
            "exclamdown", "\u00a1", "questiondown", "\u00bf", "cent", "\u00a2", "sterling", "\u00a3", "yen", "\u00a5",
            "Euro", "\u20ac", "euro", "\u20ac", "florin", "\u0192", "currency", "\u00a4", "brokenbar", "\u00a6", "mu", "\u00b5",
            "ordfeminine", "\u00aa", "ordmasculine", "\u00ba", "onehalf", "\u00bd", "onequarter", "\u00bc", "threequarters", "\u00be",
            "onesuperior", "\u00b9", "twosuperior", "\u00b2", "threesuperior", "\u00b3", "perthousand", "\u2030",
            "nbspace", " ", "nonbreakingspace", " ", "sfthyphen", "", "softhyphen", "", "fraction", "\u2044",
            "arrowright", "\u2192", "arrowleft", "\u2190", "checkmark", "\u2713", "circle", "\u25cb", "uni00A0", " "};
        for (int i = 0; i < pairs.length; i += 2) NAMES.put(pairs[i], pairs[i + 1]);

        // "LATIN SMALL LETTER E WITH ACUTE" -> "eacute", for U+00C0..U+017F.
        Map<String, String> marks = Map.ofEntries(Map.entry("ACUTE", "acute"), Map.entry("GRAVE", "grave"),
                Map.entry("CIRCUMFLEX", "circumflex"), Map.entry("DIAERESIS", "dieresis"), Map.entry("TILDE", "tilde"),
                Map.entry("RING ABOVE", "ring"), Map.entry("CEDILLA", "cedilla"), Map.entry("CARON", "caron"),
                Map.entry("MACRON", "macron"), Map.entry("BREVE", "breve"), Map.entry("OGONEK", "ogonek"),
                Map.entry("DOT ABOVE", "dotaccent"), Map.entry("DOUBLE ACUTE", "hungarumlaut"), Map.entry("STROKE", "slash"));
        for (int cp = 0xC0; cp <= 0x17F; cp++) {
            String n = Character.getName(cp);
            if (n == null || !n.startsWith("LATIN ") || !n.contains(" LETTER ") || !n.contains(" WITH ")) continue;
            String letter = n.substring(n.indexOf(" LETTER ") + 8, n.indexOf(" WITH "));
            String mark = marks.get(n.substring(n.indexOf(" WITH ") + 6));
            if (letter.length() != 1 || mark == null) continue;
            String base = n.contains(" SMALL ") ? letter.toLowerCase(Locale.ROOT) : letter;
            NAMES.putIfAbsent(base + mark, new String(Character.toChars(cp)));
        }
    }

    /** The text a glyph name stands for, or null if unknown. */
    static String unicode(String name) {
        if (name == null || name.isEmpty()) return null;
        String known = NAMES.get(name);
        if (known != null) return known;
        if (name.length() == 1 && Character.isLetterOrDigit(name.charAt(0)) && name.charAt(0) < 128) return name;
        if (name.startsWith("uni") && name.length() >= 7 && (name.length() - 3) % 4 == 0) {      // uni0041, uni00660069
            StringBuilder out = new StringBuilder();
            for (int i = 3; i < name.length(); i += 4) {
                int v = hex(name.substring(i, i + 4));
                if (v < 0) return null;
                out.append((char) v);
            }
            return out.toString();
        }
        if (name.startsWith("u") && name.length() >= 5 && name.length() <= 7) {                  // u1F600
            int v = hex(name.substring(1));
            if (v >= 0 && Character.isValidCodePoint(v)) return new String(Character.toChars(v));
        }
        int dot = name.indexOf('.');
        if (dot > 0) return unicode(name.substring(0, dot));                                       // a.sc, one.oldstyle
        if (name.indexOf('_') > 0) {                                                               // f_f_i
            StringBuilder out = new StringBuilder();
            for (String part : name.split("_")) {
                String u = unicode(part);
                if (u == null) return null;
                out.append(u);
            }
            return out.toString();
        }
        return null;
    }

    private static int hex(String s) {
        try {
            return s.isEmpty() || s.length() > 6 ? -1 : Integer.parseInt(s, 16);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    // ---- simple-font base encodings: 256 strings each ----

    static final String[] WIN_ANSI = table(Charset.forName("windows-1252"));
    static final String[] MAC_ROMAN = Charset.isSupported("x-MacRoman") ? table(Charset.forName("x-MacRoman")) : WIN_ANSI;

    /** Adobe StandardEncoding agrees with ASCII except for the quotes; its upper half is rare in practice. */
    static final String[] STANDARD = WIN_ANSI.clone();
    static {
        STANDARD[0x27] = "\u2019";
        STANDARD[0x60] = "\u2018";
    }

    static String[] encoding(String name) {
        if (name == null) return STANDARD;
        return switch (name) {
            case "MacRomanEncoding" -> MAC_ROMAN;
            case "StandardEncoding" -> STANDARD;
            default -> WIN_ANSI;
        };
    }

    private static String[] table(Charset cs) {
        String[] out = new String[256];
        for (int i = 0; i < 256; i++) {
            String s = new String(new byte[] {(byte) i}, cs);
            out[i] = i < 32 || s.equals("\ufffd") ? null : s;
        }
        return out;
    }

    static String utf16(byte[] b) {
        return new String(b.length % 2 == 0 ? b : java.util.Arrays.copyOf(b, b.length + 1), StandardCharsets.UTF_16BE);
    }
}
