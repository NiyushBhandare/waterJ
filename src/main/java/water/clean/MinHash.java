package water.clean;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * MinHash with Locality-Sensitive Hashing (LSH) banding and exact Jaccard confirmation.
 *
 * <p>Catches near-duplicate paragraphs and conflicting drafts (lightly edited copies where 1-3
 * words changed per sentence) that evade both exact Bloom deduplication and 30-word verbatim
 * suffix-array repeats.
 *
 * <p>Each paragraph's token sequence is converted into word {@code q}-shingles hashed under a
 * keyed {@link SipHash} (preventing adversarial collisions), then summarized into {@code K = bands
 * * rows} minimum hashes via independent 64-bit bijective permutations. LSH places items sharing
 * any band hash into the same bucket, avoiding {@code O(P^2)} pairwise comparisons. Every
 * candidate pair is confirmed against the exact shingle-set Jaccard similarity, guaranteeing
 * <b>zero false positives</b>.
 */
public final class MinHash {

    public static final int DEFAULT_BANDS = 16;
    public static final int DEFAULT_ROWS = 4;        // K = 64 hashes; S-curve threshold (1/16)^(1/4) = 0.50
    public static final int DEFAULT_SHINGLE = 3;
    private static final int MAX_BUCKET_PAIRWISE = 64;

    /** Compact sketch plus sorted unique shingle hashes for exact O(|A|+|B|) confirmation. */
    public record Signature(long[] minHashes, long[] shingles) {}

    /** A verified near-duplicate pair with both estimated and exact Jaccard similarity. */
    public record Match(int a, int b, double estimatedJaccard, double exactJaccard) {}

    /** Diagnostics for empirical verification and benchmarks. */
    public record Stats(int items, int hashes, int bands, int rows, long candidatePairs,
                        long confirmedPairs, long falseCandidates) {}

    public record Result(List<Match> matches, Stats stats) {}

    private final SipHash.Key key;
    private final int bands, rows, hashes, shingleSize;
    private final long[] seeds;

    public MinHash(SipHash.Key key, int bands, int rows, int shingleSize) {
        if (key == null) throw new IllegalArgumentException("key must not be null");
        if (bands < 1 || bands > 128) throw new IllegalArgumentException("bands must be in 1..128");
        if (rows < 1 || rows > 16) throw new IllegalArgumentException("rows must be in 1..16");
        if (shingleSize < 1 || shingleSize > 8) throw new IllegalArgumentException("shingleSize must be in 1..8");
        this.key = key;
        this.bands = bands;
        this.rows = rows;
        this.hashes = bands * rows;
        this.shingleSize = shingleSize;
        this.seeds = deriveSeeds(key, hashes);
    }

    public static MinHash withRandomKey() {
        SecureRandom rng = new SecureRandom();
        return new MinHash(new SipHash.Key(rng.nextLong(), rng.nextLong()), DEFAULT_BANDS, DEFAULT_ROWS, DEFAULT_SHINGLE);
    }

    public static MinHash deterministic(long k0, long k1) {
        return new MinHash(new SipHash.Key(k0, k1), DEFAULT_BANDS, DEFAULT_ROWS, DEFAULT_SHINGLE);
    }

    public int bands() { return bands; }
    public int rows() { return rows; }
    public int hashes() { return hashes; }
    public int shingleSize() { return shingleSize; }

    /**
     * Builds the MinHash signature for a paragraph's normalized token IDs. Paragraphs shorter than
     * 3 tokens return an empty signature (too short for meaningful near-duplicate detection).
     */
    public Signature signature(int[] tokenIds) {
        if (tokenIds == null || tokenIds.length < 3) return new Signature(new long[0], new long[0]);
        int q = Math.min(shingleSize, tokenIds.length);
        int count = tokenIds.length - q + 1;
        long[] raw = new long[count];
        byte[] buf = new byte[q * 4];
        for (int i = 0; i < count; i++) {
            for (int j = 0; j < q; j++) {
                int v = tokenIds[i + j];
                int off = j * 4;
                buf[off] = (byte) v;
                buf[off + 1] = (byte) (v >>> 8);
                buf[off + 2] = (byte) (v >>> 16);
                buf[off + 3] = (byte) (v >>> 24);
            }
            raw[i] = SipHash.hash(key, buf);
        }
        Arrays.sort(raw);
        int unique = 0;
        for (int i = 0; i < raw.length; i++) if (i == 0 || raw[i] != raw[i - 1]) raw[unique++] = raw[i];
        long[] shingles = unique == raw.length ? raw : Arrays.copyOf(raw, unique);

        long[] mins = new long[hashes];
        Arrays.fill(mins, -1L); // 0xFFFF_FFFF_FFFF_FFFF: true unsigned 64-bit maximum
        for (long sh : shingles) {
            for (int h = 0; h < hashes; h++) {
                // Unsigned min over independent 64-bit SplitMix64 bijections of the keyed shingle hash.
                long v = mix64(sh ^ seeds[h]);
                if (Long.compareUnsigned(v, mins[h]) < 0) mins[h] = v;
            }
        }
        return new Signature(mins, shingles);
    }

    /** Unbiased MinHash Jaccard estimate: fraction of matching hash components. */
    public double estimateJaccard(Signature a, Signature b) {
        if (a.minHashes.length == 0 || b.minHashes.length == 0) return 0.0;
        int same = 0;
        for (int i = 0; i < hashes; i++) if (a.minHashes[i] == b.minHashes[i]) same++;
        return (double) same / hashes;
    }

    /** Exact Jaccard similarity {@code |A n B| / |A u B|} on sorted unique shingle arrays in O(|A|+|B|). */
    public static double exactJaccard(long[] a, long[] b) {
        if (a.length == 0 || b.length == 0) return 0.0;
        int i = 0, j = 0, inter = 0;
        while (i < a.length && j < b.length) {
            if (a[i] == b[j]) { inter++; i++; j++; }
            else if (a[i] < b[j]) i++;
            else j++;
        }
        int union = a.length + b.length - inter;
        return union == 0 ? 0.0 : (double) inter / union;
    }

    /**
     * Finds all pairs with verified exact Jaccard similarity {@code >= minJaccard} using LSH
     * banding followed by exact confirmation. Pairs are returned deterministically sorted by
     * exact Jaccard descending, then (a, b) ascending.
     */
    public Result findPairs(List<int[]> tokenSlices, double minJaccard) {
        if (minJaccard <= 0 || minJaccard > 1.0) throw new IllegalArgumentException("minJaccard must be in (0, 1]");
        int n = tokenSlices.size();
        Signature[] sigs = new Signature[n];
        for (int i = 0; i < n; i++) sigs[i] = signature(tokenSlices.get(i));

        Set<Long> candidates = new HashSet<>();
        for (int b = 0; b < bands; b++) {
            Map<Long, List<Integer>> buckets = new HashMap<>();
            int offset = b * rows;
            for (int i = 0; i < n; i++) {
                long[] mh = sigs[i].minHashes;
                if (mh.length == 0) continue;
                long bh = bandHash(mh, offset, rows, b);
                buckets.computeIfAbsent(bh, k -> new ArrayList<>(2)).add(i);
            }
            for (List<Integer> bucket : buckets.values()) {
                int size = bucket.size();
                if (size < 2) continue;
                if (size <= MAX_BUCKET_PAIRWISE) {
                    for (int x = 0; x < size; x++) {
                        int a = bucket.get(x);
                        for (int y = x + 1; y < size; y++) {
                            candidates.add(pairKey(a, bucket.get(y)));
                        }
                    }
                } else {
                    // Hostile / massive identical bucket guard: pair each item with the earliest anchor
                    // so worst-case work stays linear instead of exploding quadratically.
                    int anchor = bucket.get(0);
                    for (int x = 1; x < size; x++) candidates.add(pairKey(anchor, bucket.get(x)));
                }
            }
        }

        List<Match> matches = new ArrayList<>();
        long falseCandidates = 0;
        for (long pk : candidates) {
            int a = (int) (pk >>> 32);
            int b = (int) pk;
            double exact = exactJaccard(sigs[a].shingles, sigs[b].shingles);
            if (exact >= minJaccard) {
                matches.add(new Match(a, b, estimateJaccard(sigs[a], sigs[b]), exact));
            } else {
                falseCandidates++;
            }
        }
        matches.sort(Comparator.comparingDouble(Match::exactJaccard).reversed()
                .thenComparingInt(Match::a).thenComparingInt(Match::b));
        Stats stats = new Stats(n, hashes, bands, rows, candidates.size(), matches.size(), falseCandidates);
        return new Result(List.copyOf(matches), stats);
    }

    private static long pairKey(int a, int b) {
        int lo = Math.min(a, b), hi = Math.max(a, b);
        return ((long) lo << 32) | (hi & 0xFFFFFFFFL);
    }

    private static long bandHash(long[] mh, int offset, int rows, int bandIndex) {
        long h = 0x9E3779B97F4A7C15L ^ bandIndex;
        for (int r = 0; r < rows; r++) h = mix64(h ^ mh[offset + r]);
        return h;
    }

    private static long[] deriveSeeds(SipHash.Key key, int count) {
        long[] out = new long[count];
        long state = key.k0() ^ Long.rotateLeft(key.k1(), 23) ^ 0xD1B54A32D192ED03L;
        for (int i = 0; i < count; i++) {
            state += 0x9E3779B97F4A7C15L;
            out[i] = mix64(state);
        }
        return out;
    }

    /** SplitMix64 finalizer: bijective 64-bit avalanche mixer. */
    private static long mix64(long z) {
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
