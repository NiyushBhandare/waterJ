package water;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Saved briefings (reusable context recipes): stores a named question, budget, target model, and
 * options under {@code ~/.waterj/briefings/} so one click (or {@code water brief <name>})
 * recompiles fresh context from your files as they are right now.
 *
 * <p>No raw document content or secrets are stored here — only the recipe metadata.
 */
public final class BriefingStore {

    public static final int MAX_BRIEFINGS = 100;
    public static final int MAX_NAME_CHARS = 64;

    public record Briefing(String slug, String name, String purpose, long budget, String model,
                           boolean askSafely, long savedAt) {}

    private final Path root;

    public BriefingStore(Path root) {
        if (root == null) throw new IllegalArgumentException("briefings directory must not be null");
        this.root = root.toAbsolutePath().normalize();
    }

    public static Path defaultPath() {
        return Path.of(System.getProperty("user.home"), ".waterj", "briefings");
    }

    public Path root() { return root; }

    public synchronized List<Briefing> list() throws IOException {
        if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Briefing> out = new ArrayList<>();
        try (var stream = Files.list(root)) {
            for (Path child : stream.toList()) {
                String fn = child.getFileName().toString();
                if (!fn.endsWith(".properties") || Files.isSymbolicLink(child)) continue;
                Briefing b = readFile(child);
                if (b != null) out.add(b);
            }
        }
        out.sort(Comparator.comparing(Briefing::name, String.CASE_INSENSITIVE_ORDER));
        return List.copyOf(out);
    }

    public synchronized Briefing load(String nameOrSlug) throws IOException {
        String slug = slugify(nameOrSlug);
        if (slug.isEmpty()) return null;
        Path file = root.resolve(slug + ".properties");
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return null;
        return readFile(file);
    }

    public synchronized Briefing save(String name, String purpose, long budget, String model, boolean askSafely) throws IOException {
        String cleanName = name == null ? "" : name.replace('\n', ' ').replace('\r', ' ').strip();
        if (cleanName.isEmpty() || cleanName.length() > MAX_NAME_CHARS) {
            throw new IllegalArgumentException("briefing name must be 1 to " + MAX_NAME_CHARS + " characters");
        }
        String slug = slugify(cleanName);
        if (slug.isEmpty()) throw new IllegalArgumentException("briefing name must contain a letter or digit");
        ensureSafeDirectory();
        if (load(slug) == null && list().size() >= MAX_BRIEFINGS) {
            throw new IOException("at most " + MAX_BRIEFINGS + " saved briefings");
        }

        long now = System.currentTimeMillis() / 1000;
        String safePurpose = purpose == null ? "" : purpose.strip();
        if (safePurpose.length() > Workspace.MAX_PURPOSE_CHARS) safePurpose = safePurpose.substring(0, Workspace.MAX_PURPOSE_CHARS);
        long safeBudget = Math.max(1, Math.min(10_000_000, budget));
        String safeModel = model == null || model.isBlank() ? "claude" : model.strip().toLowerCase(Locale.ROOT);

        Properties p = new Properties();
        p.setProperty("slug", slug);
        p.setProperty("name", cleanName);
        p.setProperty("purpose", safePurpose);
        p.setProperty("budget", Long.toString(safeBudget));
        p.setProperty("model", safeModel);
        p.setProperty("askSafely", Boolean.toString(askSafely));
        p.setProperty("savedAt", Long.toString(now));

        Path target = root.resolve(slug + ".properties");
        Path tmp = root.resolve(slug + ".properties.tmp");
        try (var out = Files.newOutputStream(tmp)) {
            p.store(out, "waterj saved briefing recipe");
        }
        try {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
        return new Briefing(slug, cleanName, safePurpose, safeBudget, safeModel, askSafely, now);
    }

    public synchronized boolean delete(String nameOrSlug) throws IOException {
        String slug = slugify(nameOrSlug);
        if (slug.isEmpty()) return false;
        Path target = root.resolve(slug + ".properties");
        if (!Files.exists(target, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(target)) return false;
        return Files.deleteIfExists(target);
    }

    static String slugify(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder();
        boolean dash = false;
        for (int i = 0; i < raw.length() && sb.length() < 48; i++) {
            char c = Character.toLowerCase(raw.charAt(i));
            if ((c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                sb.append(c);
                dash = false;
            } else if (!dash && sb.length() > 0) {
                sb.append('-');
                dash = true;
            }
        }
        if (sb.length() > 0 && sb.charAt(sb.length() - 1) == '-') sb.setLength(sb.length() - 1);
        return sb.toString();
    }

    private Briefing readFile(Path file) throws IOException {
        if (Files.size(file) > 16_384) return null;
        Properties p = new Properties();
        try (var in = Files.newInputStream(file)) { p.load(in); }
        String slug = p.getProperty("slug", "");
        String name = p.getProperty("name", "");
        if (slug.isEmpty() || name.isEmpty()) return null;
        long budget = parseLong(p.getProperty("budget"), 300);
        long savedAt = parseLong(p.getProperty("savedAt"), 0);
        return new Briefing(slug, name, p.getProperty("purpose", ""), budget,
                p.getProperty("model", "claude"), Boolean.parseBoolean(p.getProperty("askSafely", "false")), savedAt);
    }

    private void ensureSafeDirectory() throws IOException {
        if (Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isSymbolicLink(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("briefings path is not a safe directory: " + root);
            }
            return;
        }
        Files.createDirectories(root);
        try {
            Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException ignored) { }
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null) return fallback;
        try { return Long.parseLong(raw.strip()); } catch (NumberFormatException e) { return fallback; }
    }
}
