package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import water.compile.Diff.Op;
import water.compile.Diff.Run;
import water.compile.Diff.Segment;
import water.testkit.Test;

class DiffTest {

    /** Reference: the longest common subsequence by dynamic programming, O(N·M). D = N + M - 2·LCS. */
    static int lcs(int[] a, int[] b) {
        int[][] t = new int[a.length + 1][b.length + 1];
        for (int i = 1; i <= a.length; i++)
            for (int j = 1; j <= b.length; j++)
                t[i][j] = a[i - 1] == b[j - 1] ? t[i - 1][j - 1] + 1 : Math.max(t[i - 1][j], t[i][j - 1]);
        return t[a.length][b.length];
    }

    /** Replays runs on a and checks they produce b and cover both sequences without gaps. */
    static void replays(int[] a, int[] b, List<Run> runs) {
        List<Integer> out = new ArrayList<>();
        int ai = 0, bi = 0;
        for (Run r : runs) {
            equal(ai, r.aFrom(), "runs tile a");
            equal(bi, r.bFrom(), "runs tile b");
            switch (r.op()) {
                case EQUAL -> {
                    equal(r.aTo() - r.aFrom(), r.bTo() - r.bFrom(), "equal runs have equal lengths");
                    for (int k = 0; k < r.aTo() - r.aFrom(); k++) {
                        equal(a[r.aFrom() + k], b[r.bFrom() + k], "equal means equal");
                        out.add(a[r.aFrom() + k]);
                    }
                }
                case INSERT -> { equal(r.aFrom(), r.aTo(), "inserts take nothing from a"); for (int k = r.bFrom(); k < r.bTo(); k++) out.add(b[k]); }
                case DELETE -> equal(r.bFrom(), r.bTo(), "deletes add nothing from b");
            }
            ai = r.aTo();
            bi = r.bTo();
        }
        equal(a.length, ai, "all of a accounted for");
        equal(b.length, bi, "all of b accounted for");
        equal(b, out.stream().mapToInt(Integer::intValue).toArray(), "the script turns a into b");
    }

    @Test void shortestEditScriptMatchesDynamicProgramming() {
        Random rng = new Random(5);
        for (int round = 0; round < 2000; round++) {
            int[] a = rng.ints(rng.nextInt(14), 0, 1 + rng.nextInt(5)).toArray();
            int[] b = rng.nextBoolean() ? rng.ints(rng.nextInt(14), 0, 1 + rng.nextInt(5)).toArray() : mutate(a, rng);
            List<Run> runs = Diff.runs(a, b, 1000);
            replays(a, b, runs);
            equal(a.length + b.length - 2 * lcs(a, b), Diff.distance(runs), "minimal: D = N + M - 2·LCS");
        }
    }

    @Test void edgeCases() {
        replays(new int[0], new int[0], Diff.runs(new int[0], new int[0], 10));
        equal(List.of(new Run(Op.INSERT, 0, 0, 0, 2)), Diff.runs(new int[0], new int[] {1, 2}, 10), "all inserted");
        equal(List.of(new Run(Op.DELETE, 0, 2, 0, 0)), Diff.runs(new int[] {1, 2}, new int[0], 10), "all deleted");
        equal(List.of(new Run(Op.EQUAL, 0, 3, 0, 3)), Diff.runs(new int[] {1, 2, 3}, new int[] {1, 2, 3}, 10), "identical");
        int[] a = {1, 2, 3, 4, 5, 6}, b = {9, 8, 7, 6, 5, 4};
        List<Run> capped = Diff.runs(a, b, 2);
        replays(a, b, capped);
        isTrue(capped.stream().noneMatch(r -> r.op() == Op.EQUAL), "past the cap: reported as a replacement, still correct");
    }

    @Test void wordsKeepTheirSpacingAndParagraphs() {
        List<Segment> s = Diff.words("Glaciers carve wide valleys.\n\nRivers carve narrow ones.", "Glaciers carve deep, wide valleys.\n\nRivers carve ones.", 100);
        StringBuilder after = new StringBuilder(), before = new StringBuilder();
        for (Segment seg : s) {
            if (seg.op() != Op.DELETE) after.append(seg.text());
            if (seg.op() != Op.INSERT) before.append(seg.text());
        }
        equal("Glaciers carve deep, wide valleys.\n\nRivers carve ones.", after.toString(), "equal + inserted pieces rebuild the new text exactly");
        equal(List.of("deep, "), s.stream().filter(x -> x.op() == Op.INSERT).map(Segment::text).toList(), "one insertion");
        equal(List.of("narrow "), s.stream().filter(x -> x.op() == Op.DELETE).map(Segment::text).toList(), "one deletion");
        isTrue(before.toString().contains("narrow"), "the deletion comes from the old text");
    }

    @Test void similarLongTextsAreFast() {
        Random rng = new Random(9);
        int[] a = rng.ints(200_000, 0, 5000).toArray();
        int[] b = mutate(a, rng);
        long t0 = System.nanoTime();
        List<Run> runs = Diff.runs(a, b, 5000);
        replays(a, b, runs);
        isTrue(Diff.distance(runs) <= 20, "a few edits");
        isTrue(System.nanoTime() - t0 < 2_000_000_000L, "O((N+M)·D), not O(N·M): 200,000 elements in well under 2 s");
    }

    private static int[] mutate(int[] a, Random rng) {
        List<Integer> l = new ArrayList<>();
        for (int x : a) l.add(x);
        for (int m = rng.nextInt(6); m > 0; m--) {
            int at = l.isEmpty() ? 0 : rng.nextInt(l.size() + 1);
            if (rng.nextBoolean() || l.isEmpty() || at == l.size()) l.add(at, rng.nextInt(5));
            else l.remove(at);
        }
        return l.stream().mapToInt(Integer::intValue).toArray();
    }
}
