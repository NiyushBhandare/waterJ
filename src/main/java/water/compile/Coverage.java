package water.compile;

import java.util.ArrayList;
import java.util.List;
import java.util.PriorityQueue;

/**
 * Budgeted maximum coverage: choose sets whose total cost fits a budget so that the total
 * weight of covered elements is as large as possible. NP-hard, so this is an approximation.
 *
 * <p>Algorithm (Khuller, Moss and Naor, 1999): run the greedy that always takes the affordable
 * set with the best new-weight-per-cost, then return whichever is better: that greedy result
 * or the single best affordable set. Guarantee: at least (1 - 1/e)/2 = 0.316 of the optimum.
 * Neither half has a guarantee alone. This never claims the result is optimal.
 *
 * <p>The greedy is the lazy variant (Minoux, 1978). Coverage is submodular: a set's new weight
 * can only shrink as more gets covered, so an old value is an upper bound. We keep old values in
 * a heap and recompute only the top one. Same picks as recomputing everything every round,
 * with far fewer evaluations.
 *
 * <p>All arithmetic is exact (long, compared by cross-multiplication): no floating point.
 */
public final class Coverage {

    /** Lower bound on (covered weight) / (optimal covered weight). */
    public static final double GUARANTEE = (1 - 1 / Math.E) / 2;

    /** Tighter Khuller-Moss-Naor partial-enumeration bound: (1 - 1/e) ~= 0.6321. */
    public static final double PRECISE_GUARANTEE = 1 - 1 / Math.E;

    /** Maximum candidate pool size for O(P^3) partial enumeration in {@link #selectPrecise}. */
    public static final int MAX_PRECISE_SETS = 60;

    /** {@code chosen} lists set indices in the order they were picked. */
    public record Result(int[] chosen, long covered, long cost) {}

    private Coverage() {}

    /**
     * @param sets   sets[i] = element ids, strictly increasing
     * @param weight weight[e] >= 0 for each element e
     * @param cost   cost[i] > 0 for each set
     * @param budget maximum total cost
     */
    public static Result select(int[][] sets, long[] weight, int[] cost, long budget) {
        validate(sets, weight, cost, budget);
        Result greedy = lazyGreedy(sets, weight, cost, budget);
        Result single = bestSingle(sets, weight, cost, budget);
        return single.covered() > greedy.covered() ? single : greedy;
    }

    /**
     * Precise mode (Khuller, Moss &amp; Naor, 1999, Theorem 1): enumerates every affordable seed of
     * size 1, 2, or 3, completes each 3-set seed with {@link #lazyGreedy}, and returns the best
     * solution found. Raises the proven approximation guarantee from {@code (1 - 1/e)/2 ~= 0.316}
     * to {@code (1 - 1/e) ~= 0.632}. Bounded to {@link #MAX_PRECISE_SETS} sets because seed count
     * grows as {@code O(P^3)}.
     */
    public static Result selectPrecise(int[][] sets, long[] weight, int[] cost, long budget) {
        validate(sets, weight, cost, budget);
        int n = sets.length;
        if (n > MAX_PRECISE_SETS) {
            throw new IllegalArgumentException("precise mode supports at most " + MAX_PRECISE_SETS + " sets (got " + n + ")");
        }
        if (n == 0 || budget == 0) return new Result(new int[0], 0, 0);

        // Start from fast greedy+single as baseline, then check all 1-set, 2-set, and 3-set+greedy seeds.
        Result best = select(sets, weight, cost, budget);

        for (int i = 0; i < n; i++) {
            long ci = cost[i];
            if (ci > budget) continue;
            for (int j = i + 1; j < n; j++) {
                long cij = ci + cost[j];
                if (cij > budget) continue;
                long w2 = coveredWeight(sets, weight, i, j);
                if (w2 > best.covered()) best = new Result(new int[] {i, j}, w2, cij);
                for (int l = j + 1; l < n; l++) {
                    long cijl = cij + cost[l];
                    if (cijl > budget) continue;
                    Result r = seededGreedy(sets, weight, cost, budget, i, j, l);
                    if (r.covered() > best.covered()) best = r;
                }
            }
        }
        return best;
    }

    /** Precise mode with pinned sets taken first; the (1 - 1/e) bound holds on the residual problem. */
    public static Result selectPrecise(int[][] sets, long[] weight, int[] cost, long budget, int[] forced) {
        validate(sets, weight, cost, budget);
        if (forced.length == 0) return selectPrecise(sets, weight, cost, budget);
        boolean[] isForced = new boolean[sets.length];
        long forcedCost = 0, forcedCovered = 0;
        long[] residual = weight.clone();
        for (int f : forced) {
            if (f < 0 || f >= sets.length || isForced[f]) throw new IllegalArgumentException("forced sets must be distinct indices");
            isForced[f] = true;
            forcedCost += cost[f];
            for (int el : sets[f]) { forcedCovered += residual[el]; residual[el] = 0; }
        }
        long residualBudget = Math.max(0, budget - forcedCost);
        int[] map = new int[sets.length - forced.length];
        int[][] rest = new int[map.length][];
        int[] restCost = new int[map.length];
        for (int i = 0, j = 0; i < sets.length; i++) {
            if (isForced[i]) continue;
            map[j] = i;
            rest[j] = sets[i];
            restCost[j++] = cost[i];
        }
        Result r = rest.length <= MAX_PRECISE_SETS
                ? selectPrecise(rest, residual, restCost, residualBudget)
                : select(rest, residual, restCost, residualBudget);
        int[] chosen = new int[forced.length + r.chosen().length];
        System.arraycopy(forced, 0, chosen, 0, forced.length);
        for (int i = 0; i < r.chosen().length; i++) chosen[forced.length + i] = map[r.chosen()[i]];
        return new Result(chosen, forcedCovered + r.covered(), forcedCost + r.cost());
    }

    private static long coveredWeight(int[][] sets, long[] weight, int a, int b) {
        boolean[] seen = new boolean[weight.length];
        long total = 0;
        for (int el : sets[a]) if (!seen[el]) { seen[el] = true; total = Math.addExact(total, weight[el]); }
        for (int el : sets[b]) if (!seen[el]) { seen[el] = true; total = Math.addExact(total, weight[el]); }
        return total;
    }

    private static Result seededGreedy(int[][] sets, long[] weight, int[] cost, long budget, int a, int b, int c) {
        boolean[] covered = new boolean[weight.length];
        long seedWeight = 0;
        for (int idx : new int[] {a, b, c}) {
            for (int el : sets[idx]) {
                if (!covered[el]) { covered[el] = true; seedWeight = Math.addExact(seedWeight, weight[el]); }
            }
        }
        long remaining = budget - cost[a] - cost[b] - cost[c];
        PriorityQueue<Entry> heap = new PriorityQueue<>((x, y) -> {
            long left = Math.multiplyExact(x.gain, (long) cost[y.set]);
            long right = Math.multiplyExact(y.gain, (long) cost[x.set]);
            return left != right ? Long.compare(right, left) : Integer.compare(x.set, y.set);
        });
        for (int i = 0; i < sets.length; i++) {
            if (i == a || i == b || i == c || cost[i] > remaining) continue;
            long g = gain(sets[i], weight, covered);
            if (g > 0) heap.add(new Entry(i, g));
        }
        List<Integer> chosen = new ArrayList<>();
        chosen.add(a); chosen.add(b); chosen.add(c);
        long total = seedWeight;
        int round = 0;
        while (!heap.isEmpty()) {
            Entry e = heap.poll();
            if (cost[e.set] > remaining) continue;
            if (e.round != round) {
                e.gain = gain(sets[e.set], weight, covered);
                e.round = round;
                if (e.gain > 0) heap.add(e);
                continue;
            }
            chosen.add(e.set);
            remaining -= cost[e.set];
            total += e.gain;
            for (int el : sets[e.set]) covered[el] = true;
            round++;
        }
        return new Result(chosen.stream().mapToInt(Integer::intValue).toArray(), total, budget - remaining);
    }

    /**
     * The same, with some sets required: the person pinned them. They are taken first and pay
     * their cost first (even beyond the budget: a pin is an instruction, not a suggestion); the
     * elements they cover count as already covered. The rest is chosen by {@link #select} on that
     * residual problem, so the guarantee holds for the sets that were left to choose.
     *
     * @param forced indices of required sets, distinct, in the order they should be listed
     */
    public static Result select(int[][] sets, long[] weight, int[] cost, long budget, int[] forced) {
        validate(sets, weight, cost, budget);
        if (forced.length == 0) return select(sets, weight, cost, budget);
        boolean[] isForced = new boolean[sets.length];
        long forcedCost = 0, forcedCovered = 0;
        long[] residual = weight.clone();
        for (int f : forced) {
            if (f < 0 || f >= sets.length || isForced[f]) throw new IllegalArgumentException("forced sets must be distinct indices");
            isForced[f] = true;
            forcedCost += cost[f];
            for (int el : sets[f]) { forcedCovered += residual[el]; residual[el] = 0; }
        }
        long residualBudget = Math.max(0, budget - forcedCost);
        int[] map = new int[sets.length - forced.length];
        int[][] rest = new int[map.length][];
        int[] restCost = new int[map.length];
        for (int i = 0, j = 0; i < sets.length; i++) {
            if (isForced[i]) continue;
            map[j] = i;
            rest[j] = sets[i];
            restCost[j++] = cost[i];
        }
        Result r = select(rest, residual, restCost, residualBudget);
        int[] chosen = new int[forced.length + r.chosen().length];
        System.arraycopy(forced, 0, chosen, 0, forced.length);
        for (int i = 0; i < r.chosen().length; i++) chosen[forced.length + i] = map[r.chosen()[i]];
        return new Result(chosen, forcedCovered + r.covered(), forcedCost + r.cost());
    }

    private static final class Entry {
        final int set;
        long gain;
        int round;      // the round in which gain was last computed
        Entry(int set, long gain) { this.set = set; this.gain = gain; }
    }

    static Result lazyGreedy(int[][] sets, long[] weight, int[] cost, long budget) {
        boolean[] covered = new boolean[weight.length];
        // Higher gain/cost first; ties go to the lower index so results are deterministic.
        PriorityQueue<Entry> heap = new PriorityQueue<>((a, b) -> {
            long left = Math.multiplyExact(a.gain, (long) cost[b.set]);
            long right = Math.multiplyExact(b.gain, (long) cost[a.set]);
            return left != right ? Long.compare(right, left) : Integer.compare(a.set, b.set);
        });
        for (int i = 0; i < sets.length; i++) {
            long g = gain(sets[i], weight, covered);
            if (g > 0 && cost[i] <= budget) heap.add(new Entry(i, g));
        }

        List<Integer> chosen = new ArrayList<>();
        long remaining = budget, total = 0;
        int round = 0;
        while (!heap.isEmpty()) {
            Entry e = heap.poll();
            if (cost[e.set] > remaining) continue;          // the budget only shrinks: gone for good
            if (e.round != round) {                         // stale: refresh and let the heap re-rank it
                e.gain = gain(sets[e.set], weight, covered);
                e.round = round;
                if (e.gain > 0) heap.add(e);
                continue;
            }
            // Fresh and still on top: every other entry's bound is no better, so this is the max.
            chosen.add(e.set);
            remaining -= cost[e.set];
            total += e.gain;
            for (int el : sets[e.set]) covered[el] = true;
            round++;
        }
        return new Result(chosen.stream().mapToInt(Integer::intValue).toArray(), total, budget - remaining);
    }

    private static Result bestSingle(int[][] sets, long[] weight, int[] cost, long budget) {
        int best = -1;
        long bestWeight = 0;
        boolean[] none = new boolean[weight.length];
        for (int i = 0; i < sets.length; i++) {
            if (cost[i] > budget) continue;
            long w = gain(sets[i], weight, none);
            if (w > bestWeight) { bestWeight = w; best = i; }
        }
        return best < 0 ? new Result(new int[0], 0, 0) : new Result(new int[] {best}, bestWeight, cost[best]);
    }

    private static long gain(int[] set, long[] weight, boolean[] covered) {
        long g = 0;
        for (int el : set) if (!covered[el]) g = Math.addExact(g, weight[el]);
        return g;
    }

    private static void validate(int[][] sets, long[] weight, int[] cost, long budget) {
        if (sets.length != cost.length) throw new IllegalArgumentException("sets and cost differ in length");
        if (budget < 0) throw new IllegalArgumentException("negative budget");
        for (long w : weight) if (w < 0) throw new IllegalArgumentException("negative weight");
        for (int i = 0; i < sets.length; i++) {
            if (cost[i] <= 0) throw new IllegalArgumentException("cost must be positive: set " + i);
            int prev = -1;
            for (int el : sets[i]) {
                if (el <= prev || el >= weight.length)
                    throw new IllegalArgumentException("set " + i + " must be strictly increasing ids below " + weight.length);
                prev = el;
            }
        }
    }
}
