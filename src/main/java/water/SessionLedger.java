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
import java.util.Map;
import water.api.Json;

/**
 * Per-conversation session ledger for zero-paste auto-context: tracks which paragraphs have
 * already been sent in a chat session (by {@code file:paragraph -> sha256}) so each paragraph is
 * sent once, and changed paragraphs are flagged as "updated since you saw it".
 *
 * <p>Also stores the explanation of the most recent injection ({@code last-why.json}) for
 * {@code water why}, and the last compiled text ({@code last-compile.txt}) for {@code water diff}.
 */
public final class SessionLedger {

    public static final long DEFAULT_TTL_SECONDS = 24 * 3600L;
    private static final int MAX_LEDGER_BYTES = 262_144;
    private static final int MAX_ENTRIES = 10_000;

    public enum Status { NEW, SEEN, UPDATED }

    public record PickExplanation(String file, int paragraph, int tokens, double score, String status) {}

    public record SkipExplanation(String reason, int count) {}

    public record LastInjection(long timestamp, String sessionId, String question, long tokens,
                                int sent, List<PickExplanation> picks, List<SkipExplanation> skipped,
                                String note) {}

    private final Path root;
    private final long ttlSeconds;

    public SessionLedger(Path root) {
        this(root, DEFAULT_TTL_SECONDS);
    }

    public SessionLedger(Path root, long ttlSeconds) {
        this.root = root.toAbsolutePath().normalize();
        this.ttlSeconds = Math.max(60, ttlSeconds);
    }

    public static Path defaultPath() {
        return Config.defaultHome().resolve("sessions");
    }

    public Path root() { return root; }

    /** Loads the sent map {@code file:para -> sha256} for {@code sessionId}, or empty if expired/missing. */
    public synchronized Map<String, String> loadSent(String sessionId) throws IOException {
        Path file = sessionFile(sessionId);
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) {
            return new LinkedHashMap<>();
        }
        if (Files.size(file) > MAX_LEDGER_BYTES) return new LinkedHashMap<>();
        Map<String, Object> obj = Json.asObject(Json.parse(Files.readString(file, StandardCharsets.UTF_8), 8, MAX_LEDGER_BYTES));
        long updatedAt = Json.asLong(obj.get("updatedAt"), 0);
        long now = System.currentTimeMillis() / 1000;
        if (updatedAt > 0 && now - updatedAt > ttlSeconds) {
            Files.deleteIfExists(file);
            return new LinkedHashMap<>();
        }
        Map<String, String> sent = new LinkedHashMap<>();
        Object rawSent = obj.get("sent");
        if (rawSent instanceof Map<?, ?> m) {
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (e.getKey() instanceof String k && e.getValue() instanceof String v && sent.size() < MAX_ENTRIES) {
                    sent.put(k, v);
                }
            }
        }
        return sent;
    }

    /** Classifies whether {@code (docName, paragraph, sha256)} is NEW, SEEN, or UPDATED in {@code sent}. */
    public static Status classify(Map<String, String> sent, String docName, int paragraph, String sha256) {
        String key = slotKey(docName, paragraph);
        String prev = sent.get(key);
        if (prev == null) return Status.NEW;
        return prev.equals(sha256) ? Status.SEEN : Status.UPDATED;
    }

    public static void recordSent(Map<String, String> sent, String docName, int paragraph, String sha256) {
        if (sent.size() < MAX_ENTRIES) sent.put(slotKey(docName, paragraph), sha256);
    }

    public static String slotKey(String docName, int paragraph) {
        return docName + ":" + paragraph;
    }

    /** Atomically persists the updated sent map for {@code sessionId}. */
    public synchronized void saveSent(String sessionId, Map<String, String> sent) throws IOException {
        ensureSafeDir();
        pruneExpired();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("sessionId", sanitizeId(sessionId));
        payload.put("updatedAt", System.currentTimeMillis() / 1000);
        payload.put("sent", sent);
        writeAtomic(sessionFile(sessionId), Json.write(payload) + "\n");
    }

    /** Saves the explanation for the last auto-context decision (read by {@code water why}). */
    public synchronized void saveLastInjection(LastInjection why) throws IOException {
        ensureSafeDir();
        writeAtomic(root.resolve("last-why.json"), Json.write(why) + "\n");
    }

    /** Loads the last injection explanation, or null if none exists yet. */
    public synchronized LastInjection loadLastInjection() throws IOException {
        Path file = root.resolve("last-why.json");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return null;
        if (Files.size(file) > MAX_LEDGER_BYTES) return null;
        Map<String, Object> obj = Json.asObject(Json.parse(Files.readString(file, StandardCharsets.UTF_8), 8, MAX_LEDGER_BYTES));
        List<PickExplanation> picks = new ArrayList<>();
        if (obj.get("picks") instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> p = Json.asObject(item);
                picks.add(new PickExplanation(
                        Json.asString(p.get("file"), ""),
                        (int) Json.asLong(p.get("paragraph"), 0),
                        (int) Json.asLong(p.get("tokens"), 0),
                        Json.asDouble(p.get("score"), 0.0),
                        Json.asString(p.get("status"), "NEW")));
            }
        }
        List<SkipExplanation> skips = new ArrayList<>();
        if (obj.get("skipped") instanceof List<?> list) {
            for (Object item : list) {
                Map<String, Object> s = Json.asObject(item);
                skips.add(new SkipExplanation(Json.asString(s.get("reason"), ""), (int) Json.asLong(s.get("count"), 0)));
            }
        }
        return new LastInjection(
                Json.asLong(obj.get("timestamp"), 0),
                Json.asString(obj.get("sessionId"), ""),
                Json.asString(obj.get("question"), ""),
                Json.asLong(obj.get("tokens"), 0),
                (int) Json.asLong(obj.get("sent"), 0),
                List.copyOf(picks),
                List.copyOf(skips),
                Json.asString(obj.get("note"), ""));
    }

    /** Saves the most recent compiled context text for {@code water diff}. */
    public synchronized void saveLastCompile(String text) throws IOException {
        ensureSafeDir();
        String safe = text == null ? "" : text;
        if (safe.length() > Workspace.MAX_EDIT_CHARS) safe = safe.substring(0, Workspace.MAX_EDIT_CHARS);
        writeAtomic(root.resolve("last-compile.txt"), safe);
    }

    /** Reads the most recent compiled context text, or empty string if none exists yet. */
    public synchronized String loadLastCompile() throws IOException {
        Path file = root.resolve("last-compile.txt");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return "";
        if (Files.size(file) > Workspace.MAX_EDIT_CHARS * 4L) return "";
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private void pruneExpired() {
        long now = System.currentTimeMillis() / 1000;
        try (var stream = Files.list(root)) {
            for (Path p : stream.toList()) {
                String name = p.getFileName().toString();
                if (!name.startsWith("sess-") || !name.endsWith(".json") || Files.isSymbolicLink(p)) continue;
                long modified = Files.getLastModifiedTime(p).toMillis() / 1000;
                if (now - modified > ttlSeconds) Files.deleteIfExists(p);
            }
        } catch (IOException ignored) { }
    }

    private Path sessionFile(String sessionId) {
        return root.resolve("sess-" + sanitizeId(sessionId) + ".json");
    }

    static String sanitizeId(String raw) {
        if (raw == null || raw.isBlank()) return "default";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = raw.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-' || c == '_') {
                sb.append(c);
            }
        }
        return sb.isEmpty() ? "default" : sb.toString();
    }

    private void ensureSafeDir() throws IOException {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("session ledger directory is unsafe: " + root);
            }
            return;
        }
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) { }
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
}
