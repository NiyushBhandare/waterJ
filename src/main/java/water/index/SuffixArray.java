package water.index;

import java.util.Arrays;

/**
 * Suffix array construction and LCP array, over integer sequences.
 *
 * <p>Works on {@code int[]} rather than {@code String} so the same code handles characters,
 * word ids, or a whole corpus with unique document separators. Values may be any int
 * (including negatives); they are compressed to dense ranks first.
 *
 * <ul>
 *   <li>{@link #build}: prefix doubling with a stable counting sort per round.
 *       O(n log n) time worst case, O(n) extra space. No input degrades it: "aaaa…" costs
 *       the same as random text, unlike comparison-sorting the suffixes.</li>
 *   <li>{@link #lcp}: Kasai et al. (2001). O(n) time.</li>
 * </ul>
 */
public final class SuffixArray {

    /** Doubling step k reaches at most 2n, then is shifted once more; keep 4n inside int range. */
    static final int MAX_LENGTH = 1 << 29;

    private SuffixArray() {}

    /**
     * Returns {@code sa} where {@code sa[i]} is the start of the i-th smallest suffix of {@code s}.
     * A suffix that is a proper prefix of another sorts first.
     */
    public static int[] build(int[] s) {
        int n = s.length;
        if (n > MAX_LENGTH) throw new IllegalArgumentException("input too long: " + n);
        if (n == 0) return new int[0];

        int[] rank = denseRanks(s);
        int classes = 0;
        for (int r : rank) classes = Math.max(classes, r + 1);

        int[] sa = new int[n];
        int[] count = new int[n + 1];
        countingSortByRank(identity(n), rank, classes, count, sa);

        int[] next = new int[n];
        int[] bySecondKey = new int[n];

        // Invariant at the top of each round: sa orders suffixes by their first k symbols,
        // and rank[i] is the class of suffix i under that order (equal prefix => equal rank).
        for (int k = 1; classes < n; k <<= 1) {
            // Order by second key rank[i + k]. Suffixes with i + k >= n have an empty second
            // half, which sorts before everything, so they go first. The rest come in sa order.
            int idx = 0;
            for (int i = Math.max(0, n - k); i < n; i++) bySecondKey[idx++] = i;
            for (int j = 0; j < n; j++) if (sa[j] >= k) bySecondKey[idx++] = sa[j] - k;

            // Stable sort by first key keeps second-key order among ties: radix sort on the pair.
            countingSortByRank(bySecondKey, rank, classes, count, sa);

            next[sa[0]] = 0;
            int c = 1;
            for (int j = 1; j < n; j++) {
                int a = sa[j - 1], b = sa[j];
                if (rank[a] != rank[b] || secondKey(rank, a, k, n) != secondKey(rank, b, k, n)) c++;
                next[b] = c - 1;
            }
            int[] t = rank; rank = next; next = t;
            classes = c;
        }
        return sa;
    }

    /**
     * Kasai's algorithm. {@code lcp[i]} is the length of the longest common prefix of the
     * suffixes at {@code sa[i-1]} and {@code sa[i]}; {@code lcp[0] = 0}.
     *
     * <p>O(n): h drops by at most 1 per step and never exceeds n, so total work is under 2n.
     */
    public static int[] lcp(int[] s, int[] sa) {
        int n = s.length;
        if (sa.length != n) throw new IllegalArgumentException("sa length " + sa.length + " != " + n);
        int[] rank = inverse(sa);
        int[] lcp = new int[n];
        int h = 0;
        for (int i = 0; i < n; i++) {
            int r = rank[i];
            if (r == 0) { h = 0; continue; }
            int j = sa[r - 1];
            while (i + h < n && j + h < n && s[i + h] == s[j + h]) h++;
            lcp[r] = h;
            if (h > 0) h--;
        }
        return lcp;
    }

    /** rank[sa[i]] = i. Rejects anything that is not a permutation of 0..n-1. */
    static int[] inverse(int[] sa) {
        int n = sa.length;
        int[] rank = new int[n];
        Arrays.fill(rank, -1);
        for (int i = 0; i < n; i++) {
            int p = sa[i];
            if (p < 0 || p >= n || rank[p] != -1) throw new IllegalArgumentException("not a permutation");
            rank[p] = i;
        }
        return rank;
    }

    private static int secondKey(int[] rank, int i, int k, int n) {
        return i + k < n ? rank[i + k] : -1;
    }

    /** Stable counting sort of {@code order} by {@code rank[]}, written into {@code out}. */
    private static void countingSortByRank(int[] order, int[] rank, int classes, int[] count, int[] out) {
        Arrays.fill(count, 0, classes, 0);
        for (int i : order) count[rank[i]]++;
        for (int c = 1; c < classes; c++) count[c] += count[c - 1];
        for (int j = order.length - 1; j >= 0; j--) {
            int i = order[j];
            out[--count[rank[i]]] = i;
        }
    }

    /** Maps arbitrary ints to 0..u-1 preserving order. O(n log n). */
    private static int[] denseRanks(int[] s) {
        int[] sorted = s.clone();
        Arrays.sort(sorted);
        int u = 0;
        for (int i = 0; i < sorted.length; i++) {
            if (i == 0 || sorted[i] != sorted[i - 1]) sorted[u++] = sorted[i];
        }
        int[] r = new int[s.length];
        for (int i = 0; i < s.length; i++) r[i] = Arrays.binarySearch(sorted, 0, u, s[i]);
        return r;
    }

    private static int[] identity(int n) {
        int[] a = new int[n];
        for (int i = 0; i < n; i++) a[i] = i;
        return a;
    }
}
