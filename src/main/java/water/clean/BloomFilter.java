package water.clean;

import java.security.SecureRandom;

/**
 * A Bloom filter: a set that can answer "definitely not present" or "possibly present".
 *
 * <p>Guarantee: no false negatives. After {@code add(x)}, {@code mightContain(x)} is always true.
 * A {@code true} answer for something never added is a false positive; callers must confirm
 * it exactly (see {@link ParagraphDedup}). This class never claims membership on its own.
 *
 * <p>Hashing: k bit positions g_i = h1 + i*h2 (mod m) from two independent keyed SipHash values
 * (Kirsch and Mitzenmacher, 2006), so each add/query costs two hashes regardless of k.
 *
 * <p>False-positive rate after n inserts, assuming independent uniform hashing:
 * (1 - e^(-kn/m))^k. {@link #observedFalsePositiveRate()} uses the actual fill instead.
 */
public final class BloomFilter {

    private final long[] words;
    private final long m;
    private final int k;
    private final SipHash.Key key1, key2;
    private long inserted;

    public BloomFilter(long bits, int hashes, SipHash.Key key1, SipHash.Key key2) {
        if (bits <= 0 || bits > (1L << 37)) throw new IllegalArgumentException("bits out of range: " + bits);
        if (hashes <= 0 || hashes > 64) throw new IllegalArgumentException("hashes out of range: " + hashes);
        this.m = bits;
        this.k = hashes;
        this.words = new long[(int) ((bits + 63) >>> 6)];
        this.key1 = key1;
        this.key2 = key2;
    }

    /** A filter with fresh secret keys from the OS CSPRNG. */
    public static BloomFilter withRandomKeys(long bits, int hashes) {
        SecureRandom rng = new SecureRandom();
        return new BloomFilter(bits, hashes,
                new SipHash.Key(rng.nextLong(), rng.nextLong()),
                new SipHash.Key(rng.nextLong(), rng.nextLong()));
    }

    /** Bits needed for n items at target rate p: m = -n ln p / (ln 2)^2. */
    public static long optimalBits(long n, double p) {
        checkSizing(n, p);
        return Math.max(1, (long) Math.ceil(-n * Math.log(p) / (Math.log(2) * Math.log(2))));
    }

    /** Hash count minimising the false-positive rate for m bits and n items: k = (m/n) ln 2. */
    public static int optimalHashes(long n, long bits) {
        if (n <= 0 || bits <= 0) throw new IllegalArgumentException("n and bits must be positive");
        return (int) Math.max(1, Math.min(64, Math.round((double) bits / n * Math.log(2))));
    }

    public void add(byte[] item) {
        long h1 = SipHash.hash(key1, item), h2 = SipHash.hash(key2, item);
        for (int i = 0; i < k; i++) {
            long bit = Long.remainderUnsigned(h1 + i * h2, m);
            words[(int) (bit >>> 6)] |= 1L << bit;
        }
        inserted++;
    }

    /** False means definitely never added. True means possibly added: confirm before trusting it. */
    public boolean mightContain(byte[] item) {
        long h1 = SipHash.hash(key1, item), h2 = SipHash.hash(key2, item);
        for (int i = 0; i < k; i++) {
            long bit = Long.remainderUnsigned(h1 + i * h2, m);
            if ((words[(int) (bit >>> 6)] & (1L << bit)) == 0) return false;
        }
        return true;
    }

    public long bits() { return m; }

    public int hashes() { return k; }

    public long inserted() { return inserted; }

    public long setBits() {
        long c = 0;
        for (long w : words) c += Long.bitCount(w);
        return c;
    }

    /** Textbook estimate from n, m, k: (1 - e^(-kn/m))^k. */
    public double theoreticalFalsePositiveRate() {
        return Math.pow(1 - Math.exp(-(double) k * inserted / m), k);
    }

    /** Estimate from the bits actually set: (fill)^k. Tracks reality better than the formula. */
    public double observedFalsePositiveRate() {
        return Math.pow((double) setBits() / m, k);
    }

    public long memoryBytes() { return (long) words.length * Long.BYTES; }

    private static void checkSizing(long n, double p) {
        if (n <= 0) throw new IllegalArgumentException("n must be positive");
        if (!(p > 0 && p < 1)) throw new IllegalArgumentException("p must be in (0, 1)");
    }
}
