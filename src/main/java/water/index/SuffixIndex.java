package water.index;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * A text with its suffix array, inverse and LCP array. Immutable after construction.
 *
 * <p>Memory: four int arrays of length n (text, sa, rank, lcp) = 16n bytes.
 */
public final class SuffixIndex {

    private final int[] text;
    private final int[] sa;
    private final int[] rank;
    private final int[] lcp;

    public SuffixIndex(int[] text) {
        this.text = text.clone();            // callers can't mutate the indexed text afterwards
        this.sa = SuffixArray.build(this.text);
        this.rank = SuffixArray.inverse(sa);
        this.lcp = SuffixArray.lcp(this.text, sa);
    }

    public int length() { return text.length; }

    public int[] suffixArray() { return sa.clone(); }

    public int[] lcpArray() { return lcp.clone(); }

    /** Number of positions where {@code pattern} occurs. O(m log n). */
    public int count(int[] pattern) {
        int[] r = range(pattern);
        return r[1] - r[0];
    }

    /** Start positions of every occurrence, ascending. O(m log n + occ log occ). */
    public int[] find(int[] pattern) {
        int[] r = range(pattern);
        int[] hits = Arrays.copyOfRange(sa, r[0], r[1]);
        Arrays.sort(hits);
        return hits;
    }

    /**
     * Half-open SA interval [lo, hi) of suffixes that start with {@code pattern}.
     * All matches are contiguous in the suffix array, so two binary searches suffice.
     */
    int[] range(int[] pattern) {
        if (pattern.length == 0) throw new IllegalArgumentException("empty pattern");
        int lo = lowerBound(pattern, false);
        int hi = lowerBound(pattern, true);
        return new int[] {lo, hi};
    }

    /** First SA index whose suffix compares >= pattern (or > pattern if {@code strict}). */
    private int lowerBound(int[] pattern, boolean strict) {
        int lo = 0, hi = sa.length;
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            int c = comparePrefix(sa[mid], pattern);
            if (c < 0 || (strict && c == 0)) lo = mid + 1; else hi = mid;
        }
        return lo;
    }

    /** Compares the suffix at {@code pos}, truncated to |pattern|, with pattern. */
    private int comparePrefix(int pos, int[] pattern) {
        int n = text.length;
        for (int i = 0; i < pattern.length; i++) {
            if (pos + i >= n) return -1;     // suffix ran out first: it is a proper prefix, so smaller
            int a = text[pos + i], b = pattern[i];
            if (a != b) return Integer.compare(a, b);
        }
        return 0;
    }

    /**
     * Positions covered by repeated content: position j is covered iff some substring of
     * length >= {@code minLength} that occurs at least twice contains j.
     *
     * <p>Returns merged half-open intervals [start, end), ascending. O(n).
     *
     * <p>Why this is correct: a window of length L at p occurs elsewhere iff the suffix at p shares
     * >= L symbols with its neighbour above or below in the suffix array (the longest common
     * prefix with any other suffix is attained at an adjacent one). Any longer repeat is a union
     * of repeated L-windows, so marking repeated L-windows covers exactly the right positions.
     */
    public List<int[]> repeatedIntervals(int minLength) {
        if (minLength <= 0) throw new IllegalArgumentException("minLength must be positive");
        int n = text.length;
        boolean[] starts = new boolean[n];
        for (int p = 0; p < n; p++) {
            int r = rank[p];
            starts[p] = lcp[r] >= minLength || (r + 1 < n && lcp[r + 1] >= minLength);
        }
        return mergeWindows(starts, minLength);
    }

    /**
     * Positions covered by content that already appeared earlier: position j is covered iff some
     * window of length {@code minLength} containing j equals a window starting at a smaller
     * position. This is what can be dropped while one copy of every repeated window stays.
     *
     * <p>O(n). A maximal run of suffix-array entries whose adjacent LCPs are all >= L is exactly
     * the set of positions sharing one L-symbol window. The smallest position in the run is the
     * first copy; every other member is a later copy.
     */
    public List<int[]> redundantIntervals(int minLength) {
        if (minLength <= 0) throw new IllegalArgumentException("minLength must be positive");
        int n = text.length;
        boolean[] later = new boolean[n];
        for (int i = 0; i < n; ) {
            int j = i + 1, first = sa[i];
            while (j < n && lcp[j] >= minLength) first = Math.min(first, sa[j++]);
            if (j - i > 1) for (int t = i; t < j; t++) later[sa[t]] = sa[t] != first;
            i = j;
        }
        return mergeWindows(later, minLength);
    }

    /** Union of [p, p + length) over all p with starts[p], as merged ascending intervals. */
    private static List<int[]> mergeWindows(boolean[] starts, int length) {
        List<int[]> out = new ArrayList<>();
        int curStart = -1, curEnd = -1;
        for (int p = 0; p < starts.length; p++) {
            if (!starts[p]) continue;
            int end = p + length;             // fits: a marked window always lies inside the text
            if (p <= curEnd) {
                curEnd = Math.max(curEnd, end);
            } else {
                if (curStart >= 0) out.add(new int[] {curStart, curEnd});
                curStart = p;
                curEnd = end;
            }
        }
        if (curStart >= 0) out.add(new int[] {curStart, curEnd});
        return out;
    }

    /** Length of the longest substring occurring at least twice (0 if none). O(n). */
    public int longestRepeat() {
        int best = 0;
        for (int v : lcp) best = Math.max(best, v);
        return best;
    }
}
