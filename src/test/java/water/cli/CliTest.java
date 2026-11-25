package water.cli;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import water.LibraryLoader;
import water.Workspace;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.mcp.McpServer;
import water.testkit.Test;

class CliTest {

    private record Run(int code, String out, String err) {}

    private static Run exec(Path home, Path cwd, String stdin, String... args) {
        ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
        Cli cli = new Cli(home, cwd, new ByteArrayInputStream(stdin.getBytes(UTF_8)),
                new PrintStream(outBuf, true, UTF_8), new PrintStream(errBuf, true, UTF_8));
        int code = cli.run(args);
        return new Run(code, outBuf.toString(UTF_8), errBuf.toString(UTF_8));
    }

    /** Draft 4 §6.1: CLI, MCP, and Workspace core produce byte-identical output on the same inputs. */
    @Test void cliMcpAndCoreProduceByteIdenticalContext() throws Exception {
        Path base = Files.createTempDirectory("waterj-cli-parity");
        Path home = base.resolve("home");
        Path docs = Files.createDirectory(base.resolve("docs"));
        Files.writeString(docs.resolve("a.md"),
                "Glaciers carve wide alpine valleys from solid mountain bedrock.\n\n"
                + "Tides follow the lunar cycle across every ocean basin.\n");
        Files.writeString(docs.resolve("b.md"),
                "Glaciers store fresh water as compressed ancient ice layers.\n");

        // 1. Direct Workspace core
        Workspace w = new Workspace();
        LibraryLoader.load(w, List.of(docs));
        var opts = new Workspace.CompileOptions(400, 30, 0.5, "glaciers", false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.GPT), false);
        String expected = w.formatBriefing(w.compileV2(opts).base(), ModelProfile.Format.MARKDOWN, false);

        // 2. CLI
        Run cliRun = exec(home, base, "", docs.toString(), "glaciers", "--budget", "400", "--model", "gpt", "--format", "md");
        equal(0, cliRun.code(), "cli succeeded: " + cliRun.err());
        equal(expected, cliRun.out().strip(), "CLI matches Workspace core byte-for-byte");

        // 3. MCP get_paragraphs
        McpServer mcp = new McpServer(w, null);
        String mcpOut = mcp.getParagraphs(Map.of("question", "glaciers", "budget", 400L, "format", "md", "askSafely", false));
        equal(expected, mcpOut, "MCP matches Workspace core byte-for-byte");
    }

    @Test void endToEndCliSubcommandsWorkCleanly() throws Exception {
        Path base = Files.createTempDirectory("waterj-cli-e2e");
        Path home = base.resolve("home");
        Path lib = Files.createDirectory(base.resolve("notes"));
        Files.writeString(lib.resolve("spec.md"),
                "The API gateway enforces a strict rate limit of 500 requests per minute.\n\n"
                + "Backup token api_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr is private.\n");
        Files.writeString(base.resolve("CLAUDE.md"), "# Rules\n\nSee `notes/spec.md`.\n");

        // config library + ask piped via stdin (pbpaste | water ask | pbcopy flow)
        equal(0, exec(home, base, "", "config", "library", lib.toString()).code(), "set library");
        Run asked = exec(home, base, "what is the API gateway rate limit?", "ask", "--format", "md", "--ask-safely");
        equal(0, asked.code(), "ask succeeded: " + asked.err());
        isTrue(asked.out().contains("500 requests per minute"), "includes relevant paragraph");
        isTrue(!asked.out().contains("sk_live"), "holds back secret");
        isTrue(asked.out().contains("Question: what is the API gateway rate limit?"), "question last");
        isTrue(asked.err().contains("1 secret(s) held back"), "stderr 1-line summary: " + asked.err());

        // inspect + brief save/list/compile
        Run inspected = exec(home, base, "", "inspect", "--json");
        equal(0, inspected.code(), "inspect --json");
        isTrue(inspected.out().contains("\"heldBack\":1"), "inspect reports secret held back");

        equal(0, exec(home, base, "", "brief", "save", "Gateway", "rate limit", "--budget", "300").code(), "brief save");
        Run briefRun = exec(home, base, "", "brief", "gateway");
        equal(0, briefRun.code(), "brief compile");
        isTrue(briefRun.out().contains("500 requests per minute"), "briefing compiled fresh");

        // check reply (clean -> exit 0, hallucinated -> exit 1)
        equal(0, exec(home, base, "According to [spec.md \u00B61], \"The API gateway enforces a strict rate limit of 500 requests per minute.\"", "check").code(),
                "verified reply exits 0");
        equal(1, exec(home, base, "It says \"The API gateway enforces a strict rate limit of 900 requests per minute.\"", "check").code(),
                "altered quote exits 1");

        // lint-rules clean -> exit 0
        equal(0, exec(home, base, "", "lint-rules", base.toString()).code(), "clean CLAUDE.md exits 0");

        // diff against last compile
        equal(0, exec(home, base, "", "diff", "rate limit").code(), "diff runs");

        // on / off / log / log --wipe / doctor / init-agent / uninstall-agent
        equal(0, exec(home, base, "", "off").code(), "water off");
        equal(0, exec(home, base, "", "on").code(), "water on");
        Run logRes = exec(home, base, "", "log");
        equal(0, logRes.code(), "water log");
        isTrue(logRes.out().contains("ask") && logRes.out().contains("CHANNEL"), "log recorded ask: " + logRes.out());
        equal(0, exec(home, base, "", "log", "--wipe").code(), "water log --wipe");
        equal(0, exec(home, base, "", "init-agent", base.toString()).code(), "init-agent");
        equal(0, exec(home, base, "", "doctor").code(), "doctor healthy after setup");
        equal(0, exec(home, base, "", "uninstall-agent", base.toString()).code(), "uninstall-agent");

        // The status line always answers, with or without a session on stdin.
        Run status = exec(home, base, "{\"session_id\":\"none\",\"cwd\":\"" + base.toString().replace("\\", "/") + "\"}", "statusline");
        equal(0, status.code(), "statusline exits 0");
        isTrue(status.out().contains("water"), "statusline names itself: " + status.out());
        equal(0, exec(home, base, "not json at all", "statusline").code(), "a bad payload never breaks the status bar");

        // Piped output must never contain ANSI escape sequences.
        isTrue(!asked.out().contains("\u001B"), "piped ask output is pure plain text");

        // Interactive REPL handles welcome card, question compilation, slash commands, and /quit cleanly.
        Run repl = exec(home, base, "what is the API gateway rate limit?\n/budget auto\n/model gpt\n/ask-safely\n/quit\n", "repl");
        equal(0, repl.code(), "repl exited cleanly: " + repl.err());
        isTrue(repl.out().contains("Welcome to water") && repl.out().contains("Briefing for Claude"),
                "repl showed the welcome card and a briefing: " + repl.out() + repl.err());
        isTrue(repl.out().contains("Budget set to auto") && repl.out().contains("GPT (Markdown)"), "repl slash commands applied");
        isTrue(!repl.out().contains("\u001B"), "a piped repl draws no escape codes and no prompt box");

        // Animator frames maintain exact 7x16 geometry across every phase (zero horizontal jitter).
        Term plain = new Term(System.out, false);
        Animator anim = new Animator(System.out, plain);
        for (int f = 0; f < 12; f++) {
            List<String> lines = anim.waterFrame(f);
            equal(7, lines.size(), "7 rows on frame " + f);
            for (String line : lines) equal(16, Term.visibleLength(line), "exact 16 columns on frame " + f + ": '" + line + "'");
        }
        anim.close();
    }
}
