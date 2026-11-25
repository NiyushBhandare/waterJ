package water.compile;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Computes the diminishing-returns coverage frontier from a single lazy-greedy pass and detects
 * the mathematical "optimal elbow" budget where marginal information gain per token flattens.
 *
 * <p>Elbow detection uses the parameter-free Kneedle / maximum-chord-distance rule: normalize the
 * concave curve {@code (cumulativeCost, cumulativeWeight)} to {@code [0, 1] x [0, 1]} and pick the
 * point maximizing perpendicular distance above the diagonal from {@code (0, 0)} to {@code (1, 1)}.
 *
 * <p>Also provides U-curve (edge-salient) placement for models susceptible to lost-in-the-middle
 * attention decay: highest-gain blocks go at the very beginning and very end, lowest-gain in the
 * middle.
 */
public final class Frontier {

    /** One step along the lazy-greedy coverage curve. */
    public record Point(int rank, int setIndex, long cost, long cumulativeCost, long gain,
                        long cumulativeWeight, double coverageRatio) {}

    /** Complete diminishing-returns trace and its auto-detected elbow. */
    public record Curve(List<Point> points, long totalWeight, long maxCovered, long totalCost,
                        int elbowIndex, long elbowCost, double elbowCoverage) {
        public static Curve empty() {
            return new Curve(List.of(), 0, 0, 0, -1, 0, 0);
        }
    }

    private Frontier() {}

    /**
     * Traces the full unconstrained lazy-greedy trajectory (taking forced sets first, then all
     * remaining sets with positive marginal gain) and identifies the optimal elbow budget.
     *
     * @param sets   sets[i] = sorted distinct element ids
     * @param weight non-negative element weights
     * @param cost   positive cost per set (tokens or words)
     * @param forced pinned set indices taken first
     */
    public static Curve trace(int[][] sets, long[] weight, int[] cost, int[] forced) {
        if (sets.length == 0) return Curve.empty();
        long totalWeight = 0;
        for (long w : weight) totalWeight = Math.addExact(totalWeight, w);

        boolean[] covered = new boolean[weight.length];
        boolean[] used = new boolean[sets.length];
        List<Point> points = new ArrayList<>(sets.length);
        long cumCost = 0;
        long cumWeight = 0;

        for (int f : forced) {
            if (f < 0 || f >= sets.length || used[f]) continue;
            used[f] = true;
            long g = 0;
            for (int el : sets[f]) if (!covered[el]) { covered[el] = true; g = Math.addExact(g, weight[el]); }
            cumCost += cost[f];
            cumWeight += g;
            points.add(new Point(points.size(), f, cost[f], cumCost, g, cumWeight,
                    totalWeight == 0 ? 1.0 : (double) cumWeight / totalWeight));
        }

        PriorityQueue<Entry> heap = new PriorityQueue<>((a, b) -> {
            long left = Math.multiplyExact(a.gain, (long) cost[b.set]);
            long right = Math.multiplyExact(b.gain, (long) cost[a.set]);
            return left != right ? Long.compare(right, left) : Integer.compare(a.set, b.set);
        });
        for (int i = 0; i < sets.length; i++) {
            if (used[i]) continue;
            long g = gain(sets[i], weight, covered);
            if (g > 0) heap.add(new Entry(i, g));
        }

        int round = 0;
        while (!heap.isEmpty()) {
            Entry e = heap.poll();
            if (e.round != round) {
                e.gain = gain(sets[e.set], weight, covered);
                e.round = round;
                if (e.gain > 0) heap.add(e);
                continue;
            }
            cumCost += cost[e.set];
            cumWeight += e.gain;
            for (int el : sets[e.set]) covered[el] = true;
            points.add(new Point(points.size(), e.set, cost[e.set], cumCost, e.gain, cumWeight,
                    totalWeight == 0 ? 1.0 : (double) cumWeight / totalWeight));
            round++;
        }

        if (points.isEmpty()) return new Curve(List.of(), totalWeight, 0, 0, -1, 0, 0);
        int elbow = detectElbow(points, cumCost, cumWeight);
        Point ep = points.get(elbow);
        return new Curve(List.copyOf(points), totalWeight, cumWeight, cumCost, elbow, ep.cumulativeCost(), ep.coverageRatio());
    }

    /**
     * Maximum chord-distance elbow detector on the normalized curve {@code (x, y) in [0, 1]^2}.
     * For a concave curve, the point maximizing {@code y - x} is the exact point of diminishing
     * returns where marginal gain drops below average gain.
     */
    static int detectElbow(List<Point> points, long maxCost, long maxCovered) {
        if (points.size() <= 1 || maxCost <= 0 || maxCovered <= 0) return points.size() - 1;
        int best = points.size() - 1;
        double bestDist = -Double.MAX_VALUE;
        for (int i = 0; i < points.size(); i++) {
            Point p = points.get(i);
            double x = (double) p.cumulativeCost() / maxCost;
            double y = (double) p.cumulativeWeight() / maxCovered;
            double dist = y - x;
            if (dist > bestDist + 1e-12) {
                bestDist = dist;
                best = i;
            }
        }
        return best;
    }

    /**
     * Reorders items ranked best-first into U-curve (edge-salient) order:
     * rank 0 -> start, rank 1 -> end, rank 2 -> second, rank 3 -> second-from-end, ...
     * Places the highest-gain information at the attention-strong boundaries and the lowest-gain
     * items in the middle (Liu et al., "Lost in the Middle").
     */
    public static <T> List<T> edgeSalient(List<T> rankedBestFirst) {
        int n = rankedBestFirst.size();
        if (n <= 2) return List.copyOf(rankedBestFirst);
        @SuppressWarnings("unchecked")
        T[] out = (T[]) new Object[n];
        int lo = 0, hi = n - 1;
        for (int i = 0; i < n; i++) {
            if ((i & 1) == 0) out[lo++] = rankedBestFirst.get(i);
            else out[hi--] = rankedBestFirst.get(i);
        }
        return List.of(out);
    }

    private static long gain(int[] set, long[] weight, boolean[] covered) {
        long g = 0;
        for (int el : set) if (!covered[el]) g = Math.addExact(g, weight[el]);
        return g;
    }

    private static final class Entry {
        final int set;
        long gain;
        int round;
        Entry(int set, long gain) { this.set = set; this.gain = gain; }
    }
}
