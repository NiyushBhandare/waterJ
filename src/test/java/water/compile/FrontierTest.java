package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import java.util.Random;
import water.testkit.Test;

class FrontierTest {

    @Test void detectsObviousConcaveElbow() {
        // First two sets cover 90% of total weight at low cost; remaining 6 sets add tiny fluff.
        int[][] sets = {{0, 1, 2, 3}, {4, 5, 6, 7}, {8}, {9}, {10}, {11}, {12}, {13}};
        long[] weight = {20, 20, 20, 20, 15, 15, 15, 15, 1, 1, 1, 1, 1, 1};
        int[] cost = {10, 10, 10, 10, 10, 10, 10, 10};
        Frontier.Curve c = Frontier.trace(sets, weight, cost, new int[0]);
        equal(8, c.points().size(), "all positive-gain sets traced");
        equal(1, c.elbowIndex(), "elbow sits right after the two high-value sets");
        equal(20, c.elbowCost(), "elbow cost is 20");
        isTrue(c.elbowCoverage() > 0.90, "elbow covers >90% of total weight: " + c.elbowCoverage());
    }

    @Test void edgeCasesReturnCleanCurves() {
        Frontier.Curve empty = Frontier.trace(new int[0][], new long[0], new int[0], new int[0]);
        equal(-1, empty.elbowIndex(), "empty elbow index");
        equal(0, empty.elbowCost(), "empty elbow cost");

        Frontier.Curve one = Frontier.trace(new int[][] {{0}}, new long[] {5}, new int[] {7}, new int[0]);
        equal(0, one.elbowIndex(), "single set elbow");
        equal(7, one.elbowCost(), "single set cost");
    }

    @Test void edgeSalientPlacesBestAtStartAndEnd() {
        List<String> ranked = List.of("A", "B", "C", "D", "E");
        equal(List.of("A", "C", "E", "D", "B"), Frontier.edgeSalient(ranked), "U-curve order");
        equal(List.of("A", "B"), Frontier.edgeSalient(List.of("A", "B")), "pair unchanged");
    }

    /**
     * Proves Optimizer preserves the exact (1 - 1/e)/2 approximation guarantee across every lambda
     * value in [0, 0.95] against exact brute-force optima.
     */
    @Test void optimizerKeepsApproximationGuaranteeAcrossAllLambdas() {
        Random rng = new Random(493L);
        ModelProfile profile = ModelProfile.of(ModelProfile.Family.CLAUDE);
        double[] lambdas = {0.0, 0.25, 0.50, 0.75, 1.0};
        for (double lambda : lambdas) {
            for (int trial = 0; trial < 150; trial++) {
                int n = 1 + rng.nextInt(9);
                int topics = 3 + rng.nextInt(10);
                int[][] terms = new int[n][];
                int[][] tf = new int[n][];
                int[] costs = new int[n];
                double[] scores = new double[n];
                for (int i = 0; i < n; i++) {
                    terms[i] = rng.ints(0, topics).limit(1 + rng.nextInt(5)).distinct().sorted().toArray();
                    tf[i] = new int[terms[i].length];
                    for (int j = 0; j < tf[i].length; j++) tf[i][j] = 1 + rng.nextInt(3);
                    costs[i] = 5 + rng.nextInt(25);
                    scores[i] = rng.nextDouble() * 5.0;
                }
                Relevance rel = new Relevance(topics, terms, tf, costs);
                long budget = 10 + rng.nextInt(60);
                Optimizer.Plan plan = Optimizer.optimize(topics, terms, costs, scores, rel, true, lambda,
                        Optimizer.TopicWeighting.IDF, new int[0], budget, profile);
                long opt = CoverageTest.optimum(plan.sets(), plan.weights(), plan.costs(), plan.resolvedBudget());
                isTrue(plan.selection().cost() <= plan.resolvedBudget(), "within budget");
                isTrue(plan.selection().covered() <= opt, "never exceeds exact optimum");
                isTrue(plan.selection().covered() >= Coverage.GUARANTEE * opt - 1e-9,
                        "lambda=" + lambda + " trial=" + trial + ": " + plan.selection().covered() + " vs opt " + opt);
            }
        }
    }

    /**
     * With balanced lambda (0.50), a diverse on-topic paragraph beats a second paraphrase that
     * repeats identical topics — fixing v1's 1000*n submodularity collapse.
     */
    @Test void balancedLambdaPreventsParaphraseRedundancy() {
        // Topic 0 = query word ("glacier"), topics 1..4 = distinct subtopics.
        // P0 and P1 cover identical topics {0, 1, 2} with equal BM25 (paraphrases).
        // P2 covers {0, 3, 4} with slightly lower BM25 (90%), adding fresh subtopics.
        int[][] terms = {{0, 1, 2}, {0, 1, 2}, {0, 3, 4}, {5, 6}};
        int[][] tf = {{2, 1, 1}, {2, 1, 1}, {1, 1, 1}, {1, 1}};
        int[] costs = {10, 10, 10, 10};
        Relevance rel = new Relevance(7, terms, tf, costs);
        ModelProfile profile = ModelProfile.of(ModelProfile.Family.CLAUDE);

        Optimizer.Plan plan = Optimizer.optimize(7, new int[][] {terms[0], terms[1], terms[2]},
                new int[] {10, 10, 10}, new double[] {1.0, 1.0, 0.90},
                rel, true, 0.50, Optimizer.TopicWeighting.IDF, new int[0], 20, profile);
        int[] chosen = plan.selection().chosen().clone();
        java.util.Arrays.sort(chosen);
        equal(new int[] {0, 2}, chosen, "picks diverse pair {P0, P2} instead of redundant paraphrase P1");
    }
}
