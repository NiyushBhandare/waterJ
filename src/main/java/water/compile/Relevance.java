package water.compile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What a pool of paragraphs is about, and how well each one fits a purpose. Three classic
 * techniques from information retrieval, all exact and all explainable:
 *
 * <ul>
 *   <li>{@link #bm25}: Okapi BM25 (Robertson et al., 1994), the scoring formula behind classic
 *       search engines. A rare word in the purpose counts for more than a common one, a word
 *       repeated in a paragraph counts for more with diminishing returns, and long paragraphs
 *       do not win just by being long.</li>
 *   <li>{@link #related}: words that keep appearing in the same paragraphs as a purpose word,
 *       measured by normalised pointwise mutual information (Bouma, 2009). It is learned from
 *       the user's own files, so "ice" is related to "glacier" only if their files say so.</li>
 *   <li>{@link #themes}: the words that best describe the pool, by paragraph frequency weighted
 *       with inverse document frequency (TF-IDF over paragraphs).</li>
 * </ul>
 *
 * <p>Terms are small integers (topic ids). A paragraph is its sorted distinct terms, how many
 * times each occurs, and its length in words.
 */
public final class Relevance {

    /** BM25's two tuning constants, at the values used by Lucene and most of the literature. */
    public static final double K1 = 1.2, B = 0.75;

    /** A word related to a purpose word {@code via}: they share {@code together} paragraphs. */
    public record Related(int term, int via, int together, double npmi) {}

    /** A theme: a term and how many paragraphs mention it. */
    public record Theme(int term, int paragraphs) {}

    private final int[][] terms, tf;
    private final int[] length, df;
    private final int[][] postings;     // term -> paragraphs containing it, ascending
    private final double avgLength;

    /**
     * @param topics number of distinct terms; every term id is below this
     * @param terms  terms[p] = paragraph p's distinct terms, strictly increasing
     * @param tf     tf[p][i] = how often terms[p][i] occurs in paragraph p (at least 1)
     * @param length length[p] = paragraph p's length in words (at least 1)
     */
    public Relevance(int topics, int[][] terms, int[][] tf, int[] length) {
        if (terms.length != tf.length || terms.length != length.length) throw new IllegalArgumentException("lengths differ");
        this.terms = terms;
        this.tf = tf;
        this.length = length;
        df = new int[topics];
        long total = 0;
        for (int p = 0; p < terms.length; p++) {
            if (terms[p].length != tf[p].length) throw new IllegalArgumentException("paragraph " + p + ": terms and tf differ");
            if (length[p] <= 0) throw new IllegalArgumentException("paragraph " + p + ": length must be positive");
            int prev = -1;
            for (int i = 0; i < terms[p].length; i++) {
                int t = terms[p][i];
                if (t <= prev || t >= topics || tf[p][i] <= 0) throw new IllegalArgumentException("paragraph " + p + ": bad term data");
                df[t]++;
                prev = t;
            }
            total += length[p];
        }
        avgLength = terms.length == 0 ? 0 : (double) total / terms.length;
        postings = new int[topics][];
        int[] fill = new int[topics];
        for (int t = 0; t < topics; t++) postings[t] = new int[df[t]];
        for (int p = 0; p < terms.length; p++) for (int t : terms[p]) postings[t][fill[t]++] = p;
    }

    public int size() { return terms.length; }

    /** How many paragraphs mention term {@code t}. */
    public int df(int t) { return df[t]; }

    /** Lucene's form of inverse document frequency: always positive, so a common word still counts a little. */
    public double idf(int t) {
        return Math.log(1 + (size() - df[t] + 0.5) / (df[t] + 0.5));
    }

    /**
     * BM25 score of paragraph {@code p} for weighted query terms. Each term found adds
     * weight × idf × tf(K1 + 1) / (tf + K1(1 − B + B·length/avgLength)). Zero if none occur.
     */
    public double bm25(int p, int[] query, double[] weights) {
        if (query.length != weights.length) throw new IllegalArgumentException("query and weights differ");
        double norm = K1 * (1 - B + B * length[p] / avgLength), score = 0;
        for (int q = 0; q < query.length; q++) {
            int i = Arrays.binarySearch(terms[p], query[q]);
            if (i < 0) continue;
            double f = tf[p][i];
            score += weights[q] * idf(query[q]) * f * (K1 + 1) / (f + norm);
        }
        return score;
    }

    /** How many of {@code query}'s terms paragraph {@code p} contains. */
    public int matches(int p, int[] query) {
        int n = 0;
        for (int q : query) if (Arrays.binarySearch(terms[p], q) >= 0) n++;
        return n;
    }

    /**
     * Words related to the query, learned from co-occurrence in this pool.
     *
     * <p>For a query term q and another term t that share c paragraphs out of N:
     * npmi = ln(c·N / (df(q)·df(t))) / −ln(c/N), between −1 and 1. 1 means they only ever
     * appear together, 0 means independent. A pair must share at least {@code minTogether}
     * paragraphs: one shared paragraph is a coincidence, not a relationship. A pair present in
     * every paragraph says nothing and is skipped.
     *
     * @return at most {@code perTerm} per query term and {@code max} in total, strongest first;
     *         a term related to several query terms appears once, under its strongest link
     */
    public List<Related> related(int[] query, int perTerm, int minTogether, double minNpmi, int max) {
        int n = size();
        boolean[] inQuery = new boolean[df.length];
        for (int q : query) inQuery[q] = true;
        int[] together = new int[df.length];
        Map<Integer, Related> best = new HashMap<>();
        for (int q : query) {
            if (df[q] == 0) continue;
            List<Integer> touched = new ArrayList<>();
            for (int p : postings[q]) {
                for (int t : terms[p]) {
                    if (inQuery[t]) continue;
                    if (together[t]++ == 0) touched.add(t);
                }
            }
            List<Related> mine = new ArrayList<>();
            for (int t : touched) {
                int c = together[t];
                together[t] = 0;
                if (c < minTogether || c == n) continue;
                double npmi = Math.log((double) c * n / ((double) df[q] * df[t])) / -Math.log((double) c / n);
                if (npmi >= minNpmi) mine.add(new Related(t, q, c, npmi));
            }
            mine.sort(STRONGEST_FIRST);
            for (Related r : mine.subList(0, Math.min(perTerm, mine.size()))) {
                best.merge(r.term(), r, (a, b) -> STRONGEST_FIRST.compare(a, b) <= 0 ? a : b);
            }
        }
        List<Related> out = new ArrayList<>(best.values());
        out.sort(STRONGEST_FIRST);
        return out.subList(0, Math.min(max, out.size()));
    }

    private static final Comparator<Related> STRONGEST_FIRST = Comparator.comparingDouble(Related::npmi).reversed()
            .thenComparing(Comparator.comparingInt(Related::together).reversed())
            .thenComparingInt(Related::term).thenComparingInt(Related::via);

    /**
     * The {@code k} terms that best describe the pool: score = df · ln(N / df), over terms in at
     * least two paragraphs. A word in one paragraph is not a theme, and a word in every
     * paragraph distinguishes nothing (its score is zero).
     */
    public List<Theme> themes(int k) {
        int n = size();
        List<Theme> out = new ArrayList<>();
        for (int t = 0; t < df.length; t++) if (df[t] >= 2 && df[t] < n) out.add(new Theme(t, df[t]));
        out.sort(Comparator.comparingDouble((Theme th) -> -th.paragraphs() * Math.log((double) n / th.paragraphs()))
                .thenComparing(Comparator.comparingInt(Theme::paragraphs).reversed())
                .thenComparingInt(Theme::term));
        return out.subList(0, Math.min(k, out.size()));
    }
}
