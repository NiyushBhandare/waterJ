package water.agent;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import water.AuditLog;
import water.BriefingStore;
import water.Config;
import water.SessionLedger;
import water.SessionStore;
import water.api.Json;
import water.testkit.Test;

class AgentHookAndSetupTest {

    @Test void userPromptHookEnforcesThresholdSendOnceUpdatedDeltaAndOptOut() throws Exception {
        Path base = Files.createTempDirectory("waterj-hook-test");
        Path lib = Files.createDirectory(base.resolve("notes"));
        Path apiDoc = lib.resolve("api.md");
        Files.writeString(apiDoc,
                "The authentication gateway rate limit is 500 requests per minute for standard accounts.\n\n"
                + "Glaciers carve deep alpine valleys across northern mountain ranges.\n");

        Config cfg = Config.defaults().withLibraries(List.of(lib.toString())).withDefaultBudget(600).withMinScore(0.30);
        SessionLedger ledger = new SessionLedger(base.resolve("sessions"));
        AuditLog audit = new AuditLog(base.resolve("audit.jsonl"));
        HookHandler hook = new HookHandler(cfg, ledger, null, null, audit, 5000L);

        // 1. Off-topic prompt -> below threshold, injects nothing.
        String offPayload = Json.write(Map.of("session_id", "s1", "prompt", "how do quantum superconductors work?", "cwd", base.toString()));
        HookHandler.HookResult off = hook.onUserPrompt(offPayload);
        equal(false, off.injected(), "off-topic prompt injects nothing");
        equal("{}", off.toHookJson(), "empty JSON when skipped");

        // 2. Relevant prompt -> injects with visible header & [file ¶n] label.
        String onPayload = Json.write(Map.of("session_id", "s1", "prompt", "what is the authentication gateway rate limit?", "cwd", base.toString()));
        HookHandler.HookResult first = hook.onUserPrompt(onPayload);
        isTrue(first.injected(), "relevant prompt injected");
        equal(1, first.sentCount(), "one relevant paragraph sent");
        isTrue(first.additionalContext().startsWith("waterj: 1 paragraph from api.md"), "visible 1-line header: " + first.additionalContext());
        isTrue(first.additionalContext().contains("[api.md \u00B61]"), "labelled with [file ¶n]");
        isTrue(first.toHookJson().contains("additionalContext"), "Claude Code hookSpecificOutput format");
        equal(1, audit.recent(10).size(), "audit log recorded injection");
        isTrue(ledger.loadLastInjection() != null && ledger.loadLastInjection().sent() == 1, "water why saved");

        // 3. Same prompt again in same session -> send-once skips already-sent paragraph.
        HookHandler.HookResult second = hook.onUserPrompt(onPayload);
        equal(false, second.injected(), "already-sent paragraph is not repeated in same session");

        // 4. Modify paragraph on disk -> re-injected labelled "updated since you saw it".
        Files.writeString(apiDoc,
                "The authentication gateway rate limit is now 1000 requests per minute for standard accounts.\n\n"
                + "Glaciers carve deep alpine valleys across northern mountain ranges.\n");
        HookHandler.HookResult updated = hook.onUserPrompt(onPayload);
        isTrue(updated.injected(), "changed paragraph re-injected");
        equal(1, updated.updatedCount(), "marked as updated");
        isTrue(updated.additionalContext().contains("updated since you saw it"), "explicit update label");

        // 5. Per-project .waterj-off opt-out disables injection immediately.
        Files.writeString(base.resolve(".waterj-off"), "");
        String freshSession = Json.write(Map.of("session_id", "s2", "prompt", "authentication gateway rate limit", "cwd", base.toString()));
        equal(false, hook.onUserPrompt(freshSession).injected(), ".waterj-off opts out project");
    }

    @Test void theHookTellsClaudeWhenItsSourcesDisagreeAndSpeaksToYouOnlyThen() throws Exception {
        Path base = Files.createTempDirectory("waterj-hook-clash");
        Path lib = Files.createDirectory(base.resolve("notes"));
        Files.writeString(lib.resolve("pricing-v1.md"), "Pro plan pricing is $29/mo per seat for every standard team.\n");
        Files.writeString(lib.resolve("pricing-v2.md"), "Pro plan pricing is $49/mo per seat for every standard team.\n");
        Config cfg = Config.defaults().withLibraries(List.of(lib.toString())).withDefaultBudget(600).withMinScore(0.10);
        HookHandler hook = new HookHandler(cfg, new SessionLedger(base.resolve("led")), null, null, null, 5000L);

        HookHandler.HookResult r = hook.onUserPrompt(Json.write(Map.of("session_id", "c1", "prompt", "what is the pro plan pricing per seat?", "cwd", base.toString())));
        isTrue(r.injected(), "both drafts are relevant");
        isTrue(r.additionalContext().contains("these sources disagree") && r.additionalContext().contains("pricing-v2.md \u00B61 looks newer"),
                "Claude is told which number is which: " + r.additionalContext());
        isTrue(r.systemMessage().contains("disagree"), "and the person sees one line: " + r.systemMessage());
        isTrue(r.toHookJson().contains("\"systemMessage\""), "as Claude Code's systemMessage");

        Files.writeString(lib.resolve("pricing-v1.md"), "Glaciers carve deep alpine valleys across northern mountain ranges.\n");
        HookHandler.HookResult calm = hook.onUserPrompt(Json.write(Map.of("session_id", "c2", "prompt", "what is the pro plan pricing per seat?", "cwd", base.toString())));
        isTrue(calm.injected() && calm.systemMessage().isEmpty() && !calm.toHookJson().contains("systemMessage"),
                "nothing worth saying: the hook stays silent");
    }

    @Test void theGlobalInstallShipsExactlyThePluginsCommands() throws Exception {
        for (String name : AgentSetup.COMMANDS) {
            Path plugin = Path.of("commands", name + ".md");
            isTrue(Files.exists(plugin), "plugin command exists: " + plugin);
            try (var in = AgentSetup.class.getResourceAsStream("/agent/commands/" + name + ".md")) {
                isTrue(in != null, "bundled copy exists: " + name);
                equal(Files.readString(plugin), new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8),
                        name + ".md is the same in the plugin and in the jar");
            }
        }
    }

    @Test void theStatusLineIsInstalledOnlyWhenThereIsNoneAndRemovedOnlyIfItIsOurs() throws Exception {
        Path base = Files.createTempDirectory("waterj-statusline");
        Path settings = base.resolve(".claude").resolve("settings.json");
        AgentSetup.initAgent(base, "water", Config.defaults());
        isTrue(Files.readString(settings).contains("\"water statusline\""), "added when there was none");
        AgentSetup.uninstallAgent(base);
        isTrue(!Files.readString(settings).contains("statusLine"), "and taken away again");

        Files.writeString(settings, "{\"statusLine\":{\"type\":\"command\",\"command\":\"~/.claude/mine.sh\"}}");
        AgentSetup.initAgent(base, "water", Config.defaults());
        String mine = Files.readString(settings);
        isTrue(mine.contains("mine.sh") && !mine.contains("water statusline"), "a person's own status line is never replaced");
        AgentSetup.uninstallAgent(base);
        isTrue(Files.readString(settings).contains("mine.sh"), "nor removed");
    }

    @Test void sessionStartInjectsCarryOverAndInitUninstallLeavesUserSettingsIntact() throws Exception {
        Path base = Files.createTempDirectory("waterj-setup-test");
        Path lib = Files.createDirectory(base.resolve("lib"));
        Files.writeString(lib.resolve("guide.md"), "Bloom filters support fast approximate membership queries.\n");
        Files.writeString(lib.resolve("secret.md"), "Keep safe: api_key = sk_live_51HxYzAbCdEfGhIjKlMnOpQr\n");

        // SessionStart with carry-over note
        SessionStore sess = new SessionStore(base.resolve("session"));
        sess.save(new SessionStore.Data("", 300, "Decision: use pure Java 21 with zero dependencies.", List.of(), Map.of()));
        Config cfg = Config.defaults().withLibraries(List.of(lib.toString()));
        HookHandler hook = new HookHandler(cfg, new SessionLedger(base.resolve("led")), sess,
                new BriefingStore(base.resolve("briefs")), null, 5000L);
        HookHandler.HookResult start = hook.onSessionStart(Json.write(Map.of("cwd", base.toString())));
        isTrue(start.injected() && start.additionalContext().contains("pure Java 21"), "SessionStart injects carry-over");

        // Pre-existing user settings & MCP server must survive init + uninstall untouched.
        Path project = Files.createDirectory(base.resolve("project"));
        Files.createDirectories(project.resolve(".claude"));
        Files.writeString(project.resolve(".claude/settings.json"), "{\"theme\":\"dark\",\"hooks\":{\"PostToolUse\":[{\"hooks\":[{\"type\":\"command\",\"command\":\"echo hi\"}]}]}}\n");
        Files.writeString(project.resolve(".mcp.json"), "{\"mcpServers\":{\"other\":{\"command\":\"other-mcp\"}}}\n");

        AgentSetup.InstallResult installed = AgentSetup.initAgent(project, "./water", cfg);
        equal(4, installed.writtenFiles().size(), "settings.json, .mcp.json, and 2 SKILL.md files written");
        isTrue(installed.preview().contains("Preview on your files"), "honest first-run preview: " + installed.preview());
        isTrue(Files.exists(project.resolve(".claude/skills/waterj/SKILL.md")), "Claude skill installed");
        isTrue(Files.readString(project.resolve(".claude/settings.json")).contains("hook user-prompt"), "hook added");
        isTrue(Files.readString(project.resolve(".claude/settings.json")).contains("echo hi"), "existing hook preserved");
        isTrue(Files.readString(project.resolve(".mcp.json")).contains("\"other\""), "existing MCP preserved");

        AgentSetup.UninstallResult removed = AgentSetup.uninstallAgent(project);
        equal(2, removed.updatedFiles().size(), "settings.json and .mcp.json cleaned");
        equal(2, removed.removedFiles().size(), "both SKILL.md files removed");
        isTrue(!Files.readString(project.resolve(".claude/settings.json")).contains("hook user-prompt"), "waterj hook removed");
        isTrue(Files.readString(project.resolve(".claude/settings.json")).contains("echo hi"), "user hook still intact");
        isTrue(Files.readString(project.resolve(".mcp.json")).contains("\"other\""), "other MCP still intact");
        isTrue(!Files.readString(project.resolve(".mcp.json")).contains("\"waterj\""), "waterj MCP removed");

        // Folder -> Agent Skill compiler holds back secrets
        AgentSetup.SkillResult skill = AgentSetup.compileSkill(lib, base.resolve("out-skill"), "My Notes");
        isTrue(Files.exists(skill.skillFile()), "SKILL.md generated");
        equal(1, skill.references(), "secret-only doc held back from references");
        String skillText = Files.readString(skill.skillFile());
        isTrue(!skillText.contains("sk_live"), "secret never enters compiled skill");

        // Global plugin setup (Claude Desktop, Claude Code, T3 Code, Codex, Cursor) + clean uninstall
        Path fakeHome = Files.createDirectory(base.resolve("fake-home"));
        Files.createDirectories(fakeHome.resolve(".cursor"));
        Files.createDirectories(fakeHome.resolve("Library/Application Support/Claude"));
        Files.writeString(fakeHome.resolve(".claude.json"), "{\"mcpServers\":{\"keep\":{\"command\":\"keep-mcp\"}}}\n");
        AgentSetup.InstallResult glob = AgentSetup.initAgentGlobal(fakeHome, "/usr/local/bin/water", cfg);
        isTrue(Files.exists(fakeHome.resolve(".claude/commands/water-ask.md")), "global slash command installed");
        isTrue(Files.exists(fakeHome.resolve(".claude/skills/waterj/SKILL.md")), "global Claude skill installed");
        isTrue(Files.exists(fakeHome.resolve(".agents/skills/waterj/SKILL.md")), "global Codex/T3 skill installed");
        isTrue(Files.readString(fakeHome.resolve(".claude.json")).contains("\"waterj\""), "global Claude MCP added");
        isTrue(Files.readString(fakeHome.resolve(".cursor/mcp.json")).contains("\"waterj\""), "global Cursor MCP added");
        isTrue(Files.readString(fakeHome.resolve("Library/Application Support/Claude/claude_desktop_config.json")).contains("\"waterj\""),
                "Claude Desktop local MCP server registered");
        isTrue(glob.writtenFiles().size() >= 9, "global install wrote hooks, MCP, skills, and slash commands");

        AgentSetup.UninstallResult globRem = AgentSetup.uninstallAgentGlobal(fakeHome);
        isTrue(!Files.readString(fakeHome.resolve(".claude.json")).contains("\"waterj\""), "global MCP cleaned");
        isTrue(Files.readString(fakeHome.resolve(".claude.json")).contains("\"keep\""), "existing global MCP untouched");
        isTrue(!Files.readString(fakeHome.resolve("Library/Application Support/Claude/claude_desktop_config.json")).contains("\"waterj\""),
                "Claude Desktop MCP cleaned");
        isTrue(!Files.exists(fakeHome.resolve(".claude/commands/water-ask.md")), "global slash command removed");
        isTrue(globRem.removedFiles().size() >= 6, "global uninstall removed skills and commands");
    }
}
