package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.TreeMap;
import water.compile.Relevance.Related;
import water.compile.Relevance.Theme;
import water.testkit.Test;

class RelevanceTest {

    /** A pool from paragraphs written as lists of term ids (repeats allowed, any order). */
    private static Relevance pool(int topics, int[]... paragraphs) {
        int[][] terms = new int[paragraphs.length][], tf = new int[paragraphs.length][];
        int[] length = new int[paragraphs.length];
        for (int p = 0; p < paragraphs.length; p++) {
            TreeMap<Integer, Integer> counts = new TreeMap<>();
            for (int t : paragraphs[p]) counts.merge(t, 1, Integer::sum);
            terms[p] = counts.keySet().stream().mapToInt(Integer::intValue).toArray();
            tf[p] = counts.values().stream().mapToInt(Integer::intValue).toArray();
            length[p] = Math.max(1, paragraphs[p].length);
        }
        return new Relevance(topics, terms, tf, length);
    }

    // ---- references: the formulas written out directly ----------------------------------

    static double bm25Reference(int[][] paragraphs, int p, int[] query, double[] weights) {
        int n = paragraphs.length;
        double avg = Arrays.stream(paragraphs).mapToInt(x -> Math.max(1, x.length)).average().orElse(0);
        double score = 0;
        for (int q = 0; q < query.length; q++) {
            int t = query[q], df = 0, tf = 0;
            for (int[] para : paragraphs) if (Arrays.stream(para).anyMatch(x -> x == t)) df++;
            for (int x : paragraphs[p]) if (x == t) tf++;
            if (tf == 0) continue;
            double idf = Math.log(1 + (n - df + 0.5) / (df + 0.5));
            double len = Math.max(1, paragraphs[p].length);
            score += weights[q] * idf * tf * (Relevance.K1 + 1) / (tf + Relevance.K1 * (1 - Relevance.B + Relevance.B * len / avg));
        }
        return score;
    }

    static double npmiReference(int[][] paragraphs, int a, int b) {
        int n = paragraphs.length, da = 0, db = 0, c = 0;
        for (int[] p : paragraphs) {
            boolean ha = Arrays.stream(p).anyMatch(x -> x == a), hb = Arrays.stream(p).anyMatch(x -> x == b);
            if (ha) da++;
            if (hb) db++;
            if (ha && hb) c++;
        }
        return Math.log((double) c * n / ((double) da * db)) / -Math.log((double) c / n);
    }

    // ---- tests ---------------------------------------------------------------------------

    @Test void bm25KnownValues() {
        Relevance r = pool(3, new int[] {0, 0, 1}, new int[] {1, 2});
        // idf(0) = ln(1 + 1.5/1.5) = ln 2; paragraph 0: tf 2, length 3, average 2.5
        double norm = Relevance.K1 * (1 - Relevance.B + Relevance.B * 3 / 2.5);
        double want = Math.log(2) * 2 * (Relevance.K1 + 1) / (2 + norm);
        isTrue(Math.abs(r.bm25(0, new int[] {0}, new double[] {1}) - want) < 1e-12, "hand-computed score");
        equal(0.0, r.bm25(1, new int[] {0}, new double[] {1}), "term absent: zero");
        isTrue(r.idf(1) < r.idf(0), "a word in every paragraph is worth less than a rare one");
        isTrue(r.idf(1) > 0, "but still a little");
    }

    /** 3,000 random pools: every score equals the formula written out the slow way. */
    @Test void bm25AgainstReference() {
        Random rng = new Random(11);
        for (int trial = 0; trial < 3_000; trial++) {
            int topics = 1 + rng.nextInt(8);
            int[][] paragraphs = new int[1 + rng.nextInt(10)][];
            for (int p = 0; p < paragraphs.length; p++) paragraphs[p] = rng.ints(1 + rng.nextInt(9), 0, topics).toArray();
            Relevance r = pool(topics, paragraphs);
            int[] query = rng.ints(1 + rng.nextInt(4), 0, topics).distinct().toArray();
            double[] weights = rng.doubles(query.length, 0.1, 1).toArray();
            for (int p = 0; p < paragraphs.length; p++) {
                double got = r.bm25(p, query, weights), want = bm25Reference(paragraphs, p, query, weights);
                isTrue(Math.abs(got - want) < 1e-9, "trial " + trial + " paragraph " + p + ": " + got + " vs " + want);
            }
        }
    }

    /** BM25's defining behaviours, each in isolation. */
    @Test void bm25Behaviours() {
        // More occurrences score higher, with diminishing returns.
        Relevance tf = pool(2, new int[] {0, 1, 1, 1}, new int[] {0, 0, 1, 1}, new int[] {0, 0, 0, 1}, new int[] {1, 1, 1, 1});
        double s1 = tf.bm25(0, new int[] {0}, new double[] {1}), s2 = tf.bm25(1, new int[] {0}, new double[] {1}), s3 = tf.bm25(2, new int[] {0}, new double[] {1});
        isTrue(s1 < s2 && s2 < s3, "rises with repetition");
        isTrue(s3 - s2 < s2 - s1, "but each repeat adds less");
        // The same single mention in a longer paragraph scores lower.
        Relevance len = pool(2, new int[] {0, 1}, new int[] {0, 1, 1, 1, 1, 1, 1, 1});
        isTrue(len.bm25(0, new int[] {0}, new double[] {1}) > len.bm25(1, new int[] {0}, new double[] {1}), "length normalisation");
        // Weights scale a term's contribution linearly.
        isTrue(Math.abs(len.bm25(0, new int[] {0}, new double[] {0.5}) * 2 - len.bm25(0, new int[] {0}, new double[] {1})) < 1e-12, "weights");
    }

    @Test void relatedKnownCase() {
        // Term 1 is with term 0 in all three of 0's paragraphs; term 2 is with 0 once; term 3 never.
        Relevance r = pool(4, new int[] {0, 1}, new int[] {0, 1}, new int[] {0, 1, 2}, new int[] {2, 3}, new int[] {3}, new int[] {3, 2});
        List<Related> got = r.related(new int[] {0}, 3, 2, 0.0, 8);
        equal(1, got.size(), "only term 1 shares at least two paragraphs: " + got);
        equal(1, got.get(0).term(), "term");
        equal(0, got.get(0).via(), "via");
        equal(3, got.get(0).together(), "together");
        isTrue(Math.abs(got.get(0).npmi() - 1.0) < 1e-12, "always together, never apart: npmi 1");
    }

    /** 2,000 random pools: every reported relationship is correct, and none that qualifies is missing. */
    @Test void relatedAgainstReference() {
        Random rng = new Random(23);
        for (int trial = 0; trial < 2_000; trial++) {
            int topics = 2 + rng.nextInt(7);
            int[][] paragraphs = new int[2 + rng.nextInt(12)][];
            for (int p = 0; p < paragraphs.length; p++) paragraphs[p] = rng.ints(1 + rng.nextInt(5), 0, topics).toArray();
            Relevance r = pool(topics, paragraphs);
            int q = rng.nextInt(topics);
            List<Related> got = r.related(new int[] {q}, 100, 2, -1, 100);
            for (Related rel : got) {
                isTrue(rel.via() == q && rel.term() != q, "trial " + trial);
                isTrue(Math.abs(rel.npmi() - npmiReference(paragraphs, q, rel.term())) < 1e-9, "trial " + trial + " npmi");
            }
            for (int t = 0; t < topics; t++) {
                if (t == q) continue;
                int c = 0, dq = 0;
                for (int[] p : paragraphs) {
                    boolean hq = Arrays.stream(p).anyMatch(x -> x == q), ht = false;
                    for (int x : p) if (x == t) ht = true;
                    if (hq) dq++;
                    if (hq && ht) c++;
                }
                final int term = t;
                boolean qualifies = c >= 2 && c < paragraphs.length && dq > 0;
                equal(qualifies, got.stream().anyMatch(x -> x.term() == term), "trial " + trial + " term " + t + " (together " + c + ")");
            }
            for (int i = 1; i < got.size(); i++) isTrue(got.get(i - 1).npmi() >= got.get(i).npmi(), "strongest first");
        }
    }

    @Test void relatedRespectsItsLimits() {
        int[][] paragraphs = new int[10][];
        for (int p = 0; p < 10; p++) paragraphs[p] = p < 6 ? new int[] {0, 1, 2, 3, 4} : new int[] {5};
        Relevance r = pool(6, paragraphs);
        equal(2, r.related(new int[] {0}, 2, 2, 0, 8).size(), "per-term cap");
        equal(1, r.related(new int[] {0}, 5, 2, 0, 1).size(), "total cap");
        equal(0, r.related(new int[] {0}, 5, 7, 0, 8).size(), "minimum shared paragraphs");
        equal(0, r.related(new int[] {0, 1, 2, 3, 4}, 5, 2, 0, 8).size(), "query words never relate to each other");
        isTrue(r.related(new int[] {0, 1}, 5, 2, 0, 8).stream().map(Related::term).distinct().count()
                == r.related(new int[] {0, 1}, 5, 2, 0, 8).size(), "a word related to two query words appears once");
        equal(0, pool(3, new int[] {0, 1}, new int[] {0, 1}).related(new int[] {0}, 5, 2, -1, 8).size(), "together everywhere says nothing");
        equal(0, pool(2).related(new int[] {0}, 5, 2, 0, 8).size(), "empty pool");
    }

    @Test void themesKnownCase() {
        // Term 0 in 3 of 4, term 1 in 2 of 4, term 2 in 1 (not a theme), term 3 in all 4 (says nothing).
        Relevance r = pool(4, new int[] {0, 1, 3}, new int[] {0, 1, 3}, new int[] {0, 3}, new int[] {2, 3});
        List<Theme> t = r.themes(5);
        // scores: term 0: 3 ln(4/3) = 0.863; term 1: 2 ln 2 = 1.386
        equal(List.of(1, 0), t.stream().map(Theme::term).toList(), "order by score");
        equal(List.of(2, 3), t.stream().map(Theme::paragraphs).toList(), "counts");
        equal(1, r.themes(1).size(), "k limits the list");
        equal(0, pool(1).themes(5).size(), "empty pool");
    }

    @Test void rejectsMalformedPools() {
        throwsA(IllegalArgumentException.class, () -> new Relevance(2, new int[][] {{1, 0}}, new int[][] {{1, 1}}, new int[] {2}), "unsorted terms");
        throwsA(IllegalArgumentException.class, () -> new Relevance(2, new int[][] {{0}}, new int[][] {{0}}, new int[] {1}), "zero tf");
        throwsA(IllegalArgumentException.class, () -> new Relevance(2, new int[][] {{2}}, new int[][] {{1}}, new int[] {1}), "term out of range");
        throwsA(IllegalArgumentException.class, () -> new Relevance(2, new int[][] {{0}}, new int[][] {{1}}, new int[] {0}), "zero length");
        throwsA(IllegalArgumentException.class, () -> new Relevance(2, new int[][] {{0}}, new int[][] {{1}, {1}}, new int[] {1}), "length mismatch");
        Relevance ok = pool(2, new int[] {0});
        throwsA(IllegalArgumentException.class, () -> ok.bm25(0, new int[] {0}, new double[0]), "query and weights differ");
        isTrue(new ArrayList<>(ok.themes(3)).isEmpty(), "one paragraph has no themes");
    }
}
