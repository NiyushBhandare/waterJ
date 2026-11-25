package water.clean;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.HashMap;
import java.util.Map;

/**
 * Exact-duplicate paragraph detection: Bloom filter first, exact confirmation second.
 *
 * <p>The Bloom filter answers "definitely new" for most paragraphs without touching the exact
 * store. Only "possibly present" answers are confirmed against the stored text, so a false
 * positive costs one extra lookup and can never be reported as a duplicate.
 *
 * <p>Honest scope: here the exact store is an in-memory map, so the filter saves lookups, not
 * memory. Its real value is when the exact store is expensive (disk, remote, another process);
 * {@link Stats#confirmations} counts exactly how often that store had to be consulted.
 */
public final class ParagraphDedup {

    public enum Verdict { NEW, DUPLICATE, EMPTY }

    /** Outcome for one paragraph. {@code firstSeen} is the id of the original, or -1. */
    public record Result(Verdict verdict, int firstSeen) {}

    public static final class Stats {
        public long offered, fresh, duplicates, empty, confirmations, falsePositives;
    }

    private final BloomFilter bloom;
    private final Map<String, Integer> exact = new HashMap<>();
    private final Stats stats = new Stats();

    public ParagraphDedup(BloomFilter bloom) {
        this.bloom = bloom;
    }

    /** Sized for {@code expected} paragraphs at false-positive rate {@code p}, with secret keys. */
    public static ParagraphDedup forCapacity(long expected, double p) {
        long bits = BloomFilter.optimalBits(expected, p);
        return new ParagraphDedup(BloomFilter.withRandomKeys(bits, BloomFilter.optimalHashes(expected, bits)));
    }

    public Result offer(int id, String paragraph) {
        stats.offered++;
        String norm = normalize(paragraph);
        if (norm.isEmpty()) {
            stats.empty++;
            return new Result(Verdict.EMPTY, -1);
        }
        byte[] bytes = norm.getBytes(StandardCharsets.UTF_8);
        if (bloom.mightContain(bytes)) {
            stats.confirmations++;
            Integer first = exact.get(norm);
            if (first != null) {
                stats.duplicates++;
                return new Result(Verdict.DUPLICATE, first);
            }
            stats.falsePositives++;           // filter said maybe, exact store said no
        }
        bloom.add(bytes);
        exact.put(norm, id);
        stats.fresh++;
        return new Result(Verdict.NEW, -1);
    }

    public Stats stats() { return stats; }

    public BloomFilter bloom() { return bloom; }

    /**
     * Unicode NFC, all whitespace runs collapsed to one space, trimmed. Case and punctuation are
     * kept: this finds exact duplicates, and changing words is the suffix array's job.
     */
    static String normalize(String s) {
        String nfc = Normalizer.normalize(s, Normalizer.Form.NFC);
        StringBuilder out = new StringBuilder(nfc.length());
        boolean pendingSpace = false;
        for (int i = 0; i < nfc.length(); ) {
            int cp = nfc.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                pendingSpace = out.length() > 0;
            } else {
                if (pendingSpace) out.append(' ');
                pendingSpace = false;
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }
}
