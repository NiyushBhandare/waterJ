package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import water.compile.Diff;
import water.ingest.Tokenizer;
import water.ingest.Vocabulary;
import water.testkit.Test;

class MinHashTest {

    private static int[] tokens(String text, Vocabulary vocab) {
        return Tokenizer.tokenize(text, vocab::intern).ids();
    }

    /** Brute-force exact Jaccard over word q-shingles as an independent oracle. */
    private static double bruteJaccard(int[] a, int[] b, int q) {
        Set<List<Integer>> sa = shingles(a, q), sb = shingles(b, q);
        if (sa.isEmpty() || sb.isEmpty()) return 0.0;
        int inter = 0;
        for (List<Integer> s : sa) if (sb.contains(s)) inter++;
        return (double) inter / (sa.size() + sb.size() - inter);
    }

    private static Set<List<Integer>> shingles(int[] ids, int q) {
        Set<List<Integer>> set = new HashSet<>();
        if (ids.length < 3) return set;
        int w = Math.min(q, ids.length);
        for (int i = 0; i <= ids.length - w; i++) {
            List<Integer> sh = new ArrayList<>(w);
            for (int j = 0; j < w; j++) sh.add(ids[i + j]);
            set.add(sh);
        }
        return set;
    }

    @Test void identicalDisjointAndShortEdgeCases() {
        MinHash mh = MinHash.deterministic(11L, 22L);
        Vocabulary v = new Vocabulary();
        int[] a = tokens("Glaciers carve deep valleys from solid mountain rock over time.", v);
        int[] b = tokens("Oceans hold salt water and tides rise with the moon phase.", v);
        int[] shortP = tokens("Too short.", v);

        var sa = mh.signature(a);
        var sb = mh.signature(b);
        var ss = mh.signature(shortP);

        equal(1.0, mh.estimateJaccard(sa, sa), "identical estimate is 1.0");
        equal(1.0, MinHash.exactJaccard(sa.shingles(), sa.shingles()), "identical exact is 1.0");
        equal(0.0, MinHash.exactJaccard(sa.shingles(), sb.shingles()), "disjoint exact is 0.0");
        equal(0, ss.minHashes().length, "paragraph < 3 tokens produces empty signature");
        equal(0.0, mh.estimateJaccard(sa, ss), "empty signature gives 0");
    }

    @Test void rejectsBadParameters() {
        SipHash.Key k = new SipHash.Key(1, 2);
        throwsA(IllegalArgumentException.class, () -> new MinHash(null, 16, 4, 3), "null key");
        throwsA(IllegalArgumentException.class, () -> new MinHash(k, 0, 4, 3), "zero bands");
        throwsA(IllegalArgumentException.class, () -> new MinHash(k, 16, 0, 3), "zero rows");
        throwsA(IllegalArgumentException.class, () -> new MinHash(k, 16, 4, 0), "zero shingle");
        MinHash mh = MinHash.deterministic(1, 2);
        throwsA(IllegalArgumentException.class, () -> mh.findPairs(List.of(), 0.0), "zero threshold");
        throwsA(IllegalArgumentException.class, () -> mh.findPairs(List.of(), 1.1), "threshold > 1");
    }

    /**
     * Exact confirmation guarantees ZERO false positives, and LSH achieves very high recall on
     * true near-duplicates (J >= 0.70) across random synthetic corpora.
     */
    @Test void zeroFalsePositivesAndHighRecallAgainstBruteForce() {
        MinHash mh = MinHash.deterministic(101L, 202L);
        Random rng = new Random(77L);
        List<int[]> corpus = new ArrayList<>();
        // 40 base paragraphs (36 words) + 40 lightly edited variants (1-2 word edits -> J ~= 0.70-0.84).
        for (int i = 0; i < 40; i++) {
            int[] base = new int[36];
            for (int t = 0; t < 36; t++) base[t] = i * 100 + rng.nextInt(40);
            corpus.add(base);
            int[] edited = base.clone();
            edited[10] = 99990 + i;
            if ((i & 1) == 0) edited[25] = 99950 + i;
            corpus.add(edited);
        }

        double threshold = 0.65;
        MinHash.Result res = mh.findPairs(corpus, threshold);

        Set<Long> found = new HashSet<>();
        for (MinHash.Match m : res.matches()) {
            double truth = bruteJaccard(corpus.get(m.a()), corpus.get(m.b()), 3);
            isTrue(truth >= threshold - 1e-9, "zero false positives: reported pair had brute Jaccard " + truth);
            isTrue(Math.abs(m.exactJaccard() - truth) < 1e-9, "exactJaccard matches brute oracle");
            found.add(((long) m.a() << 32) | m.b());
        }

        int trueHigh = 0, recalledHigh = 0;
        for (int i = 0; i < corpus.size(); i++) {
            for (int j = i + 1; j < corpus.size(); j++) {
                double truth = bruteJaccard(corpus.get(i), corpus.get(j), 3);
                if (truth >= 0.70) {
                    trueHigh++;
                    if (found.contains(((long) i << 32) | j)) recalledHigh++;
                }
            }
        }
        isTrue(trueHigh >= 30, "test generated enough true near-duplicates: " + trueHigh);
        double recall = (double) recalledHigh / trueHigh;
        isTrue(recall >= 0.92, "LSH recall on J>=0.70 should exceed 92%, got " + recall);
    }

    /** Empirical estimation error stays close to the theoretical standard error sqrt(J(1-J)/K). */
    @Test void estimatorVarianceMatchesTheory() {
        MinHash mh = MinHash.deterministic(7L, 13L);
        Random rng = new Random(99L);
        double sumSqErr = 0;
        int trials = 200;
        for (int t = 0; t < trials; t++) {
            int[] a = new int[40];
            for (int i = 0; i < 40; i++) a[i] = t * 1000 + i;
            int[] b = a.clone();
            // Change 4 disjoint positions -> exact Jaccard around 0.65.
            for (int e = 0; e < 4; e++) b[rng.nextInt(40)] = 900_000 + t * 10 + e;
            var sa = mh.signature(a);
            var sb = mh.signature(b);
            double err = mh.estimateJaccard(sa, sb) - MinHash.exactJaccard(sa.shingles(), sb.shingles());
            sumSqErr += err * err;
        }
        double rmse = Math.sqrt(sumSqErr / trials);
        // For K=64 and J~0.65, theoretical SE = sqrt(0.65*0.35/64) ~= 0.0596.
        isTrue(rmse < 0.09, "RMSE should stay near theoretical ~0.06, got " + rmse);
    }

    /** Hostile bucket-bomb: 500 identical paragraphs must not explode into O(P^2) candidate pairs. */
    @Test void hostileIdenticalBucketStaysLinear() {
        MinHash mh = MinHash.deterministic(5L, 9L);
        int[] p = {1, 2, 3, 4, 5, 6, 7, 8, 9, 10};
        List<int[]> bomb = new ArrayList<>();
        for (int i = 0; i < 500; i++) bomb.add(p);
        MinHash.Result res = mh.findPairs(bomb, 0.8);
        isTrue(res.stats().candidatePairs() <= 500, "capped linear fan-out on hostile bucket: " + res.stats().candidatePairs());
        equal(499, res.matches().size(), "all 499 copies linked to anchor");
    }

    /** DriftRadar surfaces conflicting specs with exact Myers word-level diffs. */
    @Test void driftRadarDetectsConflictingSpecsWithWordDiff() {
        Vocabulary v = new Vocabulary();
        String v1 = "The public authentication API rate limit is strictly 100 requests per minute for every standard client account.";
        String v2 = "The public authentication API rate limit is strictly 500 requests per minute for every standard client account.";
        String unrelated = "Glaciers carve deep mountain valleys across frozen alpine landscapes every winter season.";

        List<DriftRadar.Item> items = List.of(
                new DriftRadar.Item(0, 0, tokens(v1, v), v1),
                new DriftRadar.Item(1, 0, tokens(v2, v), v2),
                new DriftRadar.Item(2, 0, tokens(unrelated, v), unrelated));

        DriftRadar.Report report = DriftRadar.scan(items, MinHash.deterministic(3L, 4L), 0.55);
        equal(1, report.pairs().size(), "exactly one conflict pair");
        equal(1, report.conflicts(), "classified as conflict");
        equal(0, report.nearDuplicates(), "not near-identical");
        DriftRadar.Pair pair = report.pairs().get(0);
        equal(0, pair.docA(), "docA");
        equal(1, pair.docB(), "docB");
        isTrue(pair.jaccard() >= 0.65 && pair.jaccard() < 0.92, "Jaccard in conflict band: " + pair.jaccard());
        equal(2, pair.changedWords(), "1 deleted word (100) + 1 inserted word (500)");
        isTrue(pair.diff().stream().anyMatch(s -> s.op() == Diff.Op.DELETE && s.text().contains("100")), "diff shows 100 removed");
        isTrue(pair.diff().stream().anyMatch(s -> s.op() == Diff.Op.INSERT && s.text().contains("500")), "diff shows 500 inserted");
    }
}
