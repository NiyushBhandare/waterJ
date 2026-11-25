package water.compile;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Parses inline {@code @file} (include only) and {@code -@file} (exclude) scope directives out of
 * a user's question, leaving the clean question text for BM25 ranking.
 *
 * <p>Example: {@code "how do @glaciers.txt valleys form -@old.md"} produces question
 * {@code "how do valleys form"}, {@code include = ["glaciers.txt"]}, {@code exclude = ["old.md"]}.
 * Matching is case-insensitive against either full path or basename (with or without extension).
 */
public record QueryScope(String cleanQuestion, List<String> include, List<String> exclude) {

    public boolean hasFilters() { return !include.isEmpty() || !exclude.isEmpty(); }

    public static QueryScope parse(String raw) {
        if (raw == null || raw.isBlank()) return new QueryScope("", List.of(), List.of());
        List<String> inc = new ArrayList<>();
        List<String> exc = new ArrayList<>();
        StringBuilder clean = new StringBuilder();
        for (String tok : raw.strip().split("\\s+")) {
            if (tok.startsWith("-@") && tok.length() > 2) {
                exc.add(stripTrailingPunct(tok.substring(2)));
            } else if (tok.startsWith("@") && tok.length() > 1) {
                inc.add(stripTrailingPunct(tok.substring(1)));
            } else {
                if (clean.length() > 0) clean.append(' ');
                clean.append(tok);
            }
        }
        if (inc.isEmpty() && exc.isEmpty()) return new QueryScope(raw, List.of(), List.of());
        return new QueryScope(clean.toString(), List.copyOf(inc), List.copyOf(exc));
    }

    /** Returns true if a document named {@code docName} passes this scope's include/exclude filters. */
    public boolean allows(String docName) {
        if (!hasFilters()) return true;
        if (!include.isEmpty()) {
            boolean matched = false;
            for (String ref : include) if (matches(docName, ref)) { matched = true; break; }
            if (!matched) return false;
        }
        for (String ref : exclude) if (matches(docName, ref)) return false;
        return true;
    }

    private static boolean matches(String docName, String ref) {
        if (docName == null || ref == null || ref.isBlank()) return false;
        String full = docName.toLowerCase(Locale.ROOT);
        String base = AnswerCheck.shortName(docName).toLowerCase(Locale.ROOT);
        String wanted = ref.toLowerCase(Locale.ROOT);
        if (full.equals(wanted) || base.equals(wanted)) return true;
        int dot = base.lastIndexOf('.');
        String stem = dot > 0 ? base.substring(0, dot) : base;
        return stem.equals(wanted) || full.endsWith("/" + wanted);
    }

    private static String stripTrailingPunct(String s) {
        int end = s.length();
        while (end > 1 && ",;:?!)".indexOf(s.charAt(end - 1)) >= 0) end--;
        return s.substring(0, end);
    }
}
