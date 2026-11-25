package water.vault;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import water.Workspace;
import water.convert.Converter;
import water.ingest.Document;
import water.seal.Ticket;

/**
 * A connected Obsidian vault (or any folder of notes): Water reads it, keeps up with it, and
 * writes back only what you ask for.
 *
 * <ul>
 *   <li><b>Watching.</b> Every couple of seconds the folder is scanned (sizes and modification
 *       times only); new, changed and deleted notes flow into the workspace. Hidden folders such
 *       as {@code .obsidian} and {@code .trash}, and Water's own folder, are skipped. Polling is
 *       portable and predictable; macOS's file-watch service polls too, just less often.</li>
 *   <li><b>Writing.</b> Water writes only inside {@code Water/} at the top of the vault: Markdown
 *       copies of PDFs and Word files (so Obsidian can search and link them), and contexts you
 *       save, which link back to their source notes. A note of yours is changed only when you
 *       apply a sandbox edit to it, and then only if the file still is the version you edited,
 *       and only after the original is copied to {@code Water/backups/}.</li>
 * </ul>
 */
public final class Vault implements AutoCloseable {

    /** Water's own folder at the top of the vault. Nothing outside it is ever created. */
    public static final String FOLDER = "Water";

    public record Status(String name, String path, int notes, int converted, int skipped, long lastScan,
                         List<String> problems, String lastWrite) {}

    private final Path root;
    private final Workspace workspace;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "water-vault");
        t.setDaemon(true);
        return t;
    });
    private Map<String, long[]> seen = new HashMap<>();            // path -> {size, modified}
    private final Map<String, String> problems = new TreeMap<>();  // path -> why it could not be read
    private final Map<String, String> mirrors = new HashMap<>();   // mirror path -> hash of what we wrote
    private int skipped, converted;
    private long lastScan;
    private String lastWrite;

    public Vault(Path folder, Workspace workspace) throws IOException {
        this.root = folder.toRealPath();
        if (!Files.isDirectory(root)) throw new IOException("not a folder: " + folder);
        this.workspace = workspace;
    }

    /** Reads the vault now, then keeps watching it. */
    public void start(long periodMillis) {
        sync();
        timer.scheduleWithFixedDelay(() -> {
            try {
                sync();
            } catch (RuntimeException e) {
                System.err.println("water: vault scan failed: " + e);
            }
        }, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    @Override public void close() { timer.shutdownNow(); }

    public Path root() { return root; }

    public synchronized Status status() {
        return new Status(root.getFileName() == null ? root.toString() : root.getFileName().toString(), root.toString(),
                workspace.origins().size(), converted, skipped, lastScan,
                problems.entrySet().stream().limit(20).map(e -> e.getKey() + ": " + e.getValue()).toList(), lastWrite);
    }

    // ---- watching ----

    /** One pass: picks up new, changed and deleted notes. Returns how many changed. */
    public synchronized int sync() {
        Map<String, long[]> now = scan();
        int changes = 0;
        for (Map.Entry<String, long[]> f : now.entrySet()) {
            long[] before = seen.get(f.getKey());
            if (before != null && before[0] == f.getValue()[0] && before[1] == f.getValue()[1]) continue;     // untouched since last look
            try {
                byte[] bytes = SafeFiles.read(root, f.getKey(), Converter.MAX_SOURCE_BYTES);
                if (workspace.upsert(f.getKey(), bytes)) changes++;
                problems.remove(f.getKey());
                mirror(f.getKey());
            } catch (IOException | Converter.Unsupported | Document.InvalidText | Workspace.LimitExceeded e) {
                problems.put(f.getKey(), e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        }
        for (String gone : seen.keySet()) {
            if (now.containsKey(gone)) continue;
            if (workspace.removeOrigin(gone)) changes++;
            problems.remove(gone);
            unmirror(gone);
        }
        seen = now;
        converted = (int) workspace.state().docs().stream().filter(d -> d.origin() != null && !d.format().equals("text")).count();
        lastScan = System.currentTimeMillis();
        return changes;
    }

    private Map<String, long[]> scan() {
        Map<String, long[]> out = new TreeMap<>();
        int[] over = {0};
        try {
            Files.walkFileTree(root, EnumSet.noneOf(java.nio.file.FileVisitOption.class), 32, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    String name = dir.getFileName().toString();
                    boolean ours = dir.getParent().equals(root) && name.equals(FOLDER);
                    // Hidden folders are skipped twice over: here, so .git or .obsidian is never even walked,
                    // and again in relative(), which refuses any path with a hidden name in it.
                    return name.startsWith(".") || ours || name.equals("node_modules") ? FileVisitResult.SKIP_SUBTREE : FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    String name = file.getFileName().toString();
                    if (!attrs.isRegularFile() || name.startsWith(".") || !Converter.looksSupported(name)) return FileVisitResult.CONTINUE;
                    String rel = relative(file);
                    if (rel == null || attrs.size() > Converter.MAX_SOURCE_BYTES || attrs.size() == 0) return FileVisitResult.CONTINUE;
                    if (out.size() >= Workspace.MAX_DOCUMENTS) { over[0]++; return FileVisitResult.CONTINUE; }
                    out.put(rel, new long[] {attrs.size(), attrs.lastModifiedTime().toMillis()});
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException e) { return FileVisitResult.CONTINUE; }
            });
        } catch (IOException e) {
            problems.put("(vault)", e.getMessage());
        }
        skipped = over[0];
        return out;
    }

    private String relative(Path file) {
        List<String> parts = new ArrayList<>();
        for (Path p : root.relativize(file)) parts.add(p.toString());
        String rel = String.join("/", parts);
        try {
            SafeFiles.names(rel);
            return rel;
        } catch (IOException e) {
            return null;                          // a name Water would not write back to: leave it alone
        }
    }

    // ---- Markdown copies of converted files ----

    private void mirror(String origin) {
        String markdown = workspace.convertedText(origin);
        if (markdown == null) return;
        String path = FOLDER + "/converted/" + origin + ".md";
        String body = "---\nwater: converted\nsource: " + quote(link(origin)) + "\n---\n\n" + markdown + "\n";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String hash = sha256(bytes);
        try {
            Path existing = SafeFiles.existing(root, path);
            if (Files.exists(existing)) {
                byte[] old = Files.readAllBytes(existing);
                if (sha256(old).equals(hash)) { mirrors.put(path, hash); return; }
                if (!new String(old, 0, Math.min(old.length, 40), StandardCharsets.UTF_8).startsWith("---\nwater: converted")) {
                    problems.put(origin, "left " + path + " alone: it was not written by Water");
                    return;
                }
            }
            SafeFiles.write(root, path, bytes, true);
            mirrors.put(path, hash);
            lastWrite = path;
        } catch (IOException e) {
            problems.put(origin, "could not write its Markdown copy: " + e.getMessage());
        }
    }

    /** Deletes the Markdown copy of a file that is gone, but only if it is exactly what Water wrote. */
    private void unmirror(String origin) {
        String path = FOLDER + "/converted/" + origin + ".md";
        String hash = mirrors.remove(path);
        if (hash == null) return;
        try {
            Path p = SafeFiles.existing(root, path);
            if (Files.exists(p) && sha256(Files.readAllBytes(p)).equals(hash)) Files.delete(p);
        } catch (IOException ignored) {
            // a copy left behind is harmless
        }
    }

    // ---- saving a context ----

    /**
     * Saves a compiled context as a note in {@code Water/contexts/}, with its purpose, counts and
     * links to the notes it came from, and its ticket if one is given and genuinely matches.
     *
     * @return the note's path inside the vault
     */
    public synchronized String save(Workspace.CompileReport report, String ticket, Workspace.State state) throws IOException {
        if (report.picks().isEmpty()) throw new IOException("nothing to save: the context is empty");
        if (ticket != null && !ticket.isBlank() && !Ticket.check(ticket.strip(), report.text()).valid())
            throw new IOException("that ticket does not belong to this text");
        ZonedDateTime now = ZonedDateTime.now();
        String title = slug(report.purpose());
        Map<Integer, String> origins = new HashMap<>();
        for (Workspace.DocInfo d : state.docs()) if (d.origin() != null) origins.put(d.id(), d.origin());

        StringBuilder note = new StringBuilder("---\nwater: context\n");
        note.append("purpose: ").append(quote(report.purpose())).append('\n');
        note.append("created: ").append(now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)).append('\n');
        note.append("words: ").append(report.used()).append('\n');
        note.append("paragraphs: ").append(report.picks().size()).append('\n');
        note.append("limit: ").append(report.budget()).append('\n');
        note.append("sources:\n");
        for (Workspace.SourceUse s : report.sources()) {
            String origin = origins.get(s.doc());
            note.append("  - ").append(quote(origin != null ? link(origin) : s.name())).append('\n');
        }
        if (ticket != null && !ticket.isBlank()) note.append("ticket: ").append(quote(ticket.strip())).append('\n');
        note.append("---\n\n").append(report.text()).append('\n');

        byte[] bytes = note.toString().getBytes(StandardCharsets.UTF_8);
        String base = FOLDER + "/contexts/" + now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HHmm")) + " " + title;
        for (int n = 1; n < 100; n++) {
            String path = base + (n == 1 ? "" : " " + n) + ".md";
            try {
                SafeFiles.write(root, path, bytes, false);
                lastWrite = path;
                return path;
            } catch (FileAlreadyExistsException taken) {
                // try the next number
            }
        }
        throw new IOException("too many contexts saved this minute");
    }

    // ---- writing an edit back ----

    public record Applied(String note, String backup) {}

    /**
     * Writes a sandbox edit back to its note. Refuses if the note changed since the edit was made
     * (it would overwrite your newer words). Copies the original to {@code Water/backups/} first.
     */
    public synchronized Applied apply(int id) throws IOException {
        Workspace.Applicable a = workspace.applicable(id);
        if (a == null) throw new IOException("nothing to write back: only an edited note from the vault can be applied");
        byte[] current = SafeFiles.read(root, a.origin(), Converter.MAX_SOURCE_BYTES);
        if (!sha256(current).equals(a.baseSha256())) {
            sync();
            throw new IOException("the note changed since you edited it, so nothing was written; look at the new version first");
        }
        String stamp = ZonedDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));
        String dot = a.origin().contains(".") ? a.origin().substring(a.origin().lastIndexOf('.')) : "";
        String stem = a.origin().substring(0, a.origin().length() - dot.length());
        String backup = FOLDER + "/backups/" + stem + " " + stamp + dot;
        SafeFiles.write(root, backup, current, false);
        byte[] written = a.text().getBytes(StandardCharsets.UTF_8);
        SafeFiles.write(root, a.origin(), written, true);
        lastWrite = a.origin();
        try {
            workspace.upsert(a.origin(), written);      // directly: a same-second rewrite can look unchanged to a scan
        } catch (Converter.Unsupported | Document.InvalidText | Workspace.LimitExceeded e) {
            problems.put(a.origin(), e.getMessage());
        }
        return new Applied(a.origin(), backup);
    }

    // ---- helpers ----

    /** An Obsidian link to a vault path: notes without their .md, other files with their extension. */
    static String link(String origin) {
        String target = origin.endsWith(".md") ? origin.substring(0, origin.length() - 3) : origin;
        return "[[" + target + "]]";
    }

    /** A YAML double-quoted string: backslashes, quotes and line breaks escaped. */
    static String quote(String s) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c >= 32) out.append(c); }
            }
        }
        return out.append('"').toString();
    }

    /** A file name from a purpose: letters, digits and single spaces, at most 60 characters. */
    static String slug(String purpose) {
        String s = purpose.replaceAll("[^\\p{L}\\p{N} -]+", " ").replaceAll("\\s+", " ").strip();
        if (s.length() > 60) s = s.substring(0, 60).strip();
        return s.isEmpty() ? "context" : s;
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
