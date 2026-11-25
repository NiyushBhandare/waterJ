package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import water.clean.ParagraphDedup.Result;
import water.clean.ParagraphDedup.Verdict;
import water.testkit.Test;

class ParagraphDedupTest {

    private static ParagraphDedup dedup(long bits, int k) {
        return new ParagraphDedup(new BloomFilter(bits, k, new SipHash.Key(1, 2), new SipHash.Key(3, 4)));
    }

    @Test void findsExactDuplicates() {
        ParagraphDedup d = ParagraphDedup.forCapacity(100, 0.01);
        equal(new Result(Verdict.NEW, -1), d.offer(0, "It was the best of times."), "first");
        equal(new Result(Verdict.NEW, -1), d.offer(1, "It was the worst of times."), "different");
        equal(new Result(Verdict.DUPLICATE, 0), d.offer(2, "It was the best of times."), "repeat");
    }

    @Test void whitespaceAndUnicodeNormalised() {
        ParagraphDedup d = ParagraphDedup.forCapacity(100, 0.01);
        d.offer(0, "café au lait");                       // precomposed é
        equal(Verdict.DUPLICATE, d.offer(1, "  cafe\u0301 \n\t au   lait ").verdict(), "decomposed é + messy spaces");
        equal(Verdict.NEW, d.offer(2, "Café au lait").verdict(), "case is kept");
    }

    @Test void nearDuplicatesAreNotExactDuplicates() {
        ParagraphDedup d = ParagraphDedup.forCapacity(100, 0.01);
        d.offer(0, "The quick brown fox.");
        equal(Verdict.NEW, d.offer(1, "The quick brown fox!").verdict(), "one character differs");
    }

    @Test void emptyParagraphsIgnored() {
        ParagraphDedup d = ParagraphDedup.forCapacity(100, 0.01);
        equal(Verdict.EMPTY, d.offer(0, "").verdict(), "empty");
        equal(Verdict.EMPTY, d.offer(1, " \n\u00a0\t ").verdict(), "only whitespace incl. nbsp");
        equal(0, d.stats().fresh, "nothing stored");
    }

    /**
     * The safety property: a filter so small it says "maybe" to nearly everything must still
     * give exactly the same verdicts as a plain hash map. False positives cost time, never truth.
     */
    @Test void falsePositivesNeverBecomeDuplicates() {
        Random rng = new Random(5L);
        ParagraphDedup tiny = dedup(32, 2);
        Map<String, Integer> reference = new HashMap<>();
        for (int i = 0; i < 20_000; i++) {
            String p = "paragraph " + rng.nextInt(5_000);
            Integer first = reference.putIfAbsent(p, i);
            Result got = tiny.offer(i, p);
            Result want = first == null ? new Result(Verdict.NEW, -1) : new Result(Verdict.DUPLICATE, first);
            equal(want, got, "paragraph " + i);
        }
        isTrue(tiny.stats().falsePositives > 0, "test must actually exercise false positives");
    }

    @Test void statsAddUp() {
        ParagraphDedup d = ParagraphDedup.forCapacity(1_000, 0.01);
        for (int i = 0; i < 1_000; i++) d.offer(i, "p" + (i % 400));
        ParagraphDedup.Stats s = d.stats();
        equal(1_000, s.offered, "offered");
        equal(400, s.fresh, "fresh");
        equal(600, s.duplicates, "duplicates");
        equal(s.duplicates + s.falsePositives, s.confirmations, "every confirmation is a duplicate or an FP");
    }
}
