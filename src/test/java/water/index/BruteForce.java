package water.index;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;

/**
 * Obviously-correct reference implementations. Slow on purpose: each is a direct transcription
 * of the definition, so agreeing with it on thousands of random inputs is real evidence.
 */
final class BruteForce {

    private BruteForce() {}

    /** Sort all suffix start positions by comparing the suffixes symbol by symbol. */
    static int[] suffixArray(int[] s) {
        Integer[] idx = new Integer[s.length];
        for (int i = 0; i < s.length; i++) idx[i] = i;
        Arrays.sort(idx, (a, b) -> compareSuffixes(s, a, b));
        return Arrays.stream(idx).mapToInt(Integer::intValue).toArray();
    }

    static int compareSuffixes(int[] s, int a, int b) {
        int n = s.length;
        while (a < n && b < n) {
            if (s[a] != s[b]) return Integer.compare(s[a], s[b]);
            a++; b++;
        }
        return Integer.compare(n - a, n - b);    // the one that ran out is shorter, so smaller
    }

    static int[] lcp(int[] s, int[] sa) {
        int[] out = new int[sa.length];
        for (int i = 1; i < sa.length; i++) {
            int h = 0;
            while (sa[i] + h < s.length && sa[i - 1] + h < s.length && s[sa[i] + h] == s[sa[i - 1] + h]) h++;
            out[i] = h;
        }
        return out;
    }

    /** Every i where pattern matches s starting at i. */
    static int[] occurrences(int[] s, int[] p) {
        List<Integer> hits = new ArrayList<>();
        outer:
        for (int i = 0; i + p.length <= s.length; i++) {
            for (int j = 0; j < p.length; j++) if (s[i + j] != p[j]) continue outer;
            hits.add(i);
        }
        return hits.stream().mapToInt(Integer::intValue).toArray();
    }

    /** covered[j] iff some window of length L containing j occurs at least twice. */
    static boolean[] repeatedCoverage(int[] s, int L) {
        int n = s.length;
        boolean[] covered = new boolean[n];
        for (int p = 0; p + L <= n; p++) {
            boolean repeated = false;
            for (int q = 0; q + L <= n && !repeated; q++) {
                if (q == p) continue;
                repeated = Arrays.equals(s, p, p + L, s, q, q + L);
            }
            if (repeated) for (int j = p; j < p + L; j++) covered[j] = true;
        }
        return covered;
    }

    /** covered[j] iff some window of length L containing j equals a window starting earlier. */
    static boolean[] redundantCoverage(int[] s, int L) {
        int n = s.length;
        boolean[] covered = new boolean[n];
        for (int p = 0; p + L <= n; p++) {
            boolean seenEarlier = false;
            for (int q = 0; q < p && !seenEarlier; q++) seenEarlier = Arrays.equals(s, p, p + L, s, q, q + L);
            if (seenEarlier) for (int j = p; j < p + L; j++) covered[j] = true;
        }
        return covered;
    }

    static boolean[] toCoverage(List<int[]> intervals, int n) {
        boolean[] c = new boolean[n];
        for (int[] iv : intervals) for (int j = iv[0]; j < iv[1]; j++) c[j] = true;
        return c;
    }

    static int[] random(Random rng, int n, int alphabet) {
        int[] s = new int[n];
        for (int i = 0; i < n; i++) s[i] = rng.nextInt(alphabet);
        return s;
    }
}
