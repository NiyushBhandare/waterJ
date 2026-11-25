package water.agent;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import water.AuditLog;
import water.BriefingStore;
import water.Config;
import water.LibraryLoader;
import water.SessionLedger;
import water.SessionLedger.LastInjection;
import water.SessionLedger.PickExplanation;
import water.SessionLedger.SkipExplanation;
import water.SessionStore;
import water.Workspace;
import water.api.Json;
import water.compile.AnswerCheck;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.ingest.TokenEstimator;
import water.seal.Ticket;

/**
 * Claude Code hook engine for {@code SessionStart} and {@code UserPromptSubmit}.
 *
 * <p>Guarantees:
 * <ol>
 *   <li><b>Send once per session:</b> already-sent paragraphs are skipped via {@link SessionLedger}.</li>
 *   <li><b>Delta awareness:</b> modified paragraphs are re-sent labelled {@code updated since you saw it}.</li>
 *   <li><b>Confidence gated:</b> injects nothing when the top BM25 score is below {@link Config#minScore()}.</li>
 *   <li><b>Append-only &amp; deterministic:</b> never mutates prior turns; stable ordering preserves prompt caches.</li>
 *   <li><b>Fail-safe:</b> never throws or blocks a prompt; respects {@code water off} and {@code .waterj-off}.</li>
 * </ol>
 */
public final class HookHandler {

    public static final long DEFAULT_TIMEOUT_MS = 200L;

    /**
     * @param systemMessage one line Claude Code shows the person, or "" to stay silent. water
     *                      speaks only when it matters: a secret held back, or numbers that
     *                      disagree in what it just gave Claude. Everything else is in
     *                      {@code water why} and the status line.
     */
    public record HookResult(boolean injected, String additionalContext, String hookEventName,
                             String summary, int sentCount, int updatedCount, long tokens, String systemMessage) {
        HookResult(boolean injected, String additionalContext, String hookEventName,
                   String summary, int sentCount, int updatedCount, long tokens) {
            this(injected, additionalContext, hookEventName, summary, sentCount, updatedCount, tokens, "");
        }

        /** Formats the Claude Code hook JSON response (empty object when nothing is injected). */
        public String toHookJson() {
            if (!injected || additionalContext == null || additionalContext.isEmpty()) return "{}";
            Map<String, Object> specific = new LinkedHashMap<>();
            specific.put("hookEventName", hookEventName);
            specific.put("additionalContext", additionalContext);
            Map<String, Object> out = new LinkedHashMap<>();
            if (systemMessage != null && !systemMessage.isBlank()) out.put("systemMessage", systemMessage);
            out.put("hookSpecificOutput", specific);
            return Json.write(out);
        }
    }

    private final Config config;
    private final SessionLedger ledger;
    private final SessionStore sessionStore;
    private final BriefingStore briefingStore;
    private final AuditLog auditLog;
    private final long timeoutMs;

    public HookHandler(Config config, SessionLedger ledger, SessionStore sessionStore,
                       BriefingStore briefingStore, AuditLog auditLog) {
        this(config, ledger, sessionStore, briefingStore, auditLog, DEFAULT_TIMEOUT_MS);
    }

    public HookHandler(Config config, SessionLedger ledger, SessionStore sessionStore,
                       BriefingStore briefingStore, AuditLog auditLog, long timeoutMs) {
        this.config = config == null ? Config.defaults() : config;
        this.ledger = ledger;
        this.sessionStore = sessionStore;
        this.briefingStore = briefingStore;
        this.auditLog = auditLog;
        this.timeoutMs = Math.max(25, timeoutMs);
    }

    /** Handles a {@code SessionStart} hook payload: injects carry-over note + default briefing if set. */
    public HookResult onSessionStart(String stdinJson) {
        try {
            Map<String, Object> input = parsePayload(stdinJson);
            String cwd = Json.asString(input.get("cwd"), "");
            if (!config.enabled() || isProjectOptedOut(cwd)) {
                return skip("SessionStart", "paused");
            }
            StringBuilder out = new StringBuilder();
            List<String> parts = new ArrayList<>();

            if (sessionStore != null && sessionStore.exists()) {
                SessionStore.Data data = sessionStore.load();
                if (data.carryOver() != null && !data.carryOver().isBlank()) {
                    out.append("## Where we are\n\n").append(data.carryOver().strip());
                    parts.add("carry-over note");
                }
            }
            if (briefingStore != null && !config.defaultBriefing().isBlank()) {
                BriefingStore.Briefing b = briefingStore.load(config.defaultBriefing());
                if (b != null && !config.libraries().isEmpty()) {
                    Workspace w = new Workspace();
                    LibraryLoader.load(w, config.libraries().stream().map(Path::of).toList());
                    var opts = new Workspace.CompileOptions(b.budget(), 30, 0.5, b.purpose(), false, true, false,
                            0.65, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.CLAUDE), false);
                    Workspace.CompileV2Report r = w.compileV2(opts);
                    if (!r.base().picks().isEmpty()) {
                        if (out.length() > 0) out.append("\n\n");
                        out.append(w.formatBriefing(r.base(), ModelProfile.Format.MARKDOWN, b.askSafely()));
                        parts.add("briefing \"" + b.name() + "\"");
                    }
                }
            }
            if (out.isEmpty()) return skip("SessionStart", "nothing configured for session start");
            String body = out.toString();
            long tokens = TokenEstimator.estimate(body);
            String header = "waterj: loaded " + String.join(" + ", parts) + " (~" + tokens + " tokens)\n\n";
            return new HookResult(true, header + body, "SessionStart", header.strip(), parts.size(), 0, tokens);
        } catch (Exception e) {
            return skip("SessionStart", "waterj skipped: " + e.getMessage());
        }
    }

    /** Handles a {@code UserPromptSubmit} hook payload: compiles delta context for the prompt. */
    public HookResult onUserPrompt(String stdinJson) {
        long t0 = System.nanoTime();
        try {
            Map<String, Object> input = parsePayload(stdinJson);
            String prompt = Json.asString(input.get("prompt"), "").strip();
            String sessionId = Json.asString(input.get("session_id"), "default");
            String cwd = Json.asString(input.get("cwd"), "");
            if (prompt.isEmpty()) return skip("UserPromptSubmit", "empty prompt");
            if (!config.enabled() || isProjectOptedOut(cwd)) return skip("UserPromptSubmit", "waterj paused");
            if (config.libraries().isEmpty()) return skip("UserPromptSubmit", "no library configured");

            Workspace w = new Workspace();
            LibraryLoader.load(w, config.libraries().stream().map(Path::of).toList());
            if (elapsedMs(t0) > timeoutMs) {
                recordWhy(sessionId, prompt, 0, List.of(), List.of(new SkipExplanation("timed out", 1)),
                        "waterj skipped: timed out loading library");
                return skip("UserPromptSubmit", "waterj skipped: timed out");
            }

            ModelProfile.Family fam = ModelProfile.parseFamily(config.defaultModel());
            ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
            var opts = new Workspace.CompileOptions(config.defaultBudget(), 30, 0.5, prompt, false, true, false,
                    0.65, Optimizer.TopicWeighting.IDF, profile, false);
            Workspace.CompileV2Report compiled = w.compileV2(opts);
            // Semantic fallback when lexical BM25 finds zero matches (bridges paraphrases & minor typos in Claude Code).
            if (compiled.base().picks().isEmpty()) {
                compiled = w.compileV2(opts, Workspace.Phase6Options.semanticLocal());
            }
            Workspace.CompileReport base = compiled.base();

            if (elapsedMs(t0) > timeoutMs) {
                recordWhy(sessionId, prompt, 0, List.of(), List.of(new SkipExplanation("timed out", 1)),
                        "waterj skipped: timed out compiling");
                return skip("UserPromptSubmit", "waterj skipped: timed out");
            }

            List<SkipExplanation> skips = new ArrayList<>();
            if (base.heldBack() > 0) skips.add(new SkipExplanation("secret held back", base.heldBack()));
            if (base.exactDuplicates() + base.mostlyRepeated() > 0) {
                skips.add(new SkipExplanation("duplicate/repeated", base.exactDuplicates() + base.mostlyRepeated()));
            }

            double topScore = base.picks().stream().mapToDouble(Workspace.Pick::score).max().orElse(0.0);
            if (base.picks().isEmpty() || topScore < config.minScore()) {
                skips.add(new SkipExplanation("below relevance threshold", base.picks().size()));
                recordWhy(sessionId, prompt, 0, List.of(), skips,
                        "nothing injected (top score " + String.format("%.2f", topScore) + " < " + config.minScore() + ")");
                return skip("UserPromptSubmit", "below relevance threshold");
            }

            Map<String, String> sent = ledger != null ? ledger.loadSent(sessionId) : new LinkedHashMap<>();
            List<Workspace.DocInfo> docs = w.state().docs();
            List<PickExplanation> sentExplanations = new ArrayList<>();
            Set<String> touchedFiles = new LinkedHashSet<>();
            StringBuilder body = new StringBuilder();
            int alreadySent = 0, updatedCount = 0;
            long totalTokens = 0;

            for (Workspace.Pick p : base.picks()) {
                String docName = p.doc() >= 0 && p.doc() < docs.size() ? docs.get(p.doc()).name() : "document";
                String shortName = AnswerCheck.shortName(docName);
                String hash = Ticket.sha256(Ticket.canonical(p.text()));
                SessionLedger.Status st = SessionLedger.classify(sent, docName, p.paragraph(), hash);
                if (st == SessionLedger.Status.SEEN) {
                    alreadySent++;
                    continue;
                }
                if (st == SessionLedger.Status.UPDATED) updatedCount++;
                SessionLedger.recordSent(sent, docName, p.paragraph(), hash);

                if (body.length() > 0) body.append("\n\n");
                body.append('[').append(shortName).append(" \u00B6").append(p.paragraph() + 1);
                if (st == SessionLedger.Status.UPDATED) body.append(" \u00B7 updated since you saw it");
                body.append("] ").append(p.text());

                touchedFiles.add(shortName);
                totalTokens += p.tokens();
                sentExplanations.add(new PickExplanation(shortName, p.paragraph(), p.tokens(), p.score(), st.name()));
            }

            if (alreadySent > 0) skips.add(new SkipExplanation("already sent in this session", alreadySent));
            if (sentExplanations.isEmpty()) {
                recordWhy(sessionId, prompt, 0, List.of(), skips, "all relevant paragraphs were already sent in this session");
                return skip("UserPromptSubmit", "already sent");
            }

            if (ledger != null) ledger.saveSent(sessionId, sent);

            // Numbers that disagree inside what Claude is about to read: tell Claude which is which,
            // so it says so instead of quietly picking one.
            Set<String> going = new LinkedHashSet<>();
            for (Workspace.Pick p : base.picks()) going.add(p.doc() + ":" + p.paragraph());
            List<String> clashes = new ArrayList<>();
            for (water.clean.NumericConflict.Conflict c : w.numericConflicts()) {
                if (!going.contains(c.a().doc() + ":" + c.a().paragraph()) || !going.contains(c.b().doc() + ":" + c.b().paragraph())) continue;
                String a = AnswerCheck.shortName(c.a().docName()) + " \u00B6" + (c.a().paragraph() + 1);
                String b = AnswerCheck.shortName(c.b().docName()) + " \u00B6" + (c.b().paragraph() + 1);
                String newer = water.clean.DriftRadar.suggestNewer(c.a().docName(), c.a().doc(), c.b().docName(), c.b().doc())
                        .equals("keepA") ? a : b;
                clashes.add("- " + c.subject() + ": " + a + " says " + amount(c.a().value(), c.unit()) + ", " + b + " says "
                        + amount(c.b().value(), c.unit()) + "; " + newer + " looks newer.");
                if (clashes.size() == 5) break;
            }
            if (!clashes.isEmpty()) {
                body.append("\n\nwaterj note: these sources disagree. Say which one you used.\n").append(String.join("\n", clashes));
            }

            String merkleShort = w.merkleTree(base).rootHex().substring(0, 8);
            String header = "waterj: " + sentExplanations.size()
                    + (sentExplanations.size() == 1 ? " paragraph from " : " paragraphs from ")
                    + String.join(", ", touchedFiles)
                    + " (" + totalTokens + " tokens"
                    + (updatedCount > 0 ? ", " + updatedCount + " updated" : "")
                    + " \u00B7 #" + merkleShort
                    + ")";
            String full = header + "\n\n" + body;
            recordWhy(sessionId, prompt, totalTokens, sentExplanations, skips, header);
            if (auditLog != null) {
                auditLog.append(new AuditLog.Entry(System.currentTimeMillis() / 1000, "hook", prompt,
                        totalTokens, sentExplanations.size(), List.copyOf(touchedFiles),
                        Ticket.sha256(Ticket.canonical(full))));
            }
            // Speak only when the person can act on it. Held-back secrets are routine and live in
            // the status line; clashing numbers are worth a line every time they reach Claude.
            String message = clashes.isEmpty() ? "" : "\u224B water: " + (clashes.size() == 1 ? "a number disagrees" : clashes.size() + " numbers disagree")
                    + " between " + String.join(" and ", touchedFiles) + ". Claude has been told which is newer.";
            return new HookResult(true, full, "UserPromptSubmit", header, sentExplanations.size(), updatedCount, totalTokens, message);
        } catch (Exception e) {
            return skip("UserPromptSubmit", "waterj skipped: " + e.getMessage());
        }
    }

    private void recordWhy(String sessionId, String question, long tokens, List<PickExplanation> picks,
                           List<SkipExplanation> skips, String note) {
        if (ledger == null) return;
        try {
            ledger.saveLastInjection(new LastInjection(System.currentTimeMillis() / 1000, sessionId,
                    question, tokens, picks.size(), picks, skips, note));
        } catch (IOException ignored) { }
    }

    private static Map<String, Object> parsePayload(String stdinJson) {
        if (stdinJson == null || stdinJson.isBlank()) return Map.of();
        return Json.asObject(Json.parse(stdinJson, 12, 262_144));
    }

    private static boolean isProjectOptedOut(String cwd) {
        if (cwd == null || cwd.isBlank()) return false;
        return Files.exists(Path.of(cwd).resolve(".waterj-off"), LinkOption.NOFOLLOW_LINKS);
    }

    private static String amount(String value, String unit) {
        if (unit == null || unit.isEmpty()) return value;
        return switch (unit) {
            case "usd" -> "$" + value;
            case "eur" -> "\u20AC" + value;
            case "gbp" -> "\u00A3" + value;
            case "inr" -> "\u20B9" + value;
            default -> value + " " + unit;
        };
    }

    private static long elapsedMs(long startNano) {
        return (System.nanoTime() - startNano) / 1_000_000L;
    }

    private static HookResult skip(String event, String reason) {
        return new HookResult(false, "", event, reason, 0, 0, 0);
    }
}
