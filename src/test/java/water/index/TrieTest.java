package water.index;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import water.index.Trie.Suggestion;
import water.testkit.Test;

class TrieTest {

    private static Trie of(Object... wordsAndCounts) {
        Trie t = new Trie();
        for (int i = 0; i < wordsAndCounts.length; i += 2) t.add((String) wordsAndCounts[i], (int) wordsAndCounts[i + 1]);
        return t;
    }

    @Test void mostFrequentFirst() {
        Trie t = of("water", 5, "wave", 9, "wax", 1, "fire", 100);
        equal(List.of(new Suggestion("wave", 9), new Suggestion("water", 5)), t.top("wa", 2), "top 2 of wa");
        equal(List.of(new Suggestion("fire", 100)), t.top("", 1), "empty prefix = whole trie");
    }

    @Test void tiesBreakAlphabetically() {
        Trie t = of("bb", 3, "ba", 3, "b", 3, "bc", 3);
        equal(List.of("b", "ba", "bb", "bc"), t.top("b", 10).stream().map(Suggestion::word).toList(), "tie order");
    }

    @Test void edgeCases() {
        Trie t = of("water", 2);
        isTrue(t.top("fire", 5).isEmpty(), "absent prefix");
        isTrue(t.top("waterfall", 5).isEmpty(), "prefix longer than any word");
        isTrue(t.top("wa", 0).isEmpty(), "k = 0");
        isTrue(new Trie().top("", 5).isEmpty(), "empty trie");
        equal(List.of(new Suggestion("water", 2)), t.top("water", 5), "prefix is a whole word");
        throwsA(IllegalArgumentException.class, () -> t.add("", 1), "empty word");
        throwsA(IllegalArgumentException.class, () -> t.add("x", 0), "zero count");
        throwsA(IllegalArgumentException.class, () -> t.top("w", -1), "negative k");
    }

    @Test void countsAccumulate() {
        Trie t = of("sea", 1, "see", 2);
        t.add("sea", 5);
        equal(List.of(new Suggestion("sea", 6), new Suggestion("see", 2)), t.top("se", 5), "after second add");
        equal(2, t.size(), "distinct words");
    }

    @Test void accentsAndApostrophes() {
        Trie t = of("caf\u00e9", 4, "cafeteria", 2, "don't", 9, "done", 1);
        equal(List.of("caf\u00e9"), t.top("caf\u00e9", 5).stream().map(Suggestion::word).toList(), "accented prefix");
        equal(List.of("caf\u00e9", "cafeteria"), t.top("caf", 5).stream().map(Suggestion::word).toList(), "shared stem");
        equal(List.of("don't", "done"), t.top("don", 5).stream().map(Suggestion::word).toList(), "apostrophe inside a word");
    }

    /** 5,000 random tries on a 3-letter alphabet (many shared prefixes and tied counts). */
    @Test void randomAgainstBruteForce() {
        Random rng = new Random(42L);
        for (int trial = 0; trial < 5_000; trial++) {
            Trie t = new Trie();
            Map<String, Integer> counts = new HashMap<>();
            int adds = rng.nextInt(60);
            for (int i = 0; i < adds; i++) {
                String w = randomWord(rng, 1 + rng.nextInt(5));
                int c = 1 + rng.nextInt(4);
                t.add(w, c);
                counts.merge(w, c, Integer::sum);
            }
            String prefix = randomWord(rng, rng.nextInt(3));
            int k = rng.nextInt(8);

            List<Suggestion> want = new ArrayList<>();
            counts.forEach((w, c) -> { if (w.startsWith(prefix)) want.add(new Suggestion(w, c)); });
            want.sort((a, b) -> a.count() != b.count() ? Integer.compare(b.count(), a.count()) : a.word().compareTo(b.word()));

            equal(want.subList(0, Math.min(k, want.size())), t.top(prefix, k), "trial " + trial + " prefix '" + prefix + "' k=" + k);
        }
    }

    private static String randomWord(Random rng, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) sb.append((char) ('a' + rng.nextInt(3)));
        return sb.toString();
    }
}
