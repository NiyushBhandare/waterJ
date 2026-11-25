package water;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import water.api.Json;

/**
 * Local append-only JSONL record of contexts compiled or injected by waterj ({@code ~/.waterj/audit.jsonl}).
 * Stores metadata, source filenames, counts, and SHA-256 fingerprints — never secret values.
 */
public final class AuditLog {

    private static final int MAX_LOG_BYTES = 4 << 20;

    public record Entry(long timestamp, String channel, String question, long tokens,
                        int paragraphs, List<String> files, String sha256) {}

    private final Path file;

    public AuditLog(Path file) {
        this.file = file.toAbsolutePath().normalize();
    }

    public static Path defaultPath() {
        return Config.defaultHome().resolve("audit.jsonl");
    }

    public Path file() { return file; }

    public synchronized void append(Entry entry) throws IOException {
        Path parent = file.getParent();
        if (parent != null && !Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) {
            Files.createDirectories(parent);
            try {
                Files.setPosixFilePermissions(parent, PosixFilePermissions.fromString("rwx------"));
            } catch (UnsupportedOperationException ignored) { }
        }
        if (Files.isSymbolicLink(file)) throw new IOException("refusing symlink audit log: " + file);
        Files.writeString(file, Json.write(entry) + "\n", StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    /** Reads the most recent {@code limit} audit entries (newest last). */
    public synchronized List<Entry> recent(int limit) throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return List.of();
        if (Files.size(file) > MAX_LOG_BYTES) return List.of();
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        int start = Math.max(0, lines.size() - Math.max(1, limit));
        List<Entry> out = new ArrayList<>();
        for (int i = start; i < lines.size(); i++) {
            String line = lines.get(i).strip();
            if (line.isEmpty()) continue;
            try {
                Map<String, Object> m = Json.asObject(Json.parse(line, 6, 32_768));
                List<String> files = new ArrayList<>();
                if (m.get("files") instanceof List<?> fl) {
                    for (Object f : fl) if (f instanceof String s) files.add(s);
                }
                out.add(new Entry(
                        Json.asLong(m.get("timestamp"), 0),
                        Json.asString(m.get("channel"), ""),
                        Json.asString(m.get("question"), ""),
                        Json.asLong(m.get("tokens"), 0),
                        (int) Json.asLong(m.get("paragraphs"), 0),
                        List.copyOf(files),
                        Json.asString(m.get("sha256"), "")));
            } catch (Json.ParseException ignored) { }
        }
        return List.copyOf(out);
    }

    public synchronized boolean wipe() throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return false;
        return Files.deleteIfExists(file);
    }
}
