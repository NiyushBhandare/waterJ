package water.index;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.List;
import java.util.Random;
import water.index.Trie.Suggestion;
import water.testkit.Test;

class RadixTrieTest {

    private static final long SEED = 493L;

    @Test void edgeSplitsAndCountsAccumulateCorrectly() {
        RadixTrie rt = new RadixTrie();
        rt.add("cartographer", 3);
        rt.add("cart", 5);
        rt.add("car", 9);
        rt.add("carbon", 4);
        rt.add("car", 2); // now 11

        equal(4, rt.size(), "four distinct words");
        equal(List.of(new Suggestion("car", 11), new Suggestion("cart", 5)), rt.top("ca", 2), "top 2 for ca");
        equal(List.of(new Suggestion("cart", 5), new Suggestion("cartographer", 3)), rt.top("cart", 5), "prefix at split");
        equal(List.of(new Suggestion("cartographer", 3)), rt.top("carto", 5), "prefix ending mid-edge");
        equal(List.of(), rt.top("cartz", 5), "diverging mid-edge returns empty");
        isTrue(rt.nodeCount() <= 6, "compressed node count stays tiny: " + rt.nodeCount());
    }

    @Test void edgeCasesAndBadInput() {
        RadixTrie rt = new RadixTrie();
        equal(List.of(), rt.top("", 5), "empty radix trie");
        equal(List.of(), rt.top("abc", 0), "k = 0");
        throwsA(IllegalArgumentException.class, () -> rt.add("", 1), "empty word");
        throwsA(IllegalArgumentException.class, () -> rt.add(null, 1), "null word");
        throwsA(IllegalArgumentException.class, () -> rt.add("a", 0), "zero count");
        throwsA(IllegalArgumentException.class, () -> rt.top(null, 3), "null prefix");
        throwsA(IllegalArgumentException.class, () -> rt.top("a", -1), "negative k");
    }

    /** Oracle test: RadixTrie must agree bit-for-bit with plain Trie across 5,000 random queries. */
    @Test void matchesPlainTrieOnRandomVocabulariesAndCompressesNodes() {
        Random rng = new Random(SEED);
        for (int trial = 0; trial < 100; trial++) {
            Trie plain = new Trie();
            RadixTrie radix = new RadixTrie();
            int inserts = 10 + rng.nextInt(120);
            String[] stems = {"glac", "river", "bloom", "suff", "rad", "comp", "water", "tok"};
            for (int i = 0; i < inserts; i++) {
                String stem = stems[rng.nextInt(stems.length)];
                StringBuilder w = new StringBuilder(stem);
                for (int extra = rng.nextInt(7); extra > 0; extra--) w.append((char) ('a' + rng.nextInt(6)));
                int c = 1 + rng.nextInt(15);
                plain.add(w.toString(), c);
                radix.add(w.toString(), c);
            }
            equal(plain.size(), radix.size(), "trial " + trial + " size");
            for (int q = 0; q < 50; q++) {
                String stem = stems[rng.nextInt(stems.length)];
                int cut = rng.nextInt(stem.length() + 1);
                String prefix = stem.substring(0, cut) + (rng.nextBoolean() ? "" : (char) ('a' + rng.nextInt(6)));
                int k = rng.nextInt(8);
                equal(plain.top(prefix, k), radix.top(prefix, k), "trial " + trial + " prefix=" + prefix + " k=" + k);
            }
        }

        // Verify significant node compression on realistic long words.
        RadixTrie big = new RadixTrie();
        for (int i = 0; i < 500; i++) big.add("prefix_" + i + "_suffix_compression_test", i + 1);
        // Plain trie would allocate > 15,000 character nodes; RadixTrie needs ~500-1000 nodes.
        isTrue(big.nodeCount() < 1200, "dramatic node compression vs plain trie: " + big.nodeCount());
    }
}
