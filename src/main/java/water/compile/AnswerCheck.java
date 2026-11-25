package water.compile;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import water.index.Corpus;
import water.index.Corpus.Span;
import water.ingest.Document;
import water.ingest.Document.Paragraph;
import water.ingest.Tokenizer;
import water.ingest.Tokenizer.Tokens;
import water.ingest.Vocabulary;

/**
 * Verifies an AI reply against the workspace's files: every {@code [file ¶n]} citation and every
 * quoted sentence is looked up directly in the suffix array in {@code O(m log n)} time and marked
 * {@code FOUND}, {@code LOCKED}, or {@code MISSING}.
 *
 * <p>Quotes are matched on normalized word tokens (case, punctuation and spacing ignored), so
 * minor reformatting by the AI never causes a false alarm, while an altered or invented sentence
 * is caught immediately. Locked documents and detected credentials are never revealed in snippets.
 *
 * <p>A citation is only {@code FOUND} when the claim it backs agrees with the cited paragraph:
 * every number in the sentence before the citation must appear in that paragraph. A claim of
 * "$99" cited to a paragraph that says "$49" is marked {@code CLOSE} (shown as "altered"), with
 * the number the file really has and, when another file holds the claimed number, which one.
 */
public final class AnswerCheck {

    public static final int MAX_REPLY_CHARS = 65_536;
    public static final int MAX_CLAIMS = 200;
    public static final int MIN_QUOTE_WORDS = 4;
    private static final int MAX_CLOSE_QUOTE_WORDS = 80;
    private static final int MAX_CLOSE_PARA_WORDS = 600;
    private static final int MAX_CLOSE_CANDIDATES = 200;
    public static final String ASK_SAFELY_INSTRUCTION =
            "Answer only from these documents, cite each claim as [file \u00B6n], and say plainly if the answer is not in them.";

    public enum Kind { CITATION, QUOTE }

    public enum Status { FOUND, CLOSE, LOCKED, MISSING }

    /** One checked citation or quoted passage, in order of appearance in the reply. */
    public record Claim(Kind kind, Status status, int replyStart, int replyEnd, String raw,
                        int doc, String docName, int paragraph, String snippet, String detail,
                        List<Diff.Segment> diff) {}

    public record Report(int total, int found, int close, int locked, int missing, List<Claim> claims, double ms) {}

    /** Masks credentials in a document slice [from, to) without copying raw secrets out. */
    @FunctionalInterface
    public interface SnippetMasker {
        String mask(Document doc, int from, int to);
    }

    // Bounded quantifiers only (linear-time scanning even on hostile input).
    private static final Pattern CITATION = Pattern.compile(
            "\\[([^\\[\\]\\r\\n]{1,120}?)(?:,\\s*|\\s+)(?:\\u00B6|para\\.?\\s*|p\\.?\\s*|#)(\\d{1,6})\\]");
    private static final Pattern QUOTED = Pattern.compile(
            "\"([^\"\\r\\n]{8,1000})\"|\\u201C([^\\u201D\\r\\n]{8,1000})\\u201D");
    private static final Pattern BLOCKQUOTE = Pattern.compile("(?m)^>\\s*([^\\r\\n]{8,1000})$");

    private AnswerCheck() {}

    /**
     * Checks every citation and quote in {@code reply} against the documents in {@code docs}.
     *
     * @param docs       all documents in workspace order (index = doc id)
     * @param locked     locked[id] == true means the document was excluded from sharing
     * @param openIds    doc ids corresponding to positions inside {@code shareable}
     * @param shareable  suffix index over unlocked documents (may be null if none)
     * @param everything suffix index over all documents (may be null if none)
     * @param vocabulary workspace vocabulary (queried with {@code lookup} only, never mutated)
     * @param masker     masks detected credentials before returning any snippet
     */
    public static Report check(String reply, List<Document> docs, boolean[] locked, int[] openIds,
                               Corpus shareable, Corpus everything, Vocabulary vocabulary, SnippetMasker masker) {
        long t0 = System.nanoTime();
        if (reply == null || reply.isBlank()) {
            return new Report(0, 0, 0, 0, 0, List.of(), millisSince(t0));
        }
        if (reply.length() > MAX_REPLY_CHARS) {
            throw new IllegalArgumentException("reply is longer than " + MAX_REPLY_CHARS + " characters");
        }

        List<RawClaim> extracted = extractClaims(reply);
        List<Claim> claims = new ArrayList<>(extracted.size());
        int found = 0, close = 0, lockedCount = 0, missing = 0;

        int previousCitationEnd = 0;
        for (RawClaim rc : extracted) {
            Claim c;
            if (rc.kind == Kind.CITATION) {
                c = verifyCitation(rc, claimText(reply, rc, previousCitationEnd, extracted), docs, locked, masker);
                previousCitationEnd = rc.end;
            } else {
                c = verifyQuote(rc, docs, locked, openIds, shareable, everything, vocabulary, masker);
            }
            if (c == null) continue;
            claims.add(c);
            switch (c.status) {
                case FOUND -> found++;
                case CLOSE -> close++;
                case LOCKED -> lockedCount++;
                case MISSING -> missing++;
            }
        }
        return new Report(claims.size(), found, close, lockedCount, missing, List.copyOf(claims), millisSince(t0));
    }

    record RawClaim(Kind kind, int start, int end, String raw, String fileRef, int paraOneBased) {}

    private static List<RawClaim> extractClaims(String reply) {
        List<RawClaim> out = new ArrayList<>();

        Matcher cm = CITATION.matcher(reply);
        while (cm.find() && out.size() < MAX_CLAIMS) {
            int num = parsePositiveInt(cm.group(2));
            if (num > 0) {
                out.add(new RawClaim(Kind.CITATION, cm.start(), cm.end(), cm.group(0), cm.group(1).strip(), num));
            }
        }

        Matcher qm = QUOTED.matcher(reply);
        while (qm.find() && out.size() < MAX_CLAIMS) {
            String inner = qm.group(1) != null ? qm.group(1) : qm.group(2);
            String cleaned = inner.strip();
            if (!cleaned.isEmpty()) {
                out.add(new RawClaim(Kind.QUOTE, qm.start(), qm.end(), cleaned, null, -1));
            }
        }

        Matcher bm = BLOCKQUOTE.matcher(reply);
        while (bm.find() && out.size() < MAX_CLAIMS) {
            String inner = bm.group(1).strip();
            if (inner.startsWith("\"") && inner.endsWith("\"") && inner.length() > 2) {
                inner = inner.substring(1, inner.length() - 1).strip();
            }
            if (!inner.isEmpty() && !overlapsExisting(out, bm.start(), bm.end())) {
                out.add(new RawClaim(Kind.QUOTE, bm.start(), bm.end(), inner, null, -1));
            }
        }

        out.sort(Comparator.comparingInt(RawClaim::start).thenComparingInt(RawClaim::end));
        return out.size() > MAX_CLAIMS ? out.subList(0, MAX_CLAIMS) : out;
    }

    private static boolean overlapsExisting(List<RawClaim> existing, int start, int end) {
        for (RawClaim c : existing) if (c.start < end && c.end > start) return true;
        return false;
    }

    private static Claim verifyCitation(RawClaim rc, String claim, List<Document> docs, boolean[] locked, SnippetMasker masker) {
        int docId = findDocument(rc.fileRef, docs);
        if (docId < 0) {
            return new Claim(Kind.CITATION, Status.MISSING, rc.start, rc.end, rc.raw,
                    -1, rc.fileRef, -1, "", "no file named " + rc.fileRef + " in workspace", List.of());
        }
        Document d = docs.get(docId);
        int pIndex = rc.paraOneBased - 1;
        if (locked[docId]) {
            return new Claim(Kind.CITATION, Status.LOCKED, rc.start, rc.end, rc.raw,
                    docId, shortName(d.name()), pIndex, "", "file is locked and was not shared", List.of());
        }
        if (pIndex < 0 || pIndex >= d.paragraphs().size()) {
            return new Claim(Kind.CITATION, Status.MISSING, rc.start, rc.end, rc.raw,
                    docId, shortName(d.name()), -1, "",
                    shortName(d.name()) + " has only " + d.paragraphs().size() + " paragraphs", List.of());
        }
        Paragraph p = d.paragraphs().get(pIndex);
        int end = Math.min(p.end(), p.start() + 200);
        String snippet = masker.mask(d, p.start(), end) + (end < p.end() ? "..." : "");
        String where = shortName(d.name()) + " \u00B6" + rc.paraOneBased;

        // The paragraph exists; now check that it says what the claim says. Numbers are the part
        // a paraphrase never changes, so every number in the claim must appear in the paragraph.
        List<Num> claimed = numbers(claim);
        if (!claimed.isEmpty()) {
            List<Num> inParagraph = numbers(masker.mask(d, p.start(), p.end()));
            List<Num> absent = new ArrayList<>();
            for (Num n : claimed) if (!containsValue(inParagraph, n.value)) absent.add(n);
            if (!absent.isEmpty()) {
                Num first = absent.get(0);
                List<Num> theirs = sameKind(inParagraph, first);
                StringBuilder detail = new StringBuilder(where).append(" does not say ").append(joinRaw(absent, 3));
                if (!theirs.isEmpty()) detail.append("; it says ").append(joinRaw(theirs, 3));
                String elsewhere = findElsewhere(first, docId, docs, locked, masker);
                if (!elsewhere.isEmpty()) detail.append(". ").append(first.raw).append(" is in ").append(elsewhere);
                List<Diff.Segment> diff = new ArrayList<>(3);    // reads "$49 -> $99": the file's number, then the reply's
                if (!theirs.isEmpty()) {
                    diff.add(new Diff.Segment(Diff.Op.DELETE, joinRaw(theirs, 3)));
                    diff.add(new Diff.Segment(Diff.Op.EQUAL, " \u2192 "));
                }
                diff.add(new Diff.Segment(Diff.Op.INSERT, joinRaw(absent, 3)));
                return new Claim(Kind.CITATION, Status.CLOSE, rc.start, rc.end, rc.raw,
                        docId, shortName(d.name()), pIndex, snippet, detail.toString(), List.copyOf(diff));
            }
        }
        return new Claim(Kind.CITATION, Status.FOUND, rc.start, rc.end, rc.raw,
                docId, shortName(d.name()), pIndex, snippet, where, List.of());
    }

    // ---- what a citation claims -------------------------------------------------------------

    private static final int MAX_CLAIM_CHARS = 400;
    private static final int MAX_ELSEWHERE_PARAGRAPHS = 5_000;

    /**
     * The words a citation backs: the sentence before it, cut at the previous citation so two
     * citations in one sentence each own their half. A citation right after a full stop backs the
     * sentence before that stop; one at the start of a line backs the text after it.
     */
    static String claimText(String reply, RawClaim rc, int floor, List<RawClaim> all) {
        int from = sentenceStart(reply, rc.start, floor);
        String before = reply.substring(from, rc.start);
        if (!hasLetterOrDigit(before) && from > floor) {
            int earlier = sentenceStart(reply, from - 1, floor);
            before = reply.substring(earlier, from);
        }
        if (hasLetterOrDigit(before)) return before;
        int limit = Math.min(reply.length(), rc.end + MAX_CLAIM_CHARS);
        for (RawClaim other : all) {
            if (other.kind == Kind.CITATION && other.start >= rc.end) { limit = Math.min(limit, other.start); break; }
        }
        int to = rc.end;
        while (to < limit && !isBoundary(reply, to, limit)) to++;
        return reply.substring(rc.end, to);
    }

    private static int sentenceStart(String reply, int start, int floor) {
        int stop = Math.max(floor, start - MAX_CLAIM_CHARS);
        for (int i = start - 1; i >= stop; i--) {
            if (isBoundary(reply, i, start)) return i + 1;
        }
        return stop;
    }

    /** A newline, or a full stop, question or exclamation mark followed by white space. */
    private static boolean isBoundary(String s, int i, int limit) {
        char c = s.charAt(i);
        if (c == '\n' || c == '\r') return true;
        return (c == '.' || c == '!' || c == '?') && i + 1 < limit && Character.isWhitespace(s.charAt(i + 1));
    }

    private static boolean hasLetterOrDigit(String s) {
        for (int i = 0; i < s.length(); i++) if (Character.isLetterOrDigit(s.charAt(i))) return true;
        return false;
    }

    /** One number as written ({@code raw}), its value with separators and trailing zeros removed, and its kind. */
    record Num(String raw, String value, String kind) {}

    // A number not glued to a word ("v2", "SHA256", "1k" are skipped), with an optional currency
    // sign before it and a known unit after it. Bounded quantifiers only: linear on any input.
    private static final Pattern NUMBER = Pattern.compile(
            "(?<![\\p{L}\\p{N}_.,/:#\\u00B6-])([$\u20AC\u00A3\u20B9]\\s?)?(\\d{1,3}(?:,\\d{3}){1,4}|\\d{1,12})(\\.\\d{1,6})?"
            + "(\\s?(?:%|ms|s|sec|secs|seconds?|minutes?|mins?|hours?|hrs?|h|days?|weeks?|months?|years?|x|GB|MB|KB|TB))?"
            + "(?![\\p{L}\\p{N}])");

    static List<Num> numbers(String text) {
        List<Num> out = new ArrayList<>();
        if (text == null || text.isEmpty()) return out;
        Matcher m = NUMBER.matcher(text);
        while (m.find() && out.size() < 64) {
            String digits = m.group(2).replace(",", "") + (m.group(3) == null ? "" : m.group(3));
            String value;
            try {
                value = new java.math.BigDecimal(digits).stripTrailingZeros().toPlainString();
            } catch (NumberFormatException e) {
                continue;
            }
            String currency = m.group(1) == null ? "" : m.group(1).strip();
            String unit = m.group(4) == null ? "" : m.group(4).strip().toLowerCase(Locale.ROOT);
            out.add(new Num(m.group().strip(), value, !currency.isEmpty() ? currency : unitKind(unit)));
        }
        return out;
    }

    private static String unitKind(String unit) {
        if (unit.isEmpty()) return "";
        if (unit.equals("s") || unit.startsWith("sec")) return "s";
        if (unit.startsWith("min")) return "min";
        if (unit.equals("h") || unit.startsWith("h")) return "h";
        if (unit.startsWith("day")) return "day";
        return unit;
    }

    private static boolean containsValue(List<Num> nums, String value) {
        for (Num n : nums) if (n.value.equals(value)) return true;
        return false;
    }

    /** The paragraph's numbers of the same kind as {@code n} ("$" with "$", "ms" with "ms"), first three, distinct. */
    private static List<Num> sameKind(List<Num> nums, Num n) {
        List<Num> out = new ArrayList<>();
        for (Num x : nums) {
            if (out.size() == 3) break;
            if (!n.kind.isEmpty() && x.kind.equals(n.kind) && !containsValue(out, x.value)) out.add(x);
        }
        return out;
    }

    private static String joinRaw(List<Num> nums, int max) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < nums.size() && i < max; i++) {
            if (i > 0) b.append(", ");
            b.append(nums.get(i).raw);
        }
        return b.toString();
    }

    /** The first other unlocked paragraph holding {@code n}'s value with the same kind, as "file ¶n", or "". */
    private static String findElsewhere(Num n, int citedDoc, List<Document> docs, boolean[] locked, SnippetMasker masker) {
        String digits = n.value;
        int seen = 0;
        for (int id = 0; id < docs.size() && seen < MAX_ELSEWHERE_PARAGRAPHS; id++) {
            if (locked[id] || id == citedDoc) continue;
            Document d = docs.get(id);
            for (int pi = 0; pi < d.paragraphs().size() && seen < MAX_ELSEWHERE_PARAGRAPHS; pi++, seen++) {
                Paragraph p = d.paragraphs().get(pi);
                String raw = d.text().substring(p.start(), p.end()).replace(",", "");
                if (!raw.contains(digits)) continue;               // cheap test before masking and parsing
                for (Num x : numbers(masker.mask(d, p.start(), p.end()))) {
                    if (x.value.equals(n.value) && (n.kind.isEmpty() || x.kind.equals(n.kind))) {
                        return shortName(d.name()) + " \u00B6" + (pi + 1);
                    }
                }
            }
        }
        return "";
    }

    private static Claim verifyQuote(RawClaim rc, List<Document> docs, boolean[] locked, int[] openIds,
                                     Corpus shareable, Corpus everything, Vocabulary vocabulary, SnippetMasker masker) {
        Tokens q = Tokenizer.tokenize(rc.raw, vocabulary::lookup);
        if (q.size() < MIN_QUOTE_WORDS) return null; // ignore short 1-3 word terms like "Bloom filter"
        if (docs.isEmpty()) {
            return new Claim(Kind.QUOTE, Status.MISSING, rc.start, rc.end, rc.raw,
                    -1, "", -1, "", "not found in your files", List.of());
        }

        boolean unknownWord = Arrays.stream(q.ids()).anyMatch(id -> id < 0);

        if (!unknownWord) {
            // 1. Search unlocked (shareable) documents first via O(m log n) suffix array lookup.
            if (shareable != null && openIds.length > 0) {
                List<Span> hits = shareable.search(q.ids());
                if (!hits.isEmpty()) {
                    Span hit = hits.get(0);
                    int docId = openIds[hit.doc()];
                    Document d = docs.get(docId);
                    int pIndex = paragraphOf(d, hit.start());
                    int charStart = d.tokens().start()[hit.start()];
                    int charEnd = d.tokens().end()[hit.end() - 1];
                    int from = Math.max(0, charStart - 40);
                    int to = Math.min(d.text().length(), charEnd + 40);
                    String snippet = (from > 0 ? "..." : "") + masker.mask(d, from, to) + (to < d.text().length() ? "..." : "");
                    String loc = shortName(d.name()) + (pIndex >= 0 ? " \u00B6" + (pIndex + 1) : "");
                    return new Claim(Kind.QUOTE, Status.FOUND, rc.start, rc.end, rc.raw,
                            docId, shortName(d.name()), pIndex, snippet, loc, List.of());
                }
            }

            // 2. Not in unlocked files: check locked files so we flag accurately without leaking text.
            if (everything != null) {
                List<Span> allHits = everything.search(q.ids());
                for (Span hit : allHits) {
                    if (locked[hit.doc()]) {
                        Document d = docs.get(hit.doc());
                        return new Claim(Kind.QUOTE, Status.LOCKED, rc.start, rc.end, rc.raw,
                                hit.doc(), shortName(d.name()), -1, "", "exists only in locked file " + shortName(d.name()), List.of());
                    }
                }
            }
        }

        // 3. No exact match: look for a close misquote in unlocked files and show the exact word diff.
        Claim close = findCloseMatch(rc, q.ids(), docs, locked, masker);
        if (close != null) return close;

        return new Claim(Kind.QUOTE, Status.MISSING, rc.start, rc.end, rc.raw,
                -1, "", -1, "", "not found in your files", List.of());
    }

    /**
     * Searches unlocked paragraphs for a near-match (misquote) within {@code maxEdits} word
     * substitutions/insertions/deletions via semi-global Levenshtein alignment, returning the
     * closest match with a word-level Myers diff against the masked source span.
     */
    private static Claim findCloseMatch(RawClaim rc, int[] qIds, List<Document> docs, boolean[] locked, SnippetMasker masker) {
        int m = qIds.length;
        if (m < MIN_QUOTE_WORDS || m > MAX_CLOSE_QUOTE_WORDS) return null;
        int maxEdits = Math.max(1, Math.min(4, m / 3));
        int minOverlap = Math.max(2, m - maxEdits);

        // Give each unknown token in the quote a unique negative sentinel so it never matches any doc token.
        int[] pattern = new int[m];
        int knownCount = 0;
        for (int i = 0; i < m; i++) {
            if (qIds[i] >= 0) { pattern[i] = qIds[i]; knownCount++; }
            else pattern[i] = -1000 - i;
        }
        if (knownCount < minOverlap) return null;

        int[] sortedKnown = new int[knownCount];
        for (int i = 0, j = 0; i < m; i++) if (qIds[i] >= 0) sortedKnown[j++] = qIds[i];
        Arrays.sort(sortedKnown);

        int bestDist = maxEdits + 1;
        int bestDoc = -1, bestPara = -1, bestStart = -1, bestEnd = -1;
        int candidatesChecked = 0;

        for (int docId = 0; docId < docs.size() && candidatesChecked < MAX_CLOSE_CANDIDATES; docId++) {
            if (locked[docId]) continue;
            Document d = docs.get(docId);
            int[] docIds = d.tokens().ids();
            for (int pIndex = 0; pIndex < d.paragraphs().size() && candidatesChecked < MAX_CLOSE_CANDIDATES; pIndex++) {
                Paragraph p = d.paragraphs().get(pIndex);
                int pLen = p.tokenEnd() - p.tokenStart();
                if (pLen < Math.max(MIN_QUOTE_WORDS, m - maxEdits) || pLen > MAX_CLOSE_PARA_WORDS) continue;

                // Fast overlap pre-filter: count how many pattern tokens appear in this paragraph.
                int hits = 0;
                for (int t = p.tokenStart(); t < p.tokenEnd(); t++) {
                    if (Arrays.binarySearch(sortedKnown, docIds[t]) >= 0) hits++;
                }
                if (hits < minOverlap) continue;
                candidatesChecked++;

                int[] aligned = alignSubstring(pattern, docIds, p.tokenStart(), p.tokenEnd());
                int dist = aligned[0];
                if (dist > 0 && dist < bestDist) {
                    bestDist = dist;
                    bestDoc = docId;
                    bestPara = pIndex;
                    bestStart = aligned[1];
                    bestEnd = aligned[2];
                    if (bestDist == 1) break;
                }
            }
        }

        if (bestDoc < 0 || bestStart < 0 || bestEnd <= bestStart) return null;
        Document d = docs.get(bestDoc);
        int charStart = d.tokens().start()[bestStart];
        int charEnd = d.tokens().end()[bestEnd - 1];
        String matchedSource = masker.mask(d, charStart, charEnd);
        int from = Math.max(0, charStart - 40);
        int to = Math.min(d.text().length(), charEnd + 40);
        String snippet = (from > 0 ? "..." : "") + masker.mask(d, from, to) + (to < d.text().length() ? "..." : "");
        String detail = shortName(d.name()) + " \u00B6" + (bestPara + 1)
                + " (" + bestDist + (bestDist == 1 ? " word differs)" : " words differ)");
        List<Diff.Segment> diff = Diff.words(matchedSource, rc.raw, 200);
        return new Claim(Kind.QUOTE, Status.CLOSE, rc.start, rc.end, rc.raw,
                bestDoc, shortName(d.name()), bestPara, snippet, detail, diff);
    }

    /**
     * Semi-global Levenshtein alignment of {@code pattern} inside {@code text[tStart..tEnd)}:
     * returns {@code {minDistance, bestTokenStart, bestTokenEnd}} in O(m * L) time.
     */
    private static int[] alignSubstring(int[] pattern, int[] text, int tStart, int tEnd) {
        int m = pattern.length;
        int n = tEnd - tStart;
        int[] prev = new int[n + 1];
        int[] curr = new int[n + 1];
        int[] prevOrigin = new int[n + 1];
        int[] currOrigin = new int[n + 1];
        for (int j = 0; j <= n; j++) prevOrigin[j] = j;

        for (int i = 1; i <= m; i++) {
            curr[0] = i;
            currOrigin[0] = 0;
            int pi = pattern[i - 1];
            for (int j = 1; j <= n; j++) {
                int sub = prev[j - 1] + (pi == text[tStart + j - 1] ? 0 : 1);
                int del = prev[j] + 1;
                int ins = curr[j - 1] + 1;
                if (sub <= del && sub <= ins) {
                    curr[j] = sub;
                    currOrigin[j] = prevOrigin[j - 1];
                } else if (del <= ins) {
                    curr[j] = del;
                    currOrigin[j] = prevOrigin[j];
                } else {
                    curr[j] = ins;
                    currOrigin[j] = currOrigin[j - 1];
                }
            }
            int[] tmp = prev; prev = curr; curr = tmp;
            int[] tmpO = prevOrigin; prevOrigin = currOrigin; currOrigin = tmpO;
        }

        int bestDist = Integer.MAX_VALUE;
        int bestLenDiff = Integer.MAX_VALUE;
        int bestEnd = 0;
        int bestStart = 0;
        for (int j = 1; j <= n; j++) {
            int dist = prev[j];
            int lenDiff = Math.abs((j - prevOrigin[j]) - m);
            if (dist < bestDist || (dist == bestDist && lenDiff < bestLenDiff)) {
                bestDist = dist;
                bestLenDiff = lenDiff;
                bestStart = prevOrigin[j];
                bestEnd = j;
            }
        }
        return new int[] {bestDist, tStart + bestStart, tStart + bestEnd};
    }

    /** Finds a document by exact full name or case-insensitive basename. */
    static int findDocument(String ref, List<Document> docs) {
        String wanted = ref.strip().toLowerCase(Locale.ROOT);
        int partial = -1;
        for (int i = 0; i < docs.size(); i++) {
            String full = docs.get(i).name().toLowerCase(Locale.ROOT);
            String base = shortName(docs.get(i).name()).toLowerCase(Locale.ROOT);
            if (full.equals(wanted) || base.equals(wanted)) return i;
            if (partial < 0 && (stripExt(base).equals(wanted) || base.equals(stripExt(wanted)))) partial = i;
        }
        return partial;
    }

    /** Binary search for the paragraph containing {@code tokenIndex}. */
    static int paragraphOf(Document d, int tokenIndex) {
        List<Paragraph> ps = d.paragraphs();
        int lo = 0, hi = ps.size() - 1;
        while (lo <= hi) {
            int mid = (lo + hi) >>> 1;
            Paragraph p = ps.get(mid);
            if (tokenIndex < p.tokenStart()) hi = mid - 1;
            else if (tokenIndex >= p.tokenEnd()) lo = mid + 1;
            else return mid;
        }
        return -1;
    }

    /**
     * Formats selected paragraphs into a clean, source-labelled briefing with the user's question
     * placed at the very end (documents first, query last).
     */
    public static String formatBriefing(List<BriefingBlock> blocks, String question) {
        return formatBriefing(blocks, question, ModelProfile.Format.MARKDOWN);
    }

    /** Formats the briefing in Markdown or Claude-preferred XML document tags, with question last. */
    public static String formatBriefing(List<BriefingBlock> blocks, String question, ModelProfile.Format format) {
        return formatBriefing(blocks, question, format, "", false);
    }

    /**
     * Formats the briefing in Markdown or Claude XML tags: optional ask-safely grounding note,
     * optional carry-over note ("Where we are") placed first, grouped paragraphs with {@code [file ¶n]}
     * labels, and the user's question placed at the very end.
     */
    public static String formatBriefing(List<BriefingBlock> blocks, String question, ModelProfile.Format format,
                                        String carryOver, boolean askSafely) {
        if (blocks.isEmpty()) return "";
        if (format == ModelProfile.Format.XML) return formatXmlBriefing(blocks, question, carryOver, askSafely);
        StringBuilder out = new StringBuilder();
        if (askSafely) {
            out.append(ASK_SAFELY_INSTRUCTION);
        }
        String note = carryOver == null ? "" : carryOver.strip();
        if (!note.isEmpty()) {
            if (out.length() > 0) out.append("\n\n");
            out.append("## Where we are\n\n").append(note);
        }
        int prevDoc = -1;
        for (BriefingBlock b : blocks) {
            if (b.doc() != prevDoc) {
                if (out.length() > 0) out.append("\n\n");
                out.append("## ").append(shortName(b.docName())).append("\n\n");
                prevDoc = b.doc();
            } else {
                out.append("\n\n");
            }
            out.append('[').append(shortName(b.docName())).append(" \u00B6").append(b.paragraph() + 1).append("] ");
            out.append(b.text());
        }
        String q = question == null ? "" : question.strip();
        if (!q.isEmpty()) {
            out.append("\n\n---\nQuestion: ").append(q);
        }
        return out.toString();
    }

    private static String formatXmlBriefing(List<BriefingBlock> blocks, String question, String carryOver, boolean askSafely) {
        StringBuilder out = new StringBuilder();
        if (askSafely) {
            out.append("<instructions>").append(xmlEscape(ASK_SAFELY_INSTRUCTION)).append("</instructions>\n\n");
        }
        String note = carryOver == null ? "" : carryOver.strip();
        if (!note.isEmpty()) {
            out.append("<context_note>\n").append(xmlEscape(note)).append("\n</context_note>\n\n");
        }
        out.append("<documents>\n");
        int prevDoc = -1;
        for (BriefingBlock b : blocks) {
            String name = shortName(b.docName());
            if (b.doc() != prevDoc) {
                if (prevDoc >= 0) out.append("  </document>\n");
                out.append("  <document name=\"").append(xmlEscape(name)).append("\">\n");
                prevDoc = b.doc();
            }
            out.append("    <paragraph ref=\"").append(xmlEscape(name)).append(" \u00B6").append(b.paragraph() + 1).append("\">")
                    .append(xmlEscape(b.text())).append("</paragraph>\n");
        }
        if (prevDoc >= 0) out.append("  </document>\n");
        out.append("</documents>");
        String q = question == null ? "" : question.strip();
        if (!q.isEmpty()) {
            out.append("\n\n<question>").append(xmlEscape(q)).append("</question>");
        }
        return out.toString();
    }

    private static String xmlEscape(String s) {
        StringBuilder out = new StringBuilder(s.length() + 16);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    public record BriefingBlock(int doc, String docName, int paragraph, String text) {}

    public static String shortName(String name) {
        if (name == null) return "untitled";
        int slash = Math.max(name.lastIndexOf('/'), name.lastIndexOf('\\'));
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    private static String stripExt(String base) {
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private static int parsePositiveInt(String digits) {
        try {
            int v = Integer.parseInt(digits);
            return v > 0 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private static double millisSince(long t0) {
        return Math.round((System.nanoTime() - t0) / 1e4) / 100.0;
    }
}
