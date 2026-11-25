package water.index;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.Random;
import water.testkit.Test;

class SuffixArrayTest {

    @Test void emptyInput() {
        equal(new int[0], SuffixArray.build(new int[0]), "sa of empty");
        equal(new int[0], SuffixArray.lcp(new int[0], new int[0]), "lcp of empty");
    }

    @Test void singleSymbol() {
        equal(new int[] {0}, SuffixArray.build(new int[] {42}), "sa");
        equal(new int[] {0}, SuffixArray.lcp(new int[] {42}, new int[] {0}), "lcp");
    }

    @Test void banana() {
        int[] s = "banana".chars().toArray();
        int[] sa = SuffixArray.build(s);
        equal(new int[] {5, 3, 1, 0, 4, 2}, sa, "sa(banana)");
        equal(new int[] {0, 1, 3, 0, 0, 2}, SuffixArray.lcp(s, sa), "lcp(banana)");
    }

    /** The worst case for comparison-sorting suffixes: every comparison scans to the end. */
    @Test void allEqualSymbols() {
        int n = 100_000;
        int[] s = new int[n];
        int[] sa = SuffixArray.build(s);
        int[] lcp = SuffixArray.lcp(s, sa);
        for (int i = 0; i < n; i++) {
            equal(n - 1 - i, sa[i], "sa[" + i + "] of a^n");
            equal(i, lcp[i], "lcp[" + i + "] of a^n");
        }
    }

    /** Fibonacci words are maximally repetitive without being periodic: a classic hard case. */
    @Test void fibonacciWord() {
        StringBuilder a = new StringBuilder("a"), b = new StringBuilder("ab");
        while (b.length() < 3000) { StringBuilder t = new StringBuilder(b).append(a); a = b; b = t; }
        int[] s = b.chars().toArray();
        int[] sa = SuffixArray.build(s);
        equal(BruteForce.suffixArray(s), sa, "sa(fib)");
        equal(BruteForce.lcp(s, sa), SuffixArray.lcp(s, sa), "lcp(fib)");
    }

    @Test void negativeAndExtremeValues() {
        int[] s = {Integer.MAX_VALUE, -1, Integer.MIN_VALUE, 0, -1, Integer.MAX_VALUE, -1};
        equal(BruteForce.suffixArray(s), SuffixArray.build(s), "sa with extremes");
    }

    /** 12,000 random inputs across alphabet sizes from 1 to 1000 and lengths 0 to 300. */
    @Test void randomAgainstBruteForce() {
        Random rng = new Random(20261111L);
        int[] alphabets = {1, 2, 3, 4, 26, 1000};
        for (int trial = 0; trial < 12_000; trial++) {
            int sigma = alphabets[trial % alphabets.length];
            int n = rng.nextInt(301);
            int[] s = BruteForce.random(rng, n, sigma);
            int[] sa = SuffixArray.build(s);
            String ctx = "trial " + trial + " (n=" + n + ", sigma=" + sigma + ")";
            equal(BruteForce.suffixArray(s), sa, "sa " + ctx);
            equal(BruteForce.lcp(s, sa), SuffixArray.lcp(s, sa), "lcp " + ctx);
        }
    }

    /**
     * Correct output is not enough: a quadratic regression still produces the right answer.
     * On a^n with n = 300,000 the real code takes a few ms per step; a quadratic one does
     * ~4.5e10 symbol comparisons. A 2-second budget is a margin of 50x or more either way.
     */
    @Test void staysSubquadraticOnWorstCase() {
        int[] s = new int[300_000];
        long t0 = System.nanoTime();
        int[] sa = SuffixArray.build(s);
        long t1 = System.nanoTime();
        SuffixArray.lcp(s, sa);
        long t2 = System.nanoTime();
        isTrue((t1 - t0) / 1e6 < 2_000, "build took " + (t1 - t0) / 1e6 + " ms");
        isTrue((t2 - t1) / 1e6 < 2_000, "lcp took " + (t2 - t1) / 1e6 + " ms");
    }

    @Test void inputIsNotModified() {
        int[] s = {3, 1, 2, 1, 3};
        int[] copy = s.clone();
        SuffixArray.build(s);
        equal(copy, s, "input after build");
    }

    @Test void lcpRejectsBadSuffixArray() {
        int[] s = {1, 2, 3};
        throwsA(IllegalArgumentException.class, () -> SuffixArray.lcp(s, new int[] {0, 1}), "wrong length");
        throwsA(IllegalArgumentException.class, () -> SuffixArray.lcp(s, new int[] {0, 0, 1}), "duplicate");
        throwsA(IllegalArgumentException.class, () -> SuffixArray.lcp(s, new int[] {0, 1, 3}), "out of range");
    }
}
