package water.ingest;

/**
 * Deterministic, zero-dependency LLM token estimator calibrated to modern BPE tokenizers
 * (cl100k_base / o200k_base / Claude / Gemini).
 *
 * <p>Real LLM budgets are billed and truncated in subword tokens, not whitespace-separated words:
 * English prose averages ~1.3 tokens per word, whereas code identifiers, JSON, URLs and long
 * numbers split into 2-4x more tokens. This estimator runs in O(n) time with zero allocations.
 */
public final class TokenEstimator {

    private TokenEstimator() {}

    /** Estimates the BPE token count of the entire string. */
    public static int estimate(String text) {
        if (text == null || text.isEmpty()) return 0;
        return estimate(text, 0, text.length());
    }

    /** Estimates the BPE token count of {@code text[start..end)} without allocating a substring. */
    public static int estimate(String text, int start, int end) {
        if (text == null || start >= end) return 0;
        if (start < 0 || end > text.length()) throw new IndexOutOfBoundsException("range [" + start + ", " + end + ") for length " + text.length());

        int tokens = 0;
        int i = start;
        while (i < end) {
            int cp = text.codePointAt(i);
            int charLen = Character.charCount(cp);

            if (Character.isWhitespace(cp)) {
                int nl = 0;
                while (i < end) {
                    int w = text.codePointAt(i);
                    if (!Character.isWhitespace(w)) break;
                    if (w == '\n') nl++;
                    i += Character.charCount(w);
                }
                // Single spaces attach to the following word in BPE; paragraph breaks cost tokens.
                if (nl >= 2) tokens += 1;
                continue;
            }

            if (cp > 0x7F) {
                // Non-ASCII: CJK ideographs and emoji typically take 1-2 BPE tokens each;
                // Latin accented letters group inside words below.
                if (isCjkOrSymbol(cp)) {
                    tokens += charLen == 2 ? 2 : 1;
                    i += charLen;
                    continue;
                }
            }

            if (Character.isLetter(cp)) {
                int runStart = i;
                int letters = 0;
                int camelBreaks = 0;
                boolean prevLower = false;
                while (i < end) {
                    int c = text.codePointAt(i);
                    if (!Character.isLetter(c) && c != '\'' && c != '\u2019') break;
                    if (Character.isUpperCase(c) && prevLower) camelBreaks++;
                    prevLower = Character.isLowerCase(c);
                    letters++;
                    i += Character.charCount(c);
                }
                // Short common words (~1-6 letters) are usually 1 BPE token; longer words split
                // roughly every 4-5 extra characters, and camelCase humps split into subtokens.
                int base = letters <= 6 ? 1 : 1 + (letters - 6 + 4) / 5;
                tokens += Math.max(base, 1 + camelBreaks);
                if (i == runStart) i += charLen;
                continue;
            }

            if (Character.isDigit(cp)) {
                int digits = 0;
                while (i < end && Character.isDigit(text.codePointAt(i))) {
                    digits++;
                    i++;
                }
                // Modern BPE tokenizers chunk digits into groups of 1-3.
                tokens += (digits + 2) / 3;
                continue;
            }

            // Punctuation and operators: repeated runs (e.g. "---", "===") merge; single marks count 1,
            // except trailing sentence punctuation after a word which often shares or adds ~1.
            int punct = 0;
            int first = cp;
            while (i < end) {
                int c = text.codePointAt(i);
                if (c != first || punct >= 4) break;
                punct++;
                i += Character.charCount(c);
            }
            tokens += 1;
        }
        return Math.max(1, tokens);
    }

    private static boolean isCjkOrSymbol(int cp) {
        if (cp >= 0x1F000) return true;
        Character.UnicodeScript script = Character.UnicodeScript.of(cp);
        return script == Character.UnicodeScript.HAN
                || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA
                || script == Character.UnicodeScript.HANGUL;
    }
}
