package water.clean;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic numeric, date, and version conflict detector across unlocked documents.
 *
 * <p>Extracts structured {@code (subject, value, unit)} claims (e.g. {@code rate limit = 100 req/min}
 * vs {@code rate limit = 500 req/min}, {@code timeout: 30s} vs {@code timeout: 120s}, or
 * {@code launch date: 2026-03-01} vs {@code launch date is 2026-04-15}) and flags when two
 * different sources disagree on the value for the same attribute.
 *
 * <p>Honest scope: flags explicit numeric, date, and version disagreements on matching attribute
 * phrases. It does not claim general semantic contradiction detection.
 */
public final class NumericConflict {

    public static final int MAX_CONFLICTS = 100;

    public record Source(int doc, String docName, int paragraph, String text) {}

    public record Claim(int doc, String docName, int paragraph, String subject, String value, String unit, String snippet) {}

    public record Conflict(String subject, String unit, Claim a, Claim b) {}

    private static final Set<String> LEADING_NOISE = Set.of(
            "the", "a", "an", "our", "this", "that", "its", "their", "your", "my",
            "public", "internal", "current", "default", "strict", "maximum", "minimum", "max", "min", "new", "old");

    // 1. "<subject> (is|are|=|:|of|set to) [optional filler] [$]<num> <unit>"
    private static final Pattern NUM_CLAIM = Pattern.compile(
            "(?i)\\b([A-Za-z][A-Za-z0-9_-]{2,24}(?:\\s+[A-Za-z][A-Za-z0-9_-]{1,24}){0,2})\\s*"
            + "(?:is|are|=|:|set\\s+to|of)\\s*"
            + "(?:(?:strictly|now|currently|roughly|about|at\\s+most|at\\s+least|up\\s+to|around|a\\s+strict)\\s+){0,2}"
            + "(\\$)?(\\d{1,9}(?:\\.\\d{1,4})?)\\s*"
            + "(%|percent|ms|milliseconds?|s|sec|secs|seconds?|m|min|mins|minutes?|h|hr|hrs|hours?|days?"
            + "|kb|mb|gb|tb|bytes?|tokens?|words?|lines?|requests?\\s+per\\s+minute|req/min|rpm|req/s|rps|users?|retries)?\\b");

    // 2. "<subject> (date|deadline|due) (is|:|=|on)? YYYY-MM-DD"
    private static final Pattern DATE_CLAIM = Pattern.compile(
            "(?i)\\b([A-Za-z][A-Za-z0-9_-]{2,24}(?:\\s+[A-Za-z][A-Za-z0-9_-]{1,24})?)\\s+"
            + "(?:date|deadline|due)\\s*(?:is|:|=|on)?\\s*(\\d{4}-\\d{2}-\\d{2})\\b");

    // 3. "<subject> (version|v) 1.2(.3)?"
    private static final Pattern VERSION_CLAIM = Pattern.compile(
            "(?i)\\b([A-Za-z][A-Za-z0-9_-]{2,24})\\s+(?:version\\s+|v)(\\d{1,3}(?:\\.\\d{1,3}){1,2})\\b");

    private NumericConflict() {}

    /** Scans {@code sources} and returns all deterministic numeric/date/version conflicts across documents. */
    public static List<Conflict> find(List<Source> sources) {
        if (sources == null || sources.size() < 2) return List.of();
        Map<String, Claim> firstByKey = new LinkedHashMap<>();
        List<Conflict> out = new ArrayList<>();

        for (Source src : sources) {
            if (src.text() == null || src.text().isBlank()) continue;
            for (Claim c : extract(src)) {
                String key = c.subject() + "|" + c.unit();
                Claim prev = firstByKey.get(key);
                if (prev == null) {
                    firstByKey.put(key, c);
                } else if (prev.doc() != c.doc() && !prev.value().equals(c.value())) {
                    if (out.size() < MAX_CONFLICTS) out.add(new Conflict(c.subject(), c.unit(), prev, c));
                }
            }
        }
        return List.copyOf(out);
    }

    /** Extracts normalized numeric, date, and version claims from one paragraph. */
    public static List<Claim> extract(Source src) {
        List<Claim> out = new ArrayList<>();
        String text = src.text();

        Matcher dm = DATE_CLAIM.matcher(text);
        while (dm.find()) {
            String subj = normalizeSubject(dm.group(1));
            if (!subj.isEmpty()) {
                out.add(new Claim(src.doc(), src.docName(), src.paragraph(), subj + " date", dm.group(2), "date", dm.group(0).strip()));
            }
        }

        Matcher vm = VERSION_CLAIM.matcher(text);
        while (vm.find()) {
            String subj = normalizeSubject(vm.group(1));
            if (!subj.isEmpty()) {
                out.add(new Claim(src.doc(), src.docName(), src.paragraph(), subj, vm.group(2), "version", vm.group(0).strip()));
            }
        }

        Matcher nm = NUM_CLAIM.matcher(text);
        while (nm.find()) {
            String dollar = nm.group(2);
            String num = nm.group(3);
            String rawUnit = nm.group(4);
            // Require either a currency sign or an explicit unit to avoid false alarms on bare numbers ("chapter 1" vs "chapter 2").
            if ((dollar == null || dollar.isEmpty()) && (rawUnit == null || rawUnit.isEmpty())) continue;
            String subj = normalizeSubject(nm.group(1));
            if (subj.isEmpty() || subj.length() < 3) continue;
            String unit = (dollar != null && !dollar.isEmpty()) ? "usd" : normalizeUnit(rawUnit);
            out.add(new Claim(src.doc(), src.docName(), src.paragraph(), subj, num, unit, nm.group(0).strip()));
        }
        return out;
    }

    private static String normalizeSubject(String raw) {
        String[] words = raw.strip().toLowerCase(Locale.ROOT).split("\\s+");
        int start = 0;
        while (start < words.length && LEADING_NOISE.contains(words[start])) start++;
        if (start >= words.length) return "";
        // Keep the last 1-2 meaningful words so "API gateway rate limit" and "rate limit" normalize cleanly.
        int from = Math.max(start, words.length - 2);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < words.length; i++) {
            if (sb.length() > 0) sb.append(' ');
            sb.append(words[i]);
        }
        return sb.toString();
    }

    private static String normalizeUnit(String raw) {
        if (raw == null || raw.isBlank()) return "";
        String u = raw.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").strip();
        return switch (u) {
            case "%", "percent" -> "%";
            case "ms", "millisecond", "milliseconds" -> "ms";
            case "s", "sec", "secs", "second", "seconds" -> "sec";
            case "m", "min", "mins", "minute", "minutes" -> "min";
            case "h", "hr", "hrs", "hour", "hours" -> "hours";
            case "day", "days" -> "days";
            case "requests per minute", "request per minute", "req/min", "rpm" -> "req/min";
            case "req/s", "rps" -> "req/s";
            case "byte", "bytes" -> "bytes";
            case "token", "tokens" -> "tokens";
            case "word", "words" -> "words";
            case "line", "lines" -> "lines";
            case "user", "users" -> "users";
            case "retry", "retries" -> "retries";
            default -> u;
        };
    }
}
