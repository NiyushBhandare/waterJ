package water.clean;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reversible RAM-only pseudonymizer for detected secrets and email addresses.
 *
 * <p>Replaces detected credentials with deterministic per-session placeholders such as
 * {@code <API_KEY_1>}, {@code <DB_URL_1>}, {@code <EMAIL_1>}, keeping the mapping strictly in
 * memory (never persisted to disk, never printed in logs or tickets). {@link #unseal(String)}
 * restores placeholders in a pasted AI reply back to the real local values.
 */
public final class Pseudonymizer {

    public enum Mode { HOLD_BACK, SEAL, RAW }

    public record Sealed(String text, int secretsSealed, int personalSealed) {}

    public record Unsealed(String text, int restored) {}

    private static final Pattern PLACEHOLDER = Pattern.compile("<([A-Z0-9_]{2,24}_\\d{1,5})>");

    private final Map<String, String> valueToToken = new HashMap<>();
    private final Map<String, String> tokenToValue = new HashMap<>();
    private final Map<String, Integer> counters = new HashMap<>();

    /** Seals detected secrets (and optionally emails) in {@code text} using session-stable placeholders. */
    public synchronized Sealed seal(String text, boolean includePersonal) {
        if (text == null || text.isEmpty()) return new Sealed("", 0, 0);
        List<Sensitive.Finding> raw = Sensitive.scan(text);
        if (raw.isEmpty()) return new Sealed(text, 0, 0);

        // Filter by level and remove overlapping spans (keep earliest / longest).
        List<Sensitive.Finding> spans = new ArrayList<>();
        int lastEnd = -1;
        for (Sensitive.Finding f : raw) {
            if (!includePersonal && f.level() == Sensitive.Level.PERSONAL) continue;
            if (f.start() < lastEnd) continue;
            spans.add(f);
            lastEnd = f.end();
        }
        if (spans.isEmpty()) return new Sealed(text, 0, 0);

        StringBuilder out = new StringBuilder(text.length());
        int pos = 0, secCount = 0, persCount = 0;
        for (Sensitive.Finding f : spans) {
            out.append(text, pos, f.start());
            String rawVal = text.substring(f.start(), f.end());
            String token = tokenFor(f.kind(), rawVal);
            out.append(token);
            pos = f.end();
            if (f.level() == Sensitive.Level.SECRET) secCount++; else persCount++;
        }
        out.append(text, pos, text.length());
        return new Sealed(out.toString(), secCount, persCount);
    }

    /** Restores every known placeholder in {@code aiReply} back to its original local value. */
    public synchronized Unsealed unseal(String aiReply) {
        if (aiReply == null || aiReply.isEmpty() || tokenToValue.isEmpty()) {
            return new Unsealed(aiReply == null ? "" : aiReply, 0);
        }
        Matcher m = PLACEHOLDER.matcher(aiReply);
        StringBuilder out = new StringBuilder(aiReply.length());
        int last = 0, restored = 0;
        while (m.find()) {
            String full = m.group(0);
            String original = tokenToValue.get(full);
            if (original != null) {
                out.append(aiReply, last, m.start()).append(original);
                last = m.end();
                restored++;
            }
        }
        out.append(aiReply, last, aiReply.length());
        return new Unsealed(out.toString(), restored);
    }

    /** Number of distinct values currently mapped in RAM. */
    public synchronized int size() { return tokenToValue.size(); }

    /** Wipes every mapping from RAM immediately. */
    public synchronized void clear() {
        valueToToken.clear();
        tokenToValue.clear();
        counters.clear();
    }

    private String tokenFor(String kind, String value) {
        String existing = valueToToken.get(value);
        if (existing != null) return existing;
        String prefix = prefixFor(kind);
        int next = counters.merge(prefix, 1, Integer::sum);
        String token = "<" + prefix + "_" + next + ">";
        valueToToken.put(value, token);
        tokenToValue.put(token, value);
        return token;
    }

    private static String prefixFor(String kind) {
        String k = kind == null ? "" : kind.toLowerCase(Locale.ROOT);
        if (k.contains("email")) return "EMAIL";
        if (k.contains("database")) return "DB_URL";
        if (k.contains("bearer")) return "BEARER";
        if (k.contains("private key")) return "PRIVATE_KEY";
        if (k.contains("card")) return "CARD";
        if (k.contains("github")) return "GITHUB_TOKEN";
        if (k.contains("aws")) return "AWS_KEY";
        if (k.contains("slack")) return "SLACK_TOKEN";
        if (k.contains("login")) return "JWT";
        if (k.contains("api")) return "API_KEY";
        return "SECRET";
    }
}
