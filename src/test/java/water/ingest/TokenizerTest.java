package water.ingest;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import water.ingest.Tokenizer.Tokens;
import water.testkit.Test;

class TokenizerTest {

    private static List<String> words(String text) {
        List<String> out = new ArrayList<>();
        Tokenizer.tokenize(text, w -> { out.add(w); return 0; });
        return out;
    }

    @Test void splitsOnPunctuationAndLowercases() {
        equal(List.of("hello", "world", "it", "is", "2026"), words("Hello, WORLD! It is 2026."), "words");
    }

    @Test void apostrophesStayInsideWords() {
        equal(List.of("don't", "stop"), words("Don't stop"), "straight");
        equal(List.of("don't"), words("don’t"), "curly apostrophe matches straight");
        equal(List.of("rock", "n", "roll"), words("rock 'n' roll"), "quotes around a word are not part of it");
        equal(List.of("dogs"), words("dogs'"), "trailing apostrophe dropped");
    }

    @Test void edgeCases() {
        equal(List.of(), words(""), "empty");
        equal(List.of(), words(" \n\t ... --- !!! "), "no word characters");
        equal(List.of("a"), words("a"), "single letter");
    }

    /** An accent typed as a separate combining mark must not split the word or change its identity. */
    @Test void accentsStayAttached() {
        equal(List.of("caf\u00e9"), words("cafe\u0301"), "e + combining acute = \u00e9");
        equal(words("na\u00efve r\u00e9sum\u00e9"), words("nai\u0308ve re\u0301sume\u0301"), "composed and decomposed spellings match");
        equal(List.of("caf\u00e9", "au", "lait"), words("CAF\u00c9 au lait"), "accented capitals lowercase correctly");
    }

    @Test void commonEnglishShapes() {
        equal(List.of("well", "known"), words("well-known"), "hyphens split");
        equal(List.of("the", "u", "s", "economy"), words("the U.S. economy"), "abbreviation dots split");
        equal(List.of("3", "14", "and", "1", "000"), words("3.14 and 1,000"), "number punctuation splits");
        equal(List.of("o'brien's", "o'clock"), words("O'Brien's o'clock"), "names and fixed forms with apostrophes");
        equal(List.of("word", "word"), words("\u201cword\u201d \u2018word\u2019"), "curly quotes are not part of the word");
    }

    @Test void offsetsPointBackIntoTheOriginalText() {
        String text = "  The quick—brown 🌊 fox's den.\n";
        List<String> seen = new ArrayList<>();
        Tokens t = Tokenizer.tokenize(text, w -> { seen.add(w); return seen.size() - 1; });
        equal(List.of("the", "quick", "brown", "fox's", "den"), seen, "words");
        for (int i = 0; i < t.size(); i++)
            equal(seen.get(i), Tokenizer.normalize(text.substring(t.start()[i], t.end()[i])), "slice of token " + i);
    }

    /** Random strings from an awkward alphabet: offsets are always ordered, in range, and exact. */
    @Test void randomTextKeepsOffsetInvariants() {
        String[] pieces = {"a", "B", "9", " ", "'", "\u2019", "\n", ".", "\u00e9", "e\u0301", "\u0301", "\ud83c\udf0a", "\u201c", "-"};
        Random rng = new Random(8L);
        for (int trial = 0; trial < 5_000; trial++) {
            StringBuilder sb = new StringBuilder();
            for (int i = rng.nextInt(40); i > 0; i--) sb.append(pieces[rng.nextInt(pieces.length)]);
            String text = sb.toString();
            List<String> seen = new ArrayList<>();
            Tokens t = Tokenizer.tokenize(text, w -> { seen.add(w); return 0; });
            int prevEnd = 0;
            for (int i = 0; i < t.size(); i++) {
                int s = t.start()[i], e = t.end()[i];
                isTrue(prevEnd <= s && s < e && e <= text.length(), "ordered offsets in trial " + trial);
                isTrue(Character.isLetterOrDigit(text.codePointAt(s)), "token starts on a letter or digit, trial " + trial);
                equal(seen.get(i), Tokenizer.normalize(text.substring(s, e)), "slice, trial " + trial);
                prevEnd = e;
            }
        }
    }

    @Test void queriesDoNotGrowTheVocabulary() {
        Vocabulary v = new Vocabulary();
        Tokenizer.tokenize("river water river", v::intern);
        Tokens q = Tokenizer.tokenize("water lava", v::lookup);
        equal(new int[] {1, -1}, q.ids(), "known id, then -1 for unknown");
        equal(2, v.size(), "size unchanged by the query");
        equal(2, v.count(v.lookup("river")), "counts");
    }
}
