package water.compile;

import java.util.Arrays;

/**
 * Pure v2 submodular optimization pass: combines topic weights (IDF or document-frequency, both
 * selectable for empirical evaluation) with a single explicit Relevance-vs-Diversity balance
 * {@code lambda in [0, 1]} on a common integer scale, traces the full diminishing-returns
 * {@link Frontier.Curve}, resolves the automatic Kneedle elbow budget, and solves budgeted maximum
 * coverage with the exact {@code (1 - 1/e)/2} Khuller-Moss-Naor guarantee (or {@code (1 - 1/e)} in
 * precise mode via partial enumeration).
 */
public final class Optimizer {

    public enum TopicWeighting { IDF, DF }

    public record Plan(
            long[] weights,
            int[][] sets,
            int[] costs,
            long totalWeight,
            Frontier.Curve frontier,
            long resolvedBudget,
            boolean autoBudget,
            boolean usedPrecise,
            double guarantee,
            Coverage.Result selection) {}

    private Optimizer() {}

    public static Plan optimize(
            int topics,
            int[][] candTerms,
            int[] candCosts,
            double[] candScores,
            Relevance rel,
            boolean focused,
            double lambda,
            TopicWeighting topicWeighting,
            int[] forced,
            long budgetTokens,
            ModelProfile profile) {
        return optimize(topics, candTerms, candCosts, candScores, rel, focused, lambda,
                topicWeighting, forced, budgetTokens, profile, false);
    }

    public static Plan optimize(
            int topics,
            int[][] candTerms,
            int[] candCosts,
            double[] candScores,
            Relevance rel,
            boolean focused,
            double lambda,
            TopicWeighting topicWeighting,
            int[] forced,
            long budgetTokens,
            ModelProfile profile,
            boolean precise) {

        int n = candTerms.length;
        if (n == 0) {
            return new Plan(new long[0], new int[0][], new int[0], 0, Frontier.Curve.empty(),
                    Math.max(0, budgetTokens), budgetTokens <= 0, false, Coverage.GUARANTEE,
                    new Coverage.Result(new int[0], 0, 0));
        }

        double clampedLambda = Math.max(0.0, Math.min(1.0, lambda));
        TopicWeighting mode = topicWeighting == null ? TopicWeighting.IDF : topicWeighting;

        // Shared topic weights: integer-scaled for exact cross-multiplication (no floating point in greedy).
        long[] topicWeight = new long[topics];
        boolean[] seenTopic = new boolean[topics];
        long sumParaTopicWeight = 0;
        double topScore = 0;
        for (int i = 0; i < n; i++) {
            topScore = Math.max(topScore, candScores[i]);
            for (int t : candTerms[i]) {
                if (!seenTopic[t]) {
                    seenTopic[t] = true;
                    topicWeight[t] = mode == TopicWeighting.DF
                            ? Math.max(1L, rel.df(t) * 100L)
                            : Math.max(1L, Math.round(100.0 * rel.idf(t)));
                }
                sumParaTopicWeight += topicWeight[t];
            }
        }
        long avgParaTopicWeight = Math.max(100L, sumParaTopicWeight / n);

        // Explicit common-scale balance: topic elements scaled by (1 - lambda), relevance by lambda.
        boolean usePrivate = focused && topScore > 0 && clampedLambda > 0;
        long[] weight = new long[topics + (usePrivate ? n : 0)];
        double topicFactor = focused ? (1.0 - clampedLambda) : 1.0;
        for (int t = 0; t < topics; t++) {
            if (seenTopic[t]) weight[t] = Math.round(topicWeight[t] * topicFactor);
        }

        int[][] sets = new int[n][];
        for (int i = 0; i < n; i++) {
            int[] base = candTerms[i];
            if (usePrivate) {
                int[] ext = Arrays.copyOf(base, base.length + 1);
                ext[ext.length - 1] = topics + i;
                long priv = candScores[i] <= 0 ? 0L
                        : Math.max(1L, Math.round(avgParaTopicWeight * clampedLambda * 2.0 * (candScores[i] / topScore)));
                weight[topics + i] = priv;
                sets[i] = ext;
            } else {
                sets[i] = base;
            }
        }

        long totalWeight = 0;
        for (long w : weight) totalWeight = Math.addExact(totalWeight, w);

        Frontier.Curve curve = Frontier.trace(sets, weight, candCosts, forced);
        boolean autoBudget = budgetTokens <= 0;
        long resolvedBudget;
        if (autoBudget) {
            long elbow = curve.elbowCost();
            long cap = profile == null ? Long.MAX_VALUE : profile.defaultAutoCapTokens();
            long forcedCost = 0;
            for (int f : forced) forcedCost += candCosts[f];
            long target = Math.min(elbow, cap);
            if (target < forcedCost) target = forcedCost;
            if (target == 0 && !curve.points().isEmpty()) target = Math.min(curve.points().get(0).cost(), cap);
            resolvedBudget = Math.max(1L, target);
        } else {
            resolvedBudget = budgetTokens;
        }

        boolean runPrecise = precise && (n - forced.length) <= Coverage.MAX_PRECISE_SETS;
        Coverage.Result selection = runPrecise
                ? Coverage.selectPrecise(sets, weight, candCosts, resolvedBudget, forced)
                : Coverage.select(sets, weight, candCosts, resolvedBudget, forced);
        double guarantee = runPrecise ? Coverage.PRECISE_GUARANTEE : Coverage.GUARANTEE;
        return new Plan(weight, sets, candCosts, totalWeight, curve, resolvedBudget, autoBudget,
                runPrecise, guarantee, selection);
    }
}
