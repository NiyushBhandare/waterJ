package water.clean;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Finds things in text that should not be handed to anyone by accident.
 *
 * <p>SECRET findings are credentials: Compile holds their paragraphs back unless told otherwise.
 * PERSONAL findings (email addresses) are counted and reported but still shared.
 *
 * <p>Honest scope: this recognises common, well-defined formats. It is a safety net, not a
 * guarantee. A password written as plain prose ("the code is tiger") will not be caught.
 * A finding records what kind of thing was found and where, never the value itself.
 *
 * <p>Every quantifier is bounded, so matching time stays linear in the text length even on
 * input built to make a regular expression crawl.
 */
public final class Sensitive {

    public enum Level { SECRET, PERSONAL }

    /** {@code start} and {@code end} are character offsets into the scanned text. */
    public record Finding(String kind, Level level, int start, int end) {}

    private record Rule(String kind, Level level, Pattern pattern) {}

    private static final List<Rule> RULES = List.of(
            rule("private key", Level.SECRET, "-----BEGIN [A-Z ]{0,40}PRIVATE KEY-----"),
            rule("AWS access key", Level.SECRET, "\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
            rule("GitHub token", Level.SECRET, "\\b(?:gh[pousr]_[A-Za-z0-9]{36,255}|github_pat_[A-Za-z0-9_]{22,255})"),
            rule("API key", Level.SECRET, "\\bsk-[A-Za-z0-9_-]{20,255}"),
            rule("Google API key", Level.SECRET, "\\bAIza[0-9A-Za-z_-]{35}"),
            rule("Slack token", Level.SECRET, "\\bxox[abprs]-[A-Za-z0-9-]{10,255}"),
            rule("database URL", Level.SECRET,
                    "(?i)\\b(?:postgres(?:ql)?|mysql|mariadb|mongodb(?:\\+srv)?|rediss?|amqps?)://[^:@\\s]{1,64}:[^@\\s]{1,128}@[^\\s\"'<>]{1,200}"),
            rule("bearer token", Level.SECRET, "(?i)\\bBearer\\s{1,3}[A-Za-z0-9._~+/=-]{20,512}"),
            rule("login token", Level.SECRET, "\\beyJ[A-Za-z0-9_-]{10,1024}\\.eyJ[A-Za-z0-9_-]{10,1024}\\.[A-Za-z0-9_-]{10,1024}"),
            // A keyword, then : or =, then a value with both a letter and a digit. Requiring the
            // mix keeps ordinary prose ("Secret: nobody knew") from being flagged.
            rule("password or secret", Level.SECRET,
                    "(?i)\\b(?:password|passwd|pwd|secret|api[_-]?key|access[_-]?token|auth[_-]?token)\\b\\s{0,3}[:=]\\s{0,3}[\"']?"
                    + "(?=[^\\s\"']{0,200}\\d)(?=[^\\s\"']{0,200}[A-Za-z])[^\\s\"']{8,200}"),
            // The look-behind makes a match start only at the beginning of a run of address
            // characters. Without it, a megabyte of unbroken letters is retried from every position.
            rule("email address", Level.PERSONAL,
                    "(?<![A-Za-z0-9._%+-])[A-Za-z0-9._%+-]{1,64}@[A-Za-z0-9-]{1,63}(?:\\.[A-Za-z0-9-]{1,63}){1,8}"));

    /** 13 to 19 digits, optionally separated by single spaces or dashes. Confirmed with the Luhn check. */
    private static final Pattern CARD = Pattern.compile("\\b\\d(?:[ -]?\\d){12,18}\\b");

    /** Uppercase .env style secret assignments; confirmed via Shannon entropy to avoid flagging placeholders. */
    private static final Pattern ENV_SECRET = Pattern.compile(
            "\\b[A-Z][A-Z0-9_]{2,40}_(?:SECRET|TOKEN|KEY|PASSWORD|PASS|CREDENTIAL)\\s{0,2}=\\s{0,2}[\"']?([A-Za-z0-9_/+=-]{14,200})[\"']?");

    private Sensitive() {}

    /** All findings, ordered by where they start. */
    public static List<Finding> scan(String text) {
        List<Finding> out = new ArrayList<>();
        for (Rule rule : RULES) {
            Matcher m = rule.pattern.matcher(text);
            while (m.find()) {
                if (rule.level == Level.PERSONAL && overlapsSecret(out, m.start(), m.end())) continue;
                out.add(new Finding(rule.kind, rule.level, m.start(), m.end()));
            }
        }
        Matcher env = ENV_SECRET.matcher(text);
        while (env.find()) {
            if (shannonEntropy(env.group(1)) >= 3.3 && !overlapsSecret(out, env.start(), env.end())) {
                out.add(new Finding("env secret", Level.SECRET, env.start(), env.end()));
            }
        }
        Matcher m = CARD.matcher(text);
        while (m.find()) if (luhn(m.group())) out.add(new Finding("card number", Level.SECRET, m.start(), m.end()));
        out.sort(Comparator.comparingInt(Finding::start).thenComparingInt(Finding::end));
        return out;
    }

    private static boolean overlapsSecret(List<Finding> existing, int start, int end) {
        for (Finding f : existing) {
            if (f.level() == Level.SECRET && f.start() < end && f.end() > start) return true;
        }
        return false;
    }

    /** Shannon entropy in bits per character (random base64/hex secrets score ~3.5-5.5; placeholders score < 3.0). */
    static double shannonEntropy(String s) {
        if (s == null || s.isEmpty()) return 0.0;
        int[] freq = new int[128];
        int n = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 128) { freq[c]++; n++; }
        }
        if (n == 0) return 0.0;
        double h = 0.0;
        for (int f : freq) {
            if (f == 0) continue;
            double p = (double) f / n;
            h -= p * (Math.log(p) / Math.log(2.0));
        }
        return h;
    }

    /** The checksum every real payment card number satisfies. Random digit runs pass 1 time in 10. */
    static boolean luhn(String candidate) {
        int sum = 0;
        boolean twice = false;
        for (int i = candidate.length() - 1; i >= 0; i--) {
            char c = candidate.charAt(i);
            if (c < '0' || c > '9') continue;
            int d = c - '0';
            if (twice) { d *= 2; if (d > 9) d -= 9; }
            sum += d;
            twice = !twice;
        }
        return sum % 10 == 0;
    }

    private static Rule rule(String kind, Level level, String regex) {
        return new Rule(kind, level, Pattern.compile(regex));
    }
}
