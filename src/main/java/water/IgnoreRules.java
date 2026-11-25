package water;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Ignore rules for directory scanning: skips VCS/build/dependency directories and lockfiles by
 * default, and honors {@code .gitignore} and {@code .waterjignore} files at the folder root.
 */
public final class IgnoreRules {

    private static final int MAX_IGNORE_BYTES = 131_072;
    private static final int MAX_RULES = 2_000;

    private static final Set<String> DEFAULT_DIRS = Set.of(
            ".git", ".hg", ".svn", ".obsidian", ".idea", ".vscode", ".claude", ".waterj",
            "node_modules", "target", "build", "dist", "out", ".venv", "venv", "__pycache__", ".next", ".gradle");

    private static final Set<String> DEFAULT_FILES = Set.of(
            "package-lock.json", "yarn.lock", "pnpm-lock.yaml", "cargo.lock", "poetry.lock",
            "composer.lock", "gemfile.lock", "podfile.lock", "flake.lock", ".ds_store");

    private record Rule(boolean negated, boolean dirOnly, boolean anchored, Pattern regex) {}

    private final List<Rule> rules;

    private IgnoreRules(List<Rule> rules) {
        this.rules = rules;
    }

    /** Loads default ignore rules plus {@code .gitignore} and {@code .waterjignore} from {@code root}. */
    public static IgnoreRules forRoot(Path root) {
        List<Rule> parsed = new ArrayList<>();
        readRules(root.resolve(".gitignore"), parsed);
        readRules(root.resolve(".waterjignore"), parsed);
        return new IgnoreRules(List.copyOf(parsed));
    }

    public static IgnoreRules fromLines(List<String> lines) {
        List<Rule> parsed = new ArrayList<>();
        for (String line : lines) addLine(line, parsed);
        return new IgnoreRules(List.copyOf(parsed));
    }

    /**
     * Returns true if {@code relPath} (slash-separated, relative to root) should be skipped.
     * Built-in junk directories and lockfiles are always ignored.
     */
    public boolean isIgnored(String relPath, boolean isDirectory) {
        if (relPath == null || relPath.isEmpty()) return false;
        String clean = relPath.replace('\\', '/');
        while (clean.startsWith("/")) clean = clean.substring(1);
        while (clean.endsWith("/")) clean = clean.substring(0, clean.length() - 1);
        if (clean.isEmpty()) return false;

        String[] parts = clean.split("/");
        for (int i = 0; i < parts.length; i++) {
            String lower = parts[i].toLowerCase(Locale.ROOT);
            boolean partIsDir = isDirectory || i < parts.length - 1;
            if (partIsDir && DEFAULT_DIRS.contains(lower)) return true;
            if (!partIsDir && DEFAULT_FILES.contains(lower)) return true;
        }

        String baseName = parts[parts.length - 1];
        boolean ignored = false;
        for (Rule r : rules) {
            if (r.dirOnly && !isDirectory) {
                // A directory-only rule also ignores files inside that directory.
                if (matchesAnyParentDir(parts, r)) ignored = !r.negated;
                continue;
            }
            boolean match = r.anchored
                    ? r.regex.matcher(clean).matches()
                    : (r.regex.matcher(baseName).matches() || r.regex.matcher(clean).matches());
            if (match) ignored = !r.negated;
        }
        return ignored;
    }

    private static boolean matchesAnyParentDir(String[] parts, Rule r) {
        StringBuilder prefix = new StringBuilder();
        for (int i = 0; i < parts.length - 1; i++) {
            if (i > 0) prefix.append('/');
            prefix.append(parts[i]);
            if (r.anchored ? r.regex.matcher(prefix).matches() : r.regex.matcher(parts[i]).matches()) return true;
        }
        return false;
    }

    private static void readRules(Path file, List<Rule> out) {
        try {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(file)) return;
            if (Files.size(file) > MAX_IGNORE_BYTES) return;
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (out.size() >= MAX_RULES) break;
                addLine(line, out);
            }
        } catch (IOException ignored) { }
    }

    private static void addLine(String raw, List<Rule> out) {
        if (raw == null) return;
        String line = raw.strip();
        if (line.isEmpty() || line.startsWith("#")) return;
        boolean negated = line.startsWith("!");
        if (negated) line = line.substring(1);
        boolean dirOnly = line.endsWith("/");
        if (dirOnly) line = line.substring(0, line.length() - 1);
        boolean anchored = line.startsWith("/") || line.contains("/");
        if (line.startsWith("/")) line = line.substring(1);
        if (line.isEmpty()) return;
        out.add(new Rule(negated, dirOnly, anchored, globToRegex(line)));
    }

    private static Pattern globToRegex(String glob) {
        StringBuilder re = new StringBuilder("^");
        for (int i = 0; i < glob.length(); i++) {
            char c = glob.charAt(i);
            if (c == '*') {
                if (i + 1 < glob.length() && glob.charAt(i + 1) == '*') {
                    i++;
                    if (i + 1 < glob.length() && glob.charAt(i + 1) == '/') {
                        i++;
                        re.append("(?:.*/)?");
                    } else {
                        re.append(".*");
                    }
                } else {
                    re.append("[^/]*");
                }
            } else if (c == '?') {
                re.append("[^/]");
            } else if ("\\.[]{}()+-^$|".indexOf(c) >= 0) {
                re.append('\\').append(c);
            } else {
                re.append(c);
            }
        }
        re.append('$');
        return Pattern.compile(re.toString());
    }
}
