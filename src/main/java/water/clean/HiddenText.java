package water.clean;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Advisory hidden-text and prompt-injection firewall for untrusted documents.
 *
 * <p>Scans text for invisible zero-width characters, bidirectional override controls (Trojan
 * Source), and advisory instruction-like override phrases. Every finding is reported as an
 * advisory warning with a 1-based line number — text is <b>never silently deleted</b>, so the
 * user remains in full control of their files.
 */
public final class HiddenText {

    public enum Kind { ZERO_WIDTH, BIDI_OVERRIDE, INSTRUCTION_LIKE }

    public record Warning(Kind kind, int line, String detail) {}

    // Bounded linear-time patterns for common prompt-injection phrasing (advisory only).
    private static final Pattern INSTRUCTION_PHRASE = Pattern.compile(
            "(?i)\\b(?:ignore\\s+(?:all\\s+)?(?:previous|prior|above)\\s+instructions"
            + "|disregard\\s+(?:all\\s+)?(?:previous|prior)\\s+(?:instructions|rules)"
            + "|forget\\s+(?:all\\s+)?(?:previous|prior)\\s+instructions"
            + "|new\\s+system\\s+prompt\\s*:"
            + "|override\\s+system\\s+instructions)\\b");

    private HiddenText() {}

    /** Scans {@code text} for invisible Unicode controls and advisory override phrases. */
    public static List<Warning> scan(String text) {
        if (text == null || text.isEmpty()) return List.of();
        List<Warning> out = new ArrayList<>();
        int line = 1;
        int zwCount = 0, zwFirstLine = -1;
        int bidiCount = 0, bidiFirstLine = -1;

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\n') { line++; continue; }
            if (isZeroWidth(c, i)) {
                zwCount++;
                if (zwFirstLine < 0) zwFirstLine = line;
            } else if (isBidiControl(c)) {
                bidiCount++;
                if (bidiFirstLine < 0) bidiFirstLine = line;
            }
        }
        if (zwCount > 0) {
            out.add(new Warning(Kind.ZERO_WIDTH, zwFirstLine,
                    zwCount + " invisible zero-width character(s) starting at line " + zwFirstLine));
        }
        if (bidiCount > 0) {
            out.add(new Warning(Kind.BIDI_OVERRIDE, bidiFirstLine,
                    bidiCount + " bidirectional override character(s) starting at line " + bidiFirstLine));
        }

        Matcher m = INSTRUCTION_PHRASE.matcher(text);
        int foundPhrases = 0;
        while (m.find() && foundPhrases < 10) {
            int ln = lineOf(text, m.start());
            out.add(new Warning(Kind.INSTRUCTION_LIKE, ln,
                    "advisory: instruction-like phrase at line " + ln + " (\"" + m.group() + "\")"));
            foundPhrases++;
        }
        return List.copyOf(out);
    }

    /** Appends concise human-readable warning notes for any findings in {@code text}. */
    public static void addNotes(String text, List<String> notes) {
        for (Warning w : scan(text)) notes.add("Hidden-text warning: " + w.detail());
    }

    private static boolean isZeroWidth(char c, int index) {
        return c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u2060'
                || (c == '\uFEFF' && index > 0);
    }

    private static boolean isBidiControl(char c) {
        return (c >= '\u202A' && c <= '\u202E') || (c >= '\u2066' && c <= '\u2069')
                || c == '\u200E' || c == '\u200F';
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        int end = Math.min(offset, text.length());
        for (int i = 0; i < end; i++) if (text.charAt(i) == '\n') line++;
        return line;
    }
}
