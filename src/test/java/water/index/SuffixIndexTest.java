package water.index;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.Arrays;
import java.util.List;
import java.util.Random;
import water.testkit.Test;

class SuffixIndexTest {

    private static int[] str(String s) { return s.chars().toArray(); }

    @Test void searchBanana() {
        SuffixIndex idx = new SuffixIndex(str("banana"));
        equal(new int[] {1, 3}, idx.find(str("ana")), "ana");
        equal(new int[] {0}, idx.find(str("banana")), "whole text");
        equal(3, idx.count(str("a")), "count a");
        equal(0, idx.count(str("nab")), "absent");
        equal(0, idx.count(str("bananas")), "pattern longer than text");
    }

    @Test void searchEdgeCases() {
        throwsA(IllegalArgumentException.class, () -> new SuffixIndex(str("abc")).count(new int[0]), "empty pattern");
        equal(0, new SuffixIndex(new int[0]).count(str("a")), "empty text");
        equal(100_000 - 2, new SuffixIndex(new int[100_000]).count(new int[3]), "overlapping matches in a^n");
    }

    /** 10,000 random texts x 3 patterns: half drawn from the text so hits are common. */
    @Test void searchAgainstBruteForce() {
        Random rng = new Random(7L);
        for (int trial = 0; trial < 10_000; trial++) {
            int sigma = 1 + rng.nextInt(4);
            int[] s = BruteForce.random(rng, rng.nextInt(200), sigma);
            SuffixIndex idx = new SuffixIndex(s);
            for (int q = 0; q < 3; q++) {
                int m = 1 + rng.nextInt(6);
                int[] p;
                if (s.length >= m && rng.nextBoolean()) {
                    int at = rng.nextInt(s.length - m + 1);
                    p = Arrays.copyOfRange(s, at, at + m);
                } else {
                    p = BruteForce.random(rng, m, sigma);
                }
                equal(BruteForce.occurrences(s, p), idx.find(p), "trial " + trial + " pattern " + Arrays.toString(p));
            }
        }
    }

    @Test void repeatsKnownCase() {
        // "the cat sat. the cat ran." repeated "the cat " (8 chars) at 0 and 13
        SuffixIndex idx = new SuffixIndex(str("the cat sat. the cat ran."));
        List<int[]> iv = idx.repeatedIntervals(8);
        equal(2, iv.size(), "interval count");
        equal(new int[] {0, 8}, iv.get(0), "first");
        equal(new int[] {13, 21}, iv.get(1), "second");
        equal(8, idx.longestRepeat(), "longest repeat");
    }

    @Test void repeatsEdgeCases() {
        throwsA(IllegalArgumentException.class, () -> new SuffixIndex(str("aa")).repeatedIntervals(0), "L=0");
        isTrue(new SuffixIndex(str("abcdef")).repeatedIntervals(1).isEmpty(), "all distinct");
        isTrue(new SuffixIndex(str("abab")).repeatedIntervals(5).isEmpty(), "L longer than text");
        isTrue(new SuffixIndex(new int[0]).repeatedIntervals(3).isEmpty(), "empty text");
        // Overlapping self-repeat: "aaa" has "aa" at 0 and 1, so everything is covered.
        equal(List.of(List.of(0, 3)), asLists(new SuffixIndex(str("aaa")).repeatedIntervals(2)), "aaa, L=2");
    }

    /** 10,000 random texts with tiny alphabets, so repeats of every length show up. */
    @Test void repeatsAgainstBruteForce() {
        Random rng = new Random(99L);
        for (int trial = 0; trial < 10_000; trial++) {
            int[] s = BruteForce.random(rng, rng.nextInt(120), 1 + rng.nextInt(3));
            int L = 1 + rng.nextInt(10);
            SuffixIndex idx = new SuffixIndex(s);
            List<int[]> got = idx.repeatedIntervals(L);
            String ctx = "trial " + trial + " L=" + L + " s=" + Arrays.toString(s);
            isTrue(Arrays.equals(BruteForce.repeatedCoverage(s, L), BruteForce.toCoverage(got, s.length)), "coverage " + ctx);
            for (int i = 1; i < got.size(); i++)
                isTrue(got.get(i - 1)[1] < got.get(i)[0], "intervals merged and sorted " + ctx);
        }
    }

    @Test void redundantKeepsTheFirstCopy() {
        // "the cat " appears at 0 and 13: only the second one is redundant.
        SuffixIndex idx = new SuffixIndex(str("the cat sat. the cat ran."));
        equal(List.of(List.of(13, 21)), asLists(idx.redundantIntervals(8)), "later copy only");
        // Three copies: the first stays. The windows straddling the dots ("bc.", "c.a", ".ab")
        // repeat as well, so everything after the first "abc." is one redundant stretch.
        equal(List.of(List.of(4, 11)), asLists(new SuffixIndex(str("abc.abc.abc")).redundantIntervals(3)), "abc x3");
        equal(List.of(List.of(4, 7), List.of(8, 11)), asLists(new SuffixIndex(str("abc.abc!abc")).redundantIntervals(3)), "different separators: two stretches");
        // Overlapping self-repeat: "aa" at 0 is first; windows at 1 and 2 are later copies.
        equal(List.of(List.of(1, 4)), asLists(new SuffixIndex(str("aaaa")).redundantIntervals(2)), "aaaa, L=2");
        isTrue(new SuffixIndex(str("abcdef")).redundantIntervals(1).isEmpty(), "nothing repeats");
        isTrue(new SuffixIndex(new int[0]).redundantIntervals(2).isEmpty(), "empty text");
        throwsA(IllegalArgumentException.class, () -> new SuffixIndex(str("aa")).redundantIntervals(0), "L=0");
    }

    /** 10,000 random texts. Also checks that redundant positions are a subset of repeated ones. */
    @Test void redundantAgainstBruteForce() {
        Random rng = new Random(123L);
        for (int trial = 0; trial < 10_000; trial++) {
            int[] s = BruteForce.random(rng, rng.nextInt(120), 1 + rng.nextInt(3));
            int L = 1 + rng.nextInt(10);
            SuffixIndex idx = new SuffixIndex(s);
            boolean[] got = BruteForce.toCoverage(idx.redundantIntervals(L), s.length);
            String ctx = "trial " + trial + " L=" + L + " s=" + Arrays.toString(s);
            isTrue(Arrays.equals(BruteForce.redundantCoverage(s, L), got), "coverage " + ctx);
            boolean[] repeated = BruteForce.toCoverage(idx.repeatedIntervals(L), s.length);
            for (int j = 0; j < s.length; j++) isTrue(!got[j] || repeated[j], "redundant implies repeated " + ctx);
        }
    }

    @Test void indexIsImmutable() {
        int[] s = str("abcabc");
        SuffixIndex idx = new SuffixIndex(s);
        s[0] = 'z';
        idx.suffixArray()[0] = 99;
        equal(2, idx.count(str("abc")), "unaffected by caller mutation");
    }

    private static List<List<Integer>> asLists(List<int[]> ivs) {
        return ivs.stream().map(a -> List.of(a[0], a[1])).toList();
    }
}
