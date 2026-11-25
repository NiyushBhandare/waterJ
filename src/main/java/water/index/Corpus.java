package water.index;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Many documents in one suffix index.
 *
 * <p>Documents are concatenated with a separator after each one. Every separator is a different
 * negative value, and tokens must be non-negative, so no repeated substring can contain a
 * separator: matches never cross document boundaries, by construction rather than by a check.
 */
public final class Corpus {

    /** A passage, in document-local token offsets [start, end). */
    public record Span(int doc, int start, int end) {
        public int length() { return end - start; }
    }

    private final SuffixIndex index;
    private final int[] starts;       // starts[d] = global offset of document d
    private final int[] lengths;

    public Corpus(List<int[]> documents) {
        long total = 0;
        for (int[] d : documents) total += d.length + 1L;
        if (total > SuffixArray.MAX_LENGTH) throw new IllegalArgumentException("corpus too large: " + total);

        int[] text = new int[(int) total];
        starts = new int[documents.size()];
        lengths = new int[documents.size()];
        int pos = 0;
        for (int d = 0; d < documents.size(); d++) {
            int[] doc = documents.get(d);
            for (int t : doc) if (t < 0) throw new IllegalArgumentException("negative token in doc " + d);
            starts[d] = pos;
            lengths[d] = doc.length;
            System.arraycopy(doc, 0, text, pos, doc.length);
            pos += doc.length;
            text[pos++] = -1 - d;     // unique separator
        }
        index = new SuffixIndex(text);
    }

    public int documentCount() { return starts.length; }

    public SuffixIndex index() { return index; }

    /** Every passage of at least {@code minLength} tokens that also appears elsewhere in the corpus. */
    public List<Span> duplicates(int minLength) {
        return toSpans(index.repeatedIntervals(minLength));
    }

    /**
     * Every passage made of {@code minLength}-token windows that already appeared earlier
     * (in an earlier document, or earlier in the same one). First copies are not included.
     */
    public List<Span> redundant(int minLength) {
        return toSpans(index.redundantIntervals(minLength));
    }

    /** Occurrences of a phrase as document-local spans, in corpus order. */
    public List<Span> search(int[] phrase) {
        List<Span> out = new ArrayList<>();
        for (int p : index.find(phrase)) {
            int d = documentAt(p);
            out.add(new Span(d, p - starts[d], p - starts[d] + phrase.length));
        }
        return out;
    }

    /** Fraction of each document's tokens that are covered by duplicates. */
    public double[] duplicateFraction(int minLength) {
        long[] covered = new long[starts.length];
        for (Span s : duplicates(minLength)) covered[s.doc()] += s.length();
        double[] f = new double[starts.length];
        for (int d = 0; d < f.length; d++) f[d] = lengths[d] == 0 ? 0 : (double) covered[d] / lengths[d];
        return f;
    }

    /** Intervals never contain a separator, so each lies inside exactly one document. */
    private List<Span> toSpans(List<int[]> intervals) {
        List<Span> out = new ArrayList<>(intervals.size());
        for (int[] iv : intervals) {
            int d = documentAt(iv[0]);
            out.add(new Span(d, iv[0] - starts[d], iv[1] - starts[d]));
        }
        return out;
    }

    private int documentAt(int globalPos) {
        int i = Arrays.binarySearch(starts, globalPos);
        return i >= 0 ? i : -i - 2;
    }
}
