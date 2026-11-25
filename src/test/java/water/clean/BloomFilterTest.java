package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.nio.ByteBuffer;
import water.testkit.Test;

class BloomFilterTest {

    /** Fixed keys: tests are reproducible. Production uses withRandomKeys. */
    private static BloomFilter filter(long bits, int k) {
        return new BloomFilter(bits, k, new SipHash.Key(11, 22), new SipHash.Key(33, 44));
    }

    private static byte[] item(long v) { return ByteBuffer.allocate(8).putLong(v).array(); }

    @Test void emptyFilterContainsNothing() {
        BloomFilter f = filter(1024, 7);
        for (long i = 0; i < 10_000; i++) isTrue(!f.mightContain(item(i)), "empty filter said maybe for " + i);
        equal(0, f.setBits(), "no bits set");
    }

    @Test void noFalseNegatives() {
        long n = 200_000;
        long bits = BloomFilter.optimalBits(n, 0.01);
        BloomFilter f = filter(bits, BloomFilter.optimalHashes(n, bits));
        for (long i = 0; i < n; i++) f.add(item(i));
        for (long i = 0; i < n; i++) isTrue(f.mightContain(item(i)), "false negative for " + i);
    }

    /** Even a filter far too small (almost every bit set) must never forget an item. */
    @Test void noFalseNegativesWhenSaturated() {
        BloomFilter f = filter(64, 3);
        for (long i = 0; i < 5_000; i++) f.add(item(i));
        for (long i = 0; i < 5_000; i++) isTrue(f.mightContain(item(i)), "false negative for " + i);
    }

    /**
     * Measured false-positive rate on 1,000,000 non-members, at three target rates.
     * Std error of the estimate is about sqrt(p/N), so 15% relative tolerance is many sigma.
     */
    @Test void measuredRateMatchesTheory() {
        long n = 50_000, probes = 1_000_000;
        for (double p : new double[] {0.1, 0.01, 0.001}) {
            long bits = BloomFilter.optimalBits(n, p);
            BloomFilter f = filter(bits, BloomFilter.optimalHashes(n, bits));
            for (long i = 0; i < n; i++) f.add(item(i));
            long fp = 0;
            for (long i = n; i < n + probes; i++) if (f.mightContain(item(i))) fp++;
            double measured = (double) fp / probes, theory = f.theoreticalFalsePositiveRate();
            isTrue(Math.abs(measured - theory) / theory < 0.15,
                    "p=" + p + ": measured " + measured + " vs theory " + theory);
            isTrue(Math.abs(measured - p) / p < 0.15, "p=" + p + ": measured " + measured + " vs target");
        }
    }

    @Test void sizingFormulas() {
        // 1% at 1M items: about 9.59 bits per item and 7 hashes (standard figures).
        long bits = BloomFilter.optimalBits(1_000_000, 0.01);
        isTrue(Math.abs(bits / 1e6 - 9.585) < 0.01, "bits per item " + bits / 1e6);
        equal(7, BloomFilter.optimalHashes(1_000_000, bits), "k");
        equal(1, BloomFilter.optimalHashes(1_000_000, 10), "k never below 1");
    }

    @Test void rejectsBadParameters() {
        throwsA(IllegalArgumentException.class, () -> filter(0, 3), "zero bits");
        throwsA(IllegalArgumentException.class, () -> filter(64, 0), "zero hashes");
        throwsA(IllegalArgumentException.class, () -> filter(64, 65), "too many hashes");
        throwsA(IllegalArgumentException.class, () -> BloomFilter.optimalBits(10, 1.0), "p = 1");
        throwsA(IllegalArgumentException.class, () -> BloomFilter.optimalBits(10, 0.0), "p = 0");
        throwsA(IllegalArgumentException.class, () -> BloomFilter.optimalBits(0, 0.1), "n = 0");
    }

    /** Two filters with different secret keys set different bits for the same items. */
    @Test void keysDecideTheBits() {
        BloomFilter a = BloomFilter.withRandomKeys(4096, 4), b = BloomFilter.withRandomKeys(4096, 4);
        for (long i = 0; i < 300; i++) { a.add(item(i)); b.add(item(i)); }
        long agreeOnNonMembers = 0;
        for (long i = 1000; i < 11_000; i++) if (a.mightContain(item(i)) && b.mightContain(item(i))) agreeOnNonMembers++;
        // Independent filters share false positives at about rate^2; identical keys would share all.
        long fpA = 0;
        for (long i = 1000; i < 11_000; i++) if (a.mightContain(item(i))) fpA++;
        isTrue(agreeOnNonMembers < Math.max(5, fpA / 2), "shared FPs " + agreeOnNonMembers + " of " + fpA);
    }
}
