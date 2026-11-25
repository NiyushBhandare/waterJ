package water.clean;

import java.util.ArrayList;
import java.util.List;
import water.compile.Diff;

/**
 * Drift & Contradiction Radar: pairs {@link MinHash} LSH near-duplicate detection with Myers
 * word-level {@link Diff} to surface conflicting drafts and stale versions across documents.
 *
 * <p>Two paragraphs with {@code 0.55 <= J < 0.92} share the same core structure and topic while
 * disagreeing on specific words or numbers (e.g. "rate limit is 100 req/min" vs "rate limit is
 * 500 req/min"). Instead of silently feeding both contradictions to an AI — or blindly deleting
 * the newer truth — DriftRadar surfaces each pair with its exact word-level diff for one-click
 * resolution.
 */
public final class DriftRadar {

    public static final double DEFAULT_MIN_JACCARD = 0.55;
    public static final double NEAR_DUP_THRESHOLD = 0.92;
    private static final int MAX_DIFF_DISTANCE = 2_000;

    public enum Kind { NEAR_DUPLICATE, CONFLICT }

    /** Input paragraph view for drift scanning. */
    public record Item(int doc, int paragraph, int[] tokenIds, String text) {}

    /** A verified near-duplicate or conflicting draft pair with its Myers word diff. */
    public record Pair(int id, int docA, int paraA, int docB, int paraB, double jaccard,
                       Kind kind, int changedWords, List<Diff.Segment> diff) {}

    public record Report(List<Pair> pairs, int conflicts, int nearDuplicates, MinHash.Stats stats) {}

    private DriftRadar() {}

    /**
     * Scans {@code items} with {@code minHash} for verified pairs at or above {@code minJaccard},
     * skipping exact text duplicates (already handled by the Bloom filter) and computing a Myers
     * word diff for every surviving pair.
     */
    public static Report scan(List<Item> items, MinHash minHash, double minJaccard) {
        List<int[]> slices = new ArrayList<>(items.size());
        for (Item item : items) slices.add(item.tokenIds());
        MinHash.Result res = minHash.findPairs(slices, minJaccard);

        List<Pair> pairs = new ArrayList<>();
        int conflicts = 0, nearDups = 0;
        for (MinHash.Match m : res.matches()) {
            Item a = items.get(m.a());
            Item b = items.get(m.b());
            if (a.text().equals(b.text())) continue;
            List<Diff.Segment> diff = Diff.words(a.text(), b.text(), MAX_DIFF_DISTANCE);
            int changed = countChangedWords(diff);
            if (changed == 0) continue;
            Kind kind = m.exactJaccard() >= NEAR_DUP_THRESHOLD ? Kind.NEAR_DUPLICATE : Kind.CONFLICT;
            if (kind == Kind.CONFLICT) conflicts++; else nearDups++;
            pairs.add(new Pair(pairs.size(), a.doc(), a.paragraph(), b.doc(), b.paragraph(),
                    Math.round(m.exactJaccard() * 1000.0) / 1000.0, kind, changed, diff));
        }
        return new Report(List.copyOf(pairs), conflicts, nearDups, res.stats());
    }

    private static int countChangedWords(List<Diff.Segment> segments) {
        int count = 0;
        for (Diff.Segment s : segments) {
            if (s.op() == Diff.Op.EQUAL) continue;
            String t = s.text().strip();
            if (!t.isEmpty()) count += t.split("\\s+").length;
        }
        return count;
    }

    /**
     * Suggests which side of a conflict looks like the newer draft based on filename version tags
     * (e.g. {@code v2} over {@code v1}, {@code final} over {@code draft}/{@code old}), falling back
     * to the later-added document id. Returns {@code "keepA"} or {@code "keepB"}.
     */
    public static String suggestNewer(String nameA, int docA, String nameB, int docB) {
        int scoreA = versionRank(nameA);
        int scoreB = versionRank(nameB);
        if (scoreA != scoreB) return scoreA > scoreB ? "keepA" : "keepB";
        return docB >= docA ? "keepB" : "keepA";
    }

    private static int versionRank(String name) {
        if (name == null) return 0;
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        int rank = 0;
        if (lower.contains("final") || lower.contains("latest") || lower.contains("current")) rank += 1000;
        if (lower.contains("old") || lower.contains("draft") || lower.contains("bak") || lower.contains("archive")) rank -= 1000;
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?:^|[^a-z0-9])v(\\d{1,4})(?:[^0-9]|$)").matcher(lower);
        int bestVer = 0;
        while (m.find()) {
            int v = Integer.parseInt(m.group(1));
            if (v > bestVer) bestVer = v;
        }
        return rank + bestVer;
    }
}
