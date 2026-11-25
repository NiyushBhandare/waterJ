package water.index;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import water.index.Corpus.Span;
import water.testkit.Test;

class CorpusTest {

    private static int[] str(String s) { return s.chars().toArray(); }

    @Test void duplicateAcrossDocuments() {
        Corpus c = new Corpus(List.of(str("xx shared passage yy"), str("zz shared passage ww")));
        List<Span> d = c.duplicates(15);
        equal(List.of(new Span(0, 2, 18), new Span(1, 2, 18)), d, "spans");
    }

    /** "abc|" + "abc" must not see "c" followed by the next document's "a". */
    @Test void matchesNeverCrossDocumentBoundaries() {
        Corpus c = new Corpus(List.of(str("ab"), str("cab"), str("abc")));
        equal(1, c.search(str("abc")).size(), "abc only inside doc 2");
        equal(0, c.search(str("bc")).stream().filter(s -> s.doc() != 2).count(), "no cross-boundary bc");
        // Docs 0 and 1 end/start so that "ab"+"c" would form "abc" if concatenated naively.
        for (Span s : c.duplicates(3)) isTrue(s.end() <= 3, "span inside its doc: " + s);
    }

    @Test void edgeCases() {
        isTrue(new Corpus(List.of()).duplicates(1).isEmpty(), "no documents");
        isTrue(new Corpus(List.of(new int[0], new int[0])).duplicates(1).isEmpty(), "empty documents");
        throwsA(IllegalArgumentException.class, () -> new Corpus(List.of(new int[] {1, -5})), "negative token");
        double[] f = new Corpus(List.of(str("abcd"), str("abcd"), str("wxyz"))).duplicateFraction(4);
        isTrue(Arrays.equals(new double[] {1, 1, 0}, f), "fractions " + Arrays.toString(f));
    }

    /** Corpus results must equal brute force on each document checked against all others. */
    @Test void randomCorporaAgainstBruteForce() {
        Random rng = new Random(314L);
        for (int trial = 0; trial < 3_000; trial++) {
            int docs = 1 + rng.nextInt(5);
            List<int[]> ds = new ArrayList<>();
            for (int d = 0; d < docs; d++) ds.add(BruteForce.random(rng, rng.nextInt(30), 1 + rng.nextInt(3)));
            int L = 1 + rng.nextInt(6);

            // Reference: concatenate with unique separators and use the brute-force coverage.
            List<Integer> flat = new ArrayList<>();
            for (int d = 0; d < docs; d++) { for (int t : ds.get(d)) flat.add(t); flat.add(-1 - d); }
            int[] s = flat.stream().mapToInt(Integer::intValue).toArray();
            boolean[] want = BruteForce.repeatedCoverage(s, L);

            boolean[] got = new boolean[s.length];
            int[] start = new int[docs];
            for (int d = 1; d < docs; d++) start[d] = start[d - 1] + ds.get(d - 1).length + 1;
            for (Span sp : new Corpus(ds).duplicates(L))
                for (int j = sp.start(); j < sp.end(); j++) got[start[sp.doc()] + j] = true;

            isTrue(Arrays.equals(want, got), "trial " + trial + " L=" + L);
        }
    }
}
