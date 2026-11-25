package water.clean;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import water.compile.English;
import water.ingest.Tokenizer;

/**
 * Deterministic, zero-dependency local semantic scorer (Phase 6 hybrid retrieval).
 *
 * <p>Projects paragraphs and queries into a 128-dimensional unit-normalized vector space combining:
 * <ol>
 *   <li><b>Signed character 3-gram &amp; 4-gram feature hashing</b> (SipHash-2-4), bridging typos,
 *       compound identifiers ({@code idempotencyKey} &harr; {@code idempotent}), and morphological
 *       variants ({@code glaciation} &harr; {@code glacier}).</li>
 *   <li><b>Kanerva Random Indexing (corpus distributional vectors)</b>: each term accumulates the
 *       elemental random vectors of the paragraphs it appears in, so terms used in shared contexts
 *       across the user's vault align in dense space in {@code O(N)} time.</li>
 *   <li><b>Compact concept anchors</b>: small curated engineering/knowledge concept buckets so
 *       natural-language paraphrases (e.g. "stop charging twice" &harr; "billing idempotency")
 *       match even on tiny vaults without requiring external model weights.</li>
 * </ol>
 *
 * <p>Can optionally upgrade to live local neural embeddings via {@link OllamaEmbedder} when the
 * user runs Ollama on loopback {@code 127.0.0.1:11434}, falling back transparently to this engine.
 */
public final class SemanticScorer {

    public static final int DIM = 128;
    public static final double DEFAULT_ALPHA = 0.35;
    public static final double MIN_COSINE_ADMIT = 0.24;

    private static final SipHash.Key CHAR_KEY = new SipHash.Key(0x574154455253454DL, 0x9E3779B97F4A7C15L);
    private static final long KEY_ELEM = 0x52414E44494E4458L;
    private static final long KEY_CONCEPT = 0x434F4E4345505436L;
    private static final int SPARSE_NONZEROS = 8;

    private static final String[][] CONCEPT_CLUSTERS = {
            {"charge", "charg", "bill", "pay", "payment", "invoice", "fee", "price", "pric", "cost", "refund", "stripe"},
            {"twice", "double", "duplic", "repeat", "idempoten", "dedup", "redun", "replay", "again"},
            {"fast", "speed", "quick", "latenc", "slow", "perf", "bench", "millisec", "ms", "thrott", "lag", "p99"},
            {"secret", "key", "token", "password", "passwd", "credent", "auth", "login", "jwt", "apikey", "bearer", "cert", "ssh"},
            {"bug", "crash", "error", "fail", "except", "inciden", "outag", "break", "broke", "fix", "patch", "fault"},
            {"expire", "expir", "ttl", "timeout", "lifespan", "valid", "grace", "window", "inactiv", "session", "rotat"},
            {"limit", "rate", "quota", "cap", "budget", "bound", "max", "throttl", "ceiling", "restrict"},
            {"log", "audit", "journal", "record", "receipt", "ticket", "trace", "history", "fingerprint", "sign", "verify"},
            {"licens", "legal", "mit", "fsl", "commerc", "copyleft", "copyright", "patent", "sell", "resell", "clause"},
            {"port", "host", "bind", "loopback", "local", "localhost", "network", "http", "server", "deploy", "socket"},
            {"lock", "privat", "hide", "hidden", "redact", "seal", "mask", "pseudonym", "safe", "leak", "strip"},
            {"search", "find", "lookup", "query", "index", "suffix", "trie", "prefix", "match", "scan", "kmp"},
            {"memory", "ram", "heap", "byte", "compact", "compress", "bloom", "bit", "size", "footprint"},
            {"diff", "chang", "version", "draft", "conflict", "drift", "outdat", "stale", "newer", "older", "edit"},
            {"water", "river", "glacier", "ice", "snow", "rain", "cloud", "sea", "ocean", "valley", "canyon", "delta", "melt"},
            {"databas", "sql", "postgres", "mysql", "mongo", "redis", "store", "persist", "disk", "cache", "table"},
            {"model", "llm", "ai", "claude", "gpt", "gemini", "ollama", "prompt", "context", "embed", "vector", "agent"},
            {"summary", "brief", "overview", "outline", "toc", "elbow", "coverag", "divers", "rank", "score", "bm25"}
    };

    private static final Map<String, Integer> CONCEPT_BY_STEM = buildConceptMap();

    private final List<float[]> paragraphVectors;
    private final Map<String, float[]> termContext;
    private final boolean usedNeural;

    private SemanticScorer(List<float[]> paragraphVectors, Map<String, float[]> termContext, boolean usedNeural) {
        this.paragraphVectors = paragraphVectors;
        this.termContext = termContext;
        this.usedNeural = usedNeural;
    }

    public boolean usedNeural() { return usedNeural; }

    public int size() { return paragraphVectors.size(); }

    /**
     * Builds a deterministic pure-Java semantic index over the given paragraph texts.
     * Linear time {@code O(total characters)}.
     */
    public static SemanticScorer fit(List<String> paragraphs) {
        return fit(paragraphs, null);
    }

    /**
     * Builds a semantic index, using {@code neuralEmbedder} if non-null and reachable on loopback,
     * falling back cleanly to the deterministic pure-Java engine otherwise.
     */
    public static SemanticScorer fit(List<String> paragraphs, OllamaEmbedder neuralEmbedder) {
        if (paragraphs == null || paragraphs.isEmpty()) {
            return new SemanticScorer(List.of(), Map.of(), false);
        }
        if (neuralEmbedder != null) {
            List<float[]> neural = neuralEmbedder.embedBatch(paragraphs);
            if (neural != null && neural.size() == paragraphs.size()) {
                return new SemanticScorer(neural, Map.of(), true);
            }
        }

        int n = paragraphs.size();
        List<List<String>> docTokens = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();

        for (String text : paragraphs) {
            List<String> toks = extractTokens(text);
            docTokens.add(toks);
            Map<String, Boolean> seen = new HashMap<>();
            for (String t : toks) {
                if (seen.putIfAbsent(t, Boolean.TRUE) == null) {
                    df.merge(t, 1, Integer::sum);
                }
            }
        }

        // Pass 1: Kanerva Random Indexing — accumulate sparse paragraph elemental vectors into each term.
        Map<String, float[]> termCtx = new HashMap<>(df.size() * 2);
        for (int p = 0; p < n; p++) {
            int[] elemIdx = sparseIndices("para#" + p, KEY_ELEM);
            float[] elemSign = sparseSigns("para#" + p, KEY_ELEM);
            List<String> toks = docTokens.get(p);
            Map<String, Boolean> seen = new HashMap<>();
            for (String t : toks) {
                if (seen.putIfAbsent(t, Boolean.TRUE) != null) continue;
                float[] ctx = termCtx.computeIfAbsent(t, k -> new float[DIM]);
                for (int k = 0; k < SPARSE_NONZEROS; k++) {
                    ctx[elemIdx[k]] += elemSign[k];
                }
            }
        }
        for (float[] v : termCtx.values()) normalizeInPlace(v);

        // Pass 2: Build unit-normalized dense vector for every paragraph.
        List<float[]> vecs = new ArrayList<>(n);
        for (int p = 0; p < n; p++) {
            float[] v = encode(docTokens.get(p), termCtx, df, n);
            vecs.add(v);
        }
        return new SemanticScorer(vecs, termCtx, false);
    }

    /** Scores every indexed paragraph against {@code query}, returning cosine similarity in {@code [-1, 1]}. */
    public double[] score(String query, OllamaEmbedder neuralEmbedder) {
        double[] out = new double[paragraphVectors.size()];
        if (paragraphVectors.isEmpty() || query == null || query.isBlank()) return out;

        float[] qVec = null;
        if (usedNeural && neuralEmbedder != null) {
            qVec = neuralEmbedder.embedOne(query);
        }
        if (qVec == null) {
            if (usedNeural) return out; // dimension mismatch if neural offline mid-flight
            qVec = encode(extractTokens(query), termContext, Map.of(), Math.max(1, paragraphVectors.size()));
        }
        for (int i = 0; i < paragraphVectors.size(); i++) {
            out[i] = cosine(qVec, paragraphVectors.get(i));
        }
        return out;
    }

    /** Returns true if {@code text} looks like a substantive prose passage rather than a 1-3 word equation stub. */
    public static boolean isSubstantivePassage(String text) {
        if (text == null || text.length() < 36) return false;
        int words = 0;
        boolean inWord = false;
        int letters = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isLetter(c)) {
                letters++;
                if (!inWord) { inWord = true; words++; }
            } else {
                inWord = false;
            }
        }
        return words >= 6 && letters >= 24;
    }

    /** Deterministic local query scoring without network calls. */
    public double[] score(String query) {
        return score(query, null);
    }

    /**
     * Blends a lexical BM25 score with a semantic cosine similarity into one positive relevance score.
     *
     * <p>When {@code bm25 > 0}, keeps the BM25 scale and adds a bounded semantic boost.
     * When {@code bm25 == 0} (pure paraphrase miss) and {@code cos >= MIN_COSINE_ADMIT}, admits the
     * paragraph with a modest score proportional to {@code cos} so true semantic hits enter the pool
     * without drowning out exact lexical matches.
     */
    public static double blend(double bm25, double maxBm25, double cos, double alpha) {
        double a = Math.max(0.0, Math.min(1.0, alpha));
        double posCos = Math.max(0.0, cos);
        if (bm25 > 0.0) {
            double scale = maxBm25 > 0.0 ? maxBm25 : bm25;
            return (1.0 - a) * bm25 + a * posCos * scale;
        }
        if (posCos >= MIN_COSINE_ADMIT) {
            double scale = maxBm25 > 0.0 ? maxBm25 : 4.0;
            return a * posCos * scale * 0.65;
        }
        return 0.0;
    }

    /** Cosine similarity between two unit-normalized vectors of matching length. */
    public static double cosine(float[] a, float[] b) {
        if (a == null || b == null || a.length != b.length || a.length == 0) return 0.0;
        double dot = 0.0;
        for (int i = 0; i < a.length; i++) dot += (double) a[i] * b[i];
        return Math.max(-1.0, Math.min(1.0, dot));
    }

    private static float[] encode(List<String> tokens, Map<String, float[]> termCtx,
                                  Map<String, Integer> df, int docCount) {
        float[] vec = new float[DIM];
        if (tokens.isEmpty()) return vec;

        float[] subword = new float[DIM];
        float[] dist = new float[DIM];
        float[] concept = new float[DIM];

        for (String raw : tokens) {
            int count = df.getOrDefault(raw, 1);
            float idf = (float) (1.0 + Math.log((docCount + 1.0) / (count + 0.5)));

            // 1. Exact stemmed word + char 3/4-grams
            addSignedHash(subword, "w:" + raw, idf * 1.4f);
            String padded = "^" + raw + "$";
            for (int i = 0; i + 3 <= padded.length(); i++) {
                addSignedHash(subword, padded.substring(i, i + 3), idf * 0.55f);
            }
            for (int i = 0; i + 4 <= padded.length(); i++) {
                addSignedHash(subword, padded.substring(i, i + 4), idf * 0.65f);
            }

            // 2. Corpus distributional context vector (Kanerva Random Indexing)
            float[] ctx = termCtx.get(raw);
            if (ctx != null) {
                for (int d = 0; d < DIM; d++) dist[d] += ctx[d] * idf;
            }

            // 3. Concept cluster anchor (handles paraphrases even on tiny vaults)
            Integer cid = findConcept(raw);
            if (cid != null) {
                int[] idx = sparseIndices("concept#" + cid, KEY_CONCEPT);
                float[] sgn = sparseSigns("concept#" + cid, KEY_CONCEPT);
                for (int k = 0; k < SPARSE_NONZEROS; k++) {
                    concept[idx[k]] += sgn[k] * idf;
                }
            }
        }

        normalizeInPlace(subword);
        normalizeInPlace(dist);
        normalizeInPlace(concept);

        for (int d = 0; d < DIM; d++) {
            vec[d] = 0.50f * subword[d] + 0.25f * dist[d] + 0.45f * concept[d];
        }
        normalizeInPlace(vec);
        return vec;
    }

    private static List<String> extractTokens(String text) {
        List<String> out = new ArrayList<>();
        if (text == null || text.isBlank()) return out;
        Tokenizer.tokenize(text, word -> {
            String topic = English.topic(word);
            if (topic != null) out.add(topic);
            else if (word.length() >= 3 && !isStopWord(word)) out.add(word.toLowerCase(Locale.ROOT));
            return 0;
        });
        return out;
    }

    private static boolean isStopWord(String w) {
        return switch (w) {
            case "the", "and", "for", "with", "that", "this", "from", "are", "was", "were", "have", "has", "not", "but" -> true;
            default -> false;
        };
    }

    private static Integer findConcept(String stem) {
        Integer direct = CONCEPT_BY_STEM.get(stem);
        if (direct != null) return direct;
        for (Map.Entry<String, Integer> e : CONCEPT_BY_STEM.entrySet()) {
            String prefix = e.getKey();
            if (prefix.length() >= 4 && stem.startsWith(prefix)) return e.getValue();
        }
        return null;
    }

    private static Map<String, Integer> buildConceptMap() {
        Map<String, Integer> map = new HashMap<>();
        for (int c = 0; c < CONCEPT_CLUSTERS.length; c++) {
            for (String w : CONCEPT_CLUSTERS[c]) {
                map.put(w, c);
                String topic = English.topic(w);
                if (topic != null) map.putIfAbsent(topic, c);
            }
        }
        return Map.copyOf(map);
    }

    private static void addSignedHash(float[] vec, String feature, float weight) {
        byte[] bytes = feature.getBytes(StandardCharsets.UTF_8);
        long h = SipHash.hash(CHAR_KEY, bytes);
        int bucket = (int) (h & (DIM - 1));
        float sign = ((h >>> 63) == 0L) ? 1.0f : -1.0f;
        vec[bucket] += sign * weight;
    }

    private static int[] sparseIndices(String label, long seed) {
        byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
        int[] idx = new int[SPARSE_NONZEROS];
        for (int k = 0; k < SPARSE_NONZEROS; k++) {
            long h = SipHash.hash(new SipHash.Key(seed + k * 31L, 0xBF58476D1CE4E5B9L), bytes);
            idx[k] = (int) (h & (DIM - 1));
        }
        return idx;
    }

    private static float[] sparseSigns(String label, long seed) {
        byte[] bytes = label.getBytes(StandardCharsets.UTF_8);
        float[] sgn = new float[SPARSE_NONZEROS];
        for (int k = 0; k < SPARSE_NONZEROS; k++) {
            long h = SipHash.hash(new SipHash.Key(seed + k * 31L, 0x94D049BB133111EBL), bytes);
            sgn[k] = ((h & 1L) == 0L) ? 1.0f : -1.0f;
        }
        return sgn;
    }

    static void normalizeInPlace(float[] v) {
        double sumSq = 0.0;
        for (float x : v) sumSq += (double) x * x;
        if (sumSq <= 1e-12) {
            Arrays.fill(v, 0.0f);
            return;
        }
        float inv = (float) (1.0 / Math.sqrt(sumSq));
        for (int i = 0; i < v.length; i++) v[i] *= inv;
    }
}
