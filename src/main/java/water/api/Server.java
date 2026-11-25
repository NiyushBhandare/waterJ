package water.api;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import water.BigCorpus;
import water.BriefingStore;
import water.SessionStore;
import water.Workspace;
import water.Workspace.CompileReport;
import water.clean.DriftRadar;
import water.clean.NumericConflict;
import water.clean.Pseudonymizer;
import water.compile.AnswerCheck;
import water.compile.Diff;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.convert.Converter;
import water.ingest.Document;
import water.ingest.RemoteFetch;
import water.seal.Signer;
import water.seal.Ticket;
import water.vault.Vault;

/**
 * The HTTP API, on the JDK's built-in server: no framework, no third-party code.
 *
 * <p>Threat model: this is a local tool, so the attacker is a web page open in the same browser
 * (or anything else that can reach localhost), trying to read or change the user's documents.
 * Defences, in the order a request meets them:
 *
 * <ol>
 *   <li><b>Loopback only.</b> The socket binds 127.0.0.1, so other machines cannot connect.</li>
 *   <li><b>Host check.</b> The Host header must be this server's own address. This stops DNS
 *       rebinding, where a hostile site points its own domain name at 127.0.0.1.</li>
 *   <li><b>Origin check.</b> If the browser says who is asking (Origin, Sec-Fetch-Site), it must
 *       be this app's own page.</li>
 *   <li><b>Session token.</b> Every API call needs a 256-bit random token, new on each start and
 *       handed only to our own page. A custom header also means browsers will not send it
 *       cross-site without a preflight, and no preflight is ever approved.</li>
 *   <li><b>Bounded input.</b> Uploads, queries and every numeric parameter have hard limits.
 *       Text must be strict UTF-8. Upload names are labels, never file paths.</li>
 *   <li><b>Inert output.</b> A strict Content-Security-Policy (no inline script, no outside
 *       hosts), nosniff, no framing, and JSON that escapes HTML-significant characters.</li>
 *   <li><b>Fixed asset list.</b> Static files come from an allowlist, so there is no path to
 *       traverse.</li>
 * </ol>
 */
public final class Server implements AutoCloseable {

    static final int MAX_QUERY_CHARS = 500;

    private static final Map<String, String[]> ASSETS = Map.ofEntries(
            Map.entry("/", new String[] {"index.html", "text/html; charset=utf-8"}),
            Map.entry("/api.js", new String[] {"api.js", "text/javascript; charset=utf-8"}),
            Map.entry("/pool.js", new String[] {"pool.js", "text/javascript; charset=utf-8"}),
            Map.entry("/spine.js", new String[] {"spine.js", "text/javascript; charset=utf-8"}),
            Map.entry("/app.js", new String[] {"app.js", "text/javascript; charset=utf-8"}),
            Map.entry("/check.js", new String[] {"check.js", "text/javascript; charset=utf-8"}),
            Map.entry("/saved.js", new String[] {"saved.js", "text/javascript; charset=utf-8"}),
            Map.entry("/health.js", new String[] {"health.js", "text/javascript; charset=utf-8"}),
            Map.entry("/style.css", new String[] {"style.css", "text/css; charset=utf-8"}),
            Map.entry("/fonts/MEKSans-Regular.woff2", new String[] {"fonts/MEKSans-Regular.woff2", "font/woff2"}),
            Map.entry("/fonts/MonoMEK-Text.otf", new String[] {"fonts/MonoMEK-Text.otf", "font/otf"}),
            Map.entry("/fonts/ObelMono-VF.woff2", new String[] {"fonts/ObelMono-VF.woff2", "font/woff2"}));

    private static final Set<String> API_PATHS = Set.of("/api/state", "/api/version", "/api/documents", "/api/document", "/api/lock",
            "/api/clean", "/api/search", "/api/complete", "/api/compile", "/api/compile-v2", "/api/share", "/api/check", "/api/check-answer",
            "/api/edit", "/api/revert", "/api/mark", "/api/undo", "/api/sandbox/clear",
            "/api/session", "/api/session/save", "/api/session/forget",
            "/api/briefings", "/api/carry-over", "/api/drift", "/api/drift/resolve", "/api/secrets",
            "/api/conflicts", "/api/unseal", "/api/time-machine",
            "/api/big-corpus", "/api/big-corpus/scan", "/api/fetch-url",
            "/api/vault", "/api/vault/sync", "/api/vault/save", "/api/vault/apply");

    private static final String CSP = "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
            + "font-src 'self'; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'";

    private record Response(int status, String contentType, byte[] body) {}

    /** A request we refuse, with the status code and a message that is safe to show. */
    private static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final int status;
        Refusal(int status, String message) { super(message); this.status = status; }
    }

    private final HttpServer http;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private final Workspace workspace = new Workspace();
    private final byte[] token;
    private final Set<String> hosts, origins;
    private final Path keyFile;
    private final Vault vault;      // null unless started with a vault folder
    private final SessionStore sessionStore; // null unless persistence is enabled
    private final BriefingStore briefingStore; // null unless saved briefings are enabled
    private final Path bigCorpusRoot; // null unless started with --big <folder>
    private final Object bigScanLock = new Object();
    private volatile BigCorpus.Stats lastBigStats;
    private volatile String lastBigQuery = "";
    private volatile String savedPurpose = "";
    private volatile long savedBudget = 300;
    private volatile String lastSharedText = "";
    private Signer signer;          // loaded or created at the first share, not before

    /**
     * @param port    the port to listen on, or 0 for any free port
     * @param keyFile where this installation's signing key lives (created on the first share)
     */
    public Server(int port, Path keyFile) throws IOException {
        this(port, keyFile, null, null, null);
    }

    /**
     * @param vaultFolder a folder of notes to read, watch and write back to (an Obsidian vault),
     *                    or null. Only the person starting Water can choose it: the API cannot.
     */
    public Server(int port, Path keyFile, Path vaultFolder) throws IOException {
        this(port, keyFile, vaultFolder, null, null);
    }

    public Server(int port, Path keyFile, Path vaultFolder, SessionStore sessionStore) throws IOException {
        this(port, keyFile, vaultFolder, sessionStore, null);
    }

    public Server(int port, Path keyFile, Path vaultFolder, SessionStore sessionStore, BriefingStore briefingStore) throws IOException {
        this(port, keyFile, vaultFolder, sessionStore, briefingStore, null);
    }

    public Server(int port, Path keyFile, Path vaultFolder, SessionStore sessionStore,
                  BriefingStore briefingStore, Path bigCorpusRoot) throws IOException {
        this.keyFile = keyFile;
        this.vault = vaultFolder == null ? null : new Vault(vaultFolder, workspace);
        this.sessionStore = (vaultFolder == null && bigCorpusRoot == null) ? sessionStore : null;
        this.briefingStore = briefingStore;
        this.bigCorpusRoot = bigCorpusRoot == null ? null : bigCorpusRoot.toAbsolutePath().normalize();
        if (this.bigCorpusRoot != null) {
            this.lastBigStats = BigCorpus.loadSmart(workspace, List.of(this.bigCorpusRoot), "", 48, 8L << 20);
        } else if (this.sessionStore != null && this.sessionStore.exists()) {
            try {
                SessionStore.Data restored = this.sessionStore.load();
                if (!restored.docs().isEmpty()) {
                    workspace.restore(restored);
                    savedPurpose = restored.purpose();
                    savedBudget = restored.budget();
                }
            } catch (IOException | Document.InvalidText | Workspace.LimitExceeded e) {
                System.err.println("water: ignored unreadable session: " + e.getMessage());
            }
        }
        InetAddress loopback = InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        http = HttpServer.create(new InetSocketAddress(loopback, port), 16);
        int bound = http.getAddress().getPort();
        hosts = Set.of("127.0.0.1:" + bound, "localhost:" + bound);
        origins = Set.of("http://127.0.0.1:" + bound, "http://localhost:" + bound);

        byte[] secret = new byte[32];
        new SecureRandom().nextBytes(secret);
        token = Base64.getUrlEncoder().withoutPadding().encodeToString(secret).getBytes(StandardCharsets.US_ASCII);

        http.setExecutor(pool);
        http.createContext("/", this::handle);
    }

    public BigCorpus.Stats bigStats() { return lastBigStats; }

    public void start() {
        if (vault != null) vault.start(2000);
        http.start();
    }

    public Vault vault() { return vault; }

    public int port() { return http.getAddress().getPort(); }

    public String url() { return "http://127.0.0.1:" + port() + "/"; }

    /** For tests in this package only. */
    String token() { return new String(token, StandardCharsets.US_ASCII); }

    @Override public void close() {
        if (vault != null) vault.close();
        http.stop(0);
        pool.shutdownNow();
    }

    // ---- request handling ----------------------------------------------------------------

    private void handle(HttpExchange ex) throws IOException {
        Response r;
        try {
            r = respond(ex);
        } catch (Refusal e) {
            r = json(e.status, Map.of("error", e.getMessage()));
        } catch (RuntimeException | OutOfMemoryError e) {
            // Details go to the local log only. The client learns nothing about internals.
            System.err.println("water: internal error: " + e);
            r = json(500, Map.of("error", "internal error"));
        }
        try (ex) {
            Headers h = ex.getResponseHeaders();
            h.set("Content-Type", r.contentType);
            h.set("Content-Security-Policy", CSP);
            h.set("X-Content-Type-Options", "nosniff");
            h.set("X-Frame-Options", "DENY");
            h.set("Referrer-Policy", "no-referrer");
            h.set("Cross-Origin-Opener-Policy", "same-origin");
            h.set("Cross-Origin-Resource-Policy", "same-origin");
            h.set("Permissions-Policy", "camera=(), microphone=(), geolocation=()");
            h.set("Cache-Control", "no-store");
            ex.sendResponseHeaders(r.status, r.body.length == 0 ? -1 : r.body.length);
            if (r.body.length > 0) try (OutputStream out = ex.getResponseBody()) { out.write(r.body); }
        }
    }

    private Response respond(HttpExchange ex) throws IOException {
        String host = ex.getRequestHeaders().getFirst("Host");
        if (host == null || !hosts.contains(host)) throw new Refusal(403, "forbidden host");

        String method = ex.getRequestMethod();
        String path = ex.getRequestURI().getRawPath();
        if (!path.startsWith("/api/")) {
            if (!method.equals("GET")) throw new Refusal(405, "method not allowed");
            return asset(path);
        }

        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin != null && !origins.contains(origin)) throw new Refusal(403, "cross-origin request");
        String site = ex.getRequestHeaders().getFirst("Sec-Fetch-Site");
        if (site != null && !site.equals("same-origin")) throw new Refusal(403, "cross-site request");
        String given = ex.getRequestHeaders().getFirst("X-Water-Token");
        if (given == null || !MessageDigest.isEqual(token, given.getBytes(StandardCharsets.US_ASCII)))
            throw new Refusal(403, "missing or wrong session token");      // isEqual is constant-time

        Map<String, String> q = query(ex.getRequestURI().getRawQuery());
        return switch (method + " " + path) {
            case "GET /api/state" -> json(200, workspace.state());
            case "POST /api/documents" -> upload(ex, q);
            case "DELETE /api/documents" -> {
                workspace.clear();
                yield json(200, workspace.state());
            }
            case "GET /api/version" -> json(200, Map.of("version", workspace.version()));
            case "GET /api/document" -> {
                int id = intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS);
                String text = flag(q, "original", false) ? workspace.originalText(id) : workspace.text(id);
                if (text == null) throw new Refusal(404, "no such document");
                yield json(200, Map.of("text", text));
            }
            case "DELETE /api/document" -> {
                if (!workspace.remove(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS))) throw new Refusal(404, "no such document");
                yield json(200, workspace.state());
            }
            case "POST /api/lock" -> {
                var info = workspace.setLocked(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS), flag(q, "locked", null));
                if (info == null) throw new Refusal(404, "no such document");
                yield json(200, info);
            }
            case "GET /api/clean" -> json(200, workspace.clean(minTokens(q), redundancy(q),
                    longParam(q, "bits", 0, 0, 1L << 28), intParam(q, "hashes", 0, 0, 32)));
            case "GET /api/search" -> json(200,
                    workspace.search(text(q, "q", MAX_QUERY_CHARS), intParam(q, "limit", 50, 1, 200)));
            case "GET /api/complete" -> json(200, Map.of("suggestions",
                    workspace.complete(text(q, "prefix", 64), intParam(q, "k", 8, 1, 50))));
            case "GET /api/compile" -> json(200, compile(q));
            case "GET /api/compile-v2" -> compileV2(q);
            case "POST /api/share" -> share(q);
            case "POST /api/check" -> check(ex);
            case "POST /api/check-answer" -> checkAnswer(ex);
            case "POST /api/edit" -> {
                String text = utf8Body(ex, Workspace.MAX_EDIT_CHARS * 4);
                try {
                    var info = workspace.edit(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS), intParam(q, "paragraph", -1, 0, 10_000_000), text);
                    if (info == null) throw new Refusal(404, "no such paragraph");
                    yield json(200, info);
                } catch (Document.InvalidText e) {
                    throw new Refusal(400, e.getMessage());
                } catch (Workspace.LimitExceeded e) {
                    throw new Refusal(413, e.getMessage());
                }
            }
            case "POST /api/revert" -> {
                var info = workspace.revert(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS));
                if (info == null) throw new Refusal(404, "no such document");
                yield json(200, info);
            }
            case "POST /api/mark" -> {
                String state = text(q, "state", 4);
                if (!Set.of("pin", "drop", "none").contains(state)) throw new Refusal(400, "state must be pin, drop or none");
                if (!workspace.mark(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS), intParam(q, "paragraph", -1, 0, 10_000_000), state))
                    throw new Refusal(404, "no such paragraph");
                yield json(200, workspace.state());
            }
            case "POST /api/undo" -> {
                boolean undone = workspace.undo();
                yield json(200, Map.of("undone", undone, "canUndo", workspace.canUndo(), "state", workspace.state()));
            }
            case "POST /api/sandbox/clear" -> {
                workspace.clearSandbox();
                yield json(200, workspace.state());
            }
            case "GET /api/session" -> {
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("enabled", sessionStore != null);
                out.put("saved", sessionStore != null && sessionStore.exists());
                out.put("location", sessionStore == null ? "" : sessionStore.root().toString());
                out.put("purpose", savedPurpose);
                out.put("budget", savedBudget);
                out.put("carryOver", workspace.carryOver());
                out.put("canUndo", workspace.canUndo());
                yield json(200, out);
            }
            case "GET /api/carry-over" -> json(200, Map.of("text", workspace.carryOver()));
            case "POST /api/carry-over" -> {
                String body = utf8Body(ex, Workspace.MAX_CARRY_OVER_CHARS * 4);
                if (body.length() > Workspace.MAX_CARRY_OVER_CHARS) {
                    throw new Refusal(413, "carry-over note is longer than " + Workspace.MAX_CARRY_OVER_CHARS + " characters");
                }
                workspace.setCarryOver(body);
                yield json(200, Map.of("text", workspace.carryOver()));
            }
            case "GET /api/briefings" -> {
                if (briefingStore == null) yield json(200, Map.of("enabled", false, "briefings", List.of()));
                try { yield json(200, Map.of("enabled", true, "briefings", briefingStore.list())); }
                catch (IOException e) { throw new Refusal(500, "could not read saved briefings"); }
            }
            case "POST /api/briefings" -> {
                if (briefingStore == null) throw new Refusal(409, "saved briefings are disabled");
                String name = text(q, "name", BriefingStore.MAX_NAME_CHARS);
                String purpose = q.getOrDefault("purpose", "");
                if (purpose.length() > Workspace.MAX_PURPOSE_CHARS) throw new Refusal(400, "purpose too long");
                long budget = longParam(q, "budget", 300, 1, 10_000_000);
                String model = q.getOrDefault("model", "claude");
                boolean askSafely = flag(q, "askSafely", false);
                try { yield json(201, briefingStore.save(name, purpose, budget, model, askSafely)); }
                catch (IllegalArgumentException e) { throw new Refusal(400, e.getMessage()); }
                catch (IOException e) { throw new Refusal(500, e.getMessage()); }
            }
            case "DELETE /api/briefings" -> {
                if (briefingStore == null) throw new Refusal(409, "saved briefings are disabled");
                String name = text(q, "name", BriefingStore.MAX_NAME_CHARS);
                try {
                    boolean deleted = briefingStore.delete(name);
                    yield json(200, Map.of("deleted", deleted, "briefings", briefingStore.list()));
                } catch (IOException e) {
                    throw new Refusal(500, "could not delete briefing");
                }
            }
            case "GET /api/drift" -> {
                double minJ = doubleParam(q, "minJaccard", DriftRadar.DEFAULT_MIN_JACCARD, 0.2, 1.0);
                Workspace.DriftReport dr = workspace.drift(minJ);
                List<Workspace.DocInfo> docs = workspace.state().docs();
                List<String> suggestions = new ArrayList<>(dr.pairs().size());
                for (DriftRadar.Pair pair : dr.pairs()) {
                    String nameA = pair.docA() >= 0 && pair.docA() < docs.size() ? docs.get(pair.docA()).name() : "";
                    String nameB = pair.docB() >= 0 && pair.docB() < docs.size() ? docs.get(pair.docB()).name() : "";
                    suggestions.add(DriftRadar.suggestNewer(nameA, pair.docA(), nameB, pair.docB()));
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("pairs", dr.pairs());
                out.put("conflicts", dr.conflicts());
                out.put("nearDuplicates", dr.nearDuplicates());
                out.put("suggestions", suggestions);
                out.put("ms", dr.ms());
                yield json(200, out);
            }
            case "POST /api/drift/resolve" -> {
                int docA = intParam(q, "docA", -1, 0, Workspace.MAX_DOCUMENTS);
                int paraA = intParam(q, "paraA", -1, 0, 10_000_000);
                int docB = intParam(q, "docB", -1, 0, Workspace.MAX_DOCUMENTS);
                int paraB = intParam(q, "paraB", -1, 0, 10_000_000);
                String choice = text(q, "choice", 8);
                if (!Set.of("keepA", "keepB", "none").contains(choice)) {
                    throw new Refusal(400, "choice must be keepA, keepB or none");
                }
                boolean resolved = workspace.resolveDrift(docA, paraA, docB, paraB, choice);
                if (!resolved) throw new Refusal(404, "no such paragraph");
                yield json(200, Map.of("resolved", true, "state", workspace.state()));
            }
            case "GET /api/secrets" -> json(200, Map.of("secrets", workspace.secretLocations(), "sealedCount", workspace.sealedCount()));
            case "GET /api/conflicts" -> {
                // Each conflict carries which side looks newer (v2 over v1, "final" over "draft"),
                // the same guess Drafts & versions makes, so the page can offer "keep the newer".
                List<NumericConflict.Conflict> conflicts = workspace.numericConflicts();
                List<String> suggestions = new ArrayList<>(conflicts.size());
                for (NumericConflict.Conflict c : conflicts) {
                    suggestions.add(DriftRadar.suggestNewer(c.a().docName(), c.a().doc(), c.b().docName(), c.b().doc()));
                }
                yield json(200, Map.of("conflicts", conflicts, "suggestions", suggestions));
            }
            case "POST /api/unseal" -> {
                String reply = utf8Body(ex, AnswerCheck.MAX_REPLY_CHARS * 4);
                if (reply.length() > AnswerCheck.MAX_REPLY_CHARS) {
                    throw new Refusal(413, "reply is longer than " + AnswerCheck.MAX_REPLY_CHARS + " characters");
                }
                yield json(200, workspace.unsealText(reply));
            }
            case "GET /api/time-machine" -> {
                CompileReport cur = compile(q);
                String prev = lastSharedText;
                String now = workspace.formatBriefing(cur, ModelProfile.Format.MARKDOWN, false);
                yield json(200, Map.of("hadPrevious", !prev.isEmpty(),
                        "segments", prev.isEmpty() ? List.of() : Diff.words(prev, now, 20_000)));
            }
            case "POST /api/session/save" -> {
                String p = q.getOrDefault("purpose", "");
                if (p.length() > Workspace.MAX_PURPOSE_CHARS) throw new Refusal(400, "purpose too long");
                long b = longParam(q, "budget", 300, 1, 10_000_000);
                savedPurpose = p;
                savedBudget = b;
                if (sessionStore != null) {
                    try { sessionStore.save(workspace.snapshot(p, b)); }
                    catch (IOException e) { throw new Refusal(500, "could not save session"); }
                }
                yield json(200, Map.of("saved", sessionStore != null && sessionStore.exists()));
            }
            case "POST /api/session/forget" -> {
                savedPurpose = "";
                savedBudget = 300;
                lastSharedText = "";
                workspace.clear();
                boolean deleted = false;
                if (sessionStore != null) {
                    try { deleted = sessionStore.forget(); }
                    catch (IOException e) { throw new Refusal(500, "could not delete session"); }
                }
                yield json(200, Map.of("forgotten", deleted, "state", workspace.state()));
            }
            case "GET /api/big-corpus" -> {
                if (bigCorpusRoot == null) yield json(200, Map.of("connected", false));
                BigCorpus.Stats bs = lastBigStats;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("connected", true);
                out.put("name", bigCorpusRoot.getFileName() == null ? bigCorpusRoot.toString() : bigCorpusRoot.getFileName().toString());
                out.put("scannedFiles", bs == null ? 0 : bs.scannedFiles());
                out.put("scannedBytes", bs == null ? 0L : bs.scannedBytes());
                out.put("loadedFiles", bs == null ? 0 : bs.loadedFiles());
                out.put("scanMs", bs == null ? 0.0 : bs.scanMs());
                out.put("query", lastBigQuery);
                yield json(200, out);
            }
            case "POST /api/big-corpus/scan" -> {
                if (bigCorpusRoot == null) throw new Refusal(400, "no --big archive is connected");
                String query = q.getOrDefault("q", "").strip();
                if (query.length() > MAX_QUERY_CHARS) throw new Refusal(400, "query too long");
                BigCorpus.Stats bs;
                synchronized (bigScanLock) {
                    workspace.clear();
                    try {
                        bs = BigCorpus.loadSmart(workspace, List.of(bigCorpusRoot), query, 48, 8L << 20);
                    } catch (IOException e) {
                        throw new Refusal(500, "could not scan archive");
                    }
                    lastBigStats = bs;
                    lastBigQuery = query;
                    savedPurpose = query;
                }
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("scannedFiles", bs.scannedFiles());
                out.put("scannedBytes", bs.scannedBytes());
                out.put("loadedFiles", bs.loadedFiles());
                out.put("scanMs", bs.scanMs());
                out.put("query", query);
                out.put("state", workspace.state());
                yield json(200, out);
            }
            case "POST /api/fetch-url" -> {
                String rawUrl = q.getOrDefault("url", "").strip();
                if (rawUrl.isEmpty()) throw new Refusal(400, "url is required");
                try {
                    RemoteFetch.Fetched fetched = RemoteFetch.fetch(rawUrl);
                    Workspace.DocInfo info = workspace.add(fetched.fileName(), fetched.bytes());
                    Map<String, Object> out = new LinkedHashMap<>();
                    out.put("doc", info);
                    out.put("finalUrl", fetched.finalUrl());
                    out.put("bytes", fetched.bytes().length);
                    yield json(201, out);
                } catch (IllegalArgumentException e) {
                    throw new Refusal(400, e.getMessage());
                } catch (Document.InvalidText e) {
                    throw new Refusal(400, e.getMessage());
                } catch (Converter.Unsupported e) {
                    throw new Refusal(415, "can't read this file: " + e.getMessage());
                } catch (Workspace.LimitExceeded e) {
                    throw new Refusal(413, e.getMessage());
                } catch (IOException e) {
                    throw new Refusal(502, "could not fetch URL: " + e.getMessage());
                }
            }
            case "GET /api/vault" -> json(200, vault == null ? Map.of("connected", false) : Map.of("connected", true, "status", vault.status()));
            case "POST /api/vault/sync" -> {
                yield json(200, Map.of("changes", connected().sync(), "status", connected().status()));
            }
            case "POST /api/vault/save" -> {
                CompileReport report = compile(q);
                String ticket = utf8Body(ex, 4096).strip();
                try {
                    yield json(200, Map.of("path", connected().save(report, ticket.isEmpty() ? null : ticket, workspace.state())));
                } catch (IOException e) {
                    throw new Refusal(409, e.getMessage());
                }
            }
            case "POST /api/vault/apply" -> {
                try {
                    yield json(200, connected().apply(intParam(q, "id", -1, 0, Workspace.MAX_DOCUMENTS)));
                } catch (IOException e) {
                    throw new Refusal(409, e.getMessage());
                }
            }
            default -> throw API_PATHS.contains(path)
                    ? new Refusal(405, "method not allowed") : new Refusal(404, "not found");
        };
    }

    private Vault connected() {
        if (vault == null) throw new Refusal(409, "no vault connected: start Water with ./run.sh --vault <folder>");
        return vault;
    }

    /** A request body of at most {@code max} bytes, as strict UTF-8. */
    private static String utf8Body(HttpExchange ex, int max) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(max + 1);
        if (body.length > max) throw new Refusal(413, "request body too large");
        try {
            return java.nio.charset.StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                    .decode(java.nio.ByteBuffer.wrap(body)).toString();
        } catch (java.nio.charset.CharacterCodingException e) {
            throw new Refusal(400, "not valid UTF-8 text");
        }
    }

    private Response upload(HttpExchange ex, Map<String, String> q) throws IOException {
        int max = Converter.MAX_SOURCE_BYTES;          // a PDF may be larger than the text inside it
        String declared = ex.getRequestHeaders().getFirst("Content-Length");
        if (declared != null && (declared.length() > 9 || !declared.chars().allMatch(Character::isDigit)
                || Integer.parseInt(declared) > max)) throw new Refusal(413, "document too large");
        // With no Content-Length (a streamed body) we still never hold more than limit + 1 bytes,
        // and that one extra byte is how the workspace can tell the document is over the limit.
        byte[] body = ex.getRequestBody().readNBytes(max + 1);
        if (body.length == 0) throw new Refusal(400, "empty document");
        if (body.length > max) throw new Refusal(413, "document too large");
        try {
            return json(201, workspace.add(q.get("name"), body));
        } catch (Document.InvalidText e) {
            throw new Refusal(400, e.getMessage());
        } catch (Converter.Unsupported e) {
            throw new Refusal(415, "can't read this file: " + e.getMessage());
        } catch (Workspace.LimitExceeded e) {
            throw new Refusal(413, e.getMessage());
        }
    }

    private CompileReport compile(Map<String, String> q) {
        String purpose = q.getOrDefault("purpose", "");
        if (purpose.length() > Workspace.MAX_PURPOSE_CHARS) throw new Refusal(400, "purpose is longer than " + Workspace.MAX_PURPOSE_CHARS + " characters");
        return workspace.compile(longParam(q, "budget", 2000, 1, 10_000_000), minTokens(q), redundancy(q),
                purpose, flag(q, "secrets", false), flag(q, "expand", true), flag(q, "detail", false));
    }

    private Response compileV2(Map<String, String> q) {
        String purpose = q.getOrDefault("purpose", "");
        if (purpose.length() > Workspace.MAX_PURPOSE_CHARS) throw new Refusal(400, "purpose is longer than " + Workspace.MAX_PURPOSE_CHARS + " characters");
        long budgetTokens = longParam(q, "budget", 0, 0, 10_000_000);
        ModelProfile.Family fam = ModelProfile.parseFamily(q.get("model"));
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        double lambda = doubleParam(q, "lambda", 0.65, 0.0, 1.0);
        Optimizer.TopicWeighting tw = "df".equalsIgnoreCase(q.get("weighting")) ? Optimizer.TopicWeighting.DF : Optimizer.TopicWeighting.IDF;
        var opts = new Workspace.CompileOptions(budgetTokens, minTokens(q), redundancy(q), purpose,
                flag(q, "secrets", false), flag(q, "expand", true), flag(q, "detail", false),
                lambda, tw, profile, flag(q, "precise", false));
        Workspace.CompileV2Report r = workspace.compileV2(opts);
        if (!purpose.isBlank() && r.base().picks().isEmpty()) {
            r = workspace.compileV2(opts, Workspace.Phase6Options.semanticLocal());
        }
        Map<String, Object> fits = new LinkedHashMap<>();
        for (ModelProfile p : ModelProfile.defaults()) fits.put(p.id(), p.fits(r.usedTokens()));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("report", r);
        out.put("fits", fits);
        out.put("formatted", workspace.formatBriefing(r.base(), profile.format()));
        return json(200, out);
    }

    private static double doubleParam(Map<String, String> q, String key, double fallback, double lo, double hi) {
        String raw = q.get(key);
        if (raw == null) return fallback;
        try {
            double v = Double.parseDouble(raw);
            if (Double.isFinite(v) && v >= lo && v <= hi) return v;
        } catch (NumberFormatException ignored) { }
        throw new Refusal(400, key + " must be a number from " + lo + " to " + hi);
    }

    /**
     * Compiles, then issues a signed ticket for exactly that text. This is the one request that
     * can write to disk: the first share creates the signing key.
     */
    private Response share(Map<String, String> q) {
        boolean sealMode = flag(q, "seal", false);
        CompileReport report = sealMode ? compileForSeal(q) : compile(q);
        if (report.picks().isEmpty()) throw new Refusal(400, "nothing to share: no paragraph fits these settings");
        Signer key;
        try {
            synchronized (this) {
                if (signer == null) signer = Signer.at(keyFile);
                key = signer;
            }
        } catch (IOException e) {
            throw new Refusal(500, e.getMessage());        // names the key file and the fix; nothing secret
        }
        boolean labeled = flag(q, "labeled", false);
        boolean askSafely = flag(q, "askSafely", false);
        ModelProfile.Format fmt = "xml".equalsIgnoreCase(q.get("format")) ? ModelProfile.Format.XML : ModelProfile.Format.MARKDOWN;
        String sharedText = labeled ? workspace.formatBriefing(report, fmt, askSafely) : report.text();
        int sealedSecrets = 0, sealedPersonal = 0;
        if (sealMode) {
            Pseudonymizer.Sealed sealed = workspace.sealText(sharedText, true);
            sharedText = sealed.text();
            sealedSecrets = sealed.secretsSealed();
            sealedPersonal = sealed.personalSealed();
            report = sealReport(report);
        }
        lastSharedText = workspace.formatBriefing(report, ModelProfile.Format.MARKDOWN, false);
        String sourceDigest = Ticket.sha256(String.join("\n", report.sources().stream().map(Workspace.SourceUse::sha256).sorted().toList()));
        Ticket ticket = new Ticket(System.currentTimeMillis() / 1000, Ticket.sha256(Ticket.canonical(sharedText)),
                sourceDigest, report.used(), report.picks().size(), report.sources().size());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ticket", ticket.seal(key));
        out.put("signer", key.fingerprint());
        out.put("issuedAt", ticket.issuedAt());
        out.put("textSha256", ticket.textSha256());
        out.put("text", sharedText);
        out.put("sealedSecrets", sealedSecrets);
        out.put("sealedPersonal", sealedPersonal);
        out.put("report", report);
        return json(200, out);
    }

    private CompileReport compileForSeal(Map<String, String> q) {
        String purpose = q.getOrDefault("purpose", "");
        if (purpose.length() > Workspace.MAX_PURPOSE_CHARS) throw new Refusal(400, "purpose is longer than " + Workspace.MAX_PURPOSE_CHARS + " characters");
        return workspace.compile(longParam(q, "budget", 2000, 1, 10_000_000), minTokens(q), redundancy(q),
                purpose, true, flag(q, "expand", true), flag(q, "detail", false));
    }

    /** Replaces detected secrets/emails in report text & picks with session placeholders so seal responses leak nothing. */
    private CompileReport sealReport(CompileReport r) {
        List<Workspace.Pick> sealedPicks = new ArrayList<>(r.picks().size());
        for (Workspace.Pick p : r.picks()) {
            String st = workspace.sealText(p.text(), true).text();
            sealedPicks.add(new Workspace.Pick(p.rank(), p.doc(), p.paragraph(), p.start(), p.end(),
                    p.tokens(), p.gain(), p.matched(), p.also(), p.score(), st, p.mark(), p.changed()));
        }
        String sealedRaw = workspace.sealText(r.text(), true).text();
        return new CompileReport(r.purpose(), r.purposeTopics(), r.purposeMissing(), r.related(), r.themes(),
                r.budget(), r.used(), r.coveredWeight(), r.totalWeight(), r.candidates(), r.unpicked(), r.guarantee(),
                List.copyOf(sealedPicks), r.sources(), sealedRaw, r.tokensOriginal(), r.tokensClean(),
                r.exactDuplicates(), r.mostlyRepeated(), r.lockedDocuments(), r.heldBack(), r.secretsIncluded(),
                r.personal(), r.engine(), r.fates(), r.sandbox(), r.ms());
    }

    /** Body: an AI reply to verify against the workspace's files (quotes + [file ¶n] citations). */
    private Response checkAnswer(HttpExchange ex) throws IOException {
        String reply = utf8Body(ex, AnswerCheck.MAX_REPLY_CHARS * 4);
        if (reply.length() > AnswerCheck.MAX_REPLY_CHARS) {
            throw new Refusal(413, "reply is longer than " + AnswerCheck.MAX_REPLY_CHARS + " characters");
        }
        return json(200, workspace.checkAnswer(reply));
    }

    /** Body: the sealed ticket on the first line, then the text to check it against. */
    private Response check(HttpExchange ex) throws IOException {
        byte[] body = ex.getRequestBody().readNBytes(Workspace.MAX_DOCUMENT_BYTES + 2048);
        String all = new String(body, StandardCharsets.UTF_8).stripLeading();
        int lineEnd = all.indexOf('\n');
        String sealed = lineEnd < 0 ? all : all.substring(0, lineEnd);
        String text = lineEnd < 0 ? "" : all.substring(lineEnd + 1);
        return json(200, Ticket.check(sealed.strip(), text));
    }

    private Response asset(String path) throws IOException {
        String[] asset = ASSETS.get(path);
        if (asset == null) throw new Refusal(404, "not found");
        try (InputStream in = Server.class.getResourceAsStream("/web/" + asset[0])) {
            if (in == null) throw new Refusal(404, "not found");
            byte[] body = in.readAllBytes();
            if (path.equals("/")) {       // hand the session token to our own page, and only to it
                body = new String(body, StandardCharsets.UTF_8).replace("{{token}}", token()).getBytes(StandardCharsets.UTF_8);
            }
            return new Response(200, asset[1], body);
        }
    }

    private static Response json(int status, Object value) {
        return new Response(status, "application/json; charset=utf-8", Json.write(value).getBytes(StandardCharsets.UTF_8));
    }

    // ---- parameters: every one is bounded ------------------------------------------------

    private static int minTokens(Map<String, String> q) { return intParam(q, "min", 30, 2, 10_000); }

    private static double redundancy(Map<String, String> q) {
        String raw = q.get("redundancy");
        if (raw == null) return 0.5;
        try {
            double v = Double.parseDouble(raw);
            if (v >= 0.05 && v <= 1.0) return v;
        } catch (NumberFormatException ignored) { }
        throw new Refusal(400, "redundancy must be a number from 0.05 to 1");
    }

    /** true or false. With no fallback the parameter is required. */
    private static boolean flag(Map<String, String> q, String key, Boolean fallback) {
        String raw = q.get(key);
        if (raw == null && fallback != null) return fallback;
        if ("true".equals(raw)) return true;
        if ("false".equals(raw)) return false;
        throw new Refusal(400, key + " must be true or false");
    }

    private static int intParam(Map<String, String> q, String key, int fallback, int lo, int hi) {
        return (int) longParam(q, key, fallback, lo, hi);
    }

    private static long longParam(Map<String, String> q, String key, long fallback, long lo, long hi) {
        String raw = q.get(key);
        if (raw == null && fallback >= lo) return fallback;
        try {
            long v = Long.parseLong(raw == null ? "" : raw);
            if (v >= lo && v <= hi) return v;
        } catch (NumberFormatException ignored) { }
        throw new Refusal(400, key + " must be a whole number from " + lo + " to " + hi);
    }

    private static String text(Map<String, String> q, String key, int maxChars) {
        String v = q.get(key);
        if (v == null) throw new Refusal(400, key + " is required");
        if (v.length() > maxChars) throw new Refusal(400, key + " is longer than " + maxChars + " characters");
        return v;
    }

    private static Map<String, String> query(String raw) {
        Map<String, String> out = new HashMap<>();
        if (raw == null || raw.isEmpty()) return out;
        if (raw.length() > 4096) throw new Refusal(414, "query too long");
        try {
            for (String pair : raw.split("&")) {
                int eq = pair.indexOf('=');
                String key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                String value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                out.put(key, value);
            }
        } catch (IllegalArgumentException e) {
            throw new Refusal(400, "malformed query string");
        }
        return out;
    }
}
