package water.cli;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import water.AuditLog;
import water.Config;
import water.LibraryLoader;
import water.SessionLedger;
import water.Workspace;
import water.clean.DriftRadar;
import water.clean.NumericConflict;
import water.clean.Pseudonymizer;
import water.clean.SemanticScorer;
import water.compile.AnswerCheck;
import water.compile.Dossier;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.compile.Placement;
import water.seal.MerkleTree;
import water.seal.Ticket;

/**
 * The interactive shell you get from {@code water} on a terminal (or {@code water repl}).
 *
 * <p>It is built the way Claude Code's own terminal is: a rounded welcome card, a boxed prompt
 * that folds back into a plain {@code > question} line once you press Enter, every result as a
 * {@code ⏺} action with {@code ⎿} details under it, one accent colour, and a quiet footer that
 * says how the next briefing will be made. Type a question to build a briefing, or a slash
 * command ({@code /help} lists them). The old live dashboard is still there as {@code /dash}.
 */
public final class Repl {

    private final Cli cli;
    private final Path home;
    private final Path cwd;
    private final InputStream in;
    private final PrintStream out;
    private final Term term;

    private Config config;
    private Workspace workspace = new Workspace();
    private long budget;
    private String model;
    private boolean askSafely;
    private boolean semantic = true;
    private boolean seal;
    private Placement.Mode placement = Placement.Mode.DOCUMENT_ORDER;
    private String lastQuestion = "";
    private String lastBriefing = "";
    private Workspace.CompileReport lastReport;
    private MerkleTree lastMerkle;
    private long lastTokens;
    private int lastCutPct = -1;
    private int lastPicks;
    private double lastMs;
    private long lastElbow;
    private long lastResolvedBudget;
    private Animator animator;

    public Repl(Cli cli, Path home, Path cwd, InputStream in, PrintStream out, Term term) {
        this.cli = cli;
        this.home = home;
        this.cwd = cwd;
        this.in = in;
        this.out = out;
        this.term = term;
    }

    public int run() throws IOException {
        config = Config.load(home.resolve("config.json"));
        budget = config.defaultBudget();
        model = config.defaultModel();
        spin("Reading your library", this::reloadLibrary);

        try (Animator anim = new Animator(out, term)) {
            this.animator = anim;           // only /dash draws with it; the shell itself stays still
            welcome();

            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            while (true) {
                String line = prompt(reader);
                if (line == null) { out.println(); return 0; }
                String input = line.strip();
                if (input.isEmpty()) continue;

                if (input.startsWith("/") || input.equals("?")) {
                    if (!handleSlash(input)) return 0;
                } else {
                    compileQuestion(input);
                }
                out.println();
            }
        }
    }

    /** Runs slow work under a spinner that shows only if the work outlasts a blink. */
    private void spin(String verb, Runnable work) {
        Spinner sp = Spinner.start(out, term, verb);
        try { work.run(); } finally { sp.close(); }
    }

    // ---- the welcome card ---------------------------------------------------------------------

    private int cardWidth() { return Math.min(Term.width() - 4, 72); }

    private void welcome() {
        int w = cardWidth();
        Workspace.State st = workspace.state();
        List<String> rows = new ArrayList<>();
        rows.add(term.accent("\u224B") + " " + term.bold("Welcome to water"));
        rows.add("");
        rows.add("  " + term.dim("/help for commands, or just type a question"));
        rows.add("");
        if (config.libraries().isEmpty()) {
            rows.add("  " + term.dim("library  ") + term.yellow("none yet"));
        } else {
            rows.add("  " + term.dim("library  ") + shortLibraries(config.libraries()));
            rows.add("  " + term.dim("         " + count(st.docs().size(), "file", "files") + " \u00B7 "
                    + count(st.paragraphs(), "paragraph", "paragraphs") + " \u00B7 " + count((int) st.tokens(), "word", "words")));
        }
        out.println();
        for (String l : term.roundBox(rows, w, true)) out.println(l);
        out.println();

        if (config.libraries().isEmpty() || st.docs().isEmpty()) {
            out.println(" " + term.dim("Tips for getting started:"));
            out.println();
            out.println("  1. Point water at your notes: " + term.cyan("/library ~/notes"));
            out.println("  2. Ask a question. water picks the paragraphs that answer it");
            out.println("  3. " + term.cyan("/copy") + " it into Claude, then " + term.cyan("/check") + " what comes back");
            out.println();
            return;
        }
        List<String> notes = healthNotes();
        if (!notes.isEmpty()) {
            out.println(" " + term.dim("Before you ask:"));
            out.println();
            for (String n : notes) out.println("  " + n);
            out.println();
        }
    }

    /** One line per thing in the library an AI would trip over, each pointing at its command. */
    private List<String> healthNotes() {
        List<String> notes = new ArrayList<>();
        int clashes = workspace.numericConflicts().size();
        Workspace.DriftReport drift = workspace.drift();
        if (clashes > 0) {
            notes.add(term.yellow("!") + " " + count(clashes, "number disagrees", "numbers disagree") + " between your files"
                    + "   " + term.dim("/conflicts"));
        } else if (drift.conflicts() > 0) {
            notes.add(term.yellow("!") + " " + count(drift.conflicts(), "paragraph has", "paragraphs have") + " an older version"
                    + "   " + term.dim("/conflicts"));
        }
        List<Workspace.SecretHint> secrets = workspace.secretLocations();
        if (!secrets.isEmpty()) {
            notes.add(term.green("\u2713") + " " + count(secrets.size(), "secret", "secrets") + " found, held back unless you "
                    + term.cyan("/seal"));
        }
        for (Workspace.DocInfo d : workspace.state().docs()) {
            if (d.locked()) continue;
            boolean talks = d.notes().stream().anyMatch(n -> n.startsWith("Hidden-text warning") && n.contains("instruction-like"));
            if (talks) notes.add(term.red("!") + " " + AnswerCheck.shortName(d.name()) + " hides text that talks to the AI");
        }
        return notes;
    }

    // ---- the prompt -----------------------------------------------------------------------------

    /**
     * Draws the boxed prompt, reads one line, then folds the box back into {@code > question}.
     * The box is drawn first and the cursor placed inside it; the terminal echoes what you type
     * over the blank space, so the border stays put without raw-mode key handling. Without a
     * colour terminal (piped, tests, {@code NO_COLOR}) it is a plain {@code > }.
     */
    private String prompt(BufferedReader reader) throws IOException {
        if (!term.color()) {
            out.print("> ");
            out.flush();
            return reader.readLine();
        }
        int cols = Term.width();
        int w = Math.min(cols - 4, 100);
        List<String> box = term.roundBox(List.of(""), w, false);
        out.println(box.get(0));
        out.println(box.get(1));
        out.println(box.get(2));
        out.println(footer(w + 4));
        out.print("\u001B[3A\u001B[3G" + term.dim(">") + " ");
        out.flush();
        String line = reader.readLine();
        if (line == null) return null;
        int typedRows = Math.max(1, (4 + line.length() + cols - 1) / cols);
        // The cursor is now on the line after the last typed row: climb to the box's top edge and clear.
        out.print("\u001B[" + (typedRows + 1) + "A\r\u001B[J");
        if (!line.isBlank()) out.println(term.dim(">") + " " + line.strip());
        out.flush();
        return line;
    }

    /** Under the prompt: where help is on the left, how the next briefing will be made on the right. */
    private String footer(int width) {
        String left = "  " + term.dim("? /help \u00B7 /copy \u00B7 /check");
        List<String> bits = new ArrayList<>();
        bits.add(modelName(model));
        bits.add(budget == 0 ? "auto size" : budget + " tokens");
        bits.add(seal ? "secrets sealed" : "secrets held");
        if (askSafely) bits.add("ask safely");
        String right = term.dim(String.join(" \u00B7 ", bits));
        int gap = Math.max(2, width - Term.visibleLength(left) - Term.visibleLength(right));
        return left + " ".repeat(gap) + right;
    }

    /** Renders the exact 17-row Nordic 4-widget HUD (80 columns wide, rows 1..17). */
    private void drawHud() {
        Workspace.State st = workspace.state();
        List<String> art = animator != null ? animator.waterFrame(0) : term.waterArt();
        Workspace.CompileReport scan = st.docs().isEmpty() ? null : workspace.compile(10_000_000, 30, 0.5, "", false);
        Workspace.DriftReport drift = st.docs().isEmpty() ? null : workspace.drift();
        int numConf = st.docs().isEmpty() ? 0 : workspace.numericConflicts().size();
        long hiddenWarn = st.docs().stream().flatMap(d -> d.notes().stream())
                .filter(n -> n.startsWith("Hidden-text warning")).count();

        // Top-left: fastfetch-style flowing water emblem + telemetry + Nordic palette bar (inner 48 -> total 52)
        String libShort = config.libraries().isEmpty() ? "none (/library <dir>)" : shortLibraries(config.libraries());
        if (libShort.length() > 22) libShort = "\u2026" + libShort.substring(libShort.length() - 21);
        List<String> pills = new ArrayList<>();
        if (semantic) pills.add(term.cyan("sem"));
        if (seal) pills.add(term.green("seal"));
        if (askSafely) pills.add(term.green("safe"));
        if (placement == Placement.Mode.U_CURVE) pills.add(term.lavender("U"));
        String modeTail = pills.isEmpty() ? "" : " \u00B7 " + String.join(" ", pills);

        String cleanLine;
        if (scan == null) {
            cleanLine = term.dim("empty");
        } else {
            StringBuilder cb = new StringBuilder();
            cb.append(scan.exactDuplicates()).append("d ");
            cb.append(drift.conflicts() + numConf > 0
                    ? term.yellow((drift.conflicts() + numConf) + " conf") : term.green("0 conf"));
            cb.append(" ");
            cb.append(scan.heldBack() > 0 ? term.red(scan.heldBack() + " key") : term.green("0 key"));
            if (hiddenWarn > 0) cb.append(" ").append(term.yellow(hiddenWarn + " hid"));
            cleanLine = cb.toString();
        }
        List<String> meta = List.of(
                term.ice(term.bold("water")) + term.dim("@") + term.cyan("local") + term.dim("  v2.0"),
                term.lavender("lib    ") + (config.libraries().isEmpty() ? term.yellow(libShort) : term.ice(libShort)),
                term.lavender("files  ") + st.docs().size() + " files \u00B7 " + st.paragraphs() + " \u00B6",
                term.lavender("target ") + modelLabel(model),
                term.lavender("budget ") + (budget == 0 ? "auto" : budget + "t") + modeTail,
                term.lavender("clean  ") + cleanLine,
                term.paletteBar());

        List<String> leftTop = new ArrayList<>(7);
        for (int i = 0; i < 7; i++) leftTop.add(art.get(i) + " " + meta.get(i));

        // Top-right: big block numeral widget (inner 22 -> total 26; 52 + 2 + 26 = 80)
        boolean hasCompile = lastCutPct >= 0;
        long metricNum = hasCompile ? lastTokens : st.tokens();
        String bigVal = metricNum >= 10_000 ? (metricNum / 1000) + "k" : String.valueOf(metricNum);
        List<String> rightTop = new ArrayList<>();
        rightTop.add("");
        rightTop.addAll(term.bigMetric(bigVal, 22));
        rightTop.add("");
        if (hasCompile) {
            rightTop.add(term.center(term.ice("tokens") + term.dim(" \u00B7 " + lastCutPct + "% cut"), 22));
            rightTop.add(term.center(lastTokens <= 6144 ? term.green("fits Claude & 8k") : term.yellow("fits Claude"), 22));
        } else {
            rightTop.add(term.center(term.dim(st.docs().isEmpty() ? "drop a /library" : "words indexed"), 22));
            rightTop.add("");
        }

        List<String> topLeftBox = term.renderBox("water", term.dim("fastfetch"), Term.padRows(leftTop, 7), 48, false);
        List<String> topRightBox = term.renderBox("", "", Term.padRows(rightTop, 7), 22, false);
        term.tile(topLeftBox, topRightBox, 2);

        // Bottom row: cava-style flowing vertical spectrum (inner 36 -> 40) + Files/Compiled (inner 34 -> 38; 40+2+38 = 80)
        List<Double> initialBars = new ArrayList<>();
        for (Workspace.DocInfo d : st.docs()) initialBars.add((double) d.tokens());
        List<String> cavaRows = new ArrayList<>();
        cavaRows.addAll(term.verticalBars(buildSpectrum(initialBars, 18), 4, 18));
        cavaRows.add(hasCompile
                ? term.dim(lastPicks + " \u00B6 \u00B7 " + String.format("%.1f ms", lastMs) + " \u00B7 elbow ~" + lastElbow)
                : term.dim(st.docs().isEmpty() ? "idle wave" : "corpus density \u00B7 " + st.vocabulary() + " words"));

        List<String> fileRows = new ArrayList<>();
        if (st.docs().isEmpty()) {
            fileRows.add(term.dim("No files loaded yet."));
            fileRows.add(term.dim("Run /library ./samples"));
        } else {
            long maxTok = st.docs().stream().mapToLong(Workspace.DocInfo::tokens).max().orElse(1);
            int shown = Math.min(st.docs().size(), 4);
            for (int i = 0; i < shown; i++) {
                Workspace.DocInfo d = st.docs().get(i);
                String sn = AnswerCheck.shortName(d.name());
                if (sn.length() > 14) sn = sn.substring(0, 13) + "\u2026";
                fileRows.add(term.cyan(String.format("%-14s", sn)) + " "
                        + term.meter((double) d.tokens() / maxTok, 8) + term.dim(String.format(" %4dw", d.tokens())));
            }
            if (st.docs().size() > shown) {
                fileRows.add(term.dim("+" + (st.docs().size() - shown) + " more file(s)"));
            } else if (hasCompile && lastResolvedBudget > 0) {
                double ratio = (double) lastTokens / lastResolvedBudget;
                fileRows.add(term.lavender("cap ") + term.meter(ratio, 12) + term.dim(" " + lastTokens + "/" + lastResolvedBudget));
            }
        }

        String specTitle = hasCompile ? "Compiled" : "Spectrum";
        String specBadge = animator != null && animator.active() ? term.cyan("live") : term.dim("local");
        List<String> botLeft = term.renderBox(specTitle, specBadge, Term.padRows(cavaRows, 5), 36, false);
        List<String> botRight = term.renderBox("Files", term.cyan(st.docs().size() + " loaded"), Term.padRows(fileRows, 5), 34, true);
        term.tile(botLeft, botRight, 2);

        out.println(term.dim("  ask anything  \u00B7  /conflicts  \u00B7  /seal  \u00B7  /prove  \u00B7  /check  \u00B7  /help"));
    }

    private void syncSpectrumFromCorpus(boolean surge) {
        if (animator == null) return;
        List<Double> vals = new ArrayList<>();
        for (Workspace.DocInfo d : workspace.state().docs()) vals.add((double) Math.max(1, d.tokens()));
        animator.setSpectrum(vals, surge);
    }

    private static List<Double> buildSpectrum(List<Double> raw, int targetBars) {
        if (raw.isEmpty()) return List.of();
        if (raw.size() >= targetBars) return raw;
        List<Double> out = new ArrayList<>(targetBars);
        for (int i = 0; i < targetBars; i++) {
            double pos = (double) i / Math.max(1, targetBars - 1) * (raw.size() - 1);
            int lo = (int) Math.floor(pos), hi = Math.min(raw.size() - 1, lo + 1);
            double frac = pos - lo;
            double v = raw.get(lo) * (1.0 - frac) + raw.get(hi) * frac;
            // Subtle harmonic ripple so sparse 2-3 file spectra remain readable as bars
            double wave = 0.85 + 0.15 * Math.sin(i * 1.1);
            out.add(Math.max(1.0, v * wave));
        }
        return out;
    }

    private boolean handleSlash(String input) throws IOException {
        String[] parts = input.split("\\s+", 2);
        String cmd = parts[0].toLowerCase(Locale.ROOT);
        String arg = parts.length > 1 ? parts[1].strip() : "";

        switch (cmd) {
            case "/quit", "/exit", "/q" -> {
                out.println(term.dim("  See you."));
                return false;
            }
            case "/dash" -> {
                out.println();
                drawHud();
            }
            case "/help", "/h", "?" -> printHelp();
            case "/copy", "/c" -> animator.printInScroll(this::copyLastBriefing);
            case "/full", "/f" -> animator.printInScroll(() -> {
                if (lastBriefing.isEmpty()) term.bullet("yellow", "No briefing yet", "type a question first");
                else { out.println(); out.println(lastBriefing); out.println(); }
            });
            case "/inspect" -> animator.printInScroll(() -> cli.run(arg.isEmpty() ? new String[] {"inspect"} : new String[] {"inspect", arg}));
            case "/diff" -> animator.printInScroll(() -> cli.run(arg.isEmpty() ? new String[] {"diff", lastQuestion} : new String[] {"diff", arg}));
            case "/lint", "/lint-rules" -> animator.printInScroll(() -> cli.run(arg.isEmpty() ? new String[] {"lint-rules"} : new String[] {"lint-rules", arg}));
            case "/why" -> animator.printInScroll(() -> cli.run(new String[] {"why"}));
            case "/log" -> animator.printInScroll(() -> cli.run(arg.equals("--wipe") ? new String[] {"log", "--wipe"} : new String[] {"log"}));
            case "/doctor" -> animator.printInScroll(() -> cli.run(new String[] {"doctor"}));
            case "/ask-safely" -> {
                askSafely = !askSafely;
                setting("Ask safely " + onOff(askSafely), askSafely ? "the AI is told to cite [file \u00B6n] and say when it does not know" : "");
            }
            case "/semantic" -> {
                semantic = !semantic;
                setting("Meaning match " + onOff(semantic), semantic ? "related words count, not just the ones you typed" : "your exact words only");
            }
            case "/u-curve", "/ucurve" -> {
                placement = placement == Placement.Mode.U_CURVE ? Placement.Mode.DOCUMENT_ORDER : Placement.Mode.U_CURVE;
                setting("Order: " + (placement == Placement.Mode.U_CURVE ? "best at both ends" : "as in your files"),
                        placement == Placement.Mode.U_CURVE ? "models read the start and end most closely" : "");
            }
            case "/seal" -> {
                seal = !seal;
                setting("Sealing " + onOff(seal), seal ? "secrets go out as <API_KEY_1>; /unseal puts them back, on this computer"
                        : "secrets are held back again");
            }
            case "/unseal" -> animator.printInScroll(() -> {
                if (arg.isEmpty()) {
                    term.bullet("yellow", "Paste the AI's answer after /unseal", "placeholders like <API_KEY_1> get their real values back");
                } else {
                    Pseudonymizer.Unsealed restored = workspace.unsealText(arg);
                    term.bullet("green", "Unsealed", count(restored.restored(), "value", "values") + " put back, on this computer only");
                    term.branch(restored.text());
                }
            });
            case "/conflicts" -> animator.printInScroll(this::printConflicts);
            case "/prove" -> animator.printInScroll(() -> printMerkleProof(arg));
            case "/dossier" -> animator.printInScroll(() -> runDossier(arg));
            case "/budget" -> {
                if (arg.equalsIgnoreCase("auto") || arg.equals("0")) {
                    budget = 0;
                    setting("Budget set to auto", "stops where more words stop adding much");
                } else {
                    try {
                        long v = Long.parseLong(arg);
                        if (v < 50 || v > 100_000) throw new NumberFormatException();
                        budget = v;
                        setting("Budget set to " + budget + " tokens", "");
                    } catch (NumberFormatException e) {
                        term.bullet("yellow", "Budget is a number from 50 to 100000, or auto", "/budget 800");
                        return true;
                    }
                }
            }
            case "/model" -> {
                ModelProfile.Family fam = ModelProfile.parseFamily(arg);
                if (fam == null) {
                    term.bullet("yellow", "Which AI is it for?", "/model claude, gpt, gemini or local");
                    return true;
                }
                model = fam.name().toLowerCase(Locale.ROOT);
                setting("Briefings now for " + modelLabel(model), "");
            }
            case "/library" -> {
                if (arg.isEmpty()) {
                    term.bullet("dim", "Library", config.libraries().isEmpty() ? "none yet: /library ~/notes" : shortLibraries(config.libraries()));
                    return true;
                }
                List<String> libs = new ArrayList<>();
                for (String tok : arg.split("\\s+")) {
                    Path p = Path.of(tok);
                    libs.add((p.isAbsolute() ? p : cwd.resolve(p)).normalize().toString());
                }
                config = config.withLibraries(libs);
                config.save(home.resolve("config.json"));
                spin("Reading your library", this::reloadLibrary);
                lastCutPct = -1;
                Workspace.State st = workspace.state();
                term.bullet("green", "Library set", shortLibraries(config.libraries()));
                term.branch(count(st.docs().size(), "file", "files") + " \u00B7 " + count(st.paragraphs(), "paragraph", "paragraphs")
                        + " \u00B7 " + count((int) st.tokens(), "word", "words"));
                for (String n : healthNotes()) term.cont(n);
            }
            case "/check" -> {
                if (arg.isEmpty()) {
                    term.bullet("yellow", "Paste the AI's answer after /check", "every quote and [file \u00B6n] is checked against your files");
                    return true;
                }
                cli.run(new String[] {"check", arg});
            }
            case "/brief" -> {
                if (arg.isEmpty()) cli.run(new String[] {"brief", "list"});
                else {
                    String[] sub = arg.split("\\s+");
                    String[] full = new String[sub.length + 1];
                    full[0] = "brief";
                    System.arraycopy(sub, 0, full, 1, sub.length);
                    cli.run(full);
                }
            }
            default -> term.bullet("yellow", "No command called " + cmd, "/help lists them");
        }
        return true;
    }

    private void compileQuestion(String question) throws IOException {
        if (workspace.state().docs().isEmpty()) {
            term.bullet("yellow", "No files yet", "/library ~/notes points water at a folder");
            return;
        }
        ModelProfile.Family fam = ModelProfile.parseFamily(model);
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        var opts = new Workspace.CompileOptions(budget, 30, 0.5, question, seal, true, true,
                0.65, Optimizer.TopicWeighting.IDF, profile, false);
        var p6 = new Workspace.Phase6Options(semantic, SemanticScorer.DEFAULT_ALPHA, null, placement);
        Workspace.CompileV2Report compiled = workspace.compileV2(opts, p6);
        Workspace.CompileReport base = compiled.base();

        if (base.picks().isEmpty()) {
            term.bullet("yellow", "Nothing in your files answers that", "try other words, or /budget auto");
            return;
        }

        lastQuestion = question;
        lastReport = base;
        lastMerkle = workspace.merkleTree(base);
        String formatted = workspace.formatBriefing(base, profile.format(), askSafely);
        int sealedCount = 0;
        if (seal) {
            Pseudonymizer.Sealed s = workspace.sealText(formatted, true);
            formatted = s.text();
            sealedCount = s.secretsSealed() + s.personalSealed();
        }
        lastBriefing = formatted;
        lastTokens = compiled.usedTokens();
        lastPicks = base.picks().size();
        lastMs = base.ms();
        lastElbow = compiled.elbowTokens();
        lastResolvedBudget = compiled.budgetTokens();
        lastCutPct = base.tokensOriginal() > 0
                ? Math.max(0, (int) Math.round((1.0 - (double) base.used() / base.tokensOriginal()) * 100)) : 0;

        // Save for diff + audit log
        new SessionLedger(home.resolve("sessions"))
                .saveLastCompile(workspace.formatBriefing(base, ModelProfile.Format.MARKDOWN, false));
        new AuditLog(home.resolve("audit.jsonl")).append(new AuditLog.Entry(
                System.currentTimeMillis() / 1000, "repl", base.purpose(),
                compiled.usedTokens(), base.picks().size(),
                base.sources().stream().map(Workspace.SourceUse::name).toList(),
                Ticket.sha256(Ticket.canonical(lastBriefing))));

        printBriefing(base, compiled, sealedCount);
    }

    /** The compile result: one action line, where it came from, then anything to settle. */
    private void printBriefing(Workspace.CompileReport base, Workspace.CompileV2Report compiled, int sealedCount) {
        List<Workspace.DocInfo> docs = workspace.state().docs();
        out.println();
        term.bullet("accent", "Briefing for " + modelName(model),
                base.used() + " of " + base.tokensOriginal() + " words \u00B7 ~" + compiled.usedTokens() + " tokens"
                        + " \u00B7 " + String.format("%.1f ms", base.ms()));

        // Where it came from: one line per file, its paragraphs in order.
        Map<Integer, List<Integer>> byDoc = new LinkedHashMap<>();
        for (Workspace.Pick p : base.picks()) byDoc.computeIfAbsent(p.doc(), k -> new ArrayList<>()).add(p.paragraph());
        int nameWidth = 0;
        for (int d : byDoc.keySet()) nameWidth = Math.max(nameWidth, docName(docs, d).length());
        boolean first = true;
        for (Map.Entry<Integer, List<Integer>> e : byDoc.entrySet()) {
            StringBuilder ps = new StringBuilder();
            for (int para : e.getValue()) ps.append(ps.length() == 0 ? "" : " ").append("\u00B6").append(para + 1);
            String row = term.cyan(String.format("%-" + nameWidth + "s", docName(docs, e.getKey()))) + "  " + term.dim(ps.toString());
            if (first) term.branch(row); else term.cont(row);
            first = false;
        }

        // What to settle before it goes: clashes between what is going out, internal notes, secrets.
        List<String> notes = new ArrayList<>();
        java.util.Set<String> going = new java.util.HashSet<>();
        for (Workspace.Pick p : base.picks()) going.add(p.doc() + ":" + p.paragraph());
        for (NumericConflict.Conflict c : workspace.numericConflicts()) {
            boolean a = going.contains(c.a().doc() + ":" + c.a().paragraph());
            boolean b = going.contains(c.b().doc() + ":" + c.b().paragraph());
            if (!a || !b) continue;
            String newer = DriftRadar.suggestNewer(c.a().docName(), c.a().doc(), c.b().docName(), c.b().doc());
            notes.add(term.yellow("!") + " " + capital(c.subject()) + ": " + term.bold(money(c.a().value(), c.unit()))
                    + term.dim(" in " + AnswerCheck.shortName(c.a().docName()) + " \u00B6" + (c.a().paragraph() + 1) + (newer.equals("keepA") ? ", newer" : ""))
                    + " or " + term.bold(money(c.b().value(), c.unit()))
                    + term.dim(" in " + AnswerCheck.shortName(c.b().docName()) + " \u00B6" + (c.b().paragraph() + 1) + (newer.equals("keepB") ? ", newer" : "")));
        }
        for (Workspace.Pick p : base.picks()) {
            String mark = internalMark(p.text());
            if (mark != null) notes.add(term.yellow("!") + " " + docName(docs, p.doc()) + " \u00B6" + (p.paragraph() + 1)
                    + " says " + term.bold("\u201C" + mark + "\u201D"));
        }
        if (sealedCount > 0) notes.add(term.green("\u2713") + " " + count(sealedCount, "value", "values") + " sealed as <API_KEY_1>-style placeholders");
        else if (base.heldBack() > 0) notes.add(term.green("\u2713") + " " + count(base.heldBack(), "secret", "secrets") + " held back");
        if (base.exactDuplicates() + base.mostlyRepeated() > 0) {
            notes.add(term.green("\u2713") + " " + count(base.exactDuplicates() + base.mostlyRepeated(), "repeat", "repeats") + " left out");
        }
        for (int k = 0; k < notes.size(); k++) {
            if (k == 0) term.branch(notes.get(k)); else term.cont(notes.get(k));
        }
        out.println();
        out.println("  " + term.dim("/copy to copy it \u00B7 /full to read it \u00B7 /check after the AI answers"));
    }

    // Notes that say "do not pass this on"; the same phrases the page's health strip looks for.
    private static final java.util.regex.Pattern[] INTERNAL = {
        java.util.regex.Pattern.compile("(?i)\\b(?:do not|don't|never) (?:share|distribute|forward|circulate)\\b"),
        java.util.regex.Pattern.compile("(?i)\\bnot for (?:external|public)(?: use| release| distribution)?\\b"),
        java.util.regex.Pattern.compile("(?i)\\b(?:confidential|strictly private|internal (?:only|use only))\\b"),
        java.util.regex.Pattern.compile("(?i)\\binternal draft\\b"),
    };

    static String internalMark(String text) {
        for (java.util.regex.Pattern re : INTERNAL) {
            java.util.regex.Matcher m = re.matcher(text);
            if (m.find()) return m.group();
        }
        return null;
    }

    private static String money(String value, String unit) {
        if (unit == null || unit.isEmpty()) return value;
        return switch (unit) {
            case "usd" -> "$" + value;
            case "eur" -> "\u20AC" + value;
            case "gbp" -> "\u00A3" + value;
            case "inr" -> "\u20B9" + value;
            default -> value + " " + unit;
        };
    }

    private static String capital(String s) {
        if (s == null || s.isEmpty()) return "";
        String[] words = s.split(" ");
        for (int i = 0; i < words.length; i++) {
            if (List.of("api", "sla", "url", "db", "id", "ttl").contains(words[i].toLowerCase(Locale.ROOT))) words[i] = words[i].toUpperCase(Locale.ROOT);
        }
        String j = String.join(" ", words);
        return Character.toUpperCase(j.charAt(0)) + j.substring(1);
    }

    private static String docName(List<Workspace.DocInfo> docs, int d) {
        return d >= 0 && d < docs.size() ? AnswerCheck.shortName(docs.get(d).name()) : "file";
    }

    /** The engine's hidden-text notes, said the way a person would say them. */
    static String plainHiddenNote(String note) {
        String what = note.replaceFirst("^Hidden-text warning:\\s*", "");
        java.util.regex.Matcher hidden = java.util.regex.Pattern.compile("^(\\d+) visually hidden").matcher(what);
        if (hidden.find()) {
            int n = Integer.parseInt(hidden.group(1));
            return "hides " + count(n, "block", "blocks") + " from readers (display:none, opacity 0 or white on white)";
        }
        java.util.regex.Matcher said = java.util.regex.Pattern.compile("line (\\d+) \\(\"([^\"]+)\"\\)").matcher(what);
        if (said.find()) return "says \u201C" + said.group(2) + "\u201D to the AI, line " + said.group(1);
        return what;
    }

    static String count(int n, String one, String many) { return n + " " + (n == 1 ? one : many); }

    private static String onOff(boolean on) { return on ? "on" : "off"; }

    /** A setting changed: say so in one line, and rebuild the last briefing so you see the effect. */
    private void setting(String title, String detail) throws IOException {
        term.bullet("green", title, detail);
        if (!lastQuestion.isEmpty()) compileQuestion(lastQuestion);
    }

    private void copyLastBriefing() {
        if (lastBriefing.isEmpty()) {
            term.bullet("yellow", "No briefing yet", "type a question first");
            return;
        }
        String serial = Ticket.sha256(Ticket.canonical(lastBriefing)).substring(0, 8);
        serial = serial.substring(0, 4) + " " + serial.substring(4);
        if (!writeClipboard(lastBriefing)) {
            term.bullet("yellow", "No clipboard here", "here is the briefing to copy by hand");
            out.println();
            out.println(lastBriefing);
            return;
        }
        term.bullet("green", "Copied for " + modelName(model), "No. " + serial);
        if (lastReport != null) {
            long saved = Math.max(0, lastReport.tokensOriginal() - lastReport.used());
            int pct = lastReport.tokensOriginal() > 0 ? (int) Math.round(100.0 * saved / lastReport.tokensOriginal()) : 0;
            term.branch(term.bold(saved + " words saved") + term.dim(" \u00B7 " + lastReport.used() + " of " + lastReport.tokensOriginal()
                    + " went out, " + pct + "% less \u00B7 ~" + Math.round(saved * 1.33) + " tokens not spent"));
            term.cont(pilcrows(lastReport));
        }
    }

    /**
     * One pilcrow per paragraph in your files, file by file: bright if it went out, grey if it
     * stayed here, amber if it was a secret. The terminal's version of the saved card.
     */
    private String pilcrows(Workspace.CompileReport r) {
        if (r.fates() == null || r.fates().isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (Workspace.DocFates d : r.fates()) {
            if (d.locked()) continue;
            if (sb.length() > 0) sb.append(' ');
            for (Workspace.Fate f : d.paragraphs()) {
                if (shown++ >= 120) break;
                String g = "\u00B6";
                sb.append(switch (f.fate()) {
                    case "picked" -> term.accent(g);
                    case "secret" -> term.yellow(g);
                    default -> term.border(g);
                });
            }
        }
        return sb.toString();
    }

    private static boolean writeClipboard(String text) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String[] cmd = os.contains("mac") ? new String[] {"pbcopy"} : new String[] {"xclip", "-selection", "clipboard"};
        try {
            Process p = new ProcessBuilder(cmd).start();
            try (OutputStream osStream = p.getOutputStream()) {
                osStream.write(text.getBytes(StandardCharsets.UTF_8));
            }
            return p.waitFor() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private void reloadLibrary() {
        workspace = new Workspace();
        if (config.libraries().isEmpty()) return;
        try {
            LibraryLoader.load(workspace, config.libraries().stream().map(Path::of).toList());
        } catch (IOException ignored) { }
    }

    private void runDossier(String arg) {
        if (workspace.state().docs().isEmpty()) {
            term.bullet("yellow", "No files loaded", "run /library <folder> first");
            return;
        }
        String q = arg.isEmpty() ? lastQuestion : arg;
        ModelProfile.Family fam = ModelProfile.parseFamily(model);
        ModelProfile profile = ModelProfile.of(fam == null ? ModelProfile.Family.CLAUDE : fam);
        Dossier.Report rep = Dossier.build(workspace, q, Math.max(1500L, budget), profile, semantic, seal, placement);
        lastBriefing = Dossier.renderMarkdown(rep);
        lastTokens = rep.compiledTokens();
        List<String> rows = new ArrayList<>();
        rows.add(term.ice("Compression ") + rep.originalTokens() + " -> " + term.bold(rep.compiledTokens() + " tok")
                + term.green(" (" + rep.cutPct() + "% cut)") + term.dim(" · " + rep.ms() + " ms"));
        rows.add(term.ice("Merkle root ") + term.cyan("#" + rep.merkleRoot().substring(0, 16))
                + term.dim(" · " + rep.anchors().size() + " claims · " + rep.bounds().size() + " bounds"));
        int maxA = Math.min(rep.anchors().size(), 5);
        for (int i = 0; i < maxA; i++) {
            Dossier.Anchor a = rep.anchors().get(i);
            rows.add(term.lavender(a.kind() + " " + a.label()) + " " + term.cyan("[" + a.ref() + "] ") + a.summary());
        }
        int maxB = Math.min(rep.bounds().size(), 4);
        for (int i = 0; i < maxB; i++) {
            Dossier.Bound b = rep.bounds().get(i);
            rows.add(term.green(String.format("%-10s", b.metric())) + " " + term.cyan("[" + b.ref() + "] ") + b.context());
        }
        term.card("Strict Dossier", term.ice(rep.title()), rows, 76, true);
        out.println(term.dim("  /copy full Markdown dossier  \u00B7  /full print all  \u00B7  water dossier --out report.md"));
        out.println();
    }

    private void printConflicts() {
        List<String> rows = new ArrayList<>();
        List<Workspace.DocInfo> docs = workspace.state().docs();
        for (NumericConflict.Conflict c : workspace.numericConflicts()) {
            String newer = DriftRadar.suggestNewer(c.a().docName(), c.a().doc(), c.b().docName(), c.b().doc());
            rows.add(term.yellow("!") + " " + capital(c.subject()) + ": " + term.bold(money(c.a().value(), c.unit()))
                    + term.dim(" in " + AnswerCheck.shortName(c.a().docName()) + " \u00B6" + (c.a().paragraph() + 1))
                    + " or " + term.bold(money(c.b().value(), c.unit()))
                    + term.dim(" in " + AnswerCheck.shortName(c.b().docName()) + " \u00B6" + (c.b().paragraph() + 1))
                    + term.dim(newer.equals("keepA") ? "  (first looks newer)" : "  (second looks newer)"));
        }
        Workspace.DriftReport drift = workspace.drift();
        for (DriftRadar.Pair p : drift.pairs()) {
            if (p.kind() != DriftRadar.Kind.CONFLICT) continue;
            rows.add(term.yellow("!") + " Two versions: " + term.cyan(docName(docs, p.docA()) + " \u00B6" + (p.paraA() + 1))
                    + term.dim(" and ") + term.cyan(docName(docs, p.docB()) + " \u00B6" + (p.paraB() + 1))
                    + term.dim(", " + Math.round(p.jaccard() * 100) + "% the same"));
        }
        for (Workspace.DocInfo d : docs) {
            for (String note : d.notes()) {
                if (!note.startsWith("Hidden-text warning")) continue;
                rows.add(term.red("!") + " " + term.cyan(AnswerCheck.shortName(d.name())) + " " + plainHiddenNote(note));
            }
        }
        for (Workspace.SecretHint s : workspace.secretLocations()) {
            rows.add(term.green("\u2713") + " " + s.kind() + term.dim(" in ") + term.cyan(AnswerCheck.shortName(s.docName()) + " line " + s.line())
                    + term.dim(", held back"));
        }
        if (rows.isEmpty()) {
            term.bullet("green", "Nothing to settle", "no clashing numbers, older drafts, secrets or hidden text");
            return;
        }
        term.bullet("yellow", "Before it goes to an AI", count(rows.size(), "thing", "things") + " to know");
        for (int k = 0; k < rows.size(); k++) {
            if (k == 0) term.branch(rows.get(k)); else term.cont(rows.get(k));
        }
    }

    private void printMerkleProof(String rawRef) {
        if (lastMerkle == null || lastReport == null) {
            term.bullet("yellow", "Compile a question first", "then run /prove <file \u00B6n>");
            return;
        }
        if (rawRef.isEmpty()) {
            term.bullet("cyan", "Last Merkle root", lastMerkle.rootHex() + " (" + lastMerkle.size() + " leaves)");
            return;
        }
        String key = rawRef.replace(" p", " \u00B6").replace(" #", " \u00B6");
        MerkleTree.InclusionProof inc = lastMerkle.proveInclusion(key);
        if (inc != null && MerkleTree.verifyInclusion(lastMerkle.rootHex(), inc)) {
            term.bullet("green", "INCLUSION PROVEN", key + " \u00B7 root=" + lastMerkle.rootHex().substring(0, 16)
                    + " \u00B7 " + inc.path().size() + " hash steps");
            return;
        }
        MerkleTree.ExclusionProof exc = lastMerkle.proveExclusion(key);
        if (exc != null && MerkleTree.verifyExclusion(lastMerkle.rootHex(), exc)) {
            term.bullet("yellow", "EXCLUSION PROVEN", key + " was NOT in root=" + lastMerkle.rootHex().substring(0, 16));
        } else {
            term.bullet("red", "Proof failed", key);
        }
    }

    private void printHelp() {
        out.println();
        term.bullet("accent", "Commands", "or just type a question");
        section("Ask");
        help("just type", "build a briefing for your question");
        help("/copy", "copy the last briefing for your AI");
        help("/full", "print it in full");
        help("/dossier [q]", "a strict evidence dossier: claims, bounds, proof");
        section("Check");
        help("/check <reply>", "check an AI answer's quotes and [file \u00B6n] citations");
        help("/unseal <reply>", "put sealed secrets back into an AI answer");
        help("/prove <file \u00B6n>", "prove a paragraph was, or was not, in what you sent");
        section("Your files");
        help("/library <dir>", "choose the folders water reads");
        help("/conflicts", "numbers that disagree, older drafts, secrets, hidden text");
        help("/inspect", "files, themes, duplicates");
        section("How briefings are made");
        help("/model <name>", "claude, gpt, gemini or local");
        help("/budget <n|auto>", "how many tokens a briefing may use");
        help("/seal", "send secrets as <API_KEY_1> instead of holding them back");
        help("/ask-safely", "tell the AI to cite [file \u00B6n] and admit gaps");
        out.println();
        out.println("     " + term.dim("/semantic  /u-curve  /brief  /diff  /lint  /why  /log  /doctor  /dash  /quit"));
    }

    private void section(String name) {
        out.println();
        out.println("     " + term.dim(name));
    }

    private void help(String cmd, String what) {
        out.println("     " + term.cyan(String.format("%-20s", cmd)) + what);
    }

    private static String modelName(String m) {
        return switch (m == null ? "claude" : m.toLowerCase(Locale.ROOT)) {
            case "gpt" -> "GPT";
            case "gemini" -> "Gemini";
            case "local" -> "a local model";
            default -> "Claude";
        };
    }

    private static String modelLabel(String m) {
        return switch (m == null ? "claude" : m.toLowerCase(Locale.ROOT)) {
            case "gpt" -> "GPT (Markdown)";
            case "gemini" -> "Gemini (Markdown)";
            case "local" -> "Local 8k (Markdown)";
            default -> "Claude (XML)";
        };
    }

    private static String shortLibraries(List<String> libs) {
        String homeDir = System.getProperty("user.home", "");
        List<String> nice = new ArrayList<>();
        for (String l : libs) {
            nice.add(!homeDir.isEmpty() && l.startsWith(homeDir) ? "~" + l.substring(homeDir.length()) : l);
        }
        String joined = String.join(", ", nice);
        return joined.length() > 54 ? "..." + joined.substring(joined.length() - 51) : joined;
    }
}
