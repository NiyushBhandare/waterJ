package water;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Persists the active workspace session (documents, sandbox edits, locked flags, pins/drops,
 * question, and budget) under {@code ~/.waterj/session/} so restarting restores exact state.
 *
 * <p>Honest privacy note: uploaded file contents live in {@code root} until the user clicks
 * <b>Forget this session</b> ({@link #forget()}). The directory is created with owner-only
 * permissions ({@code 0700}) where POSIX permissions are supported, symlinks are refused, and
 * every restored document is strictly bounded by {@link Workspace} limits.
 */
public final class SessionStore {

    private static final int FORMAT_VERSION = 1;
    private static final String META_FILE = "session.properties";
    private static final String CARRY_OVER_FILE = "carry-over.txt";

    /** One persisted document: original UTF-8 text, optional sandbox edit, and lock flag. */
    public record SavedDoc(String name, String originalText, String editedText, boolean locked, String origin) {}

    /** Complete snapshot of one session. */
    public record Data(String purpose, long budget, String carryOver, List<SavedDoc> docs, Map<String, String> marks) {
        public static Data empty() { return new Data("", 300, "", List.of(), Map.of()); }
    }

    private final Path root;

    public SessionStore(Path root) {
        if (root == null) throw new IllegalArgumentException("session directory must not be null");
        this.root = root.toAbsolutePath().normalize();
    }

    public static Path defaultPath() {
        return Path.of(System.getProperty("user.home"), ".waterj", "session");
    }

    public Path root() { return root; }

    public boolean exists() {
        return Files.isRegularFile(root.resolve(META_FILE), LinkOption.NOFOLLOW_LINKS);
    }

    /** Atomically saves {@code data} to {@code root}, replacing any previous session files. */
    public synchronized void save(Data data) throws IOException {
        if (data == null) throw new IllegalArgumentException("data must not be null");
        if (data.docs().size() > Workspace.MAX_DOCUMENTS) throw new IOException("too many documents to save");

        ensureSafeDirectory();
        clearDocFiles();

        Properties p = new Properties();
        p.setProperty("version", Integer.toString(FORMAT_VERSION));
        p.setProperty("purpose", data.purpose() == null ? "" : data.purpose());
        p.setProperty("budget", Long.toString(Math.max(1, data.budget())));
        p.setProperty("docs", Integer.toString(data.docs().size()));

        for (int i = 0; i < data.docs().size(); i++) {
            SavedDoc d = data.docs().get(i);
            p.setProperty("doc." + i + ".name", encode(d.name()));
            p.setProperty("doc." + i + ".locked", Boolean.toString(d.locked()));
            if (d.origin() != null) p.setProperty("doc." + i + ".origin", encode(d.origin()));
            writeAtomic(root.resolve("doc-" + i + ".orig.txt"), d.originalText().getBytes(StandardCharsets.UTF_8));
            if (d.editedText() != null) {
                p.setProperty("doc." + i + ".edited", "true");
                writeAtomic(root.resolve("doc-" + i + ".edit.txt"), d.editedText().getBytes(StandardCharsets.UTF_8));
            }
        }

        int m = 0;
        for (Map.Entry<String, String> e : data.marks().entrySet()) {
            p.setProperty("mark." + m + ".state", e.getValue());
            writeAtomic(root.resolve("mark-" + m + ".txt"), e.getKey().getBytes(StandardCharsets.UTF_8));
            m++;
        }
        p.setProperty("marks", Integer.toString(m));
        String note = data.carryOver() == null ? "" : data.carryOver();
        if (!note.isEmpty()) {
            p.setProperty("hasCarryOver", "true");
            writeAtomic(root.resolve(CARRY_OVER_FILE), note.getBytes(StandardCharsets.UTF_8));
        }

        Path meta = root.resolve(META_FILE);
        Path tmp = root.resolve(META_FILE + ".tmp");
        try (var out = Files.newOutputStream(tmp)) {
            p.store(out, "waterj local session (delete via Forget this session)");
        }
        moveAtomic(tmp, meta);
    }

    /** Loads the saved session, or returns {@link Data#empty()} if none exists or it is unreadable. */
    public synchronized Data load() throws IOException {
        Path meta = root.resolve(META_FILE);
        if (!Files.exists(meta, LinkOption.NOFOLLOW_LINKS)) return Data.empty();
        if (Files.isSymbolicLink(root) || Files.isSymbolicLink(meta)) throw new IOException("refusing symlink in session directory");

        Properties p = new Properties();
        try (var in = Files.newInputStream(meta)) {
            p.load(in);
        }
        int ver = parseInt(p.getProperty("version"), -1, 0, 100);
        if (ver != FORMAT_VERSION) return Data.empty();

        String purpose = p.getProperty("purpose", "");
        long budget = parseLong(p.getProperty("budget"), 300, 1, 10_000_000);
        int docCount = parseInt(p.getProperty("docs"), 0, 0, Workspace.MAX_DOCUMENTS);

        List<SavedDoc> docs = new ArrayList<>(docCount);
        for (int i = 0; i < docCount; i++) {
            String name = decode(p.getProperty("doc." + i + ".name"));
            if (name == null) continue;
            Path origFile = root.resolve("doc-" + i + ".orig.txt");
            String orig = readBounded(origFile, Workspace.MAX_DOCUMENT_BYTES);
            if (orig == null) continue;
            boolean edited = Boolean.parseBoolean(p.getProperty("doc." + i + ".edited", "false"));
            String editText = edited ? readBounded(root.resolve("doc-" + i + ".edit.txt"), Workspace.MAX_DOCUMENT_BYTES) : null;
            boolean locked = Boolean.parseBoolean(p.getProperty("doc." + i + ".locked", "false"));
            String origin = decode(p.getProperty("doc." + i + ".origin"));
            docs.add(new SavedDoc(name, orig, editText, locked, origin));
        }

        int markCount = parseInt(p.getProperty("marks"), 0, 0, 100_000);
        Map<String, String> marks = new LinkedHashMap<>();
        for (int i = 0; i < markCount; i++) {
            String state = p.getProperty("mark." + i + ".state", "");
            if (!"pin".equals(state) && !"drop".equals(state)) continue;
            String text = readBounded(root.resolve("mark-" + i + ".txt"), Workspace.MAX_EDIT_CHARS);
            if (text != null) marks.put(text, state);
        }
        String carryOver = "";
        if (Boolean.parseBoolean(p.getProperty("hasCarryOver", "false"))) {
            String loadedNote = readBounded(root.resolve(CARRY_OVER_FILE), Workspace.MAX_CARRY_OVER_CHARS * 4);
            if (loadedNote != null) carryOver = loadedNote;
        }
        return new Data(purpose, budget, carryOver, List.copyOf(docs), Map.copyOf(marks));
    }

    /** Deletes every persisted session file and removes the session directory. */
    public synchronized boolean forget() throws IOException {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return false;
        if (Files.isSymbolicLink(root)) throw new IOException("refusing to delete symlinked session directory");
        boolean deleted = false;
        try (var stream = Files.list(root)) {
            for (Path child : stream.toList()) {
                if (!Files.isSymbolicLink(child) && Files.isRegularFile(child, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(child);
                    deleted = true;
                }
            }
        }
        Files.deleteIfExists(root);
        return deleted;
    }

    private void ensureSafeDirectory() throws IOException {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("session path is not a safe directory: " + root);
            }
            return;
        }
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) {
            // Non-POSIX filesystem.
        }
    }

    private void clearDocFiles() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return;
        try (var stream = Files.list(root)) {
            for (Path child : stream.toList()) {
                String n = child.getFileName().toString();
                if ((n.startsWith("doc-") || n.startsWith("mark-") || n.equals(CARRY_OVER_FILE)) && n.endsWith(".txt")
                        && !Files.isSymbolicLink(child)) {
                    Files.deleteIfExists(child);
                }
            }
        }
    }

    private static void writeAtomic(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        moveAtomic(tmp, target);
    }

    private static void moveAtomic(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static String readBounded(Path file, int maxBytes) throws IOException {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return null;
        if (Files.size(file) > maxBytes) throw new IOException("session file exceeds limit: " + file.getFileName());
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    private static String encode(String s) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(s.getBytes(StandardCharsets.UTF_8));
    }

    private static String decode(String raw) {
        if (raw == null) return null;
        try {
            return new String(Base64.getUrlDecoder().decode(raw), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static int parseInt(String raw, int fallback, int lo, int hi) {
        if (raw == null) return fallback;
        try { return Math.max(lo, Math.min(hi, Integer.parseInt(raw.strip()))); }
        catch (NumberFormatException e) { return fallback; }
    }

    private static long parseLong(String raw, long fallback, long lo, long hi) {
        if (raw == null) return fallback;
        try { return Math.max(lo, Math.min(hi, Long.parseLong(raw.strip()))); }
        catch (NumberFormatException e) { return fallback; }
    }
}
