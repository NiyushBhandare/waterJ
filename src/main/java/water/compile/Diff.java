package water.compile;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The smallest set of word insertions and deletions that turns one text into another: what the
 * sandbox shows when you compare your edited context with the original.
 *
 * <p>Algorithm: Myers, "An O(ND) Difference Algorithm and Its Variations" (1986). Comparing
 * sequences a (length N) and b (length M) is a shortest-path search on an edit graph where
 * diagonal moves (equal elements) are free and horizontal or vertical moves (delete, insert)
 * cost 1. For each edit count d = 0, 1, 2, ... it records, for every diagonal k = x - y, the
 * furthest point reachable with d edits, following free diagonal "snakes" as far as they go.
 * The first d that reaches (N, M) is the edit distance D. Time O((N + M) · D): fast when the
 * texts are similar, which is the case it is used for. Memory O(D²) for the path, because the
 * frontier of step d only spans diagonals -d..d.
 *
 * <p>Equal prefixes and suffixes are stripped first; the search caps D so a comparison of two
 * unrelated texts cannot run away (the result then reports everything as replaced).
 */
public final class Diff {

    public enum Op { EQUAL, INSERT, DELETE }

    /** One run: elements [aFrom, aTo) of a and [bFrom, bTo) of b. EQUAL runs have both, INSERT only b, DELETE only a. */
    public record Run(Op op, int aFrom, int aTo, int bFrom, int bTo) {}

    /** A piece of text for display, in reading order. */
    public record Segment(Op op, String text) {}

    private Diff() {}

    /** The edit script from a to b as runs, or a single delete-all + insert-all when it needs more than maxEdits. */
    public static List<Run> runs(int[] a, int[] b, int maxEdits) {
        int n = a.length, m = b.length, pre = 0, suf = 0;
        while (pre < n && pre < m && a[pre] == b[pre]) pre++;
        while (suf < n - pre && suf < m - pre && a[n - 1 - suf] == b[m - 1 - suf]) suf++;
        List<Run> out = new ArrayList<>();
        if (pre > 0) out.add(new Run(Op.EQUAL, 0, pre, 0, pre));
        middle(a, pre, n - suf, b, pre, m - suf, maxEdits, out);
        if (suf > 0) out.add(new Run(Op.EQUAL, n - suf, n, m - suf, m));
        return merge(out);
    }

    /** Myers' greedy forward search on a[aLo, aHi) and b[bLo, bHi), appending runs to out. */
    private static void middle(int[] a, int aLo, int aHi, int[] b, int bLo, int bHi, int maxEdits, List<Run> out) {
        int n = aHi - aLo, m = bHi - bLo;
        if (n == 0 && m == 0) return;
        if (n == 0) { out.add(new Run(Op.INSERT, aLo, aLo, bLo, bHi)); return; }
        if (m == 0) { out.add(new Run(Op.DELETE, aLo, aHi, bLo, bLo)); return; }
        int max = Math.min(n + m, Math.max(1, maxEdits));
        int offset = max + 1;
        int[] v = new int[2 * max + 3];                 // v[k + offset] = furthest x on diagonal k
        List<int[]> trace = new ArrayList<>();          // trace.get(d) = v for diagonals -d..d, before step d
        int found = -1;
        search:
        for (int d = 0; d <= max; d++) {
            int[] snapshot = new int[2 * d + 1];
            for (int k = -d; k <= d; k++) snapshot[k + d] = v[k + offset];
            trace.add(snapshot);
            for (int k = -d; k <= d; k += 2) {
                // Step down (insert) from diagonal k+1, or right (delete) from k-1, whichever reaches further.
                int x = (k == -d || (k != d && v[k - 1 + offset] < v[k + 1 + offset])) ? v[k + 1 + offset] : v[k - 1 + offset] + 1;
                int y = x - k;
                while (x < n && y < m && a[aLo + x] == b[bLo + y]) { x++; y++; }    // the free snake
                v[k + offset] = x;
                if (x >= n && y >= m) { found = d; break search; }
            }
        }
        if (found < 0) {                                // too different: report a replacement
            out.add(new Run(Op.DELETE, aLo, aHi, bLo, bLo));
            out.add(new Run(Op.INSERT, aHi, aHi, bLo, bHi));
            return;
        }
        // Walk back from (n, m), recovering at each d which neighbour diagonal the path came from.
        List<Run> back = new ArrayList<>();
        int x = n, y = m;
        for (int d = found; d > 0; d--) {
            int[] prev = trace.get(d);                  // v before step d: diagonals -(d-1)..(d-1) are meaningful
            int k = x - y;
            boolean down = k == -d || (k != d && at(prev, d, k - 1) < at(prev, d, k + 1));
            int prevK = down ? k + 1 : k - 1;
            int prevX = at(prev, d, prevK), prevY = prevX - prevK;
            int startX = down ? prevX : prevX + 1, startY = down ? prevY + 1 : prevY;
            if (x > startX) back.add(new Run(Op.EQUAL, aLo + startX, aLo + x, bLo + startY, bLo + y));
            if (down) back.add(new Run(Op.INSERT, aLo + prevX, aLo + prevX, bLo + prevY, bLo + prevY + 1));
            else back.add(new Run(Op.DELETE, aLo + prevX, aLo + prevX + 1, bLo + prevY, bLo + prevY));
            x = prevX;
            y = prevY;
        }
        if (x > 0) back.add(new Run(Op.EQUAL, aLo, aLo + x, bLo, bLo + y));
        for (int i = back.size() - 1; i >= 0; i--) out.add(back.get(i));
    }

    private static int at(int[] snapshot, int d, int k) {
        int i = k + d;
        return i >= 0 && i < snapshot.length ? snapshot[i] : -1;
    }

    /** Joins neighbouring runs of the same kind. */
    private static List<Run> merge(List<Run> runs) {
        List<Run> out = new ArrayList<>();
        for (Run r : runs) {
            if (r.aFrom() == r.aTo() && r.bFrom() == r.bTo()) continue;
            Run last = out.isEmpty() ? null : out.get(out.size() - 1);
            if (last != null && last.op() == r.op() && last.aTo() == r.aFrom() && last.bTo() == r.bFrom())
                out.set(out.size() - 1, new Run(r.op(), last.aFrom(), r.aTo(), last.bFrom(), r.bTo()));
            else out.add(r);
        }
        return out;
    }

    /** The number of insertions plus deletions. */
    public static int distance(List<Run> runs) {
        int d = 0;
        for (Run r : runs) if (r.op() != Op.EQUAL) d += (r.aTo() - r.aFrom()) + (r.bTo() - r.bFrom());
        return d;
    }

    // ---- words ----

    private static final Pattern WORD = Pattern.compile("\\S+");

    /**
     * A word-level comparison of two texts, as display segments. Each word keeps the white space
     * that follows it in its own text, so paragraph breaks survive. Deleted words come from
     * {@code before}; equal and inserted words from {@code after}.
     */
    public static List<Segment> words(String before, String after, int maxEdits) {
        Map<String, Integer> ids = new HashMap<>();
        int[][] wa = spans(before), wb = spans(after);
        int[] a = ids(before, wa, ids), b = ids(after, wb, ids);
        List<Segment> out = new ArrayList<>();
        for (Run r : runs(a, b, maxEdits)) {
            if (r.op() == Op.DELETE) out.add(new Segment(Op.DELETE, piece(before, wa, r.aFrom(), r.aTo())));
            else out.add(new Segment(r.op(), piece(after, wb, r.bFrom(), r.bTo())));
        }
        return out;
    }

    /** spans[0][i], spans[1][i]: where word i starts, and where the next word starts (or the text ends). */
    private static int[][] spans(String s) {
        List<Integer> starts = new ArrayList<>();
        Matcher m = WORD.matcher(s);
        while (m.find()) starts.add(m.start());
        int[][] out = new int[2][starts.size()];
        for (int i = 0; i < starts.size(); i++) {
            out[0][i] = starts.get(i);
            out[1][i] = i + 1 < starts.size() ? starts.get(i + 1) : s.length();
        }
        return out;
    }

    private static int[] ids(String s, int[][] spans, Map<String, Integer> ids) {
        int[] out = new int[spans[0].length];
        Matcher m = WORD.matcher(s);
        for (int i = 0; i < out.length; i++) {
            m.find(spans[0][i]);
            out[i] = ids.computeIfAbsent(m.group(), w -> ids.size());
        }
        return out;
    }

    private static String piece(String s, int[][] spans, int from, int to) {
        return from >= to ? "" : s.substring(spans[0][from], spans[1][to - 1]);
    }
}
