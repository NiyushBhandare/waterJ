package water.clean;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import water.clean.Sensitive.Finding;
import water.clean.Sensitive.Level;
import water.testkit.Test;

/**
 * Every fake credential here is assembled at run time from pieces. A literal that looked like a
 * real key would set off secret scanners on the repository itself, which is the right behaviour
 * for them and the wrong thing to have in a test file.
 */
class SensitiveTest {

    private static final String LETTERS = "a1B2c3D4e5F6g7H8i9J0k1L2m3N4o5P6q7R8s9T0";

    private static List<String> kinds(String text) {
        return Sensitive.scan(text).stream().map(Finding::kind).toList();
    }

    @Test void recognisesCommonCredentialFormats() {
        equal(List.of("private key"), kinds("-----BEGIN " + "RSA PRIVATE KEY-----\nMIIE..."), "PEM key");
        equal(List.of("private key"), kinds("-----BEGIN " + "PRIVATE KEY-----"), "unlabelled PEM key");
        equal(List.of("AWS access key"), kinds("id: " + "AKIA" + "ABCDEFGHIJKLMNOP"), "AWS");
        equal(List.of("GitHub token"), kinds("gh" + "p_" + LETTERS.substring(0, 36)), "GitHub classic");
        equal(List.of("GitHub token"), kinds("github" + "_pat_" + LETTERS.substring(0, 30)), "GitHub fine-grained");
        equal(List.of("API key"), kinds("key " + "sk" + "-" + LETTERS.substring(0, 32)), "sk- style");
        equal(List.of("Google API key"), kinds("AI" + "za" + LETTERS.substring(0, 35)), "Google");
        equal(List.of("Slack token"), kinds("xo" + "xb-" + "1234567890-abcdefghij"), "Slack");
        equal(List.of("database URL"), kinds("postgres" + "://admin:s3cr3tP4ss@db.internal:5432/prod"), "Postgres URL");
        equal(List.of("database URL"), kinds("mongodb+srv" + "://svc:x9K2m8Q1@cluster0.example.net/app"), "MongoDB URL");
        equal(List.of("bearer token"), kinds("Authorization: Bearer " + LETTERS.substring(0, 28)), "Bearer token");
        equal(List.of("env secret"), kinds("STRIPE_WEBHOOK_SECRET=" + "whsec_" + LETTERS.substring(0, 22)), "high-entropy .env secret");
        equal(List.of("login token"), kinds("ey" + "JhbGciOiJIUzI1NiJ9" + "." + "ey" + "JzdWIiOiIxMjM0NTYifQ" + "." + "c2lnbmF0dXJlX2hlcmU"), "JWT");
    }

    @Test void ignoresLowEntropyEnvPlaceholdersAndCredentialFreeUrls() {
        equal(List.of(), kinds("STRIPE_WEBHOOK_SECRET=aaaaaaaaaaaaaaaaaaaaaa"), "low-entropy repeated placeholder ignored");
        equal(List.of(), kinds("postgres://localhost:5432/dev"), "database URL without credentials ignored");
        equal(List.of(), kinds("Bearer short"), "short bearer prose ignored");
    }

    @Test void recognisesAssignedSecrets() {
        equal(List.of("password or secret"), kinds("password: hunter2hunter2"), "password with colon");
        equal(List.of("password or secret"), kinds("API_KEY=\"q9w8e7r6t5y4\""), "quoted, upper case");
        equal(List.of("password or secret"), kinds("the auth-token = abc123def456 expires soon"), "inside a sentence");
    }

    /** A safety net that cries wolf gets switched off. Ordinary writing must pass untouched. */
    @Test void ordinaryProseIsNotFlagged() {
        for (String text : new String[] {
                "Secret: nobody knew where the river began.",
                "The password is something only she remembers.",
                "Password: correcthorsebattery",               // letters only: no digit, so not flagged (documented limit)
                "Rivers carve valleys over thousands of years.",
                "Call me at 5 or 6, room 1204, on 2026-11-12.",
                "sk-short",
                "The task is to ask for the desk key.",
                "Version 1.2.3 shipped with 4096 tests."})
            equal(List.of(), kinds(text), text);
    }

    /** 4111 1111 1111 1111 is the standard test number: it passes the Luhn check and belongs to nobody. */
    @Test void cardNumbersNeedAValidChecksum() {
        String card = "4111 1111 1111 " + "1111";
        equal(List.of("card number"), kinds("card " + card + " exp 01/30"), "valid checksum, spaced");
        equal(List.of("card number"), kinds(card.replace(" ", "-")), "dashes");
        equal(List.of("card number"), kinds(card.replace(" ", "")), "no separators");
        equal(List.of(), kinds("4111 1111 1111 1112"), "one digit off: checksum fails");
        equal(List.of(), kinds("order 1234567890123 shipped"), "a 13-digit order number that fails the checksum");
        isTrue(Sensitive.luhn("79927398713"), "the classic Luhn example");
        isTrue(!Sensitive.luhn("79927398710"), "and its near miss");
    }

    @Test void emailsArePersonalNotSecret() {
        List<Finding> f = Sensitive.scan("Write to ada.lovelace+notes@example.co.uk today.");
        equal(1, f.size(), "one finding");
        equal(Level.PERSONAL, f.get(0).level(), "level");
        equal("email address", f.get(0).kind(), "kind");
        equal(List.of(), kinds("meet @ noon, or a@b"), "not addresses");
    }

    /** A finding says what and where. It has no field that could carry the secret itself. */
    @Test void findingsPointAtTheTextWithoutCopyingIt() {
        String secret = "sk" + "-" + LETTERS.substring(0, 24);
        String text = "First line.\nUse " + secret + " for staging, mail ops@example.com after.";
        List<Finding> f = Sensitive.scan(text);
        equal(2, f.size(), "two findings");
        equal(secret, text.substring(f.get(0).start(), f.get(0).end()), "offsets cover exactly the key");
        equal("ops@example.com", text.substring(f.get(1).start(), f.get(1).end()), "offsets cover exactly the address");
        isTrue(f.get(0).start() < f.get(1).start(), "ordered by position");
        isTrue(!f.toString().contains(secret), "the value is not in the finding");
    }

    @Test void edgeCases() {
        equal(List.of(), kinds(""), "empty text");
        equal(2, Sensitive.scan("a@b.co c@d.co").size(), "adjacent findings");
        equal(Level.SECRET, Sensitive.scan("pwd=a1b2c3d4").get(0).level(), "shortest accepted value");
        equal(List.of(), kinds("pwd=a1b2c3"), "too short to be a real secret");
    }

    /**
     * Hostile input must not make scanning crawl. Each of these megabyte texts is built to push a
     * careless regular expression into backtracking. Bounded quantifiers keep the work linear.
     */
    @Test void staysFastOnInputBuiltToBeSlow() {
        String[] hostile = {
                "a".repeat(1_000_000),
                "1".repeat(1_000_000),
                "1 ".repeat(500_000),
                "password=".repeat(110_000),
                "a.".repeat(500_000) + "@",
                ("ey" + "J" + "a".repeat(1000) + ".").repeat(1000),
                "-----BEGIN ".repeat(90_000),
                "x@".repeat(500_000)};
        for (String text : hostile) {
            long t0 = System.nanoTime();
            Sensitive.scan(text);
            double ms = (System.nanoTime() - t0) / 1e6;
            isTrue(ms < 1_500, "took " + ms + " ms on input starting " + text.substring(0, 12));
        }
        // The largest upload the workspace accepts, as one unbroken word.
        long t0 = System.nanoTime();
        Sensitive.scan("x".repeat(8 << 20));
        isTrue((System.nanoTime() - t0) / 1e6 < 3_000, "8 MB of one letter took " + (System.nanoTime() - t0) / 1e6 + " ms");
    }
}
