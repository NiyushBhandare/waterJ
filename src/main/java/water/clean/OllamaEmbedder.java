package water.clean;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import water.api.Json;
import water.seal.Ticket;

/**
 * Optional, loopback-only local neural embedding client for Ollama ({@code /api/embed}).
 *
 * <p>Enforces waterj's local-only security invariant: refuses any base URL whose host is not
 * loopback ({@code 127.0.0.1}, {@code localhost}, or {@code ::1}). Caches unit-normalized vectors
 * in RAM only (never written to disk) and fails closed (returns {@code null}) within 1.5 seconds
 * if Ollama is unavailable, letting {@link SemanticScorer} fall back transparently to pure-Java
 * deterministic vectors.
 */
public final class OllamaEmbedder {

    public static final String DEFAULT_BASE_URL = "http://127.0.0.1:11434";
    public static final String DEFAULT_MODEL = "all-minilm";
    private static final int MAX_CACHE_ENTRIES = 8_192;
    private static final Duration TIMEOUT = Duration.ofMillis(1500);

    private final URI endpoint;
    private final String model;
    private final HttpClient http;
    private final Map<String, float[]> ramCache = new ConcurrentHashMap<>();

    public OllamaEmbedder(String model) {
        this(DEFAULT_BASE_URL, model);
    }

    public OllamaEmbedder(String baseUrl, String model) {
        if (model == null || model.isBlank() || model.length() > 128) {
            throw new IllegalArgumentException("invalid embedding model name");
        }
        URI base = URI.create(baseUrl == null || baseUrl.isBlank() ? DEFAULT_BASE_URL : baseUrl.strip());
        String host = base.getHost();
        if (!isLoopbackHost(host)) {
            throw new IllegalArgumentException("refusing non-loopback embedding host: " + host);
        }
        if (!"http".equalsIgnoreCase(base.getScheme()) && !"https".equalsIgnoreCase(base.getScheme())) {
            throw new IllegalArgumentException("unsupported URI scheme: " + base.getScheme());
        }
        this.endpoint = base.resolve("/api/embed");
        this.model = model.strip();
        this.http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();
    }

    public String model() { return model; }

    public URI endpoint() { return endpoint; }

    public static boolean isLoopbackHost(String host) {
        if (host == null) return false;
        return "127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host)
                || "::1".equals(host) || "[::1]".equals(host);
    }

    /** Embeds a single text, returning a unit-normalized float vector or {@code null} on failure. */
    public float[] embedOne(String text) {
        List<float[]> batch = embedBatch(List.of(text == null ? "" : text));
        return batch == null || batch.isEmpty() ? null : batch.get(0);
    }

    /**
     * Embeds a batch of texts, serving cached hits from RAM and fetching misses from loopback Ollama.
     * Returns {@code null} if Ollama is unreachable, times out, or returns a malformed payload.
     */
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty()) return List.of();
        float[][] result = new float[texts.size()][];
        List<Integer> missingIndices = new ArrayList<>();
        List<String> missingTexts = new ArrayList<>();
        List<String> missingKeys = new ArrayList<>();

        for (int i = 0; i < texts.size(); i++) {
            String t = texts.get(i) == null ? "" : texts.get(i);
            String key = Ticket.sha256(model + "\0" + t);
            float[] cached = ramCache.get(key);
            if (cached != null) {
                result[i] = cached;
            } else {
                missingIndices.add(i);
                missingTexts.add(t);
                missingKeys.add(key);
            }
        }

        if (!missingTexts.isEmpty()) {
            List<float[]> fetched = fetchEmbeddings(missingTexts);
            if (fetched == null || fetched.size() != missingTexts.size()) return null;
            if (ramCache.size() + fetched.size() > MAX_CACHE_ENTRIES) ramCache.clear();
            for (int j = 0; j < fetched.size(); j++) {
                float[] v = fetched.get(j);
                SemanticScorer.normalizeInPlace(v);
                ramCache.put(missingKeys.get(j), v);
                result[missingIndices.get(j)] = v;
            }
        }
        return List.of(result);
    }

    private List<float[]> fetchEmbeddings(List<String> inputs) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", model);
            body.put("input", inputs);
            HttpRequest req = HttpRequest.newBuilder(endpoint)
                    .timeout(TIMEOUT)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(Json.write(body), StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (resp.statusCode() != 200) return null;
            Object parsed = Json.parse(resp.body(), 16, 4 << 20);
            if (!(parsed instanceof Map<?, ?> map)) return null;
            Object embObj = map.get("embeddings");
            if (!(embObj instanceof List<?> outer)) return null;
            List<float[]> out = new ArrayList<>(outer.size());
            for (Object rowObj : outer) {
                if (!(rowObj instanceof List<?> row) || row.isEmpty()) return null;
                float[] v = new float[row.size()];
                for (int i = 0; i < row.size(); i++) {
                    Object num = row.get(i);
                    if (!(num instanceof Number n)) return null;
                    v[i] = n.floatValue();
                }
                out.add(v);
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }
}
