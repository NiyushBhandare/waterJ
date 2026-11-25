package water;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import water.convert.Converter;
import water.ingest.Document;

/**
 * Deterministically loads files and directories into a {@link Workspace} while respecting
 * {@link IgnoreRules}, skipping symlinks, binary files, and oversized files cleanly.
 */
public final class LibraryLoader {

    private static final Set<String> READABLE_EXTS = Set.of(
            "txt", "md", "markdown", "text", "pdf", "docx", "odt", "epub", "html", "htm", "xhtml",
            "lean", "tex", "bib", "sty", "cls",
            "java", "py", "js", "ts", "tsx", "jsx", "go", "rs", "c", "h", "cpp", "hpp", "sh", "zsh",
            "json", "yaml", "yml", "toml", "xml", "sql", "css", "csv", "properties", "env", "conf", "ini");

    public record LoadSummary(int loaded, int skipped, List<String> warnings) {}

    private LibraryLoader() {}

    /** Loads all given file/folder paths into {@code workspace} in deterministic sorted order. */
    public static LoadSummary load(Workspace workspace, List<Path> roots) throws IOException {
        int loaded = 0, skipped = 0;
        List<String> warnings = new ArrayList<>();
        boolean multiRoot = roots.size() > 1;

        for (Path rawRoot : roots) {
            Path root = rawRoot.toAbsolutePath().normalize();
            if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) {
                warnings.add("Path does not exist: " + rawRoot);
                continue;
            }
            if (Files.isSymbolicLink(root)) {
                skipped++;
                continue;
            }
            if (Files.isRegularFile(root, LinkOption.NOFOLLOW_LINKS)) {
                if (ingestOne(workspace, root, root.getFileName().toString(), warnings)) loaded++;
                else skipped++;
                continue;
            }
            if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) continue;

            IgnoreRules ignore = IgnoreRules.forRoot(root);
            List<Path> found = new ArrayList<>();
            int[] dirSkipped = {0};
            Files.walkFileTree(root, new SimpleFileVisitor<>() {
                @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
                    if (dir.equals(root)) return FileVisitResult.CONTINUE;
                    if (attrs.isSymbolicLink()) { dirSkipped[0]++; return FileVisitResult.SKIP_SUBTREE; }
                    String rel = relSlash(root, dir);
                    if (ignore.isIgnored(rel, true)) { dirSkipped[0]++; return FileVisitResult.SKIP_SUBTREE; }
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
                    if (attrs.isSymbolicLink() || !attrs.isRegularFile()) { dirSkipped[0]++; return FileVisitResult.CONTINUE; }
                    String rel = relSlash(root, file);
                    if (ignore.isIgnored(rel, false) || !isReadableFile(file)) {
                        dirSkipped[0]++;
                        return FileVisitResult.CONTINUE;
                    }
                    found.add(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    dirSkipped[0]++;
                    return FileVisitResult.CONTINUE;
                }
            });
            skipped += dirSkipped[0];
            found.sort(Comparator.comparing(p -> relSlash(root, p)));

            String prefix = multiRoot && root.getFileName() != null ? root.getFileName().toString() + "/" : "";
            for (Path file : found) {
                String label = prefix + relSlash(root, file);
                if (ingestOne(workspace, file, label, warnings)) loaded++;
                else skipped++;
            }
        }
        return new LoadSummary(loaded, skipped, List.copyOf(warnings));
    }

    private static boolean ingestOne(Workspace workspace, Path file, String label, List<String> warnings) {
        try {
            long size = Files.size(file);
            if (size == 0 || size > Converter.MAX_SOURCE_BYTES) return false;
            byte[] bytes = Files.readAllBytes(file);
            workspace.add(label, bytes);
            return true;
        } catch (Document.InvalidText | Converter.Unsupported | Workspace.LimitExceeded | IOException e) {
            warnings.add(label + ": " + e.getMessage());
            return false;
        }
    }

    public static boolean isReadableFile(Path file) {
        String name = file.getFileName().toString();
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("claude.md") || lower.equals("agents.md") || lower.equals(".cursorrules")
                || lower.equals("readme") || lower.equals("makefile") || lower.equals("dockerfile")) {
            return true;
        }
        int dot = lower.lastIndexOf('.');
        if (dot <= 0 || dot == lower.length() - 1) return false;
        return READABLE_EXTS.contains(lower.substring(dot + 1));
    }

    private static String relSlash(Path root, Path target) {
        return root.relativize(target).toString().replace('\\', '/');
    }
}
