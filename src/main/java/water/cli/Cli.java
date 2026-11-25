package water.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import water.AuditLog;
import water.BigCorpus;
import water.BriefingStore;
import water.Config;
import water.LibraryLoader;
import water.Main;
import water.SessionLedger;
import water.SessionStore;
import water.Workspace;
import water.agent.AgentSetup;
import water.agent.HookHandler;
import water.api.Json;
import water.clean.OllamaEmbedder;
import water.clean.SemanticScorer;
import water.compile.AnswerCheck;
import water.compile.Diff;
import water.compile.Dossier;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.compile.Placement;
import water.ingest.RemoteFetch;
import water.lint.RulesLinter;
import water.mcp.McpServer;
import water.seal.MerkleTree;
import water.seal.Ticket;

/**
 * First-class {@code water} CLI: one deterministic core powering piped workflows
 * ({@code pbpaste | water ask | pbcopy}), Claude Code hooks, stdio MCP, rules linting,
 * citation verification, and the local web workbench.
 *
 * <p>Conventions: stdout carries the compiled context or {@code --json} payload; stderr carries
 * concise human summaries and actionable fix instructions. Respects {@code NO_COLOR}.
 */
public final class Cli {

    private final Path home;
    private final Path cwd;
    private final InputStream in;
    private final PrintStream out;
    private final PrintStream err;
    private final Term term;
    private final Term errTerm;

    public Cli(Path home, Path cwd, InputStream in, PrintStream out, PrintStream err) {
        this.home = home.toAbsolutePath().normalize();
        this.cwd = cwd.toAbsolutePath().normalize();
        this.in = in;
        this.out = out;
        this.err = err;
        this.term = new Term(out, Term.supportsColor(out));
        this.errTerm = new Term(err, Term.supportsColor(err));
    }

    private String bold(String s) { return term.bold(s); }
    private String dim(String s) { return term.dim(s); }
    private String red(String s) { return term.red(s); }
    private String green(String s) { return term.green(s); }
    private String yellow(String s) { return term.yellow(s); }
    private String cyan(String s) { return term.cyan(s); }

    public static void main(String[] args) {
        Cli cli = new Cli(Config.defaultHome(), Path.of("").toAbsolutePath().normalize(), System.in, System.out, System.err);
        int code = cli.run(args);
        if (code != 0) System.exit(code);
    }

    public int run(String[] args) {
        try {
            if (args.length == 0) {
                if (out == System.out && System.console() != null) {
                    return new Repl(this, home, cwd, in, out, term).run();
                }
                printUsage();
                return 0;
            }
            if ("--help".equals(args[0]) || "-h".equals(args[0]) || "help".equals(args[0])) {
                printUsage();
                return 0;
            }
            Parsed parsed = parseFlags(args);
            String cmd = parsed.positionals.isEmpty() ? "" : parsed.positionals.get(0);
            List<String> rest = parsed.positionals.size() > 1
                    ? parsed.positionals.subList(1, parsed.positionals.size()) : List.of();

            return switch (cmd) {
                case "repl" -> new Repl(this, home, cwd, in, out, term).run();
                case "ask" -> cmdAsk(rest, parsed);
                case "dossier" -> cmdDossier(rest, parsed);
                case "inspect" -> cmdInspect(rest, parsed);
                case "get" -> cmdGet(rest, parsed);
                case "brief" -> cmdBrief(rest, parsed);
                case "check" -> cmdCheck(rest, parsed);
                case "verify" -> cmdVerify(rest, parsed);
                case "prove" -> cmdProve(rest, parsed);
                case "diff" -> cmdDiff(rest, parsed);
                case "lint-rules" -> cmdLintRules(rest, parsed);
                case "config" -> cmdConfig(rest, parsed);
                case "on" -> cmdToggle(true, parsed);
                case "off" -> cmdToggle(false, parsed);
                case "why" -> cmdWhy(parsed);
                case "log" -> cmdLog(parsed);
                case "doctor" -> cmdDoctor(parsed);
                case "hook" -> cmdHook(rest);
                case "statusline" -> cmdStatusline();
                case "init-agent" -> cmdInitAgent(rest, parsed);
                case "uninstall-agent" -> cmdUninstallAgent(rest, parsed);
                case "skill" -> cmdSkill(rest, parsed);
                case "mcp" -> cmdMcp(rest);
                case "ui" -> {
                    try { Main.main(rest.toArray(String[]::new)); yield 0; }
                    catch (Exception e) { err.println("ui failed: " + e.getMessage()); yield 1; }
                }
                default -> cmdDefaultCompile(parsed.positionals, parsed);
            };
        } catch (IllegalArgumentException e) {
            err.println("error: " + e.getMessage());
            return 2;
        } catch (IOException e) {
            err.println("error: " + e.getMessage());
            return 1;
        }
    }

    // ---- commands ------------------------------------------------------------------------

    private int cmdDefaultCompile(List<String> args, Parsed flags) throws IOException {
        List<Path> paths = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        List<String> qParts = new ArrayList<>();
        for (String a : args) {
            if (isHttpUrl(a)) { urls.add(a); continue; }
            Path p = resolvePath(a);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) paths.add(p);
            else qParts.add(a);
        }
        String question = String.join(" ", qParts).strip();
        return runCompile(paths, urls, question, flags, "cli");
    }

    private int cmdAsk(List<String> rest, Parsed flags) throws IOException {
        String question = rest.isEmpty() ? readAllStdin().strip() : String.join(" ", rest).strip();
        if (question.isEmpty()) {
            err.println("No question provided. Pipe text (`pbpaste | water ask | pbcopy`) or pass a question.");
            return 2;
        }
        return runCompile(List.of(), List.of(), question, flags, "ask");
    }

    private int cmdDossier(List<String> rest, Parsed flags) throws IOException {
        List<Path> paths = new ArrayList<>();
        List<String> urls = new ArrayList<>();
        List<String> qParts = new ArrayList<>();
        for (String a : rest) {
            if (isHttpUrl(a)) { urls.add(a); continue; }
            Path p = resolvePath(a);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) paths.add(p);
            else qParts.add(a);
        }
        String question = flags.question != null ? flags.question : String.join(" ", qParts).strip();
        Config cfg = Config.load(configPath());
        List<Path> roots = (paths.isEmpty() && urls.isEmpty()) ? libraryPaths(cfg) : paths;
        if (roots.isEmpty() && urls.isEmpty()) {
            err.println("No library set. Run `water config library ~/Notes` or pass file/folder paths or https:// URLs.");
            return 2;
        }
        Workspace w = new Workspace();
        BigCorpus.Stats loaded = loadPathsAndUrls(w, roots, urls, question, flags.json);
        if (loaded.loadedFiles() == 0) {
            err.println("No readable files found in " + (roots.isEmpty() ? urls : roots));
            return 1;
        }
        long budget = flags.budget >= 0 ? flags.budget : Math.max(1500L, cfg.defaultBudget());
        String modelName = flags.model != null ? flags.model : cfg.defaultModel();
        ModelProfile.Family fam = ModelProfile.parseFamily(modelName);
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        Placement.Mode placement = Placement.Mode.parse(flags.placement);

        Dossier.Report rep = Dossier.build(w, question, budget, profile, flags.semantic || !question.isEmpty(),
                flags.seal, placement);
        String rendered;
        if (flags.json) {
            rendered = Json.write(rep);
        } else if ("xml".equalsIgnoreCase(flags.format)) {
            rendered = Dossier.renderXml(rep);
        } else {
            rendered = Dossier.renderMarkdown(rep);
        }

        if (flags.outDir != null && !flags.outDir.isBlank()) {
            Path target = resolvePath(flags.outDir);
            if (target.getParent() != null) Files.createDirectories(target.getParent());
            Files.writeString(target, rendered, StandardCharsets.UTF_8);
            errTerm.bullet("green", "Dossier written", target + " (" + rep.evidence().size()
                    + " passages \u00B7 " + rep.anchors().size() + " claims \u00B7 " + rep.bounds().size()
                    + " bounds \u00B7 " + rep.compiledTokens() + " tok \u00B7 " + rep.cutPct() + "% cut \u00B7 " + rep.ms() + " ms)");
        } else if (!flags.json && !"xml".equalsIgnoreCase(flags.format) && !"md".equalsIgnoreCase(flags.format) && term.color()) {
            renderDossierPretty(rep, loaded, Dossier.renderMarkdown(rep));
        } else {
            out.println(rendered);
            if (!flags.json) {
                errTerm.bullet("accent", "water dossier",
                        rep.files() + " file(s) \u00B7 " + rep.evidence().size() + " passages \u00B7 "
                        + rep.anchors().size() + " claims \u00B7 " + rep.bounds().size() + " bounds \u00B7 "
                        + rep.compiledTokens() + " tok (" + rep.cutPct() + "% cut) \u00B7 #"
                        + rep.merkleRoot().substring(0, 10) + " \u00B7 " + rep.ms() + " ms");
            }
        }
        return 0;
    }

    private BigCorpus.Stats loadPathsAndUrls(Workspace w, List<Path> roots, List<String> urls,
                                             String question, boolean quiet) throws IOException {
        BigCorpus.Stats loaded = roots.isEmpty()
                ? new BigCorpus.Stats(false, 0, 0L, 0, 0L, 0.0, List.of())
                : BigCorpus.loadSmart(w, roots, question);
        if (loaded.streamed() && !quiet) {
            errTerm.bullet("cyan", "BigCorpus stream",
                    String.format(Locale.US, "scanned %,d files (%.1f MB) in %.2f s -> top %d candidate files",
                            loaded.scannedFiles(), loaded.scannedBytes() / (1024.0 * 1024.0),
                            loaded.scanMs() / 1000.0, loaded.loadedFiles()));
        }
        int extraFiles = 0;
        long extraBytes = 0L;
        long t0 = System.nanoTime();
        for (String u : urls) {
            RemoteFetch.Fetched f = RemoteFetch.fetch(u);
            try {
                w.add(f.fileName(), f.bytes());
            } catch (Exception e) {
                throw new IOException(f.fileName() + ": " + e.getMessage(), e);
            }
            extraFiles++;
            extraBytes += f.bytes().length;
            if (!quiet) {
                errTerm.bullet("cyan", "RemoteFetch (local)",
                        String.format(Locale.US, "%s (%.1f KB) <- %s \u00B7 cleaned 100%% locally",
                                f.fileName(), f.bytes().length / 1024.0, f.finalUrl()));
            }
        }
        if (extraFiles == 0) return loaded;
        double extraMs = (System.nanoTime() - t0) / 1e6;
        return new BigCorpus.Stats(loaded.streamed(), loaded.scannedFiles() + extraFiles,
                loaded.scannedBytes() + extraBytes, loaded.loadedFiles() + extraFiles,
                loaded.loadedBytes() + extraBytes, loaded.scanMs() + extraMs, loaded.warnings());
    }

    private static boolean isHttpUrl(String s) {
        return s != null && (s.startsWith("https://") || s.startsWith("http://"));
    }

    /** Renders a sharp Nordic-bordered visual dossier directly in an interactive terminal (zero raw Markdown pipes). */
    private void renderDossierPretty(Dossier.Report r, BigCorpus.Stats bigStats, String markdownRendered) {
        out.println();
        boolean streamed = bigStats != null && bigStats.streamed();
        long rawBytes = bigStats != null ? bigStats.scannedBytes() : 0L;
        int rawFiles = streamed ? bigStats.scannedFiles() : r.files();
        long rawEstTok = streamed
                ? Math.max(r.originalTokens(), Math.round(rawBytes / 3.5))
                : r.originalTokens();
        long fullDossierTok = Math.max(r.compiledTokens(), Math.round(markdownRendered.length() / 4.0));
        double totalCutPct = rawEstTok > 0
                ? Math.max(0.0, (1.0 - (double) r.compiledTokens() / rawEstTok) * 100.0)
                : r.cutPct();
        double totalMs = (bigStats != null ? bigStats.scanMs() : 0.0) + r.ms();

        List<String> head = new ArrayList<>();
        if (!r.question().isEmpty()) head.add(term.ice("Focus   ") + term.bold(r.question()));
        if (streamed) {
            head.add(term.lavender("Archive ")
                    + String.format(Locale.US, "%,d files (%.1f MB) -> %d candidates -> ",
                            rawFiles, rawBytes / (1024.0 * 1024.0), r.files())
                    + term.bold(formatTokens(r.compiledTokens())) + " "
                    + term.green("(" + formatCutPct(totalCutPct) + " cut)"));
        } else {
            head.add(term.lavender("Corpus  ") + r.files() + " file(s) \u00B7 " + r.totalParagraphs() + " \u00B6 \u00B7 "
                    + String.format(Locale.US, "%,d", r.originalTokens()) + " words -> "
                    + term.bold(formatTokens(r.compiledTokens()))
                    + " " + term.green("(" + formatCutPct(totalCutPct) + " cut)"));
        }
        head.add(term.lavender("Proof   ") + term.cyan("#" + r.merkleRoot().substring(0, 16))
                + term.dim(" \u00B7 " + formatDuration(totalMs) + " local \u00B7 deterministic \u00B7 0 LLM calls"));
        Dossier.Integrity ig = r.integrity();
        head.add(term.lavender("Trust   ") + ig.exactDuplicates() + " dup cut \u00B7 "
                + (ig.draftConflicts() + ig.numericConflicts() > 0
                        ? term.yellow((ig.draftConflicts() + ig.numericConflicts()) + " conflict") : term.green("0 conflict"))
                + " \u00B7 " + (ig.secretsHeldBack() > 0 ? term.red(ig.secretsHeldBack() + " key held") : term.green("0 key")));
        term.card("WATER DOSSIER", term.cyan(streamed ? String.format(Locale.US, "%,d-File Archive", rawFiles) : r.title()),
                head, 78, true);

        // Live Claude Fable 5.2 (1M context window · $8.00 / 1M standard input) comparison card
        double rawCost = rawEstTok * 8.0 / 1_000_000.0;
        double evCost = r.compiledTokens() * 8.0 / 1_000_000.0;
        double fullCost = fullDossierTok * 8.0 / 1_000_000.0;
        boolean overflows = rawEstTok > 1_000_000L;
        String rawLabel = streamed
                ? String.format(Locale.US, "Raw archive (%.0f MB)", rawBytes / (1024.0 * 1024.0))
                : "Raw corpus (" + rawFiles + " file" + (rawFiles == 1 ? "" : "s") + ")";
        String rawTokCol = (streamed ? "~" : "") + formatTokens(rawEstTok);
        String rawWinCol = overflows
                ? String.format(Locale.US, "%.0fx OVER 1M", rawEstTok / 1_000_000.0)
                : formatWindowPct(rawEstTok);
        String rawCostCol = (streamed ? "~" : "") + formatUsd(rawCost) + "/pass";

        List<String> costRows = new ArrayList<>();
        costRows.add(term.dim(String.format(Locale.US, "%-24s %-16s %-18s %s",
                "APPROACH", "TOKENS SENT", "1M WINDOW", "EST. INPUT")));
        costRows.add(term.border("\u2500".repeat(76)));
        costRows.add((overflows ? term.red(String.format("%-24s", rawLabel)) : term.ice(String.format("%-24s", rawLabel)))
                + " " + (overflows ? term.red(String.format("%-16s", rawTokCol)) : String.format("%-16s", rawTokCol))
                + " " + (overflows ? term.red(String.format("%-18s", rawWinCol)) : term.dim(String.format("%-18s", rawWinCol)))
                + " " + (overflows ? term.red(rawCostCol) : term.yellow(rawCostCol)));
        costRows.add(term.green(String.format("%-24s", "water evidence spine"))
                + " " + term.bold(term.green(String.format("%-16s", formatTokens(r.compiledTokens()))))
                + " " + term.green(String.format("%-18s", formatWindowPct(r.compiledTokens())))
                + " " + term.bold(term.green(formatUsd(evCost))));
        costRows.add(term.cyan(String.format("%-24s", "water full dossier"))
                + " " + term.cyan(String.format("%-16s", "~" + formatTokens(fullDossierTok)))
                + " " + term.green(String.format("%-18s", formatWindowPct(fullDossierTok)))
                + " " + term.green("~" + formatUsd(fullCost)));
        costRows.add(term.border("\u2500".repeat(76)));
        costRows.add(term.green(term.bold("Cut " + formatCutPct(totalCutPct))) + "  "
                + term.meter(totalCutPct / 100.0, 28) + "  "
                + term.dim("Local: " + formatDuration(totalMs) + " \u00B7 $0"));
        term.card("Claude Fable 5.2 \u00B7 Cost & Window Impact", term.dim("1M ctx \u00B7 $8/1M input"), costRows, 78, true);

        if (!r.evidence().isEmpty()) {
            List<List<Dossier.CrossLink>> xlinks = Dossier.crossLinks(r.evidence());
            List<String> evRows = new ArrayList<>();
            for (int i = 0; i < r.evidence().size(); i++) {
                Dossier.Evidence ev = r.evidence().get(i);
                String scoreTag = ev.score() > 0 ? term.dim(String.format(Locale.US, " (%.1f)", ev.score())) : "";
                evRows.add(term.cyan("[" + ev.ref() + "]") + scoreTag);
                for (String wline : wrapText(ev.text(), 74)) evRows.add("  " + wline);
                if (!xlinks.get(i).isEmpty()) {
                    StringBuilder lb = new StringBuilder("  ").append(term.lavender("\u2194 "));
                    for (int k = 0; k < xlinks.get(i).size(); k++) {
                        if (k > 0) lb.append(term.dim(" \u00B7 "));
                        Dossier.CrossLink xl = xlinks.get(i).get(k);
                        lb.append(term.cyan("[" + xl.ref() + "]")).append(term.dim(" (" + xl.topic() + ")"));
                    }
                    evRows.add(lb.toString());
                }
                evRows.add("");
            }
            if (!evRows.isEmpty() && evRows.get(evRows.size() - 1).isEmpty()) evRows.remove(evRows.size() - 1);
            term.card("Key Evidence", term.dim(r.evidence().size() + " ranked & linked passages"), evRows, 78, false);
        }

        if (!r.anchors().isEmpty()) {
            List<String> aRows = new ArrayList<>();
            for (Dossier.Anchor a : r.anchors()) {
                aRows.add(term.lavender(a.kind() + " " + a.label()) + " " + term.dim("[" + a.ref() + "]"));
                for (String wline : wrapText(a.summary(), 74)) aRows.add("  " + wline);
            }
            term.card("Formal Claims", term.dim(r.anchors().size() + " declarations"), aRows, 78, false);
        }

        if (!r.bounds().isEmpty()) {
            List<String> bRows = new ArrayList<>();
            for (Dossier.Bound b : r.bounds()) {
                bRows.add(term.green(String.format("%-14s", b.metric())) + " " + term.dim("[" + b.ref() + "]"));
                for (String wline : wrapText(b.context(), 74)) bRows.add("  " + wline);
            }
            term.card("Quantitative Bounds", term.dim(r.bounds().size() + " figures"), bRows, 78, false);
        }

        if (!r.themes().isEmpty() || !r.links().isEmpty()) {
            List<String> cRows = new ArrayList<>();
            if (!r.themes().isEmpty()) {
                StringBuilder tb = new StringBuilder(term.lavender("Themes  "));
                for (int i = 0; i < r.themes().size(); i++) {
                    if (i > 0) tb.append(term.dim(" \u00B7 "));
                    tb.append(term.ice(r.themes().get(i).word())).append(term.dim("(" + r.themes().get(i).paragraphs() + ")"));
                }
                cRows.add(tb.toString());
            }
            if (!r.links().isEmpty()) {
                StringBuilder lb = new StringBuilder(term.lavender("Links   "));
                int lim = Math.min(r.links().size(), 5);
                for (int i = 0; i < lim; i++) {
                    if (i > 0) lb.append(term.dim(" \u00B7 "));
                    Workspace.RelatedWord rw = r.links().get(i);
                    lb.append(term.cyan(rw.via())).append(term.dim("\u2194")).append(term.cyan(rw.word()));
                }
                cRows.add(lb.toString());
            }
            term.card("Concept Network", "", cRows, 78, false);
        }
        out.println(term.dim("  export: --out report.md   |   pipe: --format md / xml / --json   |   web: water ui --big <dir>"));
        out.println();
    }

    private static String formatTokens(long tok) {
        if (tok >= 1_000_000L) return String.format(Locale.US, "%.1fM tok", tok / 1_000_000.0);
        if (tok >= 10_000L) return String.format(Locale.US, "%.1fk tok", tok / 1_000.0);
        return String.format(Locale.US, "%,d tok", tok);
    }

    private static String formatWindowPct(long tok) {
        double pct = tok / 10_000.0;
        if (pct < 0.01) return "<0.01% of 1M";
        if (pct < 1.0) return String.format(Locale.US, "%.2f%% of 1M", pct);
        return String.format(Locale.US, "%.1f%% of 1M", pct);
    }

    private static String formatUsd(double usd) {
        if (usd >= 100.0) return String.format(Locale.US, "$%,.0f", usd);
        if (usd >= 1.0) return String.format(Locale.US, "$%.2f", usd);
        if (usd >= 0.01) return String.format(Locale.US, "$%.3f", usd);
        return String.format(Locale.US, "$%.4f", usd);
    }

    private static String formatCutPct(double pct) {
        if (pct >= 99.95) return String.format(Locale.US, "%.3f%%", Math.min(99.999, pct));
        return String.format(Locale.US, "%.1f%%", pct);
    }

    private static String formatDuration(double ms) {
        if (ms >= 1000.0) return String.format(Locale.US, "%.2f s", ms / 1000.0);
        return String.format(Locale.US, "%.0f ms", ms);
    }

    private static List<String> wrapText(String raw, int width) {
        String flat = raw.replace('\n', ' ').replaceAll("\\s+", " ").strip();
        List<String> lines = new ArrayList<>();
        int i = 0;
        while (i < flat.length()) {
            int end = Math.min(flat.length(), i + width);
            if (end < flat.length()) {
                int sp = flat.lastIndexOf(' ', end);
                if (sp > i + width / 3) end = sp;
            }
            lines.add(flat.substring(i, end).strip());
            i = end;
            while (i < flat.length() && flat.charAt(i) == ' ') i++;
        }
        return lines;
    }

    private int runCompile(List<Path> explicitPaths, List<String> urls, String question, Parsed flags, String channel) throws IOException {
        Config cfg = Config.load(configPath());
        List<Path> roots = (explicitPaths.isEmpty() && urls.isEmpty()) ? libraryPaths(cfg) : explicitPaths;
        if (roots.isEmpty() && urls.isEmpty()) {
            err.println("No library set. Run `water config library ~/Notes` or pass file/folder paths.");
            return 2;
        }
        Workspace w = new Workspace();
        BigCorpus.Stats loaded = loadPathsAndUrls(w, roots, urls, question, flags.json);
        if (loaded.loadedFiles() == 0) {
            err.println("No readable files found in " + (roots.isEmpty() ? urls : roots));
            return 1;
        }
        long budget = flags.budget >= 0 ? flags.budget : cfg.defaultBudget();
        String modelName = flags.model != null ? flags.model : cfg.defaultModel();
        ModelProfile.Family fam = ModelProfile.parseFamily(modelName);
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        ModelProfile.Format fmt = flags.format != null
                ? ("xml".equalsIgnoreCase(flags.format) ? ModelProfile.Format.XML : ModelProfile.Format.MARKDOWN)
                : profile.format();

        var opts = new Workspace.CompileOptions(budget, 30, 0.5, question, flags.seal, true, false,
                0.65, Optimizer.TopicWeighting.IDF, profile, flags.precise);
        OllamaEmbedder embedder = flags.embedModel != null ? new OllamaEmbedder(flags.embedModel) : null;
        Placement.Mode placement = Placement.Mode.parse(flags.placement);
        var p6 = new Workspace.Phase6Options(flags.semantic || embedder != null,
                SemanticScorer.DEFAULT_ALPHA, embedder, placement);
        Workspace.CompileV2Report compiled = w.compileV2(opts, p6);
        Workspace.CompileReport base = compiled.base();
        String formatted = w.formatBriefing(base, fmt, flags.askSafely);
        int sealedCount = 0;
        if (flags.seal) {
            water.clean.Pseudonymizer.Sealed s = w.sealText(formatted, true);
            formatted = s.text();
            sealedCount = s.secretsSealed() + s.personalSealed();
        }
        String merkleRoot = flags.merkle ? w.merkleTree(base).rootHex() : null;

        if (flags.json) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("question", base.purpose());
            payload.put("tokens", compiled.usedTokens());
            payload.put("budget", compiled.budgetTokens());
            payload.put("paragraphs", base.picks().size());
            payload.put("files", base.sources().stream().map(Workspace.SourceUse::name).toList());
            payload.put("heldBack", base.heldBack());
            payload.put("sealed", sealedCount);
            if (p6.semantic()) payload.put("semantic", true);
            if (placement != Placement.Mode.DOCUMENT_ORDER) payload.put("placement", placement.name().toLowerCase());
            if (merkleRoot != null) payload.put("merkleRoot", merkleRoot);
            payload.put("text", formatted);
            out.println(Json.write(payload));
        } else {
            out.println(formatted);
            String summary = base.picks().size()
                    + (base.picks().size() == 1 ? " paragraph" : " paragraphs")
                    + " from " + base.sources().size() + (base.sources().size() == 1 ? " file" : " files")
                    + " \u00B7 " + compiled.usedTokens() + " tokens"
                    + (p6.semantic() ? " \u00B7 semantic" : "")
                    + (placement == Placement.Mode.U_CURVE ? " \u00B7 u-curve" : "")
                    + (sealedCount > 0 ? " \u00B7 " + sealedCount + " value(s) sealed" : "")
                    + (base.heldBack() > 0 ? " \u00B7 " + base.heldBack() + " secret(s) held back" : "")
                    + (merkleRoot != null ? " \u00B7 merkle:" + merkleRoot.substring(0, 12) : "");
            errTerm.bullet("accent", "waterj", summary);
        }

        if (!formatted.isEmpty()) {
            // Always store canonical labeled Markdown for clean format-independent `water diff`.
            String canonicalDiffBase = w.formatBriefing(base, ModelProfile.Format.MARKDOWN, false);
            ledger().saveLastCompile(canonicalDiffBase);
            auditLog().append(new AuditLog.Entry(System.currentTimeMillis() / 1000, channel, base.purpose(),
                    compiled.usedTokens(), base.picks().size(),
                    base.sources().stream().map(Workspace.SourceUse::name).toList(),
                    Ticket.sha256(Ticket.canonical(formatted))));
        }
        return 0;
    }

    private int cmdInspect(List<String> rest, Parsed flags) throws IOException {
        Workspace w = loadWorkspace(rest);
        if (w == null) return 2;
        Workspace.State state = w.state();
        Workspace.CompileReport scan = w.compile(10_000_000, 30, 0.5, "", false);
        Workspace.DriftReport drift = w.drift();
        var numConflicts = w.numericConflicts();
        long hiddenWarnings = state.docs().stream().flatMap(d -> d.notes().stream())
                .filter(n -> n.startsWith("Hidden-text warning")).count();
        if (flags.json) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("state", state);
            m.put("themes", scan.themes());
            m.put("exactDuplicates", scan.exactDuplicates());
            m.put("mostlyRepeated", scan.mostlyRepeated());
            m.put("conflicts", drift.conflicts());
            m.put("numericConflicts", numConflicts);
            m.put("hiddenWarnings", hiddenWarnings);
            m.put("heldBack", scan.heldBack());
            out.println(Json.write(m));
            return 0;
        }
        // The library at a glance, in the same grammar as everything else: what is there, then
        // what an AI would trip over, then what it is about.
        out.println();
        term.bullet("accent", "Library", Repl.count(state.docs().size(), "file", "files") + " \u00B7 "
                + Repl.count(state.paragraphs(), "paragraph", "paragraphs") + " \u00B7 " + Repl.count((int) state.tokens(), "word", "words"));
        int nameW = 0;
        int limit = Math.min(state.docs().size(), 24);
        for (int i = 0; i < limit; i++) nameW = Math.max(nameW, AnswerCheck.shortName(state.docs().get(i).name()).length());
        for (int i = 0; i < limit; i++) {
            Workspace.DocInfo d = state.docs().get(i);
            StringBuilder row = new StringBuilder(cyan(String.format("%-" + nameW + "s", AnswerCheck.shortName(d.name()))));
            row.append(dim(String.format("  %2d\u00B6  %5d words", d.paragraphs(), d.tokens())));
            if (d.locked()) row.append("  ").append(yellow("locked"));
            if (d.secrets() > 0) row.append("  ").append(green(d.secrets() + (d.secrets() == 1 ? " secret held" : " secrets held")));
            if (d.notes().stream().anyMatch(n -> n.startsWith("Hidden-text warning"))) row.append("  ").append(red("hidden text"));
            if (i == 0) term.branch(row.toString()); else term.cont(row.toString());
        }
        if (state.docs().size() > limit) term.cont(dim("and " + (state.docs().size() - limit) + " more"));

        List<String> notes = new ArrayList<>();
        if (!numConflicts.isEmpty()) notes.add(yellow("!") + " " + Repl.count(numConflicts.size(), "number disagrees", "numbers disagree") + " between files");
        if (drift.conflicts() > 0) notes.add(yellow("!") + " " + Repl.count(drift.conflicts(), "paragraph has", "paragraphs have") + " an older version");
        if (scan.exactDuplicates() + scan.mostlyRepeated() > 0) {
            notes.add(dim("\u00B7") + " " + Repl.count(scan.exactDuplicates() + scan.mostlyRepeated(), "repeat", "repeats") + dim(", never sent twice"));
        }
        if (!notes.isEmpty()) {
            out.println();
            term.bullet(numConflicts.isEmpty() && drift.conflicts() == 0 ? "green" : "yellow", "Before it goes to an AI", "/conflicts in water for detail");
            for (int i = 0; i < notes.size(); i++) { if (i == 0) term.branch(notes.get(i)); else term.cont(notes.get(i)); }
        }
        if (!scan.themes().isEmpty()) {
            out.println();
            List<String> words = new ArrayList<>();
            for (int i = 0; i < Math.min(scan.themes().size(), 8); i++) {
                Workspace.Theme th = scan.themes().get(i);
                words.add(th.word() + dim(" " + th.paragraphs()));
            }
            term.bullet("dim", "About", "");
            term.branch(String.join(dim(" \u00B7 "), words));
        }
        out.println();
        return 0;
    }

    private int cmdGet(List<String> rest, Parsed flags) throws IOException {
        List<Path> paths = new ArrayList<>();
        List<String> refs = new ArrayList<>();
        for (String a : rest) {
            Path p = resolvePath(a);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) paths.add(p);
            else refs.add(a);
        }
        Workspace w = loadWorkspace(paths.stream().map(Path::toString).toList());
        if (w == null) return 2;
        McpServer mcp = new McpServer(w, briefings());
        Map<String, Object> args = new LinkedHashMap<>();
        if (!refs.isEmpty()) args.put("refs", refs);
        if (flags.question != null) args.put("question", flags.question);
        if (flags.budget >= 0) args.put("budget", flags.budget);
        if (flags.format != null) args.put("format", flags.format);
        args.put("askSafely", flags.askSafely);
        String text = mcp.getParagraphs(args);
        out.println(flags.json ? Json.write(Map.of("text", text)) : text);
        return 0;
    }

    private int cmdBrief(List<String> rest, Parsed flags) throws IOException {
        BriefingStore store = briefings();
        if (rest.isEmpty() || "list".equals(rest.get(0))) {
            List<BriefingStore.Briefing> list = store.list();
            if (flags.json) { out.println(Json.write(list)); return 0; }
            if (list.isEmpty()) { out.println("No saved briefings. Save one with: water brief save <name> \"<question>\""); return 0; }
            out.println();
            out.println(dim(String.format("  %-16s %7s  %-8s %s", "NAME", "BUDGET", "MODEL", "QUESTION")));
            for (BriefingStore.Briefing b : list) {
                out.printf("  %s %7d  %-8s %s%n", cyan(String.format("%-16s", b.slug())), b.budget(), b.model(), b.purpose());
            }
            out.println();
            return 0;
        }
        if ("save".equals(rest.get(0))) {
            if (rest.size() < 2) { err.println("Usage: water brief save <name> [question]"); return 2; }
            String name = rest.get(1);
            String q = rest.size() > 2 ? String.join(" ", rest.subList(2, rest.size())) : "";
            Config cfg = Config.load(configPath());
            long budget = flags.budget >= 0 ? flags.budget : cfg.defaultBudget();
            String model = flags.model != null ? flags.model : cfg.defaultModel();
            BriefingStore.Briefing saved = store.save(name, q, budget, model, flags.askSafely);
            out.println(flags.json ? Json.write(saved) : "Saved briefing \"" + saved.name() + "\" (" + saved.slug() + ").");
            return 0;
        }
        if ("delete".equals(rest.get(0))) {
            if (rest.size() < 2) { err.println("Usage: water brief delete <name>"); return 2; }
            boolean del = store.delete(rest.get(1));
            out.println(flags.json ? Json.write(Map.of("deleted", del)) : (del ? "Deleted." : "Not found."));
            return del ? 0 : 1;
        }
        BriefingStore.Briefing b = store.load(rest.get(0));
        if (b == null) { err.println("No saved briefing named \"" + rest.get(0) + "\"."); return 1; }
        Parsed overridden = new Parsed(flags.json, b.budget(), b.model(), flags.format, b.askSafely(),
                flags.precise, flags.seal, flags.wipe, flags.semantic, flags.merkle, flags.global,
                flags.embedModel, flags.placement, flags.outDir, flags.question, flags.positionals);
        return runCompile(List.of(), List.of(), b.purpose(), overridden, "brief:" + b.slug());
    }

    private int cmdCheck(List<String> rest, Parsed flags) throws IOException {
        List<Path> corpusPaths = new ArrayList<>();
        String reply = null;
        if (!rest.isEmpty() && !"-".equals(rest.get(0))) {
            Path first = resolvePath(rest.get(0));
            if (Files.isRegularFile(first, LinkOption.NOFOLLOW_LINKS)) {
                reply = Files.readString(first, StandardCharsets.UTF_8);
                for (int i = 1; i < rest.size(); i++) corpusPaths.add(resolvePath(rest.get(i)));
            } else {
                reply = String.join(" ", rest);
            }
        } else {
            reply = readAllStdin();
        }
        Workspace w = loadWorkspace(corpusPaths.stream().map(Path::toString).toList());
        if (w == null) return 2;
        AnswerCheck.Report r = w.checkAnswer(reply);
        if (flags.json) {
            out.println(Json.write(r));
        } else {
            out.println();
            boolean clean = r.missing() == 0 && r.close() == 0 && r.locked() == 0;
            List<String> counts = new ArrayList<>();
            if (r.found() > 0) counts.add(green(r.found() + " found"));
            long wrongCites = r.claims().stream().filter(c -> c.status() == AnswerCheck.Status.CLOSE && c.kind() == AnswerCheck.Kind.CITATION).count();
            if (wrongCites > 0) counts.add(red(wrongCites + (wrongCites == 1 ? " citation does not match" : " citations do not match")));
            if (r.close() - wrongCites > 0) counts.add(yellow((r.close() - wrongCites) + " altered"));
            if (r.missing() > 0) counts.add(red(r.missing() + " missing"));
            if (r.locked() > 0) counts.add(red(r.locked() + " locked"));
            String stats = counts.isEmpty() ? dim("no quotes or citations found") : String.join(dim(" \u00B7 "), counts);
            term.bullet(clean ? "green" : "yellow", "Check", stats + dim(" · " + r.ms() + " ms"));
            for (int i = 0; i < r.claims().size(); i++) {
                AnswerCheck.Claim c = r.claims().get(i);
                String badge = switch (c.status()) {
                    case FOUND -> green("FOUND  ");
                    case CLOSE -> c.kind() == AnswerCheck.Kind.CITATION ? red("WRONG  ") : yellow("ALTERED");
                    case LOCKED -> red("LOCKED ");
                    case MISSING -> red("MISSING");
                };
                String rawShown = c.kind() == AnswerCheck.Kind.QUOTE ? "\"" + c.raw() + "\"" : c.raw();
                if (i == 0) term.branch(badge + "  " + rawShown);
                else term.cont(badge + "  " + rawShown);
                term.cont("         " + dim(c.detail()));
                if (c.status() == AnswerCheck.Status.CLOSE && !c.diff().isEmpty()) {
                    StringBuilder d = new StringBuilder("         diff: ");
                    for (Diff.Segment seg : c.diff()) {
                        if (seg.op() == Diff.Op.EQUAL) d.append(seg.text());
                        else if (seg.op() == Diff.Op.DELETE) d.append(red("-" + seg.text().strip() + " "));
                        else d.append(green("+" + seg.text().strip() + " "));
                    }
                    term.cont(d.toString());
                }
            }
            out.println();
        }
        return (r.missing() == 0 && r.close() == 0 && r.locked() == 0) ? 0 : 1;
    }

    private int cmdVerify(List<String> rest, Parsed flags) throws IOException {
        if (rest.isEmpty()) { err.println("Usage: water verify <ticket> [text-file]"); return 2; }
        String ticket = rest.get(0).strip();
        String text = rest.size() > 1 && !"-".equals(rest.get(1))
                ? Files.readString(resolvePath(rest.get(1)), StandardCharsets.UTF_8)
                : readAllStdin();
        Ticket.Check v = Ticket.check(ticket, text);
        if (flags.json) out.println(Json.write(v));
        else out.println(v.valid() ? "VALID: signature genuine and matches text (" + v.words() + " words, signer " + v.signer() + ")"
                : v.signatureValid() ? "MISMATCH: ticket signature is genuine, but text differs"
                : "INVALID: not a genuine waterj1 ticket");
        return v.valid() ? 0 : 1;
    }

    private int cmdDiff(List<String> rest, Parsed flags) throws IOException {
        String previous = ledger().loadLastCompile();
        Config cfg = Config.load(configPath());
        List<Path> paths = new ArrayList<>();
        List<String> qParts = new ArrayList<>();
        for (String a : rest) {
            Path p = resolvePath(a);
            if (Files.exists(p, LinkOption.NOFOLLOW_LINKS)) paths.add(p);
            else qParts.add(a);
        }
        List<Path> roots = paths.isEmpty() ? libraryPaths(cfg) : paths;
        if (roots.isEmpty()) { err.println("No library set. Run `water config library ~/Notes`."); return 2; }
        Workspace w = new Workspace();
        LibraryLoader.load(w, roots);
        long budget = flags.budget >= 0 ? flags.budget : cfg.defaultBudget();
        var opts = new Workspace.CompileOptions(budget, 30, 0.5, String.join(" ", qParts), false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.CLAUDE), flags.precise);
        String current = w.formatBriefing(w.compileV2(opts).base(), ModelProfile.Format.MARKDOWN, false);
        List<Diff.Segment> segs = Diff.words(previous, current, 20_000);
        if (flags.json) {
            out.println(Json.write(Map.of("hadPrevious", !previous.isEmpty(), "segments", segs)));
            return 0;
        }
        out.println();
        if (previous.equals(current)) {
            out.println(green("No changes") + dim(" since last compile."));
            out.println();
            return 0;
        }
        List<String> prevBlocks = splitBlocks(previous);
        List<String> currBlocks = splitBlocks(current);
        java.util.Set<String> prevSet = new java.util.LinkedHashSet<>(prevBlocks);
        java.util.Set<String> currSet = new java.util.LinkedHashSet<>(currBlocks);
        List<String> removed = prevBlocks.stream().filter(b -> !currSet.contains(b)).toList();
        List<String> added = currBlocks.stream().filter(b -> !prevSet.contains(b)).toList();
        int unchanged = currBlocks.size() - added.size();
        String delta = (removed.isEmpty() ? "" : red("-" + removed.size() + " removed"))
                + (!removed.isEmpty() && !added.isEmpty() ? dim(" \u00B7 ") : "")
                + (added.isEmpty() ? "" : green("+" + added.size() + " added"))
                + dim(" · " + unchanged + " unchanged");
        term.bullet("accent", "Diff vs last compile", delta);
        boolean first = true;
        for (String b : removed) {
            String row = red("- " + oneLinePreview(b));
            if (first) { term.branch(row); first = false; } else term.cont(row);
        }
        for (String b : added) {
            String row = green("+ " + oneLinePreview(b));
            if (first) { term.branch(row); first = false; } else term.cont(row);
        }
        out.println();
        return 0;
    }

    private static List<String> splitBlocks(String text) {
        if (text == null || text.isBlank()) return List.of();
        List<String> out = new ArrayList<>();
        for (String block : text.split("\\n\\n+")) {
            String s = block.strip();
            if (!s.isEmpty() && !s.startsWith("## ") && !s.equals("---")) out.add(s);
        }
        return out;
    }

    private static String oneLinePreview(String s) {
        String flat = s.replace('\n', ' ').replaceAll("\\s+", " ").strip();
        return flat.length() > 110 ? flat.substring(0, 107) + "..." : flat;
    }

    private int cmdLintRules(List<String> rest, Parsed flags) throws IOException {
        RulesLinter.Report report;
        if (rest.isEmpty()) {
            report = RulesLinter.lintRepo(cwd);
        } else if (rest.size() == 1 && Files.isDirectory(resolvePath(rest.get(0)), LinkOption.NOFOLLOW_LINKS)) {
            report = RulesLinter.lintRepo(resolvePath(rest.get(0)));
        } else {
            List<Path> files = rest.stream().map(this::resolvePath).toList();
            report = RulesLinter.lint(cwd, files);
        }
        if (flags.json) {
            out.println(Json.write(report));
        } else {
            if (report.files().isEmpty()) {
                out.println("No rules files found (CLAUDE.md, AGENTS.md, .cursorrules).");
                return 0;
            }
            out.println();
            for (RulesLinter.FileStats fs : report.files()) {
                out.println("  " + cyan(fs.file()) + dim("  ~" + fs.tokens() + " tokens · " + fs.lines() + " lines"));
            }
            out.println();
            if (report.ok()) {
                out.println("  " + green("OK") + "  No issues found.");
            } else {
                for (RulesLinter.Issue i : report.issues()) {
                    String badge = i.severity() == RulesLinter.Severity.ERROR ? red("ERROR") : yellow("WARN ");
                    out.println("  " + badge + "  " + bold(i.code()) + "  " + dim(i.file() + ":" + i.line()));
                    out.println("         " + i.message());
                }
            }
            out.println();
        }
        return report.ok() ? 0 : 1;
    }

    private int cmdConfig(List<String> rest, Parsed flags) throws IOException {
        Config cfg = Config.load(configPath());
        if (rest.isEmpty() || "show".equals(rest.get(0))) {
            out.println(flags.json ? Json.write(cfg) : "libraries=" + cfg.libraries() + " enabled=" + cfg.enabled()
                    + " budget=" + cfg.defaultBudget() + " model=" + cfg.defaultModel() + " minScore=" + cfg.minScore());
            return 0;
        }
        if ("library".equals(rest.get(0)) && rest.size() >= 2) {
            List<String> libs = rest.subList(1, rest.size()).stream().map(s -> resolvePath(s).toString()).toList();
            Config next = cfg.withLibraries(libs);
            next.save(configPath());
            out.println(flags.json ? Json.write(next) : "Library set to: " + String.join(", ", next.libraries()));
            return 0;
        }
        err.println("Usage: water config [show | library <dir...>]");
        return 2;
    }

    private int cmdToggle(boolean on, Parsed flags) throws IOException {
        Config next = Config.load(configPath()).withEnabled(on);
        next.save(configPath());
        out.println(flags.json ? Json.write(Map.of("enabled", on)) : (on ? "waterj auto-context is ON." : "waterj auto-context is OFF."));
        return 0;
    }

    private int cmdWhy(Parsed flags) throws IOException {
        SessionLedger.LastInjection why = ledger().loadLastInjection();
        if (why == null) {
            out.println(flags.json ? "null" : "No hook injections recorded yet.");
            return 0;
        }
        if (flags.json) { out.println(Json.write(why)); return 0; }
        out.println();
        out.println(bold(why.note()));
        out.println(dim("Question: ") + why.question());
        if (!why.picks().isEmpty()) out.println();
        for (SessionLedger.PickExplanation p : why.picks()) {
            out.println("  " + green("+") + " " + cyan(p.file() + " \u00B6" + (p.paragraph() + 1))
                    + dim("  " + p.tokens() + " tok · score " + String.format("%.2f", p.score()) + " · " + p.status()));
        }
        for (SessionLedger.SkipExplanation s : why.skipped()) {
            out.println("  " + dim("- skipped " + s.count() + ": " + s.reason()));
        }
        out.println();
        return 0;
    }

    private int cmdLog(Parsed flags) throws IOException {
        AuditLog log = auditLog();
        if (flags.wipe) {
            boolean wiped = log.wipe();
            out.println(flags.json ? Json.write(Map.of("wiped", wiped)) : (wiped ? "Audit log wiped." : "Audit log was already empty."));
            return 0;
        }
        List<AuditLog.Entry> entries = log.recent(50);
        if (flags.json) { out.println(Json.write(entries)); return 0; }
        if (entries.isEmpty()) { out.println("No contexts logged yet."); return 0; }
        out.println();
        out.println(dim(String.format("  %-14s %5s %7s  %-10s %s", "CHANNEL", "PARAS", "TOKENS", "SHA", "FILES")));
        for (AuditLog.Entry e : entries) {
            String sha = e.sha256().substring(0, Math.min(8, e.sha256().length()));
            out.printf("  %s %5d %7d  %s  %s%n",
                    cyan(String.format("%-14s", e.channel())), e.paragraphs(), e.tokens(),
                    dim(String.format("%-10s", sha)), String.join(", ", e.files()));
        }
        out.println();
        return 0;
    }

    private int cmdDoctor(Parsed flags) throws IOException {
        Config cfg = Config.load(configPath());
        List<Map<String, String>> checks = new ArrayList<>();
        boolean ok = true;
        if (cfg.libraries().isEmpty()) {
            ok = false;
            checks.add(Map.of("status", "WARN", "check", "library", "fix", "water config library ~/Notes"));
        } else {
            for (String lib : cfg.libraries()) {
                boolean exists = Files.exists(Path.of(lib), LinkOption.NOFOLLOW_LINKS);
                if (!exists) ok = false;
                checks.add(Map.of("status", exists ? "OK" : "FAIL", "check", "library:" + lib,
                        "fix", exists ? "" : "water config library <existing-folder>"));
            }
        }
        boolean hasHooks = Files.exists(cwd.resolve(".claude/settings.json"), LinkOption.NOFOLLOW_LINKS);
        checks.add(Map.of("status", hasHooks ? "OK" : "INFO", "check", "claude-hooks",
                "fix", hasHooks ? "" : "water init-agent"));
        boolean hasMcp = Files.exists(cwd.resolve(".mcp.json"), LinkOption.NOFOLLOW_LINKS);
        checks.add(Map.of("status", hasMcp ? "OK" : "INFO", "check", "mcp-config",
                "fix", hasMcp ? "" : "water init-agent"));
        checks.add(Map.of("status", cfg.enabled() ? "OK" : "INFO", "check", "auto-context",
                "fix", cfg.enabled() ? "" : "water on"));

        if (flags.json) {
            out.println(Json.write(Map.of("ok", ok, "checks", checks)));
        } else {
            out.println();
            for (Map<String, String> c : checks) {
                String st = switch (c.get("status")) {
                    case "OK" -> green("OK  ");
                    case "WARN" -> yellow("WARN");
                    case "FAIL" -> red("FAIL");
                    default -> dim("INFO");
                };
                String fix = c.get("fix").isEmpty() ? "" : dim("  ->  ") + c.get("fix");
                out.println("  " + st + "  " + c.get("check") + fix);
            }
            out.println();
        }
        return ok ? 0 : 1;
    }

    /**
     * One line for Claude Code's status bar ({@code "statusLine": {"type": "command", "command":
     * "water statusline"}}). Claude Code pipes the session as JSON on stdin and redraws on every
     * event, so this reads only the small session ledger, never the library, and never fails:
     * a broken status line would be worse than a quiet one.
     */
    private int cmdStatusline() {
        Term t = new Term(out, System.getenv("NO_COLOR") == null);
        String mark = t.accent("\u224B") + " " + t.bold("water");
        try {
            String payload = readAllStdin();
            String sessionId = "default";
            String cwd = "";
            if (!payload.isBlank()) {
                Map<String, Object> in = water.api.Json.asObject(water.api.Json.parse(payload, 12, 262_144));
                sessionId = water.api.Json.asString(in.get("session_id"), "default");
                cwd = water.api.Json.asString(in.get("cwd"), "");
            }
            Config cfg = Config.load(configPath());
            boolean optedOut = !cwd.isBlank() && java.nio.file.Files.exists(Path.of(cwd).resolve(".waterj-off"));
            if (!cfg.enabled() || optedOut) { out.println(mark + t.dim(" paused \u00B7 water on to resume")); return 0; }
            if (cfg.libraries().isEmpty()) { out.println(mark + t.dim(" no library yet \u00B7 water config library <dir>")); return 0; }

            SessionLedger l = ledger();
            int sent = l.loadSent(sessionId).size();
            List<String> bits = new ArrayList<>();
            Path firstLib = Path.of(cfg.libraries().get(0));
            String libName = firstLib.getFileName() != null ? firstLib.getFileName().toString() : firstLib.toString();
            if (cfg.libraries().size() > 1) libName += " +" + (cfg.libraries().size() - 1);
            bits.add(t.cyan(libName));
            bits.add(sent == 0 ? "ready" : sent + (sent == 1 ? " paragraph" : " paragraphs") + " sent this session");
            SessionLedger.LastInjection last = l.loadLastInjection();
            if (last != null && sessionId.equals(last.sessionId())) {
                java.util.LinkedHashSet<String> files = new java.util.LinkedHashSet<>();
                for (SessionLedger.PickExplanation p : last.picks()) files.add(p.file());
                if (!files.isEmpty()) {
                    List<String> names = new ArrayList<>(files);
                    String shown = names.size() <= 2 ? String.join(", ", names) : names.get(0) + " +" + (names.size() - 1);
                    bits.add("last: " + last.sent() + " from " + shown + " (~" + last.tokens() + " tok)");
                }
                int held = 0;
                for (SessionLedger.SkipExplanation sk : last.skipped()) if (sk.reason().startsWith("secret")) held += sk.count();
                if (held > 0) bits.add(t.green(held + " held"));
            }
            out.println(mark + " " + t.dim(String.join(" \u00B7 ", bits)));
        } catch (Exception e) {
            out.println(mark);
        }
        return 0;
    }

    private int cmdHook(List<String> rest) throws IOException {
        if (rest.isEmpty()) { err.println("Usage: water hook <session-start|user-prompt>"); return 2; }
        String payload = readAllStdin();
        Config cfg = Config.load(configPath());
        HookHandler handler = new HookHandler(cfg, ledger(), new SessionStore(home.resolve("session")),
                briefings(), auditLog());
        HookHandler.HookResult res = switch (rest.get(0)) {
            case "session-start" -> handler.onSessionStart(payload);
            case "user-prompt" -> handler.onUserPrompt(payload);
            default -> throw new IllegalArgumentException("unknown hook event: " + rest.get(0));
        };
        out.println(res.toHookJson());
        return 0;
    }

    private int cmdInitAgent(List<String> rest, Parsed flags) throws IOException {
        Config cfg = Config.load(configPath());
        String waterBin = resolveWaterCommand();
        AgentSetup.InstallResult res;
        if (flags.global) {
            Path userHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
            res = AgentSetup.initAgentGlobal(userHome, waterBin, cfg);
        } else {
            Path project = rest.isEmpty() ? cwd : resolvePath(rest.get(0));
            res = AgentSetup.initAgent(project, waterBin, cfg);
        }
        if (flags.json) {
            out.println(Json.write(res));
        } else {
            out.println();
            term.bullet("accent", flags.global ? "water installed globally" : "water installed for this project",
                    "Claude Code \u00B7 Claude Desktop \u00B7 Codex / T3 Code \u00B7 Cursor");
            term.branch(dim("MCP:      ") + cyan("10 tools") + dim(" (incl. list_conflicts, fetch_url, compile_dossier) \u00B7 ")
                    + cyan("4 Prompts") + dim(" \u00B7 ") + cyan("2 Resources"));
            term.cont(dim("Hooks:    ") + "SessionStart + UserPromptSubmit " + dim("(semantic fallback + clash alerts + status line)"));
            if (flags.global) {
                term.cont(dim("Commands: ") + cyan("/water-ask  /water-check  /water-conflicts  /water-dossier  /water-lint  /water-why"));
            }
            for (String f : res.writtenFiles()) term.cont(green("+ ") + dim(f));
            term.cont("");
            term.cont(res.preview());
            out.println();
        }
        return 0;
    }

    private int cmdUninstallAgent(List<String> rest, Parsed flags) throws IOException {
        AgentSetup.UninstallResult res;
        if (flags.global) {
            Path userHome = Path.of(System.getProperty("user.home", ".")).toAbsolutePath().normalize();
            res = AgentSetup.uninstallAgentGlobal(userHome);
        } else {
            Path project = rest.isEmpty() ? cwd : resolvePath(rest.get(0));
            res = AgentSetup.uninstallAgent(project);
        }
        if (flags.json) {
            out.println(Json.write(res));
        } else {
            out.println("Removed waterj agent integration:");
            for (String f : res.updatedFiles()) out.println("  ~ cleaned " + f);
            for (String f : res.removedFiles()) out.println("  - deleted " + f);
        }
        return 0;
    }

    private static String resolveWaterCommand() {
        Path installed = Path.of(System.getProperty("user.home", ""), ".local", "bin", "water");
        if (Files.isExecutable(installed)) return installed.toAbsolutePath().normalize().toString();
        return "water";
    }

    private int cmdSkill(List<String> rest, Parsed flags) throws IOException {
        if (rest.isEmpty()) { err.println("Usage: water skill <source-dir> [--out <dir>]"); return 2; }
        Path src = resolvePath(rest.get(0));
        Path dst = flags.outDir != null ? resolvePath(flags.outDir) : src.resolve("skill-out");
        AgentSetup.SkillResult res = AgentSetup.compileSkill(src, dst, rest.size() > 1 ? rest.get(1) : "");
        if (flags.json) out.println(Json.write(Map.of("skillFile", res.skillFile().toString(), "references", res.references(), "tokens", res.tokens())));
        else out.println("Compiled skill to " + res.skillFile() + " (" + res.references() + " reference files, ~" + res.tokens() + " overview tokens)");
        return 0;
    }

    private int cmdProve(List<String> rest, Parsed flags) throws IOException {
        if (rest.isEmpty()) {
            err.println("Usage: water prove <file ¶n> [paths...] --question \"...\"");
            return 2;
        }
        String targetKey = rest.get(0).replace(" p", " \u00B6").replace(" #", " \u00B6");
        List<String> pathArgs = rest.size() > 1 ? rest.subList(1, rest.size()) : List.of();
        Workspace w = loadWorkspace(pathArgs);
        if (w == null) return 2;
        Config cfg = Config.load(configPath());
        long budget = flags.budget >= 0 ? flags.budget : cfg.defaultBudget();
        ModelProfile profile = ModelProfile.of(ModelProfile.Family.CLAUDE);
        String q = flags.question != null ? flags.question : "";
        var opts = new Workspace.CompileOptions(budget, 30, 0.5, q, false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, profile, flags.precise);
        var p6 = new Workspace.Phase6Options(flags.semantic, SemanticScorer.DEFAULT_ALPHA,
                flags.embedModel != null ? new OllamaEmbedder(flags.embedModel) : null,
                Placement.Mode.parse(flags.placement));
        Workspace.CompileV2Report compiled = w.compileV2(opts, p6);
        MerkleTree tree = w.merkleTree(compiled.base());
        MerkleTree.InclusionProof inc = tree.proveInclusion(targetKey);
        if (inc != null) {
            boolean ok = MerkleTree.verifyInclusion(tree.rootHex(), inc);
            if (flags.json) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("kind", "inclusion");
                m.put("verified", ok);
                m.put("proof", inc);
                out.println(Json.write(m));
            } else {
                out.println(green("INCLUSION PROVEN") + "  " + cyan(targetKey) + "  root=" + tree.rootHex().substring(0, 16) + "  steps=" + inc.path().size());
            }
            return ok ? 0 : 1;
        }
        MerkleTree.ExclusionProof exc = tree.proveExclusion(targetKey);
        boolean ok = MerkleTree.verifyExclusion(tree.rootHex(), exc);
        if (flags.json) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("kind", "exclusion");
            m.put("verified", ok);
            m.put("proof", exc);
            out.println(Json.write(m));
        } else {
            out.println(yellow("EXCLUSION PROVEN") + "  " + cyan(targetKey) + " not in root=" + tree.rootHex().substring(0, 16));
        }
        return ok ? 0 : 1;
    }

    private int cmdMcp(List<String> rest) throws IOException {
        Workspace w = new Workspace();
        List<Path> roots = rest.isEmpty() ? libraryPaths(Config.load(configPath())) : rest.stream().map(this::resolvePath).toList();
        BigCorpus.Stats stats = roots.isEmpty() ? null : BigCorpus.loadSmart(w, roots, "", 48, 8L << 20);
        McpServer server = new McpServer(w, briefings(), roots, stats);
        BufferedReader br = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        PrintWriter pw = new PrintWriter(new OutputStreamWriter(out, StandardCharsets.UTF_8), true);
        server.serve(br, pw);
        return 0;
    }

    // ---- helpers -------------------------------------------------------------------------

    private Workspace loadWorkspace(List<String> pathArgs) throws IOException {
        List<Path> roots = pathArgs.isEmpty()
                ? libraryPaths(Config.load(configPath()))
                : pathArgs.stream().map(this::resolvePath).toList();
        if (roots.isEmpty()) {
            err.println("No library set. Run `water config library ~/Notes` or pass file/folder paths.");
            return null;
        }
        Workspace w = new Workspace();
        LibraryLoader.load(w, roots);
        return w;
    }

    private Path configPath() { return home.resolve("config.json"); }
    private SessionLedger ledger() { return new SessionLedger(home.resolve("sessions")); }
    private BriefingStore briefings() { return new BriefingStore(home.resolve("briefings")); }
    private AuditLog auditLog() { return new AuditLog(home.resolve("audit.jsonl")); }

    private List<Path> libraryPaths(Config cfg) {
        return cfg.libraries().stream().map(Path::of).toList();
    }

    private Path resolvePath(String raw) {
        Path p = Path.of(raw);
        return p.isAbsolute() ? p.normalize() : cwd.resolve(p).normalize();
    }

    private String readAllStdin() throws IOException {
        byte[] bytes = in.readNBytes(Workspace.MAX_DOCUMENT_BYTES);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private record Parsed(boolean json, long budget, String model, String format, boolean askSafely,
                          boolean precise, boolean seal, boolean wipe, boolean semantic, boolean merkle,
                          boolean global, String embedModel, String placement, String outDir, String question,
                          List<String> positionals) {}

    private static Parsed parseFlags(String[] args) {
        boolean json = false, askSafely = false, precise = false, seal = false, wipe = false;
        boolean semantic = false, merkle = false, global = false;
        long budget = -1;
        String model = null, format = null, embedModel = null, placement = null, outDir = null, question = null;
        List<String> pos = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            String a = args[i];
            switch (a) {
                case "--json" -> json = true;
                case "--ask-safely" -> askSafely = true;
                case "--precise" -> precise = true;
                case "--seal" -> seal = true;
                case "--wipe" -> wipe = true;
                case "--semantic" -> semantic = true;
                case "--merkle" -> merkle = true;
                case "--global", "-g" -> global = true;
                case "--budget" -> budget = parseLongArg(args, ++i, "--budget");
                case "--model" -> model = requireArg(args, ++i, "--model");
                case "--format" -> format = requireArg(args, ++i, "--format");
                case "--embed-model" -> embedModel = requireArg(args, ++i, "--embed-model");
                case "--placement" -> placement = requireArg(args, ++i, "--placement");
                case "--out" -> outDir = requireArg(args, ++i, "--out");
                case "--question", "-q" -> question = requireArg(args, ++i, a);
                default -> pos.add(a);
            }
        }
        return new Parsed(json, budget, model, format, askSafely, precise, seal, wipe, semantic, merkle,
                global, embedModel, placement, outDir, question, List.copyOf(pos));
    }

    private static String requireArg(String[] args, int idx, String flag) {
        if (idx >= args.length) throw new IllegalArgumentException(flag + " requires a value");
        return args[idx];
    }

    private static long parseLongArg(String[] args, int idx, String flag) {
        try { return Long.parseLong(requireArg(args, idx, flag)); }
        catch (NumberFormatException e) { throw new IllegalArgumentException(flag + " must be a whole number"); }
    }

    private void printUsage() {
        out.println("""
                water — local privacy firewall & fact-checker for Claude, T3 Code, Codex & Cursor
                Seals secrets before they leave · catches AI misquotes in 3 ms · cuts wasted prompt tokens.

                Core Workflow:
                  water                          Open the interactive Nordic terminal HUD
                  water config library <dir...>  Point water at your notes, PDFs, or Obsidian vault
                  water init-agent --global      Plug into Claude Desktop, Claude Code, T3 Code, Codex & Cursor
                  water ask [question]           Compile context from library (pipe: pbpaste | water ask --seal | pbcopy)
                  water check [reply-file|-]     Verify quotes & [file ¶n] citations (catches 1-word lies + fakes)
                  water lint-rules [dir]         Lint CLAUDE.md / AGENTS.md / .cursorrules for rot & secrets
                  water ui [--vault dir]         Start the local loopback web workbench & Obsidian sync

                Trust, Inspection & Control:
                  water inspect [paths...]       Corpus TOC: files, duplicates, draft/number conflicts, secrets
                  water on | off                 Pause or resume auto-context hooks (writes .waterj-off)
                  water why | log [--wipe]       Inspect last injection or local audit trail
                  water doctor                   Diagnose setup with exact fix commands
                  water uninstall-agent [--global]  Cleanly remove only what init-agent added

                Power & Verification Tools:
                  water <path...> "question"     One-off compile on explicit files or folders
                  water dossier [paths...] [q]   Generate strict Evidence Dossier (--out report.md)
                  water get <refs...>            Fetch exact paragraphs (e.g. 'notes.md ¶1')
                  water brief [list|save|delete|<name>]  Reusable saved briefing recipes
                  water diff [paths...]          Word diff vs last compiled context
                  water prove <file ¶n> [paths]  Cryptographic Merkle inclusion/exclusion proof
                  water verify <ticket> [file]   Verify an Ed25519 signed waterj1 ticket
                  water skill <dir> [--out dir]  Compile a folder into a portable Agent Skill
                  water mcp [paths...]           Run the zero-dependency stdio MCP server

                Key Flags: --seal  --ask-safely  --semantic  --budget N  --model claude|gpt|gemini|local
                           --format md|xml  --json  --out <path>  --precise  --placement u-curve  --merkle""");
    }
}
