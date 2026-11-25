package water.lint;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import water.testkit.Test;

class RulesLinterTest {

    @Test void catchesPlantedRotAndStaysSilentOnCleanRepo() throws Exception {
        // 1. Clean repo produces zero false alarms.
        Path clean = Files.createTempDirectory("waterj-lint-clean");
        Files.createDirectories(clean.resolve("src"));
        Files.writeString(clean.resolve("src/App.java"), "class App {}\n");
        Files.writeString(clean.resolve("build.sh"), "#!/bin/sh\n");
        Files.writeString(clean.resolve("CLAUDE.md"),
                "# Project Rules\n\nMUST run `./build.sh` before commits.\nMain entry is `src/App.java`.\nKeep functions under 50 lines.\n");

        RulesLinter.Report cleanReport = RulesLinter.lintRepo(clean);
        equal(1, cleanReport.files().size(), "found CLAUDE.md");
        isTrue(cleanReport.ok(), "clean repo has zero issues: " + cleanReport.issues());

        // 2. Repo with all 5 planted rot classes catches every single one.
        Path rotten = Files.createTempDirectory("waterj-lint-rot");
        StringBuilder claude = new StringBuilder();
        claude.append("# Agent Rules\n\n");
        claude.append("Run `./scripts/deleted-deploy.sh` and edit `src/missing/OldService.java`.\n\n");
        claude.append("Keep every helper file at max 100 lines for readability.\n\n");
        claude.append("Always validate every incoming HTTP request header and strictly check session tokens before reading workspace state.\n\n");
        claude.append("Temporary token: api_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\n\n");
        // Pad > 800 tokens so a critical rule at the bottom is detected as buried.
        for (int i = 0; i < 65; i++) {
            claude.append("Background architecture note number ").append(i)
                    .append(" explaining historical context about modules, folders, and local caches.\n");
        }
        claude.append("\nNEVER commit generated build artifacts into main.\n");
        Files.writeString(rotten.resolve("CLAUDE.md"), claude.toString());

        Files.writeString(rotten.resolve("AGENTS.md"),
                "# Secondary Rules\n\n"
                + "Keep every helper file at max 250 lines for maintainability.\n\n"
                + "Always validate every incoming HTTP request header and strictly verify session tokens before reading workspace state.\n");

        RulesLinter.Report report = RulesLinter.lintRepo(rotten);
        equal(2, report.files().size(), "found both CLAUDE.md and AGENTS.md");
        isTrue(!report.ok(), "rotten repo flagged");
        Set<String> codes = report.issues().stream().map(RulesLinter.Issue::code).collect(Collectors.toSet());
        isTrue(codes.contains("DEAD_PATH"), "caught dead path: " + codes);
        isTrue(codes.contains("SECRET_IN_RULES"), "caught secret: " + codes);
        isTrue(codes.contains("CONFLICTING_NUMBER"), "caught conflicting 100 vs 250 lines: " + codes);
        isTrue(codes.contains("NEAR_DUPLICATE_RULE"), "caught near-duplicate rule across files: " + codes);
        isTrue(codes.contains("BURIED_CRITICAL_RULE"), "caught buried NEVER rule: " + codes);
        for (RulesLinter.Issue issue : report.issues()) {
            isTrue(!issue.message().contains("sk_live"), "secret value never leaked in lint output");
        }
    }
}
