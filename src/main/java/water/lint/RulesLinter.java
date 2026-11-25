package water.lint;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import water.clean.DriftRadar;
import water.clean.MinHash;
import water.clean.Sensitive;
import water.clean.SipHash;
import water.ingest.Document;
import water.ingest.TokenEstimator;
import water.ingest.Vocabulary;

/**
 * Lints AI agent rules files ({@code CLAUDE.md}, {@code AGENTS.md}, {@code .cursorrules},
 * {@code .github/copilot-instructions.md}) for silent rot using waterj's own engines:
 *
 * <ol>
 *   <li>Dead file/script paths mentioned in backticks that no longer exist in the repository.</li>
 *   <li>Near-duplicate or drifted rules across files (via {@link MinHash} + {@link DriftRadar}).</li>
 *   <li>Conflicting numeric constraints (e.g. {@code max 100 lines} vs {@code max 200 lines}).</li>
 *   <li>Token size and critical directives ({@code MUST}/{@code NEVER}/{@code CRITICAL}) buried
 *       past 70% of a long rules file.</li>
 *   <li>Credentials accidentally committed inside a rules file (via {@link Sensitive}).</li>
 * </ol>
 */
public final class RulesLinter {

    public static final int LONG_RULES_TOKENS = 800;
    private static final int MAX_RULES_BYTES = 1 << 20;

    private static final List<String> DEFAULT_RULE_FILES = List.of(
            "CLAUDE.md", "AGENTS.md", ".cursorrules", ".github/copilot-instructions.md", ".claude/CLAUDE.md");

    // Backticked repo-relative paths like `src/main/App.java` or `./build.sh` (bounded, linear-time).
    private static final Pattern BACKTICK_PATH = Pattern.compile(
            "`((?:\\./)?[A-Za-z0-9_.-]+(?:/[A-Za-z0-9_.-]+)+|(?:\\./)[A-Za-z0-9_.-]+\\.[A-Za-z0-9]{1,8})`");

    // Numeric constraints like "max 100 lines", "under 200 ms", "limit 50 tokens".
    private static final Pattern NUMERIC_RULE = Pattern.compile(
            "(?i)\\b(max(?:imum)?|min(?:imum)?|at\\s+most|at\\s+least|under|limit(?:ed\\s+to)?)\\s+(\\d{1,7})\\s+([a-z]{2,20})\\b");

    private static final Pattern CRITICAL_WORD = Pattern.compile("\\b(MUST|NEVER|CRITICAL|DO NOT|ALWAYS)\\b");

    public enum Severity { ERROR, WARN }

    public record Issue(Severity severity, String code, String file, int line, String message) {}

    public record FileStats(String file, int tokens, int lines) {}

    public record Report(List<FileStats> files, List<Issue> issues) {
        public boolean ok() { return issues.isEmpty(); }
    }

    private record LoadedRule(String label, Path path, String text, String[] lines, int tokens) {}

    private record NumClaim(String file, int line, String qualifier, String value, String unit) {}

    private RulesLinter() {}

    /** Discovers default rules files under {@code repoRoot} and lints them. */
    public static Report lintRepo(Path repoRoot) throws IOException {
        Path root = repoRoot.toAbsolutePath().normalize();
        List<Path> found = new ArrayList<>();
        for (String rel : DEFAULT_RULE_FILES) {
            Path p = root.resolve(rel);
            if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(p)) found.add(p);
        }
        return lint(root, found);
    }

    /** Lints the specified {@code ruleFiles} resolved against {@code repoRoot}. */
    public static Report lint(Path repoRoot, List<Path> ruleFiles) throws IOException {
        Path root = repoRoot.toAbsolutePath().normalize();
        List<LoadedRule> loaded = new ArrayList<>();
        List<FileStats> stats = new ArrayList<>();
        List<Issue> issues = new ArrayList<>();

        for (Path raw : ruleFiles) {
            Path p = raw.isAbsolute() ? raw.normalize() : root.resolve(raw).normalize();
            if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.isSymbolicLink(p)) continue;
            if (Files.size(p) > MAX_RULES_BYTES) {
                issues.add(new Issue(Severity.ERROR, "TOO_LARGE", label(root, p), 1, "rules file exceeds 1 MiB"));
                continue;
            }
            String text = Files.readString(p, StandardCharsets.UTF_8);
            String[] lines = text.split("\\r?\\n", -1);
            int tokens = TokenEstimator.estimate(text);
            String lbl = label(root, p);
            loaded.add(new LoadedRule(lbl, p, text, lines, tokens));
            stats.add(new FileStats(lbl, tokens, lines.length));
        }

        // 1. Secrets, dead paths, buried critical rules, and numeric claims per file.
        List<NumClaim> claims = new ArrayList<>();
        for (LoadedRule r : loaded) {
            checkSecrets(r, issues);
            checkDeadPaths(root, r, issues);
            checkBuriedCritical(r, issues);
            collectNumericClaims(r, claims);
        }

        // 2. Conflicting numeric constraints across rules.
        checkNumericConflicts(claims, issues);

        // 3. Near-duplicate / drifted rules via MinHash + DriftRadar.
        checkNearDuplicateRules(loaded, issues);

        return new Report(List.copyOf(stats), List.copyOf(issues));
    }

    private static void checkSecrets(LoadedRule r, List<Issue> issues) {
        for (Sensitive.Finding f : Sensitive.scan(r.text)) {
            if (f.level() != Sensitive.Level.SECRET) continue;
            int line = lineOf(r.text, f.start());
            issues.add(new Issue(Severity.ERROR, "SECRET_IN_RULES", r.label, line,
                    "detected " + f.kind() + " in rules file (remove from file)"));
        }
    }

    private static void checkDeadPaths(Path root, LoadedRule r, List<Issue> issues) {
        for (int i = 0; i < r.lines.length; i++) {
            Matcher m = BACKTICK_PATH.matcher(r.lines[i]);
            while (m.find()) {
                String ref = m.group(1);
                if (looksLikeNonPath(ref)) continue;
                String clean = ref.startsWith("./") ? ref.substring(2) : ref;
                Path resolved = root.resolve(clean).normalize();
                if (!resolved.startsWith(root)) continue;
                if (!Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
                    issues.add(new Issue(Severity.ERROR, "DEAD_PATH", r.label, i + 1,
                            "referenced path does not exist: " + ref));
                }
            }
        }
    }

    private static boolean looksLikeNonPath(String ref) {
        if (ref.contains("://") || ref.contains("*") || ref.contains("..") || ref.contains("example")) return true;
        // Skip MIME types or HTTP route prefixes like /api/... or application/json
        if (ref.startsWith("application/") || ref.startsWith("text/") || ref.startsWith("image/")
                || ref.startsWith("api/") || ref.startsWith("http/") || ref.startsWith("v1/")) return true;
        // Require either ./ prefix or a file extension on the last segment so "foo/bar" prose isn't flagged.
        if (ref.startsWith("./")) return false;
        int slash = ref.lastIndexOf('/');
        String last = slash >= 0 ? ref.substring(slash + 1) : ref;
        int dot = last.lastIndexOf('.');
        return dot <= 0 || dot == last.length() - 1;
    }

    private static void checkBuriedCritical(LoadedRule r, List<Issue> issues) {
        if (r.tokens <= LONG_RULES_TOKENS || r.lines.length < 20) return;
        int cutoffLine = (int) Math.floor(r.lines.length * 0.70);
        int buried = 0;
        int firstBuriedLine = -1;
        for (int i = cutoffLine; i < r.lines.length; i++) {
            if (CRITICAL_WORD.matcher(r.lines[i]).find()) {
                buried++;
                if (firstBuriedLine < 0) firstBuriedLine = i + 1;
            }
        }
        if (buried > 0) {
            issues.add(new Issue(Severity.WARN, "BURIED_CRITICAL_RULE", r.label, firstBuriedLine,
                    buried + " critical rule(s) appear past 70% of a " + r.tokens + "-token file; move key constraints near the top"));
        }
    }

    private static void collectNumericClaims(LoadedRule r, List<NumClaim> out) {
        for (int i = 0; i < r.lines.length; i++) {
            Matcher m = NUMERIC_RULE.matcher(r.lines[i]);
            while (m.find()) {
                String q = normalizeQualifier(m.group(1));
                String val = m.group(2);
                String unit = singularizeUnit(m.group(3).toLowerCase(Locale.ROOT));
                out.add(new NumClaim(r.label, i + 1, q, val, unit));
            }
        }
    }

    private static void checkNumericConflicts(List<NumClaim> claims, List<Issue> issues) {
        Map<String, NumClaim> seen = new LinkedHashMap<>();
        for (NumClaim c : claims) {
            String key = c.qualifier + ":" + c.unit;
            NumClaim prev = seen.get(key);
            if (prev == null) {
                seen.put(key, c);
            } else if (!prev.value.equals(c.value)) {
                issues.add(new Issue(Severity.WARN, "CONFLICTING_NUMBER", c.file, c.line,
                        "conflicts with " + prev.file + ":" + prev.line + " (" + prev.qualifier + " "
                                + prev.value + " " + prev.unit + " vs " + c.value + " " + c.unit + ")"));
            }
        }
    }

    private static void checkNearDuplicateRules(List<LoadedRule> loaded, List<Issue> issues) {
        Vocabulary vocab = new Vocabulary();
        List<DriftRadar.Item> items = new ArrayList<>();
        List<String> fileNames = new ArrayList<>();
        List<Integer> startLines = new ArrayList<>();

        for (int idx = 0; idx < loaded.size(); idx++) {
            LoadedRule r = loaded.get(idx);
            try {
                Document d = Document.parse(idx, r.label, r.text.getBytes(StandardCharsets.UTF_8), vocab);
                int[] ids = d.tokens().ids();
                for (int p = 0; p < d.paragraphs().size(); p++) {
                    Document.Paragraph para = d.paragraphs().get(p);
                    if (para.tokens() < 8) continue;
                    String sliceText = d.text().substring(para.start(), para.end());
                    items.add(new DriftRadar.Item(idx, p, Arrays.copyOfRange(ids, para.tokenStart(), para.tokenEnd()), sliceText));
                    fileNames.add(r.label);
                    startLines.add(lineOf(r.text, para.start()));
                }
            } catch (Document.InvalidText ignored) { }
        }
        if (items.size() < 2) return;

        // Check both exact duplicates and near-duplicates (J >= 0.70).
        Map<String, Integer> exact = new LinkedHashMap<>();
        for (int i = 0; i < items.size(); i++) {
            String norm = items.get(i).text().replaceAll("\\s+", " ").strip().toLowerCase(Locale.ROOT);
            Integer first = exact.putIfAbsent(norm, i);
            if (first != null) {
                issues.add(new Issue(Severity.WARN, "DUPLICATE_RULE", fileNames.get(i), startLines.get(i),
                        "duplicate rule also in " + fileNames.get(first) + ":" + startLines.get(first)));
            }
        }

        MinHash mh = new MinHash(new SipHash.Key(0x52756C65734C696EL, 0x7465724D696E4861L), 20, 3, MinHash.DEFAULT_SHINGLE);
        DriftRadar.Report dr = DriftRadar.scan(items, mh, DriftRadar.DEFAULT_MIN_JACCARD);
        for (DriftRadar.Pair pair : dr.pairs()) {
            String fA = loaded.get(pair.docA()).label;
            String fB = loaded.get(pair.docB()).label;
            issues.add(new Issue(Severity.WARN, "NEAR_DUPLICATE_RULE", fB, 1,
                    Math.round(pair.jaccard() * 100) + "% similar to " + fA + " \u00B6" + (pair.paraA() + 1)
                            + " (" + pair.changedWords() + " words differ)"));
        }
    }

    private static String normalizeQualifier(String raw) {
        String s = raw.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        if (s.startsWith("max") || s.equals("at most") || s.equals("under") || s.startsWith("limit")) return "max";
        if (s.startsWith("min") || s.equals("at least")) return "min";
        return s;
    }

    private static String singularizeUnit(String u) {
        return u.length() > 3 && u.endsWith("s") ? u.substring(0, u.length() - 1) : u;
    }

    private static int lineOf(String text, int offset) {
        int line = 1;
        int end = Math.min(offset, text.length());
        for (int i = 0; i < end; i++) if (text.charAt(i) == '\n') line++;
        return line;
    }

    private static String label(Path root, Path file) {
        return file.startsWith(root) ? root.relativize(file).toString().replace('\\', '/') : file.getFileName().toString();
    }
}
