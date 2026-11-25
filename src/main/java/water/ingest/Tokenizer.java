package water.ingest;

import java.text.Normalizer;
import java.util.Arrays;
import java.util.Locale;
import java.util.function.ToIntFunction;

/**
 * Splits text into word tokens and remembers where each one sits in the original text.
 *
 * <p>Built for English. A word is a run of letters and digits. An apostrophe between two word
 * characters stays inside the word, so "don't" and "river's" are one token each. Accents written
 * as separate combining marks stay attached, so "café" is the same word however it was typed.
 * Words are lowercased for matching; punctuation and spacing are ignored. Offsets are UTF-16
 * indices, the same indexing a JavaScript string uses, so the frontend can highlight directly.
 */
public final class Tokenizer {

    /** Token ids with their [start, end) character offsets in the source text. */
    public record Tokens(int[] ids, int[] start, int[] end) {
        public int size() { return ids.length; }
    }

    private Tokenizer() {}

    /**
     * @param idOf maps a normalised word to its id: {@code Vocabulary::intern} when ingesting,
     *             {@code Vocabulary::lookup} for queries (unknown words then get id -1)
     */
    public static Tokens tokenize(String text, ToIntFunction<String> idOf) {
        int n = text.length();
        int cap = n / 2 + 1;                       // a word needs at least one char plus a gap
        int[] ids = new int[cap], start = new int[cap], end = new int[cap];
        int count = 0;

        for (int i = 0; i < n; ) {
            int cp = text.codePointAt(i);
            if (!Character.isLetterOrDigit(cp)) { i += Character.charCount(cp); continue; }
            int s = i;
            while (i < n) {
                cp = text.codePointAt(i);
                int len = Character.charCount(cp);
                boolean innerApostrophe = isApostrophe(cp) && i + len < n && Character.isLetterOrDigit(text.codePointAt(i + len));
                if (!isWordPart(cp) && !innerApostrophe) break;
                i += len;
            }
            ids[count] = idOf.applyAsInt(normalize(text.substring(s, i)));
            start[count] = s;
            end[count] = i;
            count++;
        }
        return new Tokens(Arrays.copyOf(ids, count), Arrays.copyOf(start, count), Arrays.copyOf(end, count));
    }

    /** Letters, digits, and combining accents (the second half of an "e" + "´" pair). */
    private static boolean isWordPart(int cp) {
        return Character.isLetterOrDigit(cp) || Character.getType(cp) == Character.NON_SPACING_MARK;
    }

    /** Straight or curly. Part of a word only when it sits between two word characters. */
    private static boolean isApostrophe(int cp) {
        return cp == '\'' || cp == 0x2019;
    }

    /** Lowercase, straight apostrophes, NFC: the form in which words are compared. */
    public static String normalize(String word) {
        String w = word.toLowerCase(Locale.ROOT).replace('’', '\'');
        return Normalizer.isNormalized(w, Normalizer.Form.NFC) ? w : Normalizer.normalize(w, Normalizer.Form.NFC);
    }
}
