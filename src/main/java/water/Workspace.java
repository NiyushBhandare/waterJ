package water;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import water.clean.BloomFilter;
import water.clean.DriftRadar;
import water.clean.MinHash;
import water.clean.NumericConflict;
import water.clean.OllamaEmbedder;
import water.clean.ParagraphDedup;
import water.clean.ParagraphDedup.Verdict;
import water.clean.Pseudonymizer;
import water.clean.SemanticScorer;
import water.clean.Sensitive;
import water.clean.Sensitive.Level;
import water.compile.AnswerCheck;
import water.compile.Coverage;
import water.compile.Diff;
import water.compile.English;
import water.compile.Frontier;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.compile.Placement;
import water.compile.QueryScope;
import water.compile.Relevance;
import water.convert.Converter;
import water.index.Corpus;
import water.index.Corpus.Span;
import water.index.RadixTrie;
import water.index.Trie;
import water.ingest.Document;
import water.ingest.Document.Paragraph;
import water.ingest.TokenEstimator;
import water.ingest.Tokenizer;
import water.ingest.Tokenizer.Tokens;
import water.ingest.Vocabulary;
import water.seal.MerkleTree;
import water.seal.Ticket;

/**
 * The pipeline: Ingest → Clean → Index → Compile, over the documents of one session.
 *
 * <p>What can leave is decided here and nowhere else. Three rules, all enforced in
 * {@link #compile}: a locked document contributes nothing; a paragraph holding a credential is
 * held back unless the caller explicitly asks for it; and only whole paragraphs that survived
 * cleaning are ever emitted. Search and autocomplete stay local, so they cover every document.
 *
 * <p>Everything lives in memory. All methods are synchronized: one request at a time touches
 * the state, which keeps the reasoning simple and is plenty for a single-user local tool.
 */
public final class Workspace {

    public static final int MAX_DOCUMENTS = 2_000;
    public static final int MAX_DOCUMENT_BYTES = 8 << 20;       // of text, after any conversion
    public static final int MAX_EDIT_CHARS = 1 << 20;
    public static final long MAX_TOTAL_BYTES = 64L << 20;
    public static final int MAX_PURPOSE_CHARS = 500;
    public static final int MAX_CARRY_OVER_CHARS = 8_000;

    public static final class LimitExceeded extends Exception {
        private static final long serialVersionUID = 1L;
        LimitExceeded(String message) { super(message); }
    }

    // ---- what the API returns ------------------------------------------------------------

    /**
     * {@code secrets} and {@code personal} count findings (credentials, email addresses) in the
     * document. {@code format}: text, pdf, docx, odt, epub or html. {@code sha256} is of the text
     * Water reads (as edited in the sandbox, if it is); {@code sourceSha256} is of the file itself.
     * {@code origin}: the note's path inside a connected vault, or null for an added file.
     * {@code edited}: the sandbox holds a changed copy. {@code stale}: the file changed after you
     * edited it. {@code notes}: anything the conversion wants you to know.
     */
    public record DocInfo(int id, String name, String sha256, int chars, int tokens, int paragraphs,
                          boolean locked, int secrets, int personal, String format, String sourceSha256,
                          String origin, boolean edited, boolean stale, List<String> notes) {}

    /** {@code version} goes up with every change, so a page can tell when to refresh. */
    public record State(List<DocInfo> docs, long tokens, int paragraphs, int vocabulary, long version,
                        int edited, int pinned, int dropped) {}

    /** {@code status}: kept, duplicate (exact copy of ofDoc/ofParagraph) or repeated (mostly seen before). */
    public record ParagraphInfo(int start, int end, int tokens, String status, int ofDoc, int ofParagraph,
                                double repeated, int secrets) {}

    /** Character spans: {@code repeats} = every copy of repeated text, {@code redundant} = later copies only. */
    public record DocClean(int id, List<int[]> repeats, List<int[]> redundant, List<ParagraphInfo> paragraphs,
                           List<Sensitive.Finding> findings) {}

    public record BloomInfo(long bits, int hashes, long inserted, long confirmations, long falsePositives,
                            double theoreticalFpr, double fillFpr, double probedFpr, long memoryBytes) {}

    /** Covers unlocked documents only. Locked ones are counted in {@code lockedDocuments} and otherwise absent. */
    public record CleanReport(int minTokens, double redundancy, BloomInfo bloom, List<DocClean> docs,
                              long tokensBefore, long tokensAfter, int paragraphs, int kept, int exactDuplicates,
                              int mostlyRepeated, int longestRepeat, int lockedDocuments, double ms) {}

    public record Hit(int doc, int start, int end, String before, String match, String after) {}

    public record SearchReport(String query, List<String> words, int count, List<Hit> hits, double ms) {}

    /**
     * One selected paragraph. {@code matched}: how many purpose words it mentions. {@code also}:
     * the related words it mentions. {@code score}: its BM25 relevance (0 without a purpose).
     */
    public record Pick(int rank, int doc, int paragraph, int start, int end, int tokens, long gain, int matched,
                       List<String> also, double score, String text, String mark, boolean changed) {}

    /** A word learned to be related to the purpose word {@code via}: they share {@code together} paragraphs. */
    public record RelatedWord(String word, String via, int together, double strength) {}

    /** A word that describes the shareable files, and how many paragraphs mention it. */
    public record Theme(String word, int paragraphs) {}

    /**
     * What happened to one paragraph. {@code fate}: picked, unpicked (did not fit or added nothing
     * new), off-topic, secret (held back), duplicate (of ofDoc/ofParagraph), repeated (mostly said
     * before), dropped (you left it out) or empty (no words). {@code text} has detected
     * credentials dotted out. {@code mark}: "pin", "drop" or null. {@code changed}: you edited it.
     */
    public record Fate(int paragraph, int tokens, String fate, String text, int ofDoc, int ofParagraph,
                       double repeated, double score, int matched, List<String> also, String mark, boolean changed) {}

    /** Every paragraph of one document. A locked document lists none: it takes no part. */
    public record DocFates(int doc, String name, boolean locked, boolean edited, List<Fate> paragraphs) {}

    /**
     * The sandbox compared with the original. {@code baseline*}: what Compile picks from your files
     * as they are, with no edits, pins or drops. {@code added}/{@code removed}: paragraphs in one
     * result and not the other. {@code changes}: the word-level difference between the two texts.
     */
    public record Sandbox(int edited, int pinned, int dropped, long baselineUsed, int baselineParagraphs,
                          int added, int removed, List<Diff.Segment> changes) {}

    /** The engine's own numbers for this run, so its work can be checked rather than trusted. */
    public record Engine(long tokensIndexed, double indexMs, int longestRepeat, BloomInfo bloom,
                         int pool, double cleanMs, double selectMs) {}

    /** A document that contributed to the compiled text: {@code used} of its {@code paragraphs}. */
    public record SourceUse(int doc, String name, String sha256, int used, int paragraphs) {}

    /**
     * {@code purposeTopics}: the topic words read from the purpose. {@code purposeMissing}: those that no
     * shareable paragraph mentions. {@code heldBack}: paragraphs withheld because they contain a
     * credential. {@code personal}: email addresses inside the compiled text. {@code unpicked}:
     * candidates that did not make it into the selection.
     */
    public record CompileReport(String purpose, List<String> purposeTopics, List<String> purposeMissing,
                                List<RelatedWord> related, List<Theme> themes,
                                long budget, long used, long coveredWeight, long totalWeight, int candidates,
                                int unpicked, double guarantee, List<Pick> picks, List<SourceUse> sources, String text,
                                long tokensOriginal, long tokensClean, int exactDuplicates, int mostlyRepeated,
                                int lockedDocuments, int heldBack, boolean secretsIncluded, int personal,
                                Engine engine, List<DocFates> fates, Sandbox sandbox, double ms) {}

    /** Options for v2 token-calibrated, deterministic compilation with explicit lambda, Auto-Elbow, and optional precise mode. */
    public record CompileOptions(long budgetTokens, int minTokens, double redundancy, String purpose,
                                 boolean includeSecrets, boolean expand, boolean detail, double lambda,
                                 Optimizer.TopicWeighting topicWeighting, ModelProfile profile, boolean precise) {
        public static CompileOptions defaults(String purpose) {
            return new CompileOptions(0, 30, 0.5, purpose == null ? "" : purpose, false, true, false,
                    0.65, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.CLAUDE), false);
        }
    }

    /** Optional Phase 6 experimental controls: hybrid semantic scoring and U-curve paragraph placement. */
    public record Phase6Options(boolean semantic, double semanticAlpha, OllamaEmbedder embedder,
                                Placement.Mode placement) {
        public static Phase6Options off() {
            return new Phase6Options(false, SemanticScorer.DEFAULT_ALPHA, null, Placement.Mode.DOCUMENT_ORDER);
        }
        public static Phase6Options semanticLocal() {
            return new Phase6Options(true, SemanticScorer.DEFAULT_ALPHA, null, Placement.Mode.DOCUMENT_ORDER);
        }
    }

    /** One point on the live diminishing-returns coverage frontier, mapped back to its paragraph. */
    public record FrontierStep(int rank, int doc, int paragraph, long tokens, long cumulativeTokens,
                               long gain, long cumulativeWeight, double coverageRatio) {}

    /** Extended v2 compile report carrying real LLM token counts, model profile, elbow, and frontier trace. */
    public record CompileV2Report(CompileReport base, ModelProfile profile, double lambda, boolean autoBudget,
                                  long budgetTokens, long usedTokens, long elbowTokens, double elbowCoverage,
                                  int elbowIndex, List<FrontierStep> frontier) {}

    /** Near-duplicates and conflicting drafts found across unlocked documents via MinHash LSH + Myers diff. */
    public record DriftReport(List<DriftRadar.Pair> pairs, int conflicts, int nearDuplicates,
                              MinHash.Stats stats, double ms) {}

    /** Location of a detected credential in an unlocked file (1-based line number and kind; never the secret value). */
    public record SecretHint(int doc, String docName, int line, String kind) {}

    // ---- state ---------------------------------------------------------------------------

    /**
     * One document. {@code original} is the file as it is and is never changed by anything you do
     * here; {@code edited} is the sandbox copy, if you changed it. Everything reads {@link #doc()}.
     */
    private static final class Entry {
        Document original, edited;
        boolean[] changed;              // per paragraph of the edited copy: not in the original
        final String format, origin;
        String sourceSha256;
        List<String> notes;
        int bytes;
        boolean locked, stale;

        Entry(Document original, int bytes, String format, String sourceSha256, String origin, List<String> notes) {
            this.original = original;
            this.bytes = bytes;
            this.format = format;
            this.sourceSha256 = sourceSha256;
            this.origin = origin;
            this.notes = notes;
        }

        Document doc() { return edited != null ? edited : original; }
    }

    private static final int MAX_UNDO = 32;

    private record CleanKey(int cache, int minTokens, double redundancy, long bloomBits, int bloomHashes) {}

    private record SandboxSnapshot(Map<Integer, String> editedTexts, Map<String, String> marks) {}

    private final ReentrantReadWriteLock rw = new ReentrantReadWriteLock();
    private final Object cacheLock = new Object();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, String> marks = new HashMap<>();     // paragraph text -> "pin" or "drop"
    private final Deque<SandboxSnapshot> undoStack = new ArrayDeque<>();
    private final Map<CleanKey, Analysis> analysisCache = new ConcurrentHashMap<>();
    private final Map<Double, DriftReport> driftCache = new ConcurrentHashMap<>();
    private final Pseudonymizer pseudonymizer = new Pseudonymizer();
    private Vocabulary vocabulary = new Vocabulary();
    private String carryOver = "";
    private long totalBytes, version;
    private volatile Corpus everything;      // all documents: for search. Built on demand.
    private final Corpus[] shareable = new Corpus[2];     // unlocked documents, [0] originals, [1] sandbox
    private final double[] shareableMs = new double[2];
    private volatile RadixTrie trie;

    // ---- Ingest --------------------------------------------------------------------------

    /**
     * Adds a file: plain text as it is, or a PDF, Word, OpenDocument, EPUB or HTML file converted
     * to Markdown first (see {@link Converter}).
     */
    public DocInfo add(String name, byte[] bytes) throws Document.InvalidText, Converter.Unsupported, LimitExceeded {
        rw.writeLock().lock();
        try {
            return add(name, bytes, null);
        } finally {
            rw.writeLock().unlock();
        }
    }

    private DocInfo add(String name, byte[] bytes, String origin) throws Document.InvalidText, Converter.Unsupported, LimitExceeded {
        if (entries.size() >= MAX_DOCUMENTS) throw new LimitExceeded("at most " + MAX_DOCUMENTS + " documents");
        Converter.Converted c = Converter.convert(name, bytes);
        byte[] utf8 = c.utf8();
        if (utf8.length > MAX_DOCUMENT_BYTES) throw new LimitExceeded("document larger than " + MAX_DOCUMENT_BYTES + " bytes of text");
        if (totalBytes + utf8.length > MAX_TOTAL_BYTES) throw new LimitExceeded("workspace is full");
        Document d = Document.parse(entries.size(), name, utf8, vocabulary);
        Entry e = new Entry(d, utf8.length, c.format(), c.converted() ? sha256(bytes) : d.sha256(), origin, c.notes());
        entries.add(e);
        totalBytes += utf8.length;
        changed();
        return info(e);
    }

    /**
     * Adds or refreshes a note from a connected vault, keyed by its path there. Unchanged bytes do
     * nothing. A changed file replaces the original; a sandbox edit of it is kept and marked stale,
     * because it was made against the old version.
     *
     * @return true if anything changed
     */
    public boolean upsert(String origin, byte[] bytes) throws Document.InvalidText, Converter.Unsupported, LimitExceeded {
        rw.writeLock().lock();
        try {
            Entry e = byOrigin(origin);
            if (e == null) {
                add(origin, bytes, origin);
                return true;
            }
            String sha = sha256(bytes);
            if (sha.equals(e.sourceSha256)) return false;
            Converter.Converted c = Converter.convert(origin, bytes);
            if (c.utf8().length > MAX_DOCUMENT_BYTES) throw new LimitExceeded("document larger than " + MAX_DOCUMENT_BYTES + " bytes of text");
            if (totalBytes - e.bytes + c.utf8().length > MAX_TOTAL_BYTES) throw new LimitExceeded("workspace is full");
            int id = entries.indexOf(e);
            e.original = Document.parse(id, origin, c.utf8(), vocabulary);
            totalBytes += c.utf8().length - e.bytes;
            e.bytes = c.utf8().length;
            e.sourceSha256 = sha;
            e.notes = c.notes();
            if (e.edited != null) {
                if (e.edited.text().equals(e.original.text())) dropEdit(e);       // the file now says what you wrote
                else e.stale = true;
            }
            changed();
            return true;
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Removes the vault note at this path, if present. */
    public boolean removeOrigin(String origin) {
        rw.writeLock().lock();
        try {
            Entry e = byOrigin(origin);
            return e != null && removeLocked(entries.indexOf(e));
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Vault path -> SHA-256 of the file as last read, for every vault note. */
    public Map<String, String> origins() {
        rw.readLock().lock();
        try {
            Map<String, String> out = new HashMap<>();
            for (Entry e : entries) if (e.origin != null) out.put(e.origin, e.sourceSha256);
            return out;
        } finally {
            rw.readLock().unlock();
        }
    }

    /** The Markdown Water made from a converted vault file (PDF, Word, ...), or null for a plain note or no such path. */
    public String convertedText(String origin) {
        rw.readLock().lock();
        try {
            Entry e = byOrigin(origin);
            return e == null || e.format.equals("text") ? null : e.original.text();
        } finally {
            rw.readLock().unlock();
        }
    }

    /** For writing an edit back to its note: the vault path, the hash of the file it was made against, and the edited text. */
    public record Applicable(String origin, String baseSha256, String text) {}

    /** The sandbox edit of a vault note that can be written back, or null if there is none to apply. */
    public Applicable applicable(int id) {
        rw.readLock().lock();
        try {
            if (id < 0 || id >= entries.size()) return null;
            Entry e = entries.get(id);
            if (e.origin == null || e.edited == null || !e.format.equals("text")) return null;
            return new Applicable(e.origin, e.sourceSha256, e.edited.text());
        } finally {
            rw.readLock().unlock();
        }
    }

    private Entry byOrigin(String origin) {
        for (Entry e : entries) if (origin.equals(e.origin)) return e;
        return null;
    }

    /** Removes one document. The rest are renumbered from 0, so ids always match list positions. */
    public boolean remove(int id) {
        rw.writeLock().lock();
        try {
            return removeLocked(id);
        } finally {
            rw.writeLock().unlock();
        }
    }

    private boolean removeLocked(int id) {
        if (id < 0 || id >= entries.size()) return false;
        totalBytes -= entries.remove(id).bytes;
        undoStack.clear();
        vocabulary = new Vocabulary();          // rebuilt, so no word of the removed text lingers
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            e.original = e.original.rebuild(i, vocabulary);
            if (e.edited != null) e.edited = e.edited.rebuild(i, vocabulary);
        }
        changed();
        return true;
    }

    public void clear() {
        rw.writeLock().lock();
        try {
            entries.clear();
            marks.clear();
            undoStack.clear();
            pseudonymizer.clear();
            carryOver = "";
            vocabulary = new Vocabulary();
            totalBytes = 0;
            changed();
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Returns the active "Where we are" carry-over note (placed at the top of copied briefings). */
    public String carryOver() {
        rw.readLock().lock();
        try { return carryOver; } finally { rw.readLock().unlock(); }
    }

    /** Sets the "Where we are" carry-over note, bounded to {@link #MAX_CARRY_OVER_CHARS} characters. */
    public void setCarryOver(String note) {
        String clean = note == null ? "" : note.replace("\r\n", "\n").replace('\r', '\n').strip();
        if (clean.length() > MAX_CARRY_OVER_CHARS) {
            throw new IllegalArgumentException("carry-over note exceeds " + MAX_CARRY_OVER_CHARS + " characters");
        }
        rw.writeLock().lock();
        try {
            carryOver = clean;
            version++;
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Seals detected secrets/emails in {@code text} using this session's RAM-only pseudonymizer. */
    public Pseudonymizer.Sealed sealText(String text, boolean includePersonal) {
        return pseudonymizer.seal(text, includePersonal);
    }

    /** Restores session placeholders ({@code <API_KEY_1>}, {@code <EMAIL_1>}) in an AI reply from RAM. */
    public Pseudonymizer.Unsealed unsealText(String aiReply) {
        return pseudonymizer.unseal(aiReply);
    }

    public int sealedCount() { return pseudonymizer.size(); }

    /**
     * Scans unlocked, non-dropped, non-secret paragraphs for deterministic numeric, date, and
     * version disagreements across documents.
     */
    public List<NumericConflict.Conflict> numericConflicts() {
        rw.readLock().lock();
        try {
            List<Document> docs = view(true);
            List<NumericConflict.Source> sources = new ArrayList<>();
            for (int id = 0; id < docs.size(); id++) {
                if (entries.get(id).locked) continue;
                Document d = docs.get(id);
                for (int p = 0; p < d.paragraphs().size(); p++) {
                    Paragraph para = d.paragraphs().get(p);
                    if (para.tokens() < 3) continue;
                    if (d.findings(Level.SECRET, para.start(), para.end()) > 0) continue;
                    String text = d.text().substring(para.start(), para.end());
                    if ("drop".equals(marks.get(text))) continue;
                    sources.add(new NumericConflict.Source(id, d.name(), p, text));
                }
            }
            return NumericConflict.find(sources);
        } finally {
            rw.readLock().unlock();
        }
    }

    /**
     * Returns 1-based line numbers and kinds of detected credentials across unlocked documents,
     * never including any credential value or surrounding secret text.
     */
    public List<SecretHint> secretLocations() {
        rw.readLock().lock();
        try {
            List<SecretHint> out = new ArrayList<>();
            for (int id = 0; id < entries.size(); id++) {
                Entry e = entries.get(id);
                if (e.locked) continue;
                Document d = e.doc();
                String text = d.text();
                for (Sensitive.Finding f : d.findings()) {
                    if (f.level() != Level.SECRET) continue;
                    int line = 1;
                    int pos = Math.min(f.start(), text.length());
                    for (int i = 0; i < pos; i++) if (text.charAt(i) == '\n') line++;
                    out.add(new SecretHint(id, d.name(), line, f.kind()));
                }
            }
            return List.copyOf(out);
        } finally {
            rw.readLock().unlock();
        }
    }

    /** Locks or unlocks a document. Nothing from a locked document is ever compiled or shared. */
    public DocInfo setLocked(int id, boolean locked) {
        rw.writeLock().lock();
        try {
            if (id < 0 || id >= entries.size()) return null;
            entries.get(id).locked = locked;
            synchronized (cacheLock) {
                shareable[0] = shareable[1] = null;
                analysisCache.clear();
                driftCache.clear();
            }
            version++;
            return info(entries.get(id));
        } finally {
            rw.writeLock().unlock();
        }
    }

    public State state() {
        rw.readLock().lock();
        try {
            long tokens = 0;
            int paragraphs = 0, edited = 0;
            List<DocInfo> infos = new ArrayList<>();
            for (Entry e : entries) {
                infos.add(info(e));
                tokens += e.doc().tokens().size();
                paragraphs += e.doc().paragraphs().size();
                if (e.edited != null) edited++;
            }
            int pinned = (int) marks.values().stream().filter("pin"::equals).count();
            return new State(infos, tokens, paragraphs, vocabulary.size(), version, edited, pinned, marks.size() - pinned);
        } finally {
            rw.readLock().unlock();
        }
    }

    public long version() {
        rw.readLock().lock();
        try { return version; } finally { rw.readLock().unlock(); }
    }

    /** The text as Water reads it (the sandbox copy if edited), or null if there is no such document. */
    public String text(int id) {
        rw.readLock().lock();
        try {
            return id >= 0 && id < entries.size() ? entries.get(id).doc().text() : null;
        } finally {
            rw.readLock().unlock();
        }
    }

    /** The text of the file itself, ignoring any sandbox edit, or null if there is no such document. */
    public String originalText(int id) {
        rw.readLock().lock();
        try {
            return id >= 0 && id < entries.size() ? entries.get(id).original.text() : null;
        } finally {
            rw.readLock().unlock();
        }
    }

    private void changed() {
        synchronized (cacheLock) {
            everything = null;
            shareable[0] = shareable[1] = null;
            analysisCache.clear();
            driftCache.clear();
            trie = null;
        }
        version++;
    }

    private static DocInfo info(Entry e) {
        Document d = e.doc();
        int end = d.text().length();
        return new DocInfo(d.id(), d.name(), d.sha256(), end, d.tokens().size(), d.paragraphs().size(),
                e.locked, d.findings(Level.SECRET, 0, end), d.findings(Level.PERSONAL, 0, end), e.format, e.sourceSha256,
                e.origin, e.edited != null, e.stale, e.notes);
    }

    private static String sha256(byte[] bytes) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- Sandbox ---------------------------------------------------------------------------

    /**
     * Replaces one paragraph's text in the sandbox copy of a document. The file itself is never
     * touched: {@link #revert} or {@link #clearSandbox} brings the original back exactly. Empty
     * text removes the paragraph; text with blank lines in it becomes several paragraphs.
     *
     * @param paragraph index among the paragraphs as Water currently reads them
     */
    public DocInfo edit(int id, int paragraph, String text) throws Document.InvalidText, LimitExceeded {
        rw.writeLock().lock();
        try {
            if (id < 0 || id >= entries.size()) return null;
            Entry e = entries.get(id);
            Document current = e.doc();
            if (paragraph < 0 || paragraph >= current.paragraphs().size()) return null;
            if (text.length() > MAX_EDIT_CHARS) throw new LimitExceeded("an edit longer than " + MAX_EDIT_CHARS + " characters");
            Paragraph p = current.paragraphs().get(paragraph);
            String replacement = text.replace("\r\n", "\n").replace('\r', '\n').strip();
            String before = current.text().substring(0, p.start()), after = current.text().substring(p.end());
            String updated;
            if (!replacement.isEmpty()) updated = before + replacement + after;
            else {                                          // removed: close the gap it leaves, keep one blank line
                String head = before.stripTrailing(), tail = after.stripLeading();
                if (head.isEmpty()) updated = tail;
                else if (tail.isEmpty()) updated = head + (after.contains("\n") ? "\n" : "");
                else updated = head + "\n\n" + tail;
            }
            byte[] utf8 = updated.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            if (utf8.length > MAX_DOCUMENT_BYTES) throw new LimitExceeded("document larger than " + MAX_DOCUMENT_BYTES + " bytes of text");
            pushUndo();
            String oldText = current.text().substring(p.start(), p.end());
            String mark = marks.remove(oldText);
            if (updated.equals(e.original.text())) dropEdit(e);
            else {
                e.edited = Document.parse(id, e.original.name(), utf8, vocabulary);
                e.changed = changedParagraphs(e.original, e.edited);
            }
            if (mark != null && !replacement.isEmpty()) marks.put(replacement, mark);       // a pin follows the text you rewrote
            changed();
            return info(e);
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Throws away the sandbox copy of one document. */
    public DocInfo revert(int id) {
        rw.writeLock().lock();
        try {
            if (id < 0 || id >= entries.size()) return null;
            if (entries.get(id).edited != null) pushUndo();
            dropEdit(entries.get(id));
            changed();
            return info(entries.get(id));
        } finally {
            rw.writeLock().unlock();
        }
    }

    private static void dropEdit(Entry e) {
        e.edited = null;
        e.changed = null;
        e.stale = false;
    }

    /**
     * Pins a paragraph (always included, whatever the purpose or size limit says), drops it (never
     * included), or clears either ("none"). Marks follow the paragraph's text, so they survive
     * re-ordering and changes elsewhere.
     */
    public boolean mark(int id, int paragraph, String state) {
        rw.writeLock().lock();
        try {
            if (id < 0 || id >= entries.size()) return false;
            Document d = entries.get(id).doc();
            if (paragraph < 0 || paragraph >= d.paragraphs().size()) return false;
            if (!"pin".equals(state) && !"drop".equals(state) && !"none".equals(state))
                throw new IllegalArgumentException("state must be pin, drop or none");
            pushUndo();
            Paragraph p = d.paragraphs().get(paragraph);
            String key = d.text().substring(p.start(), p.end());
            switch (state) {
                case "pin", "drop" -> marks.put(key, state);
                case "none" -> marks.remove(key);
                default -> throw new IllegalArgumentException("state must be pin, drop or none");
            }
            driftCache.clear();
            version++;
            return true;
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Throws away every edit, pin and drop. What is left is exactly your files. */
    public void clearSandbox() {
        rw.writeLock().lock();
        try {
            if (sandboxActive()) pushUndo();
            for (Entry e : entries) dropEdit(e);
            marks.clear();
            changed();
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Whether there is a sandbox step available to undo. */
    public boolean canUndo() {
        rw.readLock().lock();
        try { return !undoStack.isEmpty(); } finally { rw.readLock().unlock(); }
    }

    /** Captures the complete workspace state (documents, sandbox edits, locks, marks) for persistence. */
    public SessionStore.Data snapshot(String purpose, long budget) {
        rw.readLock().lock();
        try {
            List<SessionStore.SavedDoc> saved = new ArrayList<>(entries.size());
            for (Entry e : entries) {
                saved.add(new SessionStore.SavedDoc(
                        e.original.name(),
                        e.original.text(),
                        e.edited == null ? null : e.edited.text(),
                        e.locked,
                        e.origin));
            }
            return new SessionStore.Data(purpose == null ? "" : purpose, budget, carryOver, List.copyOf(saved), Map.copyOf(marks));
        } finally {
            rw.readLock().unlock();
        }
    }

    /** Restores a previously persisted session snapshot cleanly, replacing current workspace state. */
    public void restore(SessionStore.Data data) throws Document.InvalidText, LimitExceeded {
        rw.writeLock().lock();
        try {
            entries.clear();
            marks.clear();
            undoStack.clear();
            carryOver = data.carryOver() == null ? "" : data.carryOver();
            vocabulary = new Vocabulary();
            totalBytes = 0;
            for (SessionStore.SavedDoc sd : data.docs()) {
                if (entries.size() >= MAX_DOCUMENTS) throw new LimitExceeded("at most " + MAX_DOCUMENTS + " documents");
                byte[] origBytes = sd.originalText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                if (origBytes.length > MAX_DOCUMENT_BYTES) throw new LimitExceeded("document larger than " + MAX_DOCUMENT_BYTES + " bytes of text");
                if (totalBytes + origBytes.length > MAX_TOTAL_BYTES) throw new LimitExceeded("workspace is full");
                int id = entries.size();
                Document orig = Document.parse(id, sd.name(), origBytes, vocabulary);
                Entry e = new Entry(orig, origBytes.length, "text", orig.sha256(), sd.origin(), List.of());
                e.locked = sd.locked();
                if (sd.editedText() != null && !sd.editedText().equals(sd.originalText())) {
                    byte[] editBytes = sd.editedText().getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    if (editBytes.length <= MAX_DOCUMENT_BYTES) {
                        e.edited = Document.parse(id, orig.name(), editBytes, vocabulary);
                        e.changed = changedParagraphs(orig, e.edited);
                    }
                }
                entries.add(e);
                totalBytes += origBytes.length;
            }
            marks.putAll(data.marks());
            changed();
        } finally {
            rw.writeLock().unlock();
        }
    }

    /** Restores the previous sandbox state (edits, pins and drops). Original files are untouched. */
    public boolean undo() {
        rw.writeLock().lock();
        try {
            SandboxSnapshot snap = undoStack.pollLast();
            if (snap == null) return false;
            marks.clear();
            marks.putAll(snap.marks());
            for (int i = 0; i < entries.size(); i++) {
                Entry e = entries.get(i);
                String text = snap.editedTexts().get(i);
                if (text == null || text.equals(e.original.text())) {
                    dropEdit(e);
                } else {
                    try {
                        e.edited = Document.parse(i, e.original.name(), text.getBytes(java.nio.charset.StandardCharsets.UTF_8), vocabulary);
                        e.changed = changedParagraphs(e.original, e.edited);
                        e.stale = false;
                    } catch (Document.InvalidText impossible) {
                        dropEdit(e);
                    }
                }
            }
            changed();
            return true;
        } finally {
            rw.writeLock().unlock();
        }
    }

    private void pushUndo() {
        Map<Integer, String> edits = new HashMap<>();
        for (int i = 0; i < entries.size(); i++) {
            Entry e = entries.get(i);
            if (e.edited != null) edits.put(i, e.edited.text());
        }
        if (undoStack.size() >= MAX_UNDO) undoStack.pollFirst();
        undoStack.addLast(new SandboxSnapshot(edits, new HashMap<>(marks)));
    }

    private boolean sandboxActive() {
        if (!marks.isEmpty()) return true;
        for (Entry e : entries) if (e.edited != null) return true;
        return false;
    }

    /** Which paragraphs of the edited copy are not in the original, by a paragraph-level diff. */
    private static boolean[] changedParagraphs(Document original, Document edited) {
        Map<String, Integer> ids = new HashMap<>();
        int[] a = paragraphIds(original, ids), b = paragraphIds(edited, ids);
        boolean[] changed = new boolean[b.length];
        for (Diff.Run r : Diff.runs(a, b, 10_000)) if (r.op() == Diff.Op.INSERT) for (int i = r.bFrom(); i < r.bTo(); i++) changed[i] = true;
        return changed;
    }

    private static int[] paragraphIds(Document d, Map<String, Integer> ids) {
        return d.paragraphs().stream().mapToInt(p -> ids.computeIfAbsent(d.text().substring(p.start(), p.end()), k -> ids.size())).toArray();
    }

    /** The documents as one view sees them: index = id. */
    private List<Document> view(boolean sandbox) {
        return entries.stream().map(e -> sandbox ? e.doc() : e.original).toList();
    }

    // ---- Clean ---------------------------------------------------------------------------

    /**
     * Marks each paragraph of the unlocked documents as kept, an exact duplicate (Bloom filter +
     * exact confirmation), or mostly repeated (at least {@code redundancy} of its tokens lie in
     * passages of {@code minTokens}+ tokens that appeared earlier, found with the suffix array).
     *
     * <p>Locked documents take no part. If they did, a shareable paragraph could be dropped as a
     * "duplicate" of a locked one, and its content would silently vanish from what you share.
     *
     * @param bloomBits   filter size, or 0 to size it for a 1% false-positive rate
     * @param bloomHashes hash count, or 0 for the optimum at that size
     */
    public CleanReport clean(int minTokens, double redundancy, long bloomBits, int bloomHashes) {
        rw.readLock().lock();
        try {
            return analyze(view(true), 1, minTokens, redundancy, bloomBits, bloomHashes).report;
        } finally {
            rw.readLock().unlock();
        }
    }

    /** Scans unlocked documents for near-duplicate and conflicting draft pairs via MinHash LSH + Myers diff. */
    public DriftReport drift() {
        return drift(DriftRadar.DEFAULT_MIN_JACCARD);
    }

    public DriftReport drift(double minJaccard) {
        if (minJaccard <= 0 || minJaccard > 1.0) throw new IllegalArgumentException("minJaccard must be in (0, 1]");
        rw.readLock().lock();
        try {
            DriftReport cached = driftCache.get(minJaccard);
            if (cached != null) return cached;
            long t0 = System.nanoTime();
            List<Document> docs = view(true);
            List<DriftRadar.Item> items = new ArrayList<>();
            for (int id = 0; id < docs.size(); id++) {
                if (entries.get(id).locked) continue;
                Document d = docs.get(id);
                int[] allIds = d.tokens().ids();
                for (int p = 0; p < d.paragraphs().size(); p++) {
                    Paragraph para = d.paragraphs().get(p);
                    if (para.tokens() < 3) continue;
                    String text = d.text().substring(para.start(), para.end());
                    if ("drop".equals(marks.get(text))) continue;
                    int[] slice = Arrays.copyOfRange(allIds, para.tokenStart(), para.tokenEnd());
                    items.add(new DriftRadar.Item(d.id(), p, slice, text));
                }
            }
            // Deterministic LSH (20 bands x 3 rows, exact Jaccard confirmation = zero false positives).
            MinHash mh = new MinHash(new water.clean.SipHash.Key(0x77617465726A2D32L, 0x4D696E4861736831L),
                    20, 3, MinHash.DEFAULT_SHINGLE);
            DriftRadar.Report r = DriftRadar.scan(items, mh, minJaccard);
            DriftReport out = new DriftReport(r.pairs(), r.conflicts(), r.nearDuplicates(), r.stats(), millisSince(t0));
            driftCache.put(minJaccard, out);
            return out;
        } finally {
            rw.readLock().unlock();
        }
    }

    /**
     * Resolves a drift/conflict pair cleanly in the sandbox (fully undoable via {@link #undo()}):
     * {@code "keepA"} drops B, {@code "keepB"} drops A, {@code "none"} clears any drop on both.
     */
    public boolean resolveDrift(int docA, int paraA, int docB, int paraB, String choice) {
        boolean ok = switch (choice) {
            case "keepA" -> mark(docB, paraB, "drop");
            case "keepB" -> mark(docA, paraA, "drop");
            case "none" -> mark(docA, paraA, "none") && mark(docB, paraB, "none");
            default -> throw new IllegalArgumentException("choice must be keepA, keepB or none");
        };
        if (ok) {
            rw.writeLock().lock();
            try { driftCache.clear(); } finally { rw.writeLock().unlock(); }
        }
        return ok;
    }

    private record Analysis(CleanReport report, List<int[]> kept) {}

    /** @param cache which cached corpus belongs to this view: 0 for the originals, 1 for the sandbox */
    private Analysis analyze(List<Document> docs, int cache, int minTokens, double redundancy, long bloomBits, int bloomHashes) {
        CleanKey ck = new CleanKey(cache, minTokens, redundancy, bloomBits, bloomHashes);
        Analysis cached = analysisCache.get(ck);
        if (cached != null) return cached;

        long t0 = System.nanoTime();
        List<Document> open = new ArrayList<>();
        for (int i = 0; i < docs.size(); i++) if (!entries.get(i).locked) open.add(docs.get(i));
        Corpus c;
        synchronized (cacheLock) {
            if (shareable[cache] == null) {
                long ti = System.nanoTime();
                shareable[cache] = new Corpus(open.stream().map(d -> d.tokens().ids()).toList());
                shareableMs[cache] = millisSince(ti);
            }
            c = shareable[cache];
        }

        int totalParagraphs = 0;
        for (Document d : open) totalParagraphs += d.paragraphs().size();
        long bits = bloomBits > 0 ? bloomBits : BloomFilter.optimalBits(Math.max(1, totalParagraphs), 0.01);
        int hashes = bloomHashes > 0 ? bloomHashes : BloomFilter.optimalHashes(Math.max(1, totalParagraphs), bits);
        ParagraphDedup dedup = new ParagraphDedup(BloomFilter.withRandomKeys(bits, hashes));

        // The corpus numbers documents by position in `open`, not by document id.
        List<List<int[]>> repeats = byPosition(c.duplicates(minTokens), open.size());
        List<List<int[]>> redundant = byPosition(c.redundant(minTokens), open.size());

        List<DocClean> out = new ArrayList<>();
        List<int[]> kept = new ArrayList<>();
        List<int[]> seen = new ArrayList<>();          // global paragraph number -> {doc id, paragraph}
        long before = 0, after = 0;
        int exact = 0, mostly = 0;

        for (int i = 0; i < open.size(); i++) {
            Document d = open.get(i);
            int[] redundantBefore = prefixCounts(redundant.get(i), d.tokens().size());
            List<ParagraphInfo> infos = new ArrayList<>();
            for (int p = 0; p < d.paragraphs().size(); p++) {
                Paragraph para = d.paragraphs().get(p);
                int tokens = para.tokens();
                before += tokens;
                double repeated = tokens == 0 ? 0
                        : (double) (redundantBefore[para.tokenEnd()] - redundantBefore[para.tokenStart()]) / tokens;

                ParagraphDedup.Result r = dedup.offer(seen.size(), d.text().substring(para.start(), para.end()));
                seen.add(new int[] {d.id(), p});
                String status;
                int ofDoc = -1, ofParagraph = -1;
                if (r.verdict() == Verdict.DUPLICATE) {
                    status = "duplicate";
                    ofDoc = seen.get(r.firstSeen())[0];
                    ofParagraph = seen.get(r.firstSeen())[1];
                    exact++;
                } else if (tokens > 0 && repeated >= redundancy) {
                    status = "repeated";
                    mostly++;
                } else {
                    status = "kept";
                    after += tokens;
                    kept.add(new int[] {d.id(), p});
                }
                infos.add(new ParagraphInfo(para.start(), para.end(), tokens, status, ofDoc, ofParagraph, repeated,
                        d.findings(Level.SECRET, para.start(), para.end())));
            }
            out.add(new DocClean(d.id(), toChars(d, repeats.get(i)), toChars(d, redundant.get(i)), infos, d.findings()));
        }

        BloomFilter f = dedup.bloom();
        ParagraphDedup.Stats s = dedup.stats();
        BloomInfo bloom = new BloomInfo(f.bits(), f.hashes(), f.inserted(), s.confirmations, s.falsePositives,
                f.theoreticalFalsePositiveRate(), f.observedFalsePositiveRate(), probe(f), f.memoryBytes());
        CleanReport report = new CleanReport(minTokens, redundancy, bloom, out, before, after, totalParagraphs,
                kept.size(), exact, mostly, c.index().longestRepeat(), entries.size() - open.size(), millisSince(t0));
        Analysis result = new Analysis(report, kept);
        analysisCache.put(ck, result);
        return result;
    }

    /**
     * Measures the filter's real false-positive rate: 20,000 random 16-byte strings that were
     * never added (random bytes are essentially never valid paragraph text, let alone a match).
     */
    private static double probe(BloomFilter f) {
        SplittableRandom rng = new SplittableRandom();
        int probes = 20_000, positives = 0;
        byte[] item = new byte[16];
        for (int i = 0; i < probes; i++) {
            rng.nextBytes(item);
            if (f.mightContain(item)) positives++;
        }
        return (double) positives / probes;
    }

    // ---- Index ---------------------------------------------------------------------------

    /**
     * Every place the phrase occurs, in any document. Case, punctuation and spacing are ignored.
     * The snippets shown around each hit have detected credentials dotted out.
     */
    public SearchReport search(String query, int maxHits) {
        rw.readLock().lock();
        try {
            long t0 = System.nanoTime();
            List<String> words = new ArrayList<>();
            Tokens q = Tokenizer.tokenize(query, word -> {
                words.add(word);
                return vocabulary.lookup(word);        // lookup, not intern: queries never grow the vocabulary
            });

            boolean unknownWord = Arrays.stream(q.ids()).anyMatch(id -> id < 0);
            if (q.size() == 0 || unknownWord) return new SearchReport(query, words, 0, List.of(), millisSince(t0));

            Corpus all = everything;
            if (all == null) {
                synchronized (cacheLock) {
                    if (everything == null) everything = new Corpus(entries.stream().map(e -> e.doc().tokens().ids()).toList());
                    all = everything;
                }
            }
            List<Span> spans = all.search(q.ids());
            List<Hit> hits = new ArrayList<>();
            for (Span s : spans.subList(0, Math.min(maxHits, spans.size()))) {
                Document d = entries.get(s.doc()).doc();
                int start = d.tokens().start()[s.start()], end = d.tokens().end()[s.end() - 1];
                String text = d.text();
                int from = Math.max(0, start - 60), to = Math.min(text.length(), end + 60);
                if (from > 0 && Character.isLowSurrogate(text.charAt(from))) from++;      // don't split a pair
                if (to < text.length() && Character.isHighSurrogate(text.charAt(to - 1))) to--;
                // Search reads every file, locked ones included, so a result must never put a
                // detected credential on screen. Its characters are replaced with dots; offsets stay true.
                String shown = masked(d, from, to);
                hits.add(new Hit(s.doc(), start, end, shown.substring(0, start - from),
                        shown.substring(start - from, end - from), shown.substring(end - from)));
            }
            return new SearchReport(query, words, spans.size(), hits, millisSince(t0));
        } finally {
            rw.readLock().unlock();
        }
    }

    /** The {@code k} most frequent words in the workspace that start with {@code prefix} (compressed radix tree). */
    public List<Trie.Suggestion> complete(String prefix, int k) {
        rw.readLock().lock();
        try {
            RadixTrie t = trie;
            if (t == null) {
                synchronized (cacheLock) {
                    if (trie == null) {
                        RadixTrie built = new RadixTrie();
                        for (int id = 0; id < vocabulary.size(); id++) built.add(vocabulary.word(id), vocabulary.count(id));
                        trie = built;
                    }
                    t = trie;
                }
            }
            return t.top(Tokenizer.normalize(prefix.strip()), k);
        } finally {
            rw.readLock().unlock();
        }
    }

    /**
     * Checks an AI reply against this workspace's files: every {@code [file ¶n]} citation and
     * quoted sentence is looked up via the suffix array and marked {@code FOUND}, {@code LOCKED},
     * or {@code MISSING}. Never modifies the vocabulary and never exposes locked text or secrets.
     */
    public AnswerCheck.Report checkAnswer(String reply) {
        rw.readLock().lock();
        try {
            List<Document> docs = view(true);
            boolean[] locked = new boolean[docs.size()];
            List<Document> open = new ArrayList<>();
            int[] openIds = new int[docs.size()];
            int openCount = 0;
            for (int i = 0; i < docs.size(); i++) {
                locked[i] = entries.get(i).locked;
                if (!locked[i]) {
                    open.add(docs.get(i));
                    openIds[openCount++] = i;
                }
            }
            int[] trimmedOpenIds = Arrays.copyOf(openIds, openCount);
            Corpus openCorpus;
            Corpus allCorpus;
            synchronized (cacheLock) {
                if (shareable[1] == null) {
                    long ti = System.nanoTime();
                    shareable[1] = new Corpus(open.stream().map(d -> d.tokens().ids()).toList());
                    shareableMs[1] = millisSince(ti);
                }
                openCorpus = shareable[1];
                if (everything == null) {
                    everything = new Corpus(docs.stream().map(d -> d.tokens().ids()).toList());
                }
                allCorpus = everything;
            }
            return AnswerCheck.check(reply, docs, locked, trimmedOpenIds, openCorpus, allCorpus, vocabulary, Workspace::masked);
        } finally {
            rw.readLock().unlock();
        }
    }

    /** Formats a compiled report grouped by file with {@code [file ¶n]} labels and the question last. */
    public String formatBriefing(CompileReport report) {
        return formatBriefing(report, ModelProfile.Format.MARKDOWN);
    }

    /** Formats a compiled report in Markdown or Claude XML tags, with the question last. */
    public String formatBriefing(CompileReport report, ModelProfile.Format format) {
        return formatBriefing(report, format, false);
    }

    /** Formats a compiled report with carry-over note first, optional ask-safely prompt, and question last. */
    public String formatBriefing(CompileReport report, ModelProfile.Format format, boolean askSafely) {
        rw.readLock().lock();
        try {
            List<AnswerCheck.BriefingBlock> blocks = new ArrayList<>(report.picks().size());
            for (Pick p : report.picks()) {
                String name = p.doc() >= 0 && p.doc() < entries.size() ? entries.get(p.doc()).doc().name() : "document";
                blocks.add(new AnswerCheck.BriefingBlock(p.doc(), name, p.paragraph(), p.text()));
            }
            return AnswerCheck.formatBriefing(blocks, report.purpose(), format, carryOver, askSafely);
        } finally {
            rw.readLock().unlock();
        }
    }

    /** Builds a sorted SHA-256 Merkle tree over the paragraphs included in {@code report}. */
    public MerkleTree merkleTree(CompileReport report) {
        rw.readLock().lock();
        try {
            if (report == null || report.picks().isEmpty()) return MerkleTree.of(List.of());
            List<MerkleTree.Leaf> leaves = new ArrayList<>(report.picks().size());
            for (Pick p : report.picks()) {
                String name = p.doc() >= 0 && p.doc() < entries.size()
                        ? AnswerCheck.shortName(entries.get(p.doc()).doc().name()) : "document";
                String key = name + " \u00B6" + (p.paragraph() + 1);
                leaves.add(new MerkleTree.Leaf(key, Ticket.sha256(p.text())));
            }
            return MerkleTree.of(leaves);
        } finally {
            rw.readLock().unlock();
        }
    }

    // ---- Compile -------------------------------------------------------------------------

    public CompileReport compile(long budget, int minTokens, double redundancy,
                                 String purpose, boolean includeSecrets) {
        return compile(budget, minTokens, redundancy, purpose, includeSecrets, true, false);
    }

    /**
     * Picks the paragraphs worth sharing within a budget of word tokens.
     *
     * <p>The pool is every paragraph that survived cleaning, has words in it, and is not held
     * back for holding a credential. Without a purpose, the goal is breadth: cover as much topic
     * weight as possible, where a topic is a content word in its base form (see {@link English})
     * and its weight is the number of candidates that mention it.
     *
     * <p>With a purpose, each pool paragraph gets a BM25 relevance score for the purpose words,
     * plus, at a discount, for words learned to be related to them from the user's own files
     * (see {@link Relevance}). Paragraphs scoring zero are off-topic. Each candidate carries a
     * private element weighted by its relevance, scaled so that the most relevant paragraph is
     * worth far more than any amount of variety. It stays one budgeted-coverage instance, so the
     * same algorithm and the same guarantee apply. Matching is by word and co-occurrence, not by
     * meaning.
     *
     * @param includeSecrets share paragraphs containing credentials too. False holds them back.
     * @param expand         learn related words and use them. False matches the purpose words only.
     * @param detail         also report the fate of every paragraph (larger response)
     */
    public CompileReport compile(long budget, int minTokens, double redundancy, String purpose,
                                 boolean includeSecrets, boolean expand, boolean detail) {
        rw.readLock().lock();
        try {
            // With anything in the sandbox, compile the untouched files too, to show what changed.
            CompileReport baseline = sandboxActive()
                    ? compile(false, budget, minTokens, redundancy, purpose, includeSecrets, expand, false, null) : null;
            return compile(true, budget, minTokens, redundancy, purpose, includeSecrets, expand, detail, baseline);
        } finally {
            rw.readLock().unlock();
        }
    }

    /**
     * v2 target-aware compilation: BPE-calibrated LLM token costs, IDF-weighted shared topics,
     * normalized Relevance-vs-Diversity ({@code lambda}), full diminishing-returns frontier, and
     * automatic optimal elbow resolution when {@code options.budgetTokens() <= 0}.
     */
    public CompileV2Report compileV2(CompileOptions options) {
        return compileV2(options, Phase6Options.off());
    }

    /**
     * Extended v2 compilation with optional Phase 6 hybrid semantic scoring and U-curve placement.
     */
    public CompileV2Report compileV2(CompileOptions options, Phase6Options phase6) {
        rw.readLock().lock();
        try {
            Phase6Options p6 = phase6 != null ? phase6 : Phase6Options.off();
            long t0 = System.nanoTime();
            ModelProfile profile = options.profile() != null ? options.profile()
                    : ModelProfile.of(ModelProfile.Family.CLAUDE);
            double lambda = Double.isFinite(options.lambda()) ? options.lambda() : 0.65;
            List<Document> docs = view(true);
            Analysis a = analyze(docs, 1, options.minTokens(), options.redundancy(), 0, 0);
            long tSelect = System.nanoTime();

            Map<String, Integer> topicIds = new HashMap<>();
            List<String> topicName = new ArrayList<>();
            int[] topicOfWord = new int[vocabulary.size()];
            for (int id = 0; id < topicOfWord.length; id++) {
                String topic = English.topic(vocabulary.word(id));
                if (topic == null) { topicOfWord[id] = -1; continue; }
                Integer known = topicIds.putIfAbsent(topic, topicIds.size());
                if (known == null) topicName.add(topic);
                topicOfWord[id] = known != null ? known : topicIds.size() - 1;
            }
            int topics = topicIds.size();

            QueryScope scope = QueryScope.parse(Document.oneLine(options.purpose(), MAX_PURPOSE_CHARS));
            List<int[]> pool = new ArrayList<>();
            List<int[]> poolTerms = new ArrayList<>(), poolTf = new ArrayList<>();
            Map<Long, String> fateOf = new HashMap<>();
            List<Boolean> pinned = new ArrayList<>();
            int heldBack = 0;
            for (int[] k : a.kept) {
                Document d = docs.get(k[0]);
                Paragraph p = d.paragraphs().get(k[1]);
                if (p.tokens() == 0) { fateOf.put(key(k), "empty"); continue; }
                if (scope.hasFilters() && !scope.allows(d.name())) { fateOf.put(key(k), "off-topic"); continue; }
                if (!options.includeSecrets() && d.findings(Level.SECRET, p.start(), p.end()) > 0) {
                    heldBack++;
                    fateOf.put(key(k), "secret");
                    continue;
                }
                String mark = marks.get(d.text().substring(p.start(), p.end()));
                if ("drop".equals(mark)) { fateOf.put(key(k), "dropped"); continue; }
                pinned.add("pin".equals(mark));
                int[] ids = Arrays.stream(d.tokens().ids(), p.tokenStart(), p.tokenEnd())
                        .map(id -> topicOfWord[id]).filter(t -> t >= 0).sorted().toArray();
                int distinct = 0;
                for (int i = 0; i < ids.length; i++) if (i == 0 || ids[i] != ids[i - 1]) distinct++;
                int[] terms = new int[distinct], tf = new int[distinct];
                for (int i = 0, j = -1; i < ids.length; i++) {
                    if (i == 0 || ids[i] != ids[i - 1]) terms[++j] = ids[i];
                    tf[j]++;
                }
                pool.add(k);
                poolTerms.add(terms);
                poolTf.add(tf);
            }
            int[] wordLengths = pool.stream().mapToInt(k -> docs.get(k[0]).paragraphs().get(k[1]).tokens()).toArray();
            int[] llmLengths = pool.stream().mapToInt(k -> {
                Document d = docs.get(k[0]);
                Paragraph p = d.paragraphs().get(k[1]);
                return Math.max(1, TokenEstimator.estimate(d.text(), p.start(), p.end()));
            }).toArray();
            Relevance rel = new Relevance(topics, poolTerms.toArray(new int[0][]), poolTf.toArray(new int[0][]), wordLengths);

            String purposeLine = scope.cleanQuestion();
            List<String> purposeTopics = new ArrayList<>();
            Tokenizer.tokenize(purposeLine, word -> {
                String topic = English.topic(word);
                if (topic != null && !purposeTopics.contains(topic) && purposeTopics.size() < 32) purposeTopics.add(topic);
                return 0;
            });
            boolean focused = !purposeTopics.isEmpty();
            List<String> missing = purposeTopics.stream().filter(t -> !topicIds.containsKey(t) || rel.df(topicIds.get(t)) == 0).toList();
            int[] query = purposeTopics.stream().filter(t -> !missing.contains(t)).mapToInt(topicIds::get).toArray();
            List<Relevance.Related> learned = focused && options.expand() ? rel.related(query, 3, 2, 0.3, 8) : List.of();
            List<RelatedWord> related = learned.stream()
                    .map(r -> new RelatedWord(topicName.get(r.term()), topicName.get(r.via()), r.together(), round3(r.npmi()))).toList();
            int[] relatedTerms = learned.stream().mapToInt(Relevance.Related::term).toArray();
            int[] allTerms = new int[query.length + relatedTerms.length];
            double[] allWeights = new double[allTerms.length];
            for (int i = 0; i < query.length; i++) { allTerms[i] = query[i]; allWeights[i] = 1; }
            for (int i = 0; i < relatedTerms.length; i++) {
                allTerms[query.length + i] = relatedTerms[i];
                allWeights[query.length + i] = 0.5 * learned.get(i).npmi();
            }

            List<Integer> candidates = new ArrayList<>();
            double[] score = new double[pool.size()];
            double maxBm25 = 0.0;
            for (int i = 0; i < pool.size(); i++) {
                score[i] = focused ? rel.bm25(i, allTerms, allWeights) : 0;
                if (score[i] > maxBm25) maxBm25 = score[i];
            }
            if (focused && p6.semantic() && !pool.isEmpty()) {
                List<String> poolTexts = new ArrayList<>(pool.size());
                for (int[] k : pool) {
                    Document d = docs.get(k[0]);
                    Paragraph p = d.paragraphs().get(k[1]);
                    poolTexts.add(d.text().substring(p.start(), p.end()));
                }
                SemanticScorer sem = SemanticScorer.fit(poolTexts, p6.embedder());
                double[] cos = sem.score(purposeLine, p6.embedder());
                double alpha = Double.isFinite(p6.semanticAlpha()) ? p6.semanticAlpha() : SemanticScorer.DEFAULT_ALPHA;
                for (int i = 0; i < pool.size(); i++) {
                    // Never let pure-semantic fallback rescue tiny 1-5 word equation stubs when BM25 was 0.
                    double cVal = (score[i] > 0 || SemanticScorer.isSubstantivePassage(poolTexts.get(i))) ? cos[i] : 0.0;
                    score[i] = SemanticScorer.blend(score[i], maxBm25, cVal, alpha);
                }
            }
            for (int i = 0; i < pool.size(); i++) {
                if (!focused || score[i] > 0 || pinned.get(i)) candidates.add(i); else fateOf.put(key(pool.get(i)), "off-topic");
            }

            int n = candidates.size();
            int[][] candTerms = new int[n][];
            int[] candCosts = new int[n];
            double[] candScores = new double[n];
            for (int i = 0; i < n; i++) {
                int pi = candidates.get(i);
                candTerms[i] = poolTerms.get(pi);
                candCosts[i] = llmLengths[pi];
                candScores[i] = score[pi];
            }
            int[] forced = java.util.stream.IntStream.range(0, n).filter(i -> pinned.get(candidates.get(i))).toArray();
            Optimizer.Plan plan = Optimizer.optimize(topics, candTerms, candCosts, candScores, rel, focused, lambda,
                    options.topicWeighting(), forced, options.budgetTokens(), profile, options.precise());

            boolean[] covered = new boolean[plan.weights().length];
            List<Pick> picks = new ArrayList<>();
            int[] usedByDoc = new int[docs.size()];
            int personal = 0;
            for (int rank = 0; rank < plan.selection().chosen().length; rank++) {
                int i = plan.selection().chosen()[rank], poolIndex = candidates.get(i);
                long gain = 0;
                for (int e : plan.sets()[i]) if (!covered[e]) { covered[e] = true; gain += plan.weights()[e]; }
                int[] k = pool.get(poolIndex);
                Document d = docs.get(k[0]);
                Paragraph p = d.paragraphs().get(k[1]);
                String text = d.text().substring(p.start(), p.end());
                picks.add(new Pick(rank, k[0], k[1], p.start(), p.end(), candCosts[i], gain, rel.matches(poolIndex, query),
                        names(poolTerms.get(poolIndex), relatedTerms, topicName), round3(score[poolIndex]), text,
                        marks.get(text), changed(k[0], k[1])));
                fateOf.put(key(k), "picked");
                usedByDoc[k[0]]++;
                personal += d.findings(Level.PERSONAL, p.start(), p.end());
            }
            for (int i : candidates) fateOf.putIfAbsent(key(pool.get(i)), "unpicked");

            picks.sort(Comparator.comparingInt(Pick::doc).thenComparingInt(Pick::paragraph));
            if (p6.placement() == Placement.Mode.U_CURVE) {
                picks = new ArrayList<>(Placement.order(picks, Pick::score, Placement.Mode.U_CURVE));
            }
            StringBuilder text = new StringBuilder();
            for (Pick p : picks) {
                if (text.length() > 0) text.append("\n\n");
                text.append(p.text());
            }
            List<SourceUse> sources = new ArrayList<>();
            for (int d = 0; d < usedByDoc.length; d++) {
                Document doc = docs.get(d);
                if (usedByDoc[d] > 0) sources.add(new SourceUse(d, doc.name(), doc.sha256(), usedByDoc[d], doc.paragraphs().size()));
            }
            List<Theme> themes = rel.themes(6).stream().map(t -> new Theme(topicName.get(t.term()), t.paragraphs())).toList();

            List<FrontierStep> frontier = new ArrayList<>(plan.frontier().points().size());
            for (Frontier.Point pt : plan.frontier().points()) {
                int[] k = pool.get(candidates.get(pt.setIndex()));
                frontier.add(new FrontierStep(pt.rank(), k[0], k[1], pt.cost(), pt.cumulativeCost(),
                        pt.gain(), pt.cumulativeWeight(), round3(pt.coverageRatio())));
            }

            double selectMs = millisSince(tSelect);
            List<DocFates> fates = options.detail() ? fates(docs, marks, true, a.report, fateOf, pool, score, query, relatedTerms, poolTerms, topicName, rel) : null;
            CleanReport clean = a.report;
            Engine engine = new Engine(shareable[1].index().length(), shareableMs[1], clean.longestRepeat(), clean.bloom(),
                    pool.size(), clean.ms(), selectMs);
            CompileReport base = new CompileReport(purposeLine, purposeTopics, missing, related, themes, plan.resolvedBudget(),
                    plan.selection().cost(), plan.selection().covered(), plan.totalWeight(), n, n - picks.size(),
                    plan.guarantee(), picks, sources, text.toString(), clean.tokensBefore(), clean.tokensAfter(),
                    clean.exactDuplicates(), clean.mostlyRepeated(), clean.lockedDocuments(), heldBack,
                    options.includeSecrets(), personal, engine, fates, null, millisSince(t0));
            return new CompileV2Report(base, profile, lambda, plan.autoBudget(), plan.resolvedBudget(),
                    plan.selection().cost(), plan.frontier().elbowCost(), round3(plan.frontier().elbowCoverage()),
                    plan.frontier().elbowIndex(), frontier);
        } finally {
            rw.readLock().unlock();
        }
    }

    private CompileReport compile(boolean sandbox, long budget, int minTokens, double redundancy, String purpose,
                                  boolean includeSecrets, boolean expand, boolean detail, CompileReport baseline) {
        long t0 = System.nanoTime();
        List<Document> docs = view(sandbox);
        Map<String, String> marks = sandbox ? this.marks : Map.of();
        Analysis a = analyze(docs, sandbox ? 1 : 0, minTokens, redundancy, 0, 0);
        long tSelect = System.nanoTime();

        // Topic ids for every word in the vocabulary (-1 for function words), and their names.
        Map<String, Integer> topicIds = new HashMap<>();
        List<String> topicName = new ArrayList<>();
        int[] topicOfWord = new int[vocabulary.size()];
        for (int id = 0; id < topicOfWord.length; id++) {
            String topic = English.topic(vocabulary.word(id));
            if (topic == null) { topicOfWord[id] = -1; continue; }
            Integer known = topicIds.putIfAbsent(topic, topicIds.size());
            if (known == null) topicName.add(topic);
            topicOfWord[id] = known != null ? known : topicIds.size() - 1;
        }
        int topics = topicIds.size();

        // The pool: kept paragraphs with words, minus those excluded by @file scope or holding a credential.
        QueryScope scope = QueryScope.parse(Document.oneLine(purpose, MAX_PURPOSE_CHARS));
        List<int[]> pool = new ArrayList<>();
        List<int[]> poolTerms = new ArrayList<>(), poolTf = new ArrayList<>();
        Map<Long, String> fateOf = new HashMap<>();
        List<Boolean> pinned = new ArrayList<>();
        int heldBack = 0;
        for (int[] k : a.kept) {
            Document d = docs.get(k[0]);
            Paragraph p = d.paragraphs().get(k[1]);
            if (p.tokens() == 0) { fateOf.put(key(k), "empty"); continue; }
            if (scope.hasFilters() && !scope.allows(d.name())) { fateOf.put(key(k), "off-topic"); continue; }
            // A pin never overrides the credential rule: only the secrets switch lets those out.
            if (!includeSecrets && d.findings(Level.SECRET, p.start(), p.end()) > 0) {
                heldBack++;
                fateOf.put(key(k), "secret");
                continue;
            }
            String mark = marks.get(d.text().substring(p.start(), p.end()));
            if ("drop".equals(mark)) { fateOf.put(key(k), "dropped"); continue; }
            pinned.add("pin".equals(mark));
            int[] ids = Arrays.stream(d.tokens().ids(), p.tokenStart(), p.tokenEnd())
                    .map(id -> topicOfWord[id]).filter(t -> t >= 0).sorted().toArray();
            int distinct = 0;
            for (int i = 0; i < ids.length; i++) if (i == 0 || ids[i] != ids[i - 1]) distinct++;
            int[] terms = new int[distinct], tf = new int[distinct];
            for (int i = 0, j = -1; i < ids.length; i++) {
                if (i == 0 || ids[i] != ids[i - 1]) terms[++j] = ids[i];
                tf[j]++;
            }
            pool.add(k);
            poolTerms.add(terms);
            poolTf.add(tf);
        }
        int[] lengths = pool.stream().mapToInt(k -> docs.get(k[0]).paragraphs().get(k[1]).tokens()).toArray();
        Relevance rel = new Relevance(topics, poolTerms.toArray(new int[0][]), poolTf.toArray(new int[0][]), lengths);

        // The purpose: its topic words, which of them the pool knows, and words learned to be related.
        String purposeLine = scope.cleanQuestion();
        List<String> purposeTopics = new ArrayList<>();
        Tokenizer.tokenize(purposeLine, word -> {
            String topic = English.topic(word);
            if (topic != null && !purposeTopics.contains(topic) && purposeTopics.size() < 32) purposeTopics.add(topic);
            return 0;
        });
        boolean focused = !purposeTopics.isEmpty();
        List<String> missing = purposeTopics.stream().filter(t -> !topicIds.containsKey(t) || rel.df(topicIds.get(t)) == 0).toList();
        int[] query = purposeTopics.stream().filter(t -> !missing.contains(t)).mapToInt(topicIds::get).toArray();
        List<Relevance.Related> learned = focused && expand ? rel.related(query, 3, 2, 0.3, 8) : List.of();
        List<RelatedWord> related = learned.stream()
                .map(r -> new RelatedWord(topicName.get(r.term()), topicName.get(r.via()), r.together(), round3(r.npmi()))).toList();
        int[] relatedTerms = learned.stream().mapToInt(Relevance.Related::term).toArray();
        int[] allTerms = new int[query.length + relatedTerms.length];
        double[] allWeights = new double[allTerms.length];
        for (int i = 0; i < query.length; i++) { allTerms[i] = query[i]; allWeights[i] = 1; }
        for (int i = 0; i < relatedTerms.length; i++) {
            allTerms[query.length + i] = relatedTerms[i];
            allWeights[query.length + i] = 0.5 * learned.get(i).npmi();       // a related word counts for less
        }

        // Candidates: the whole pool without a purpose; the paragraphs scoring above zero with one.
        List<Integer> candidates = new ArrayList<>();
        double[] score = new double[pool.size()];
        double top = 0;
        for (int i = 0; i < pool.size(); i++) {
            score[i] = focused ? rel.bm25(i, allTerms, allWeights) : 0;
            top = Math.max(top, score[i]);
            if (!focused || score[i] > 0 || pinned.get(i)) candidates.add(i); else fateOf.put(key(pool.get(i)), "off-topic");
        }

        // Elements 0..topics-1 are topics. With a purpose, element topics+i is candidate i's own relevance.
        int n = candidates.size();
        long[] weight = new long[topics + (focused ? n : 0)];
        int[][] sets = new int[n][];
        int[] cost = new int[n];
        for (int i = 0; i < n; i++) {
            int[] set = poolTerms.get(candidates.get(i));
            for (int t : set) weight[t]++;
            if (focused) {
                set = Arrays.copyOf(set, set.length + 1);
                set[set.length - 1] = topics + i;
                weight[topics + i] = (long) n * Math.max(1, Math.round(1000 * score[candidates.get(i)] / top));
            }
            sets[i] = set;
            cost[i] = lengths[candidates.get(i)];
        }
        long totalWeight = Arrays.stream(weight).sum();

        int[] forced = java.util.stream.IntStream.range(0, n).filter(i -> pinned.get(candidates.get(i))).toArray();
        Coverage.Result result = Coverage.select(sets, weight, cost, budget, forced);

        // Replay the picks in order to report how much new weight each one added.
        boolean[] covered = new boolean[weight.length];
        List<Pick> picks = new ArrayList<>();
        int[] usedByDoc = new int[docs.size()];
        int personal = 0;
        for (int rank = 0; rank < result.chosen().length; rank++) {
            int i = result.chosen()[rank], poolIndex = candidates.get(i);
            long gain = 0;
            for (int e : sets[i]) if (!covered[e]) { covered[e] = true; gain += weight[e]; }
            int[] k = pool.get(poolIndex);
            Document d = docs.get(k[0]);
            Paragraph p = d.paragraphs().get(k[1]);
            String text = d.text().substring(p.start(), p.end());
            picks.add(new Pick(rank, k[0], k[1], p.start(), p.end(), p.tokens(), gain, rel.matches(poolIndex, query),
                    names(poolTerms.get(poolIndex), relatedTerms, topicName), round3(score[poolIndex]), text,
                    marks.get(text), sandbox && changed(k[0], k[1])));
            fateOf.put(key(k), "picked");
            usedByDoc[k[0]]++;
            personal += d.findings(Level.PERSONAL, p.start(), p.end());
        }
        for (int i : candidates) fateOf.putIfAbsent(key(pool.get(i)), "unpicked");

        // The compiled text reads in document order, not pick order.
        picks.sort(Comparator.comparingInt(Pick::doc).thenComparingInt(Pick::paragraph));
        StringBuilder text = new StringBuilder();
        for (Pick p : picks) {
            if (text.length() > 0) text.append("\n\n");
            text.append(p.text());
        }
        List<SourceUse> sources = new ArrayList<>();
        for (int d = 0; d < usedByDoc.length; d++) {
            Document doc = docs.get(d);
            if (usedByDoc[d] > 0) sources.add(new SourceUse(d, doc.name(), doc.sha256(), usedByDoc[d], doc.paragraphs().size()));
        }
        List<Theme> themes = rel.themes(6).stream().map(t -> new Theme(topicName.get(t.term()), t.paragraphs())).toList();

        double selectMs = millisSince(tSelect);
        List<DocFates> fates = detail ? fates(docs, marks, sandbox, a.report, fateOf, pool, score, query, relatedTerms, poolTerms, topicName, rel) : null;
        CleanReport clean = a.report;
        int cache = sandbox ? 1 : 0;
        Engine engine = new Engine(shareable[cache].index().length(), shareableMs[cache], clean.longestRepeat(), clean.bloom(),
                pool.size(), clean.ms(), selectMs);
        Sandbox compared = baseline == null ? null : compare(baseline, picks, text.toString());
        return new CompileReport(purposeLine, purposeTopics, missing, related, themes, budget, result.cost(),
                result.covered(), totalWeight, n, n - picks.size(), Coverage.GUARANTEE, picks, sources, text.toString(),
                clean.tokensBefore(), clean.tokensAfter(), clean.exactDuplicates(), clean.mostlyRepeated(),
                clean.lockedDocuments(), heldBack, includeSecrets, personal, engine, fates, compared, millisSince(t0));
    }

    /** The sandbox result against the untouched one: counts, and the word-level difference of the two texts. */
    private Sandbox compare(CompileReport baseline, List<Pick> picks, String text) {
        java.util.Set<String> before = new java.util.HashSet<>(), after = new java.util.HashSet<>();
        for (Pick p : baseline.picks()) before.add(p.text());
        for (Pick p : picks) after.add(p.text());
        int added = (int) after.stream().filter(t -> !before.contains(t)).count();
        int removed = (int) before.stream().filter(t -> !after.contains(t)).count();
        int edited = (int) entries.stream().filter(e -> e.edited != null).count();
        int pins = (int) marks.values().stream().filter("pin"::equals).count();
        return new Sandbox(edited, pins, marks.size() - pins, baseline.used(), baseline.picks().size(), added, removed,
                Diff.words(baseline.text(), text, 20_000));
    }

    private boolean changed(int doc, int paragraph) {
        boolean[] c = entries.get(doc).changed;
        return c != null && paragraph < c.length && c[paragraph];
    }

    /** The fate of every paragraph, document by document, for showing what Compile did and why. */
    private List<DocFates> fates(List<Document> docs, Map<String, String> marks, boolean sandbox, CleanReport clean,
                                 Map<Long, String> fateOf, List<int[]> pool, double[] score,
                                 int[] query, int[] related, List<int[]> poolTerms, List<String> topicName, Relevance rel) {
        Map<Long, Integer> poolIndex = new HashMap<>();
        for (int i = 0; i < pool.size(); i++) poolIndex.put(key(pool.get(i)), i);
        Map<Integer, DocClean> cleaned = new HashMap<>();
        for (DocClean dc : clean.docs()) cleaned.put(dc.id(), dc);
        List<DocFates> out = new ArrayList<>();
        for (int id = 0; id < docs.size(); id++) {
            Entry e = entries.get(id);
            Document d = docs.get(id);
            boolean edited = sandbox && e.edited != null;
            if (e.locked) { out.add(new DocFates(d.id(), d.name(), true, edited, List.of())); continue; }
            List<Fate> fates = new ArrayList<>();
            List<ParagraphInfo> infos = cleaned.get(d.id()).paragraphs();
            for (int p = 0; p < infos.size(); p++) {
                ParagraphInfo info = infos.get(p);
                long k = key(new int[] {d.id(), p});
                String fate = switch (info.status()) {
                    case "duplicate" -> "duplicate";
                    case "repeated" -> "repeated";
                    default -> fateOf.getOrDefault(k, "empty");
                };
                Integer i = poolIndex.get(k);
                fates.add(new Fate(p, info.tokens(), fate, masked(d, info.start(), info.end()), info.ofDoc(), info.ofParagraph(),
                        round3(info.repeated()), i == null ? 0 : round3(score[i]), i == null ? 0 : rel.matches(i, query),
                        i == null ? List.of() : names(poolTerms.get(i), related, topicName),
                        marks.get(d.text().substring(info.start(), info.end())), sandbox && changed(id, p)));
            }
            out.add(new DocFates(d.id(), d.name(), false, edited, fates));
        }
        return out;
    }

    /** The names of those {@code wanted} terms that appear in {@code terms} (sorted). */
    private static List<String> names(int[] terms, int[] wanted, List<String> topicName) {
        List<String> out = new ArrayList<>();
        for (int t : wanted) if (Arrays.binarySearch(terms, t) >= 0) out.add(topicName.get(t));
        return out;
    }

    private static long key(int[] docAndParagraph) {
        return ((long) docAndParagraph[0] << 32) | docAndParagraph[1];
    }

    private static double round3(double v) {
        return Math.round(v * 1000) / 1000.0;
    }

    /** Text from [from, to) of a document with every detected credential replaced by dots, same length. */
    private static String masked(Document d, int from, int to) {
        char[] shown = d.text().substring(from, to).toCharArray();
        for (Sensitive.Finding f : d.findings()) {
            if (f.level() != Level.SECRET) continue;
            for (int i = Math.max(f.start(), from); i < Math.min(f.end(), to); i++) shown[i - from] = '•';
        }
        return new String(shown);
    }

    // ---- helpers -------------------------------------------------------------------------

    private static List<List<int[]>> byPosition(List<Span> spans, int documents) {
        List<List<int[]>> out = new ArrayList<>();
        for (int d = 0; d < documents; d++) out.add(new ArrayList<>());
        for (Span s : spans) out.get(s.doc()).add(new int[] {s.start(), s.end()});
        return out;
    }

    /** before[t] = how many of the first t tokens fall inside the given token intervals. */
    private static int[] prefixCounts(List<int[]> intervals, int tokens) {
        int[] before = new int[tokens + 1];
        for (int[] iv : intervals) for (int t = iv[0]; t < iv[1]; t++) before[t + 1] = 1;
        for (int t = 0; t < tokens; t++) before[t + 1] += before[t];
        return before;
    }

    private static List<int[]> toChars(Document d, List<int[]> tokenIntervals) {
        List<int[]> out = new ArrayList<>(tokenIntervals.size());
        for (int[] iv : tokenIntervals) out.add(new int[] {d.tokens().start()[iv[0]], d.tokens().end()[iv[1] - 1]});
        return out;
    }

    private static double millisSince(long t0) {
        return Math.round((System.nanoTime() - t0) / 1e4) / 100.0;
    }
}
