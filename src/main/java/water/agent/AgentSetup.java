package water.agent;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import water.Config;
import water.LibraryLoader;
import water.Workspace;
import water.api.Json;
import water.compile.AnswerCheck;
import water.compile.ModelProfile;
import water.compile.Optimizer;

/**
 * Installs and cleanly uninstalls waterj integrations for coding agents (Claude Code hooks,
 * stdio MCP server config, portable {@code SKILL.md}) and compiles folders into standalone Agent
 * Skills ({@code water skill <dir>}).
 */
public final class AgentSetup {

    private static final String HOOK_MARKER = " hook ";

    public record InstallResult(List<String> writtenFiles, String preview) {}

    public record UninstallResult(List<String> updatedFiles, List<String> removedFiles) {}

    public record SkillResult(Path skillFile, int references, long tokens) {}

    private AgentSetup() {}

    /**
     * Installs Claude Code hooks ({@code .claude/settings.json}), MCP registration ({@code .mcp.json}),
     * and portable {@code SKILL.md} into {@code projectDir} without clobbering existing entries.
     */
    public static InstallResult initAgent(Path projectDir, String waterCommand, Config config) throws IOException {
        Path root = projectDir.toAbsolutePath().normalize();
        List<String> written = new ArrayList<>();

        // 1. Install SessionStart + UserPromptSubmit hooks into .claude/settings.json
        Path settingsFile = root.resolve(".claude").resolve("settings.json");
        Map<String, Object> settings = readJsonObject(settingsFile);
        Map<String, Object> hooks = getOrCreateMap(settings, "hooks");
        upsertHook(hooks, "SessionStart", waterCommand + " hook session-start");
        upsertHook(hooks, "UserPromptSubmit", waterCommand + " hook user-prompt");
        installStatusLine(settings, waterCommand);
        writeJsonAtomic(settingsFile, settings);
        written.add(rel(root, settingsFile));

        // 2. Register stdio MCP server in .mcp.json
        Path mcpFile = root.resolve(".mcp.json");
        Map<String, Object> mcp = readJsonObject(mcpFile);
        Map<String, Object> servers = getOrCreateMap(mcp, "mcpServers");
        Map<String, Object> waterEntry = new LinkedHashMap<>();
        waterEntry.put("command", waterCommand);
        waterEntry.put("args", List.of("mcp"));
        servers.put("waterj", waterEntry);
        writeJsonAtomic(mcpFile, mcp);
        written.add(rel(root, mcpFile));

        // 3. Install portable SKILL.md for Claude Code and cross-agent skill loaders
        String skillBody = bundledSkill();
        for (Path dest : List.of(
                root.resolve(".claude").resolve("skills").resolve("waterj").resolve("SKILL.md"),
                root.resolve(".agents").resolve("skills").resolve("waterj").resolve("SKILL.md"))) {
            Files.createDirectories(dest.getParent());
            writeAtomic(dest, skillBody);
            written.add(rel(root, dest));
        }

        // 4. Honest first-run preview on the user's own library (no synthetic demo data).
        String preview = buildFirstRunPreview(config);
        return new InstallResult(List.copyOf(written), preview);
    }

    /**
     * Installs water globally into the user's home directory so every Claude Code, T3 Code,
     * Codex, and Cursor session gets hooks, MCP tools, skills, and slash commands automatically
     * without clobbering existing user entries.
     */
    public static InstallResult initAgentGlobal(Path userHome, String waterCommand, Config config) throws IOException {
        Path root = userHome.toAbsolutePath().normalize();
        List<String> written = new ArrayList<>();

        // 1. Global Claude Code / T3 Code hooks in ~/.claude/settings.json
        Path settingsFile = root.resolve(".claude").resolve("settings.json");
        Map<String, Object> settings = readJsonObject(settingsFile);
        Map<String, Object> hooks = getOrCreateMap(settings, "hooks");
        upsertHook(hooks, "SessionStart", waterCommand + " hook session-start");
        upsertHook(hooks, "UserPromptSubmit", waterCommand + " hook user-prompt");
        installStatusLine(settings, waterCommand);
        writeJsonAtomic(settingsFile, settings);
        written.add(settingsFile.toString());

        // 2. Global MCP servers: Claude Code (~/.claude.json), Cursor (~/.cursor/mcp.json),
        //    and Claude Desktop (macOS ~/Library/Application Support/Claude/claude_desktop_config.json
        //    or Linux ~/.config/Claude/claude_desktop_config.json) when installed.
        List<Path> mcpTargets = new ArrayList<>();
        mcpTargets.add(root.resolve(".claude.json"));
        Path cursorDir = root.resolve(".cursor");
        if (Files.isDirectory(cursorDir, LinkOption.NOFOLLOW_LINKS)) {
            mcpTargets.add(cursorDir.resolve("mcp.json"));
        }
        for (Path claudeDesktopDir : List.of(
                root.resolve("Library").resolve("Application Support").resolve("Claude"),
                root.resolve(".config").resolve("Claude"))) {
            if (Files.isDirectory(claudeDesktopDir, LinkOption.NOFOLLOW_LINKS)) {
                mcpTargets.add(claudeDesktopDir.resolve("claude_desktop_config.json"));
            }
        }
        for (Path mcpFile : mcpTargets) {
            Map<String, Object> mcp = readJsonObject(mcpFile);
            Map<String, Object> servers = getOrCreateMap(mcp, "mcpServers");
            Map<String, Object> waterEntry = new LinkedHashMap<>();
            waterEntry.put("command", waterCommand);
            waterEntry.put("args", List.of("mcp"));
            servers.put("waterj", waterEntry);
            writeJsonAtomic(mcpFile, mcp);
            written.add(mcpFile.toString());
        }

        // 3. Global Skills for Claude Code, T3 Code & Codex (~/.claude/skills & ~/.agents/skills)
        String skillBody = bundledSkill();
        for (Path dest : List.of(
                root.resolve(".claude").resolve("skills").resolve("waterj").resolve("SKILL.md"),
                root.resolve(".agents").resolve("skills").resolve("waterj").resolve("SKILL.md"))) {
            Files.createDirectories(dest.getParent());
            writeAtomic(dest, skillBody);
            written.add(dest.toString());
        }

        // 4. Global slash commands for Claude Code & T3 Code (~/.claude/commands/water-*.md)
        Path cmdDir = root.resolve(".claude").resolve("commands");
        Files.createDirectories(cmdDir);
        for (Map.Entry<String, String> cmd : bundledCommands().entrySet()) {
            Path dest = cmdDir.resolve(cmd.getKey());
            writeAtomic(dest, cmd.getValue());
            written.add(dest.toString());
        }

        String preview = buildFirstRunPreview(config);
        return new InstallResult(List.copyOf(written), preview);
    }

    /** Cleanly removes only what {@link #initAgentGlobal} added from {@code userHome}. */
    public static UninstallResult uninstallAgentGlobal(Path userHome) throws IOException {
        Path root = userHome.toAbsolutePath().normalize();
        List<String> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();

        Path settingsFile = root.resolve(".claude").resolve("settings.json");
        if (Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS)) {
            Map<String, Object> settings = readJsonObject(settingsFile);
            boolean ownStatusLine = removeStatusLine(settings);
            if (ownStatusLine && !(settings.get("hooks") instanceof Map<?, ?>)) settings.put("hooks", new LinkedHashMap<String, Object>());
            if (settings.get("hooks") instanceof Map<?, ?>) {
                @SuppressWarnings("unchecked")
                Map<String, Object> hooks = (Map<String, Object>) settings.get("hooks");
                boolean changed = removeHook(hooks, "SessionStart") | removeHook(hooks, "UserPromptSubmit") | ownStatusLine;
                if (changed) {
                    if (hooks.isEmpty()) settings.remove("hooks");
                    writeJsonAtomic(settingsFile, settings);
                    updated.add(settingsFile.toString());
                }
            }
        }

        for (Path mcpFile : List.of(
                root.resolve(".claude.json"),
                root.resolve(".cursor").resolve("mcp.json"),
                root.resolve("Library").resolve("Application Support").resolve("Claude").resolve("claude_desktop_config.json"),
                root.resolve(".config").resolve("Claude").resolve("claude_desktop_config.json"))) {
            if (Files.isRegularFile(mcpFile, LinkOption.NOFOLLOW_LINKS)) {
                Map<String, Object> mcp = readJsonObject(mcpFile);
                if (mcp.get("mcpServers") instanceof Map<?, ?>) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> servers = (Map<String, Object>) mcp.get("mcpServers");
                    if (servers.remove("waterj") != null) {
                        writeJsonAtomic(mcpFile, mcp);
                        updated.add(mcpFile.toString());
                    }
                }
            }
        }

        List<Path> filesToDelete = new ArrayList<>(List.of(
                root.resolve(".claude").resolve("skills").resolve("waterj").resolve("SKILL.md"),
                root.resolve(".agents").resolve("skills").resolve("waterj").resolve("SKILL.md")));
        for (String name : bundledCommands().keySet()) {
            filesToDelete.add(root.resolve(".claude").resolve("commands").resolve(name));
        }
        for (Path f : filesToDelete) {
            if (Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(f)) {
                Files.deleteIfExists(f);
                removed.add(f.toString());
            }
        }
        return new UninstallResult(List.copyOf(updated), List.copyOf(removed));
    }

    /** The plugin's slash commands, installed as water-ask.md and so on. */
    static final List<String> COMMANDS = List.of("ask", "check", "conflicts", "dossier", "lint", "why");

    /**
     * The same command files the Claude Code plugin ships ({@code commands/*.md}), read from the
     * jar so a global install and the plugin never say different things. A test keeps the two
     * copies identical.
     */
    private static Map<String, String> bundledCommands() throws IOException {
        Map<String, String> m = new LinkedHashMap<>();
        for (String name : COMMANDS) {
            try (var in = AgentSetup.class.getResourceAsStream("/agent/commands/" + name + ".md")) {
                if (in == null) throw new IOException("missing bundled command " + name + ".md");
                m.put("water-" + name + ".md", new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return m;
    }

    /** Removes only the hooks, MCP entry, and SKILL.md files added by {@link #initAgent}. */
    public static UninstallResult uninstallAgent(Path projectDir) throws IOException {
        Path root = projectDir.toAbsolutePath().normalize();
        List<String> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();

        Path settingsFile = root.resolve(".claude").resolve("settings.json");
        if (Files.isRegularFile(settingsFile, LinkOption.NOFOLLOW_LINKS)) {
            Map<String, Object> settings = readJsonObject(settingsFile);
            boolean ownStatusLine = removeStatusLine(settings);
            if (ownStatusLine && !(settings.get("hooks") instanceof Map<?, ?>)) settings.put("hooks", new LinkedHashMap<String, Object>());
            if (settings.get("hooks") instanceof Map<?, ?>) {
                @SuppressWarnings("unchecked")
                Map<String, Object> hooks = (Map<String, Object>) settings.get("hooks");
                boolean changed = removeHook(hooks, "SessionStart") | removeHook(hooks, "UserPromptSubmit") | ownStatusLine;
                if (changed) {
                    if (hooks.isEmpty()) settings.remove("hooks");
                    writeJsonAtomic(settingsFile, settings);
                    updated.add(rel(root, settingsFile));
                }
            }
        }

        Path mcpFile = root.resolve(".mcp.json");
        if (Files.isRegularFile(mcpFile, LinkOption.NOFOLLOW_LINKS)) {
            Map<String, Object> mcp = readJsonObject(mcpFile);
            if (mcp.get("mcpServers") instanceof Map<?, ?>) {
                @SuppressWarnings("unchecked")
                Map<String, Object> servers = (Map<String, Object>) mcp.get("mcpServers");
                if (servers.remove("waterj") != null) {
                    writeJsonAtomic(mcpFile, mcp);
                    updated.add(rel(root, mcpFile));
                }
            }
        }

        for (Path skill : List.of(
                root.resolve(".claude").resolve("skills").resolve("waterj").resolve("SKILL.md"),
                root.resolve(".agents").resolve("skills").resolve("waterj").resolve("SKILL.md"))) {
            if (Files.isRegularFile(skill, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(skill)) {
                Files.deleteIfExists(skill);
                removed.add(rel(root, skill));
            }
        }

        return new UninstallResult(List.copyOf(updated), List.copyOf(removed));
    }

    /**
     * Compiles a folder of documents into a portable Agent Skill ({@code SKILL.md} +
     * {@code references/*.md}) with duplicates removed and detected credentials held back.
     */
    public static SkillResult compileSkill(Path sourceDir, Path outDir, String skillName) throws IOException {
        Path src = sourceDir.toAbsolutePath().normalize();
        Path dst = outDir.toAbsolutePath().normalize();
        Workspace w = new Workspace();
        LibraryLoader.load(w, List.of(src));
        String cleanName = (skillName == null || skillName.isBlank())
                ? (src.getFileName() != null ? src.getFileName().toString() : "compiled-skill")
                : skillName.strip();
        String slug = cleanName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) slug = "compiled-skill";

        var opts = new Workspace.CompileOptions(1200, 30, 0.5, "", false, true, false,
                0.5, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.CLAUDE), false);
        Workspace.CompileV2Report overview = w.compileV2(opts);

        Path refsDir = dst.resolve("references");
        Files.createDirectories(refsDir);
        int refCount = 0;
        List<String> refLinks = new ArrayList<>();
        for (Workspace.DocInfo doc : w.state().docs()) {
            // Compile each single doc with secrets held back so references never leak credentials.
            Workspace single = new Workspace();
            String docText = w.text(doc.id());
            if (docText == null) continue;
            try { single.add(doc.name(), docText.getBytes(StandardCharsets.UTF_8)); }
            catch (Exception ignored) { continue; }
            Workspace.CompileReport clean = single.compile(10_000_000, 30, 0.5, "", false);
            if (clean.picks().isEmpty()) continue;
            String safeFile = AnswerCheck.shortName(doc.name()).replaceAll("[^A-Za-z0-9._-]", "_");
            if (!safeFile.endsWith(".md")) safeFile += ".md";
            writeAtomic(refsDir.resolve(safeFile), "# " + doc.name() + "\n\n" + clean.text() + "\n");
            refLinks.add("- [" + doc.name() + "](references/" + safeFile + ") (" + clean.picks().size() + " paragraphs)");
            refCount++;
        }

        StringBuilder md = new StringBuilder();
        md.append("---\nname: ").append(slug).append("\ndescription: Compiled reference skill from ")
                .append(cleanName).append(" (").append(refCount).append(" documents, secrets held back).\n---\n\n");
        md.append("# ").append(cleanName).append("\n\n");
        if (!overview.base().themes().isEmpty()) {
            md.append("**Key themes:** ");
            List<String> words = overview.base().themes().stream().map(Workspace.Theme::word).toList();
            md.append(String.join(", ", words)).append("\n\n");
        }
        md.append("## Overview\n\n");
        md.append(overview.base().picks().isEmpty() ? "(No shareable paragraphs found.)" : overview.base().text()).append("\n\n");
        if (!refLinks.isEmpty()) {
            md.append("## References\n\n");
            for (String link : refLinks) md.append(link).append('\n');
        }
        Path skillFile = dst.resolve("SKILL.md");
        writeAtomic(skillFile, md.toString());
        return new SkillResult(skillFile, refCount, overview.usedTokens());
    }

    public static String bundledSkill() throws IOException {
        try (InputStream in = AgentSetup.class.getResourceAsStream("/skill/SKILL.md")) {
            if (in != null) return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        return "---\nname: waterj\ndescription: Local context compiler and citation verifier.\n---\n\n"
                + "Call inspect_corpus, fetch only needed paragraphs with get_paragraphs, and verify quotes with check_answer.\n";
    }

    private static String buildFirstRunPreview(Config config) {
        if (config == null || config.libraries().isEmpty()) {
            return "No library set yet. Run `water config library ~/Notes` to enable auto-context on your files.";
        }
        try {
            Workspace w = new Workspace();
            LibraryLoader.LoadSummary loaded = LibraryLoader.load(w, config.libraries().stream().map(Path::of).toList());
            if (loaded.loaded() == 0) {
                return "Library folders had 0 readable files. Add notes or run `water config library <folder>`.";
            }
            Workspace.CompileReport scan = w.compile(config.defaultBudget(), 30, 0.5, "", false);
            String topic = scan.themes().stream()
                    .map(Workspace.Theme::word)
                    .filter(word -> word.length() >= 3 && word.chars().anyMatch(Character::isLetter))
                    .findFirst()
                    .orElse("");
            if (topic.isEmpty() && !scan.picks().isEmpty()) {
                String[] found = {""};
                water.ingest.Tokenizer.tokenize(scan.picks().get(0).text(), word -> {
                    if (found[0].isEmpty()) {
                        String t = water.compile.English.topic(word);
                        if (t != null) found[0] = t;
                    }
                    return 0;
                });
                topic = found[0];
            }
            if (topic.isEmpty()) {
                return "Indexed " + loaded.loaded() + " files (" + w.state().paragraphs() + " paragraphs).";
            }
            var opts = new Workspace.CompileOptions(config.defaultBudget(), 30, 0.5, topic, false, true, false,
                    0.65, Optimizer.TopicWeighting.IDF, ModelProfile.of(ModelProfile.Family.CLAUDE), false);
            Workspace.CompileV2Report r = w.compileV2(opts);
            return "Preview on your files: if you asked about \"" + topic + "\", waterj would send "
                    + r.base().picks().size() + " paragraph(s) from " + r.base().sources().size()
                    + " file(s) (~" + r.usedTokens() + " tokens).";
        } catch (IOException e) {
            return "Library check failed: " + e.getMessage();
        }
    }

    /**
     * Adds water's line to Claude Code's status bar, but only when there is no status line yet:
     * a person's own status line is theirs, and one configured hides Claude Code's footer hints,
     * so water never replaces or wraps it. ({@code water doctor} says how to add water to yours.)
     */
    static void installStatusLine(Map<String, Object> settings, String waterCommand) {
        if (settings.containsKey("statusLine")) return;
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("type", "command");
        line.put("command", waterCommand + " statusline");
        line.put("padding", 0);
        settings.put("statusLine", line);
    }

    /** Removes the status line only if it is the one water installed; returns whether it did. */
    static boolean removeStatusLine(Map<String, Object> settings) {
        if (!(settings.get("statusLine") instanceof Map<?, ?> line)) return false;
        Object cmd = line.get("command");
        if (!(cmd instanceof String c) || !c.strip().endsWith(" statusline") || !c.contains("water")) return false;
        settings.remove("statusLine");
        return true;
    }

    private static void upsertHook(Map<String, Object> hooks, String event, String command) {
        removeHook(hooks, event);
        @SuppressWarnings("unchecked")
        List<Object> list = hooks.get(event) instanceof List<?> existing
                ? new ArrayList<>((List<Object>) existing) : new ArrayList<>();
        Map<String, Object> hookCmd = new LinkedHashMap<>();
        hookCmd.put("type", "command");
        hookCmd.put("command", command);
        Map<String, Object> group = new LinkedHashMap<>();
        group.put("hooks", List.of(hookCmd));
        list.add(group);
        hooks.put(event, list);
    }

    private static boolean removeHook(Map<String, Object> hooks, String event) {
        if (!(hooks.get(event) instanceof List<?> existing)) return false;
        List<Object> kept = new ArrayList<>();
        boolean removedAny = false;
        for (Object item : existing) {
            if (isWaterjHookEntry(item)) { removedAny = true; continue; }
            kept.add(item);
        }
        if (kept.isEmpty()) hooks.remove(event);
        else hooks.put(event, kept);
        return removedAny;
    }

    private static boolean isWaterjHookEntry(Object item) {
        if (!(item instanceof Map<?, ?> m)) return false;
        Object inner = m.get("hooks");
        if (!(inner instanceof List<?> list)) return false;
        for (Object h : list) {
            if (h instanceof Map<?, ?> hm && hm.get("command") instanceof String cmd
                    && cmd.contains(HOOK_MARKER) && (cmd.contains("session-start") || cmd.contains("user-prompt"))) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> getOrCreateMap(Map<String, Object> parent, String key) {
        Object existing = parent.get(key);
        if (existing instanceof Map<?, ?> m) return (Map<String, Object>) m;
        Map<String, Object> fresh = new LinkedHashMap<>();
        parent.put(key, fresh);
        return fresh;
    }

    private static Map<String, Object> readJsonObject(Path file) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            return new LinkedHashMap<>();
        }
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        if (raw.isBlank()) return new LinkedHashMap<>();
        return new LinkedHashMap<>(Json.asObject(Json.parse(raw, 16, 262_144)));
    }

    private static void writeJsonAtomic(Path file, Map<String, Object> obj) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        writeAtomic(file, Json.write(obj) + "\n");
    }

    private static void writeAtomic(Path target, String content) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String rel(Path root, Path target) {
        return target.startsWith(root) ? root.relativize(target).toString().replace('\\', '/') : target.toString();
    }
}
