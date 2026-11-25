package water;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import water.api.Json;

/**
 * Local configuration persisted at {@code ~/.waterj/config.json}: default library folders,
 * auto-context on/off switch, default token budget, target model, default briefing, and BM25
 * relevance threshold for hook injection.
 */
public record Config(List<String> libraries, boolean enabled, long defaultBudget, String defaultModel,
                     String defaultBriefing, double minScore) {

    public static final int MAX_LIBRARIES = 64;
    public static final long DEFAULT_BUDGET = 1_500;
    public static final double DEFAULT_MIN_SCORE = 0.35;
    private static final int MAX_CONFIG_BYTES = 65_536;

    public static Config defaults() {
        return new Config(List.of(), true, DEFAULT_BUDGET, "claude", "", DEFAULT_MIN_SCORE);
    }

    public static Path defaultHome() {
        String env = System.getenv("WATERJ_HOME");
        if (env != null && !env.isBlank()) return Path.of(env).toAbsolutePath().normalize();
        return Path.of(System.getProperty("user.home"), ".waterj").toAbsolutePath().normalize();
    }

    public static Path defaultPath() {
        return defaultHome().resolve("config.json");
    }

    public Config withEnabled(boolean next) {
        return new Config(libraries, next, defaultBudget, defaultModel, defaultBriefing, minScore);
    }

    public Config withLibraries(List<String> next) {
        List<String> clean = new ArrayList<>();
        for (String p : next) {
            if (p == null || p.isBlank()) continue;
            String norm = Path.of(p).toAbsolutePath().normalize().toString();
            if (!clean.contains(norm) && clean.size() < MAX_LIBRARIES) clean.add(norm);
        }
        return new Config(List.copyOf(clean), enabled, defaultBudget, defaultModel, defaultBriefing, minScore);
    }

    public Config withDefaultBudget(long next) {
        long clamped = Math.max(50, Math.min(100_000, next));
        return new Config(libraries, enabled, clamped, defaultModel, defaultBriefing, minScore);
    }

    public Config withDefaultModel(String next) {
        String clean = next == null || next.isBlank() ? "claude" : next.strip().toLowerCase(Locale.ROOT);
        return new Config(libraries, enabled, defaultBudget, clean, defaultBriefing, minScore);
    }

    public Config withDefaultBriefing(String next) {
        return new Config(libraries, enabled, defaultBudget, defaultModel, next == null ? "" : next.strip(), minScore);
    }

    public Config withMinScore(double next) {
        double clamped = Double.isFinite(next) ? Math.max(0.0, Math.min(20.0, next)) : DEFAULT_MIN_SCORE;
        return new Config(libraries, enabled, defaultBudget, defaultModel, defaultBriefing, clamped);
    }

    /** Loads config from {@code file}, returning {@link #defaults()} if it does not exist yet. */
    public static Config load(Path file) throws IOException {
        if (file == null || !Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return defaults();
        if (Files.isSymbolicLink(file)) throw new IOException("refusing symlink config file: " + file);
        if (Files.size(file) > MAX_CONFIG_BYTES) throw new IOException("config file too large: " + file);
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        Map<String, Object> obj = Json.asObject(Json.parse(raw, 8, MAX_CONFIG_BYTES));

        List<String> libs = new ArrayList<>();
        Object libsVal = obj.get("libraries");
        if (libsVal instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s && !s.isBlank() && libs.size() < MAX_LIBRARIES) libs.add(s);
            }
        }
        boolean enabled = Json.asBoolean(obj.get("enabled"), true);
        long budget = Math.max(50, Math.min(100_000, Json.asLong(obj.get("defaultBudget"), DEFAULT_BUDGET)));
        String model = Json.asString(obj.get("defaultModel"), "claude");
        String briefing = Json.asString(obj.get("defaultBriefing"), "");
        double minScore = Math.max(0.0, Math.min(20.0, Json.asDouble(obj.get("minScore"), DEFAULT_MIN_SCORE)));
        return new Config(List.copyOf(libs), enabled, budget, model, briefing, minScore);
    }

    /** Atomically writes this config to {@code file} under an owner-only ({@code 0700}) directory. */
    public void save(Path file) throws IOException {
        Path norm = file.toAbsolutePath().normalize();
        Path parent = norm.getParent();
        if (parent != null) {
            if (Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(parent) || !Files.isDirectory(parent, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("config directory is not safe: " + parent);
                }
            } else {
                Files.createDirectories(parent);
                try {
                    Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"));
                } catch (UnsupportedOperationException ignored) { }
            }
        }
        if (Files.isSymbolicLink(norm)) throw new IOException("refusing symlink config file: " + norm);

        Map<String, Object> map = new LinkedHashMap<>();
        map.put("libraries", libraries);
        map.put("enabled", enabled);
        map.put("defaultBudget", defaultBudget);
        map.put("defaultModel", defaultModel);
        map.put("defaultBriefing", defaultBriefing);
        map.put("minScore", minScore);

        Path tmp = norm.resolveSibling(norm.getFileName() + ".tmp");
        Files.writeString(tmp, Json.write(map) + "\n", StandardCharsets.UTF_8);
        try {
            Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, norm, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
