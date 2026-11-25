package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import water.compile.Coverage.Result;
import water.testkit.Test;

class CoverageTest {

    // ---- references ----------------------------------------------------------------------

    /** The true optimum, by trying every subset. Only for small instances. */
    static long optimum(int[][] sets, long[] weight, int[] cost, long budget) {
        long best = 0;
        for (int mask = 0; mask < 1 << sets.length; mask++) {
            long c = 0;
            boolean[] covered = new boolean[weight.length];
            for (int i = 0; i < sets.length; i++) if ((mask >> i & 1) == 1) { c += cost[i]; for (int e : sets[i]) covered[e] = true; }
            if (c > budget) continue;
            long w = 0;
            for (int e = 0; e < weight.length; e++) if (covered[e]) w += weight[e];
            best = Math.max(best, w);
        }
        return best;
    }

    /** Textbook greedy: recompute every set's gain every round. Same tie-breaking as the lazy one. */
    static Result plainGreedy(int[][] sets, long[] weight, int[] cost, long budget) {
        boolean[] covered = new boolean[weight.length];
        boolean[] used = new boolean[sets.length];
        List<Integer> chosen = new ArrayList<>();
        long remaining = budget, total = 0;
        while (true) {
            int best = -1;
            long bestGain = 0;
            for (int i = 0; i < sets.length; i++) {
                if (used[i] || cost[i] > remaining) continue;
                long g = 0;
                for (int e : sets[i]) if (!covered[e]) g += weight[e];
                if (g > 0 && (best < 0 || g * cost[best] > bestGain * cost[i])) { best = i; bestGain = g; }
            }
            if (best < 0) break;
            used[best] = true;
            chosen.add(best);
            remaining -= cost[best];
            total += bestGain;
            for (int e : sets[best]) covered[e] = true;
        }
        return new Result(chosen.stream().mapToInt(Integer::intValue).toArray(), total, budget - remaining);
    }

    private record Instance(int[][] sets, long[] weight, int[] cost, long budget) {}

    private static Instance random(Random rng, int maxSets) {
        int n = rng.nextInt(maxSets + 1), u = 1 + rng.nextInt(12);
        long[] weight = new long[u];
        for (int e = 0; e < u; e++) weight[e] = rng.nextInt(6);            // zeros included on purpose
        int[][] sets = new int[n][];
        int[] cost = new int[n];
        for (int i = 0; i < n; i++) {
            sets[i] = rng.ints(0, u).limit(rng.nextInt(6)).distinct().sorted().toArray();
            cost[i] = 1 + rng.nextInt(8);
        }
        return new Instance(sets, weight, cost, rng.nextInt(25));
    }

    // ---- tests ---------------------------------------------------------------------------

    @Test void picksObviousBest() {
        int[][] sets = {{0, 1}, {1, 2}, {0, 1, 2, 3}};
        Result r = Coverage.select(sets, new long[] {1, 1, 1, 1}, new int[] {2, 2, 4}, 4);
        equal(4, r.covered(), "covered");
        equal(4, r.cost(), "cost");
    }

    /**
     * The case that breaks ratio-greedy alone: a cheap set with a great ratio blocks the one set
     * that is worth almost everything. Comparing against the best single set is what rescues it.
     */
    @Test void bestSingleSetRescuesGreedy() {
        int[][] sets = {{0}, {1}};
        long[] weight = {2, 10};
        int[] cost = {1, 10};
        equal(2, Coverage.lazyGreedy(sets, weight, cost, 10).covered(), "greedy alone is stuck at 2");
        Result r = Coverage.select(sets, weight, cost, 10);
        equal(10, r.covered(), "select");
        equal(new int[] {1}, r.chosen(), "chosen");
    }

    @Test void edgeCases() {
        Result none = Coverage.select(new int[0][], new long[0], new int[0], 10);
        equal(0, none.covered(), "no sets");
        equal(0, Coverage.select(new int[][] {{0}}, new long[] {5}, new int[] {3}, 0).covered(), "zero budget");
        equal(0, Coverage.select(new int[][] {{0}}, new long[] {5}, new int[] {3}, 2).covered(), "nothing affordable");
        equal(0, Coverage.select(new int[][] {{}, {0}}, new long[] {0}, new int[] {1, 1}, 5).chosen().length, "no weight to gain");
        Result exact = Coverage.select(new int[][] {{0}}, new long[] {5}, new int[] {3}, 3);
        equal(5, exact.covered(), "cost equal to budget fits");
    }

    @Test void rejectsBadInput() {
        long[] w = {1, 1};
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{0}}, w, new int[] {0}, 5), "zero cost");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{0}}, w, new int[] {1}, -1), "negative budget");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{1, 0}}, w, new int[] {1}, 5), "unsorted set");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{0, 0}}, w, new int[] {1}, 5), "repeated element");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{2}}, w, new int[] {1}, 5), "unknown element");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{0}}, new long[] {-1}, new int[] {1}, 5), "negative weight");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(new int[][] {{0}}, w, new int[] {1, 2}, 5), "length mismatch");
    }

    /** Lazy evaluation is an optimisation, not a different algorithm: same picks, same order. */
    @Test void lazyGreedyEqualsPlainGreedy() {
        Random rng = new Random(2026L);
        for (int trial = 0; trial < 20_000; trial++) {
            Instance in = random(rng, 14);
            Result want = plainGreedy(in.sets, in.weight, in.cost, in.budget);
            Result got = Coverage.lazyGreedy(in.sets, in.weight, in.cost, in.budget);
            equal(want.chosen(), got.chosen(), "trial " + trial + " picks");
            equal(want.covered(), got.covered(), "trial " + trial + " covered");
            equal(want.cost(), got.cost(), "trial " + trial + " cost");
        }
    }

    /**
     * 5,000 random instances against the true optimum. The result must fit the budget, be
     * internally consistent, never beat the optimum, and never fall below the proven 0.316 bound.
     */
    @Test void withinGuaranteeOfOptimum() {
        Random rng = new Random(1999L);
        double worst = 1;
        for (int trial = 0; trial < 5_000; trial++) {
            Instance in = random(rng, 12);
            Result r = Coverage.select(in.sets, in.weight, in.cost, in.budget);
            long opt = optimum(in.sets, in.weight, in.cost, in.budget);

            long cost = 0;
            boolean[] covered = new boolean[in.weight.length];
            for (int i : r.chosen()) { cost += in.cost[i]; for (int e : in.sets[i]) covered[e] = true; }
            long weight = 0;
            for (int e = 0; e < covered.length; e++) if (covered[e]) weight += in.weight[e];

            String ctx = "trial " + trial;
            equal(cost, r.cost(), ctx + " reported cost");
            equal(weight, r.covered(), ctx + " reported weight");
            isTrue(cost <= in.budget, ctx + " over budget");
            isTrue(Arrays.stream(r.chosen()).distinct().count() == r.chosen().length, ctx + " set chosen twice");
            isTrue(r.covered() <= opt, ctx + " beats the optimum?");
            isTrue(r.covered() >= Coverage.GUARANTEE * opt, ctx + ": " + r.covered() + " vs optimum " + opt);
            if (opt > 0) worst = Math.min(worst, (double) r.covered() / opt);
        }
        isTrue(worst < 1, "instances should be hard enough that greedy is sometimes suboptimal (worst " + worst + ")");
    }

    @Test void pinnedSetsAreAlwaysTakenAndTheRestKeepsTheGuarantee() {
        Random rng = new Random(11);
        for (int round = 0; round < 400; round++) {
            Instance in = random(rng, 9);
            int n = in.sets().length;
            int[] forced = rng.ints(0, Math.max(1, n)).limit(n == 0 ? 0 : rng.nextInt(3)).distinct().toArray();
            Result r = Coverage.select(in.sets(), in.weight(), in.cost(), in.budget(), forced);
            equal(forced, Arrays.copyOf(r.chosen(), forced.length), "pins first, in order");
            isTrue(Arrays.stream(r.chosen()).distinct().count() == r.chosen().length, "no set twice");

            long forcedCost = Arrays.stream(forced).map(f -> in.cost()[f]).sum();
            long restCost = Arrays.stream(r.chosen()).skip(forced.length).map(c -> in.cost()[c]).sum();
            isTrue(restCost <= Math.max(0, in.budget() - forcedCost), "the rest fits what the pins left");
            equal(forcedCost + restCost, r.cost(), "cost reported truly");

            boolean[] covered = new boolean[in.weight().length];
            for (int c : r.chosen()) for (int e : in.sets()[c]) covered[e] = true;
            long w = 0;
            for (int e = 0; e < covered.length; e++) if (covered[e]) w += in.weight()[e];
            equal(w, r.covered(), "covered weight reported truly");

            // The residual problem: what the pins left uncovered, with what they left of the budget.
            long[] residual = in.weight().clone();
            long pinned = 0;
            for (int f : forced) for (int e : in.sets()[f]) { pinned += residual[e]; residual[e] = 0; }
            boolean[] isForced = new boolean[n];
            for (int f : forced) isForced[f] = true;
            int[][] rest = java.util.stream.IntStream.range(0, n).filter(i -> !isForced[i]).mapToObj(i -> in.sets()[i]).toArray(int[][]::new);
            int[] restCosts = java.util.stream.IntStream.range(0, n).filter(i -> !isForced[i]).map(i -> in.cost()[i]).toArray();
            long best = optimum(rest, residual, restCosts, Math.max(0, in.budget() - forcedCost));
            isTrue(r.covered() - pinned >= Coverage.GUARANTEE * best - 1e-9, "guarantee on the residual: " + (r.covered() - pinned) + " vs optimum " + best);
        }
    }

    @Test void pinsBeyondTheBudgetStillGoIn() {
        int[][] sets = {{0}, {1}, {2}};
        Result r = Coverage.select(sets, new long[] {5, 5, 5}, new int[] {10, 10, 1}, 5, new int[] {0, 1});
        equal(new int[] {0, 1}, r.chosen(), "both pins, nothing else: the budget is spent");
        equal(20, r.cost(), "over budget, and reported as such");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(sets, new long[] {1, 1, 1}, new int[] {1, 1, 1}, 5, new int[] {1, 1}),
                "a pin listed twice");
        throwsA(IllegalArgumentException.class, () -> Coverage.select(sets, new long[] {1, 1, 1}, new int[] {1, 1, 1}, 5, new int[] {3}),
                "a pin that does not exist");
    }

    /**
     * Precise mode (partial enumeration of <=3-set seeds) must stay within budget, never beat the
     * exact optimum, always beat or tie fast greedy, and always reach at least (1 - 1/e) ~= 0.632.
     */
    @Test void preciseModeMeetsTighterGuarantee() {
        Random rng = new Random(493L);
        int beatGreedy = 0;
        for (int trial = 0; trial < 400; trial++) {
            Instance in = random(rng, 10);
            Result fast = Coverage.select(in.sets, in.weight, in.cost, in.budget);
            Result precise = Coverage.selectPrecise(in.sets, in.weight, in.cost, in.budget);
            long opt = optimum(in.sets, in.weight, in.cost, in.budget);
            isTrue(precise.cost() <= in.budget, "trial " + trial + " within budget");
            isTrue(precise.covered() <= opt, "trial " + trial + " <= optimum");
            isTrue(precise.covered() >= fast.covered(), "trial " + trial + " at least as good as fast greedy");
            isTrue(precise.covered() >= Coverage.PRECISE_GUARANTEE * opt - 1e-9,
                    "trial " + trial + ": " + precise.covered() + " vs 0.632 * " + opt);
            if (precise.covered() > fast.covered()) beatGreedy++;
        }
        isTrue(beatGreedy > 0, "precise mode should strictly beat fast greedy on some instances");

        // Enforce pool cap cleanly.
        int over = Coverage.MAX_PRECISE_SETS + 1;
        int[][] many = new int[over][0];
        int[] costs = new int[over];
        Arrays.fill(costs, 1);
        throwsA(IllegalArgumentException.class, () -> Coverage.selectPrecise(many, new long[] {1}, costs, 10),
                "precise mode enforces MAX_PRECISE_SETS");
    }

    /**
     * Deterministic instance where neither fast greedy (12), best single (5), nor any 2-set pair (10)
     * reaches the optimum (15) — only 3-set partial enumeration finds {1, 2, 3}.
     */
    @Test void threeSetSeedRescuesGreedyAndPairs() {
        int[][] sets = {{0}, {1}, {2}, {3}};
        long[] weight = {2, 5, 5, 5};
        int[] cost = {1, 3, 3, 3};
        equal(12, Coverage.select(sets, weight, cost, 9).covered(), "fast greedy is trapped at 12");
        Result precise = Coverage.selectPrecise(sets, weight, cost, 9);
        equal(15, precise.covered(), "3-set seed finds the exact optimum 15");
        equal(9, precise.cost(), "uses exact budget 9");
    }
}
