package water.mcp;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import water.BigCorpus;
import water.BriefingStore;
import water.Workspace;
import water.api.Json;
import water.clean.DriftRadar;
import water.clean.NumericConflict;
import water.compile.AnswerCheck;
import water.compile.Dossier;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.compile.Placement;
import water.ingest.RemoteFetch;
import water.seal.Ticket;

/**
 * Zero-dependency stdio Model Context Protocol (MCP) server speaking JSON-RPC 2.0.
 *
 * <p>Exposes 10 deterministic, strictly size-bounded tools with read-only / open-world annotations,
 * 4 native MCP Prompts ({@code ask-library}, {@code evidence-dossier}, {@code audit-conflicts},
 * {@code verify-reply}), and 2 live MCP Resources ({@code water://corpus/toc},
 * {@code water://corpus/conflicts}) over the same {@link Workspace} engine used by the CLI,
 * Claude Code hooks, and web workbench.
 */
public final class McpServer {

    public static final String PROTOCOL_VERSION = "2024-11-05";
    public static final int MAX_REQUEST_BYTES = 1 << 20;
    public static final int MAX_TOOL_OUTPUT_CHARS = 24_000;

    private static final String SERVER_INSTRUCTIONS =
            "water is a local, deterministic context compiler and citation verifier. "
            + "Call inspect_corpus or list_conflicts before reading large libraries, "
            + "fetch only needed passages via get_paragraphs or compile_dossier, "
            + "pull public https:// docs locally via fetch_url, cite every claim as [file \u00B6n], "
            + "and verify draft replies with check_answer before answering.";

    private static final Pattern REF_PATTERN = Pattern.compile(
            "^\\[?([^\\[\\]]+?)(?:,\\s*|\\s+)(?:\\u00B6|para\\.?\\s*|p\\.?\\s*|#)(\\d{1,6})\\]?$");

    private final Workspace workspace;
    private final BriefingStore briefingStore;
    private final List<Path> bigRoots;
    private final BigCorpus.Stats bigStats;

    public McpServer(Workspace workspace, BriefingStore briefingStore) {
        this(workspace, briefingStore, List.of(), null);
    }

    public McpServer(Workspace workspace, BriefingStore briefingStore,
                     List<Path> bigRoots, BigCorpus.Stats bigStats) {
        this.workspace = workspace;
        this.briefingStore = briefingStore;
        this.bigRoots = bigRoots == null ? List.of() : List.copyOf(bigRoots);
        this.bigStats = bigStats;
    }

    /** Runs the newline-delimited JSON-RPC 2.0 loop until EOF on {@code in}. */
    public void serve(BufferedReader in, PrintWriter out) throws IOException {
        String line;
        while ((line = in.readLine()) != null) {
            String trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            String response = handleLine(trimmed);
            if (response != null) {
                out.println(response);
                out.flush();
            }
        }
    }

    /** Processes one JSON-RPC 2.0 request line, or returns null for notifications (no {@code id}). */
    public String handleLine(String line) {
        Object id = null;
        try {
            Map<String, Object> req = Json.asObject(Json.parse(line, 16, MAX_REQUEST_BYTES));
            id = req.get("id");
            boolean isNotification = !req.containsKey("id");
            String method = Json.asString(req.get("method"), "");
            if (method.isEmpty()) return error(id, -32600, "missing method");

            Map<String, Object> params = req.get("params") instanceof Map<?, ?>
                    ? Json.asObject(req.get("params")) : Map.of();

            if (isNotification || method.startsWith("notifications/")) return null;

            Object result = switch (method) {
                case "initialize" -> initializeResult();
                case "ping" -> Map.of();
                case "tools/list" -> Map.of("tools", toolSchemas());
                case "tools/call" -> callTool(params);
                case "prompts/list" -> Map.of("prompts", promptSchemas());
                case "prompts/get" -> getPrompt(params);
                case "resources/list" -> Map.of("resources", resourceSchemas());
                case "resources/read" -> readResource(params);
                default -> null;
            };
            if (result == null) return error(id, -32601, "unknown method: " + method);
            return ok(id, result);
        } catch (Json.ParseException e) {
            return error(id, -32700, "parse error: " + e.getMessage());
        } catch (IllegalArgumentException e) {
            return error(id, -32602, e.getMessage());
        } catch (Exception e) {
            return error(id, -32603, "internal error");
        }
    }

    private Map<String, Object> initializeResult() {
        Map<String, Object> caps = new LinkedHashMap<>();
        caps.put("tools", Map.of());
        caps.put("prompts", Map.of());
        caps.put("resources", Map.of());
        Map<String, Object> info = Map.of("name", "waterj", "version", "2.0.0");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("protocolVersion", PROTOCOL_VERSION);
        out.put("capabilities", caps);
        out.put("serverInfo", info);
        out.put("instructions", SERVER_INSTRUCTIONS);
        return out;
    }

    private Map<String, Object> callTool(Map<String, Object> params) throws IOException {
        String name = Json.asString(params.get("name"), "");
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?>
                ? Json.asObject(params.get("arguments")) : Map.of();
        return switch (name) {
            case "inspect_corpus" -> textResult(inspectCorpus(), false);
            case "list_conflicts" -> textResult(listConflicts(), false);
            case "get_paragraphs" -> textResult(getParagraphs(args), false);
            case "search_phrase" -> textResult(searchPhrase(args), false);
            case "check_answer" -> textResult(checkAnswer(args), false);
            case "list_briefings" -> textResult(listBriefings(), false);
            case "compile_briefing" -> textResult(compileBriefing(args), false);
            case "compile_dossier" -> textResult(compileDossier(args), false);
            case "fetch_url" -> fetchUrlTool(args);
            case "verify_ticket" -> textResult(verifyTicket(args), false);
            default -> textResult("Unknown tool: " + name, true);
        };
    }

    /** ~150-token deterministic table of contents of the loaded corpus. */
    public String inspectCorpus() {
        Workspace.State state = workspace.state();
        Workspace.CompileReport scan = workspace.compile(10_000_000, 30, 0.5, "", false);
        Workspace.DriftReport drift = workspace.drift();
        StringBuilder sb = new StringBuilder();
        if (bigStats != null && bigStats.streamed()) {
            sb.append(String.format(Locale.US, "Archive: %,d files (%.1f MB) streamed locally -> %d active candidate files.\n",
                    bigStats.scannedFiles(), bigStats.scannedBytes() / (1024.0 * 1024.0), state.docs().size()));
        }
        sb.append("Corpus: ").append(state.docs().size()).append(" file(s), ")
                .append(state.paragraphs()).append(" paragraphs, ")
                .append(state.tokens()).append(" words.\n");
        if (!scan.themes().isEmpty()) {
            sb.append("Themes: ");
            for (int i = 0; i < scan.themes().size(); i++) {
                if (i > 0) sb.append(", ");
                Workspace.Theme t = scan.themes().get(i);
                sb.append(t.word()).append(" (").append(t.paragraphs()).append(')');
            }
            sb.append('\n');
        }
        sb.append("Cleaning: ").append(scan.exactDuplicates()).append(" exact duplicate(s), ")
                .append(scan.mostlyRepeated()).append(" repeated, ")
                .append(drift.conflicts()).append(" conflicting draft(s), ")
                .append(workspace.numericConflicts().size()).append(" numeric conflict(s), ")
                .append(scan.heldBack()).append(" paragraph(s) held back for secrets.\n");
        long hiddenWarnings = state.docs().stream().flatMap(d -> d.notes().stream())
                .filter(n -> n.startsWith("Hidden-text warning")).count();
        if (hiddenWarnings > 0) {
            sb.append("Hidden-text firewall: ").append(hiddenWarnings).append(" advisory warning(s).\n");
        }
        sb.append("Files:\n");
        int limit = Math.min(state.docs().size(), 40);
        for (int i = 0; i < limit; i++) {
            Workspace.DocInfo d = state.docs().get(i);
            sb.append("- ").append(d.name()).append(" (").append(d.paragraphs()).append(" para, ")
                    .append(d.tokens()).append(" words");
            if (d.locked()) sb.append(", LOCKED");
            if (d.secrets() > 0) sb.append(", ").append(d.secrets()).append(" secret(s) held back");
            sb.append(")\n");
        }
        if (state.docs().size() > limit) {
            sb.append("... and ").append(state.docs().size() - limit).append(" more file(s).\n");
        }
        return bound(sb.toString());
    }

    /** Detailed audit of clashing numbers, conflicting drafts, secret locations (never values), and hidden text. */
    public String listConflicts() {
        Workspace.State state = workspace.state();
        List<Workspace.DocInfo> docs = state.docs();
        List<NumericConflict.Conflict> nums = workspace.numericConflicts();
        Workspace.DriftReport drift = workspace.drift();
        List<Workspace.SecretHint> secrets = workspace.secretLocations();

        StringBuilder sb = new StringBuilder();
        sb.append("# Corpus Risks & Conflicts\n\n");

        sb.append("## Numbers that disagree (").append(nums.size()).append(")\n");
        if (nums.isEmpty()) {
            sb.append("- None found.\n");
        } else {
            for (NumericConflict.Conflict c : nums) {
                String aRef = AnswerCheck.shortName(c.a().docName()) + " \u00B6" + (c.a().paragraph() + 1);
                String bRef = AnswerCheck.shortName(c.b().docName()) + " \u00B6" + (c.b().paragraph() + 1);
                String newer = DriftRadar.suggestNewer(c.a().docName(), c.a().doc(), c.b().docName(), c.b().doc())
                        .equals("keepA") ? aRef : bRef;
                sb.append("- **").append(c.subject()).append("**: `[")
                        .append(aRef).append("]` = ").append(formatAmount(c.a().value(), c.unit()))
                        .append(" vs `[").append(bRef).append("]` = ").append(formatAmount(c.b().value(), c.unit()))
                        .append(" (newer: `").append(newer).append("`)\n");
            }
        }

        List<DriftRadar.Pair> conflicts = drift.pairs().stream()
                .filter(p -> p.kind() == DriftRadar.Kind.CONFLICT && p.docA() != p.docB())
                .limit(20)
                .toList();
        sb.append("\n## Conflicting drafts (").append(conflicts.size()).append(")\n");
        if (conflicts.isEmpty()) {
            sb.append("- None found.\n");
        } else {
            for (DriftRadar.Pair p : conflicts) {
                String nA = p.docA() >= 0 && p.docA() < docs.size() ? AnswerCheck.shortName(docs.get(p.docA()).name()) : "doc";
                String nB = p.docB() >= 0 && p.docB() < docs.size() ? AnswerCheck.shortName(docs.get(p.docB()).name()) : "doc";
                sb.append("- `[").append(nA).append(" \u00B6").append(p.paraA() + 1).append("]` vs `[")
                        .append(nB).append(" \u00B6").append(p.paraB() + 1).append("]` — ")
                        .append(Math.round(p.jaccard() * 100)).append("% similar, ")
                        .append(p.changedWords()).append(" word(s) differ\n");
            }
        }

        sb.append("\n## Secrets held back (").append(secrets.size()).append(" — values never exposed)\n");
        if (secrets.isEmpty()) {
            sb.append("- None found.\n");
        } else {
            for (Workspace.SecretHint s : secrets) {
                sb.append("- ").append(s.kind()).append(" in `")
                        .append(AnswerCheck.shortName(s.docName())).append(":").append(s.line()).append("`\n");
            }
        }

        List<String> hidden = new ArrayList<>();
        for (Workspace.DocInfo d : docs) {
            for (String note : d.notes()) {
                if (note.startsWith("Hidden-text warning")) {
                    hidden.add("`" + AnswerCheck.shortName(d.name()) + "`: " + note);
                }
            }
        }
        sb.append("\n## Hidden text warnings (").append(hidden.size()).append(")\n");
        if (hidden.isEmpty()) {
            sb.append("- None found.\n");
        } else {
            for (String h : hidden) sb.append("- ").append(h).append('\n');
        }
        return bound(sb.toString());
    }

    /** Fetches exact paragraphs by {@code [file ¶n]} labels OR compiles for {@code question} within {@code budget}. */
    public String getParagraphs(Map<String, Object> args) throws IOException {
        Object refsObj = args.get("refs");
        if (refsObj instanceof List<?> refs && !refs.isEmpty()) {
            return fetchByRefs(refs);
        }
        String question = Json.asString(args.get("question"), "");
        long budget = Math.max(0, Math.min(100_000, Json.asLong(args.get("budget"), 1500)));
        String fmtStr = Json.asString(args.get("format"), "md");
        ModelProfile.Format fmt = "xml".equalsIgnoreCase(fmtStr) ? ModelProfile.Format.XML : ModelProfile.Format.MARKDOWN;
        boolean askSafely = Json.asBoolean(args.get("askSafely"), false);
        ModelProfile profile = ModelProfile.of(fmt == ModelProfile.Format.XML ? ModelProfile.Family.CLAUDE : ModelProfile.Family.GPT);
        Workspace target = workspaceForQuestion(question);
        var opts = new Workspace.CompileOptions(budget, 30, 0.5, question, false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, profile, false);
        Workspace.CompileV2Report compiled = target.compileV2(opts);
        if (compiled.base().picks().isEmpty()) return "No matching paragraphs found.";
        return bound(target.formatBriefing(compiled.base(), fmt, askSafely));
    }

    private Workspace workspaceForQuestion(String question) throws IOException {
        if (bigStats != null && bigStats.streamed() && !bigRoots.isEmpty() && question != null && !question.isBlank()) {
            Workspace focused = new Workspace();
            BigCorpus.loadSmart(focused, bigRoots, question, 48, 8L << 20);
            if (!focused.state().docs().isEmpty()) return focused;
        }
        return workspace;
    }

    private String fetchByRefs(List<?> refs) {
        List<Workspace.DocInfo> docs = workspace.state().docs();
        StringBuilder out = new StringBuilder();
        int count = 0;
        for (Object item : refs) {
            if (!(item instanceof String raw) || count >= 30) continue;
            Matcher m = REF_PATTERN.matcher(raw.strip());
            if (!m.matches()) {
                out.append("Invalid ref (use 'file ¶n'): ").append(raw).append('\n');
                continue;
            }
            String fileRef = m.group(1).strip();
            int paraOneBased = Integer.parseInt(m.group(2));
            int docId = findDoc(fileRef, docs);
            if (docId < 0) { out.append("Not found: ").append(raw).append('\n'); continue; }
            Workspace.DocInfo info = docs.get(docId);
            if (info.locked()) { out.append("Locked: ").append(info.name()).append('\n'); continue; }
            Workspace.CleanReport clean = workspace.clean(30, 0.5, 0, 0);
            Workspace.DocClean dc = clean.docs().stream().filter(d -> d.id() == docId).findFirst().orElse(null);
            int pIdx = paraOneBased - 1;
            if (dc == null || pIdx < 0 || pIdx >= dc.paragraphs().size()) {
                out.append("Out of range: ").append(raw).append('\n');
                continue;
            }
            Workspace.ParagraphInfo pi = dc.paragraphs().get(pIdx);
            if (pi.secrets() > 0) {
                out.append('[').append(AnswerCheck.shortName(info.name())).append(" \u00B6").append(paraOneBased)
                        .append("] (held back: contains detected credential)\n");
                continue;
            }
            String docText = workspace.text(docId);
            if (out.length() > 0) out.append("\n\n");
            out.append('[').append(AnswerCheck.shortName(info.name())).append(" \u00B6").append(paraOneBased).append("] ")
                    .append(docText, pi.start(), pi.end());
            count++;
        }
        return bound(out.isEmpty() ? "No paragraphs fetched." : out.toString());
    }

    private String searchPhrase(Map<String, Object> args) {
        String query = Json.asString(args.get("query"), "");
        if (query.isBlank()) throw new IllegalArgumentException("query is required");
        int limit = (int) Math.max(1, Math.min(50, Json.asLong(args.get("limit"), 15)));
        Workspace.SearchReport sr = workspace.search(query, limit);
        List<Workspace.DocInfo> docs = workspace.state().docs();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", sr.query());
        out.put("count", sr.count());
        List<Map<String, Object>> hits = new ArrayList<>();
        for (Workspace.Hit h : sr.hits()) {
            String name = h.doc() >= 0 && h.doc() < docs.size() ? docs.get(h.doc()).name() : "doc";
            hits.add(Map.of("file", name, "snippet", h.before() + h.match() + h.after()));
        }
        out.put("hits", hits);
        return bound(Json.write(out));
    }

    private String checkAnswer(Map<String, Object> args) {
        String reply = Json.asString(args.get("reply"), "");
        if (reply.isBlank()) throw new IllegalArgumentException("reply is required");
        AnswerCheck.Report report = workspace.checkAnswer(reply);
        return bound(Json.write(report));
    }

    private String listBriefings() throws IOException {
        if (briefingStore == null) return Json.write(List.of());
        return bound(Json.write(briefingStore.list()));
    }

    private String compileBriefing(Map<String, Object> args) throws IOException {
        if (briefingStore == null) throw new IllegalArgumentException("briefing storage is not configured");
        String name = Json.asString(args.get("name"), "");
        BriefingStore.Briefing b = briefingStore.load(name);
        if (b == null) throw new IllegalArgumentException("no saved briefing named: " + name);
        ModelProfile.Family fam = ModelProfile.parseFamily(b.model());
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        var opts = new Workspace.CompileOptions(b.budget(), 30, 0.5, b.purpose(), false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, profile, false);
        Workspace.CompileV2Report compiled = workspace.compileV2(opts);
        if (compiled.base().picks().isEmpty()) return "No paragraphs matched saved briefing \"" + b.name() + "\".";
        return bound(workspace.formatBriefing(compiled.base(), profile.format(), b.askSafely()));
    }

    /** Generates a strict structured Evidence Dossier (claims, bounds, conflicts, Merkle root, evidence). */
    public String compileDossier(Map<String, Object> args) throws IOException {
        String question = Json.asString(args.get("question"), "");
        long budget = Math.max(0, Math.min(100_000, Json.asLong(args.get("budget"), 1500)));
        String fmt = Json.asString(args.get("format"), "md");
        boolean semantic = Json.asBoolean(args.get("semantic"), true);
        boolean seal = Json.asBoolean(args.get("seal"), false);
        ModelProfile profile = ModelProfile.of("xml".equalsIgnoreCase(fmt) ? ModelProfile.Family.CLAUDE : ModelProfile.Family.GPT);
        Workspace target = workspaceForQuestion(question);
        Dossier.Report rep = Dossier.build(target, question, budget, profile, semantic, seal, Placement.Mode.DOCUMENT_ORDER);
        if ("json".equalsIgnoreCase(fmt)) return bound(Json.write(rep));
        if ("xml".equalsIgnoreCase(fmt)) return bound(Dossier.renderXml(rep));
        return bound(Dossier.renderMarkdown(rep));
    }

    /** Pulls a public https:// document directly into the local workspace (SSRF-hardened, cleaned 100% locally). */
    private Map<String, Object> fetchUrlTool(Map<String, Object> args) {
        String url = Json.asString(args.get("url"), "");
        if (url.isBlank()) return textResult("url is required (must be a public https:// URL).", true);
        try {
            RemoteFetch.Fetched fetched = RemoteFetch.fetch(url);
            Workspace.DocInfo info = workspace.add(fetched.fileName(), fetched.bytes());
            String summary = String.format(Locale.US,
                    "Pulled %s (%.1f KB) from %s — converted, scanned, and indexed 100%% locally.\n"
                    + "Paragraphs: %d · Words: %d · Secrets held back: %d\n"
                    + "You can now query it with get_paragraphs, compile_dossier, or search_phrase.",
                    info.name(), fetched.bytes().length / 1024.0, fetched.finalUrl(),
                    info.paragraphs(), info.tokens(), info.secrets());
            return textResult(summary, false);
        } catch (Exception e) {
            return textResult("Could not fetch URL: " + e.getMessage(), true);
        }
    }

    private String verifyTicket(Map<String, Object> args) {
        String ticket = Json.asString(args.get("ticket"), "");
        String text = Json.asString(args.get("text"), "");
        return bound(Json.write(Ticket.check(ticket, text)));
    }

    // ---- MCP Prompts (native Claude Desktop + Claude Code prompt templates) ---------------

    private static List<Map<String, Object>> promptSchemas() {
        return List.of(
                prompt("ask-library", "Answer a question strictly from your local water library with verified [file ¶n] citations.",
                        List.of(Map.of("name", "question", "description", "Question to answer from your local files", "required", true))),
                prompt("evidence-dossier", "Compile a structured Evidence Dossier (theorems, bounds, conflicts, Merkle root) on a question.",
                        List.of(Map.of("name", "question", "description", "Optional focus question", "required", false))),
                prompt("audit-conflicts", "Audit your library for clashing numbers, conflicting drafts, leaked secrets, and hidden text.",
                        List.of()),
                prompt("verify-reply", "Check every quote and [file ¶n] citation in a draft reply against your local files.",
                        List.of(Map.of("name", "reply", "description", "Draft reply text to fact-check", "required", true)))
        );
    }

    private Map<String, Object> getPrompt(Map<String, Object> params) {
        String name = Json.asString(params.get("name"), "");
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?>
                ? Json.asObject(params.get("arguments")) : Map.of();
        String text = switch (name) {
            case "ask-library" -> {
                String q = Json.asString(args.get("question"), "");
                yield "Answer this question strictly from my local water library: \"" + q + "\".\n"
                        + "1. Call get_paragraphs with question=\"" + q + "\", askSafely=true, format=\"xml\".\n"
                        + "2. Cite every factual claim as [file \u00B6n]. If sources disagree on a number, state both and note which looks newer.\n"
                        + "3. Run check_answer on your draft before replying and fix any CLOSE, MISSING, or LOCKED items.";
            }
            case "evidence-dossier" -> {
                String q = Json.asString(args.get("question"), "");
                yield "Call compile_dossier with question=\"" + q + "\", format=\"md\", semantic=true, and present the claims, "
                        + "quantitative bounds, conflicts, and Merkle root cleanly with every row cited as [file \u00B6n].";
            }
            case "audit-conflicts" ->
                    "Call list_conflicts and inspect_corpus, then give a concise prioritized summary of: "
                    + "(1) numbers that disagree and which draft looks newer, (2) conflicting drafts, "
                    + "(3) secrets held back (kind and file:line only — never print values), and (4) hidden-text warnings.";
            case "verify-reply" -> {
                String r = Json.asString(args.get("reply"), "");
                yield "Call check_answer on the following draft reply and report every FOUND, CLOSE (with exact fix), "
                        + "MISSING, or LOCKED claim:\n\n" + r;
            }
            default -> throw new IllegalArgumentException("unknown prompt: " + name);
        };
        return Map.of(
                "description", "water prompt: " + name,
                "messages", List.of(Map.of(
                        "role", "user",
                        "content", Map.of("type", "text", "text", text))));
    }

    // ---- MCP Resources (attachable live views in Claude Desktop) --------------------------

    private static List<Map<String, Object>> resourceSchemas() {
        return List.of(
                Map.of(
                        "uri", "water://corpus/toc",
                        "name", "Corpus Table of Contents",
                        "description", "Live ~150-token summary of files, themes, duplicates, conflicts, and secrets in your local water library.",
                        "mimeType", "text/plain"),
                Map.of(
                        "uri", "water://corpus/conflicts",
                        "name", "Corpus Conflicts & Privacy Audit",
                        "description", "Live report of clashing numbers, conflicting drafts, held-back secret locations, and hidden-text warnings.",
                        "mimeType", "text/markdown")
        );
    }

    private Map<String, Object> readResource(Map<String, Object> params) {
        String uri = Json.asString(params.get("uri"), "");
        return switch (uri) {
            case "water://corpus/toc" -> Map.of("contents", List.of(
                    Map.of("uri", uri, "mimeType", "text/plain", "text", inspectCorpus())));
            case "water://corpus/conflicts" -> Map.of("contents", List.of(
                    Map.of("uri", uri, "mimeType", "text/markdown", "text", listConflicts())));
            default -> throw new IllegalArgumentException("unknown resource URI: " + uri);
        };
    }

    private static String formatAmount(String value, String unit) {
        if (unit == null || unit.isEmpty()) return value;
        return switch (unit) {
            case "usd" -> "$" + value;
            case "eur" -> "\u20AC" + value;
            case "gbp" -> "\u00A3" + value;
            case "inr" -> "\u20B9" + value;
            default -> value + " " + unit;
        };
    }

    private static int findDoc(String ref, List<Workspace.DocInfo> docs) {
        String wanted = ref.toLowerCase(Locale.ROOT);
        for (int i = 0; i < docs.size(); i++) {
            String full = docs.get(i).name().toLowerCase(Locale.ROOT);
            String base = AnswerCheck.shortName(docs.get(i).name()).toLowerCase(Locale.ROOT);
            if (full.equals(wanted) || base.equals(wanted)) return i;
        }
        return -1;
    }

    private static String bound(String s) {
        if (s.length() <= MAX_TOOL_OUTPUT_CHARS) return s;
        return s.substring(0, MAX_TOOL_OUTPUT_CHARS) + "\n...[truncated at " + MAX_TOOL_OUTPUT_CHARS + " chars]";
    }

    private static Map<String, Object> textResult(String text, boolean isError) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("content", List.of(Map.of("type", "text", "text", text)));
        if (isError) out.put("isError", true);
        return out;
    }

    private static String ok(Object id, Object result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("result", result);
        return Json.write(resp);
    }

    private static String error(Object id, int code, String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("jsonrpc", "2.0");
        resp.put("id", id);
        resp.put("error", Map.of("code", code, "message", message));
        return Json.write(resp);
    }

    private static List<Map<String, Object>> toolSchemas() {
        return List.of(
                tool("inspect_corpus", "Return a compact (~150-token) table of contents: files, themes, duplicates, conflicting drafts, and held-back secret counts.",
                        Map.of(), List.of(), true, false),
                tool("list_conflicts", "List every numeric conflict (with newer draft suggestion), conflicting draft pair, held-back secret location (no values), and hidden-text warning.",
                        Map.of(), List.of(), true, false),
                tool("get_paragraphs", "Fetch exact paragraphs by [file ¶n] refs, or compile the most relevant paragraphs for a question within a token budget.",
                        Map.of(
                                "question", Map.of("type", "string", "description", "Question to rank paragraphs by (supports @file and -@file)"),
                                "budget", Map.of("type", "integer", "description", "Token budget (0 for auto-elbow, default 1500)"),
                                "refs", Map.of("type", "array", "items", Map.of("type", "string"), "description", "Optional explicit paragraph refs like 'notes.md ¶1'"),
                                "format", Map.of("type", "string", "description", "Output format: 'md' or 'xml'"),
                                "askSafely", Map.of("type", "boolean", "description", "Prepend grounding/citation instruction")),
                        List.of(), true, false),
                tool("search_phrase", "Find every exact occurrence of a word or phrase across loaded files using the suffix array (secrets masked).",
                        Map.of(
                                "query", Map.of("type", "string", "description", "Exact phrase to search for"),
                                "limit", Map.of("type", "integer", "description", "Maximum hits to return (default 15)")),
                        List.of("query"), true, false),
                tool("check_answer", "Verify every quote and [file ¶n] citation in a draft AI reply: returns FOUND, CLOSE (with word diff), LOCKED, or MISSING.",
                        Map.of("reply", Map.of("type", "string", "description", "Draft reply text to verify")),
                        List.of("reply"), true, false),
                tool("list_briefings", "List saved reusable context briefing recipes.", Map.of(), List.of(), true, false),
                tool("compile_briefing", "Compile a saved briefing recipe fresh from current files.",
                        Map.of("name", Map.of("type", "string", "description", "Name or slug of the saved briefing")),
                        List.of("name"), true, false),
                tool("compile_dossier", "Generate a strict Evidence Dossier: extracted Theorems/Lemmas/Decisions, quantitative bounds, concept network, conflict/secret audit, Merkle root, and grounded passages.",
                        Map.of(
                                "question", Map.of("type", "string", "description", "Optional focus question"),
                                "budget", Map.of("type", "integer", "description", "Token budget for evidence spine (default 1500)"),
                                "format", Map.of("type", "string", "description", "Output format: 'md', 'xml', or 'json'"),
                                "semantic", Map.of("type", "boolean", "description", "Enable hybrid semantic scoring (default true)"),
                                "seal", Map.of("type", "boolean", "description", "Pseudonymize secrets in RAM (default false)")),
                        List.of(), true, false),
                tool("fetch_url", "Pull a public https:// document (arXiv paper, GitHub file, PDF, webpage) strictly into the local water workspace for local-only cleaning and citation.",
                        Map.of("url", Map.of("type", "string", "description", "Public https:// URL to download and index locally")),
                        List.of("url"), false, true),
                tool("verify_ticket", "Verify a signed waterj1 release ticket against a context text.",
                        Map.of(
                                "ticket", Map.of("type", "string", "description", "Signed waterj1 ticket string"),
                                "text", Map.of("type", "string", "description", "Context text to check against the ticket")),
                        List.of("ticket", "text"), true, false)
        );
    }

    private static Map<String, Object> tool(String name, String description, Map<String, Object> props,
                                            List<String> required, boolean readOnly, boolean openWorld) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", props);
        if (!required.isEmpty()) schema.put("required", required);
        Map<String, Object> annotations = new LinkedHashMap<>();
        annotations.put("readOnlyHint", readOnly);
        annotations.put("destructiveHint", false);
        annotations.put("idempotentHint", readOnly);
        annotations.put("openWorldHint", openWorld);
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("name", name);
        t.put("description", description);
        t.put("inputSchema", schema);
        t.put("annotations", annotations);
        return t;
    }

    private static Map<String, Object> prompt(String name, String description, List<Map<String, Object>> arguments) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", name);
        p.put("description", description);
        p.put("arguments", arguments);
        return p;
    }
}
