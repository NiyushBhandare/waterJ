package water.seal;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Random;
import water.seal.Ticket.Check;
import water.testkit.Test;

class TicketTest {

    private static final String TEXT = "Rivers carve valleys.\n\nGlaciers carve wider ones.";

    private static Ticket ticketFor(String text) {
        return new Ticket(1_794_000_000L, Ticket.sha256(Ticket.canonical(text)), Ticket.sha256("sources"), 7, 2, 2);
    }

    @Test void aGenuineTicketChecksOutAndReportsItsCounts() {
        Signer signer = Signer.ephemeral();
        Check c = Ticket.check(ticketFor(TEXT).seal(signer), TEXT);
        isTrue(c.valid() && c.signatureValid() && c.textMatches(), c.reason());
        equal(signer.fingerprint(), c.signer(), "names its signer");
        equal(1_794_000_000L, c.issuedAt(), "time");
        equal(7, c.words(), "words");
        equal(2, c.paragraphs(), "paragraphs");
        equal(2, c.sources(), "sources");
    }

    /** What copy and paste does to text must not break a receipt. */
    @Test void survivesWhatCopyAndPasteDoes() {
        String sealed = ticketFor(TEXT).seal(Signer.ephemeral());
        isTrue(Ticket.check(sealed, TEXT + "\n").valid(), "trailing newline");
        isTrue(Ticket.check(sealed, "  \n" + TEXT + "  \n\n").valid(), "outer blank space");
        isTrue(Ticket.check(sealed, TEXT.replace("\n", "\r\n")).valid(), "Windows line endings");
        isTrue(Ticket.check("  " + sealed + " \n", TEXT).valid(), "blank space around the ticket");
    }

    @Test void anyChangeToTheTextIsNoticed() {
        String sealed = ticketFor(TEXT).seal(Signer.ephemeral());
        for (String changed : new String[] {TEXT + " Honest.", TEXT.replace("Rivers", "rivers"), TEXT.replace("\n\n", "\n"),
                TEXT.replace("valleys.", "valleys"), "", TEXT.substring(1)}) {
            Check c = Ticket.check(sealed, changed);
            isTrue(!c.valid() && c.signatureValid() && !c.textMatches(), "should be genuine-but-different for: " + changed);
        }
        isTrue(!Ticket.check(sealed, null).valid(), "no text at all");
    }

    /** Change any one character of the sealed ticket, at every position: it must never check out. */
    @Test void anyChangeToTheTicketIsNoticed() {
        String sealed = ticketFor(TEXT).seal(Signer.ephemeral());
        String alphabet = "ABCabc019-_.";
        Random rng = new Random(4);
        for (int i = 0; i < sealed.length(); i++) {
            char replacement;
            do { replacement = alphabet.charAt(rng.nextInt(alphabet.length())); } while (replacement == sealed.charAt(i));
            String forged = sealed.substring(0, i) + replacement + sealed.substring(i + 1);
            isTrue(!Ticket.check(forged, TEXT).valid(), "position " + i + " of " + sealed.length());
        }
    }

    /**
     * Base64 leaves spare bits in the last character of each part, so several spellings decode to
     * the same bytes. Only the canonical spelling is accepted: one ticket, one string.
     */
    @Test void lookAlikeSpellingsAreRejected() {
        String alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
        String[] parts = ticketFor(TEXT).seal(Signer.ephemeral()).split("\\.");
        for (int part = 0; part < 3; part++) {
            String p = parts[part];
            char last = p.charAt(p.length() - 1);
            char twin = alphabet.charAt(alphabet.indexOf(last) | 1);          // differs only in a spare bit
            isTrue(twin != last, "part " + part + " has spare bits to flip");
            String[] forged = parts.clone();
            forged[part] = p.substring(0, p.length() - 1) + twin;
            isTrue(!Ticket.check(String.join(".", forged), TEXT).valid(), "look-alike of part " + part);
        }
    }

    /** The attack that matters: keep a real signature, swap in different facts or a different key. */
    @Test void piecesOfRealTicketsCannotBeRecombined() {
        Signer alice = Signer.ephemeral(), mallory = Signer.ephemeral();
        String[] real = ticketFor(TEXT).seal(alice).split("\\.");
        String[] other = ticketFor("something else entirely").seal(alice).split("\\.");
        String[] forged = ticketFor(TEXT).seal(mallory).split("\\.");
        isTrue(!Ticket.check(other[0] + "." + real[1] + "." + real[2], "something else entirely").valid(), "payload swapped under an old signature");
        isTrue(!Ticket.check(real[0] + "." + forged[1] + "." + real[2], TEXT).valid(), "public key swapped");
        isTrue(!Ticket.check(real[0] + "." + real[1] + "." + forged[2], TEXT).valid(), "signature from another key");
        // Mallory can issue a ticket of her own. It is valid, and it says so under HER fingerprint, not Alice's.
        Check hers = Ticket.check(String.join(".", forged), TEXT);
        isTrue(hers.valid() && !hers.signer().equals(alice.fingerprint()), "a different signer is visibly a different signer");
    }

    @Test void junkIsNeverATicket() {
        Random rng = new Random(9);
        String[] junk = {null, "", ".", "..", "a.b", "a.b.c.d", "not a ticket", "!!!.???.***", "x".repeat(5000),
                "AAAA.AAAA.AAAA", " . . "};
        for (String j : junk) isTrue(!Ticket.check(j, TEXT).valid(), "junk: " + j);
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        for (int i = 0; i < 2_000; i++) {
            byte[] a = new byte[rng.nextInt(120)], b = new byte[rng.nextInt(60)], c = new byte[rng.nextInt(80)];
            rng.nextBytes(a); rng.nextBytes(b); rng.nextBytes(c);
            isTrue(!Ticket.check(b64.encodeToString(a) + "." + b64.encodeToString(b) + "." + b64.encodeToString(c), TEXT).valid(), "random ticket " + i);
        }
    }

    /** A correctly signed payload that is not a ticket is reported as signed-but-unknown, not as valid. */
    @Test void aSignedNonTicketIsNotValid() {
        Signer s = Signer.ephemeral();
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        for (String body : new String[] {"waterj2\n1\na\nb\n1\n1\n1", "waterj1\nnot-a-number\na\nb\n1\n1\n1", "waterj1\n1\na\nb", "hello"}) {
            byte[] payload = body.getBytes(StandardCharsets.US_ASCII);
            Check c = Ticket.check(b64.encodeToString(payload) + "." + b64.encodeToString(s.publicKey()) + "." + b64.encodeToString(s.sign(payload)), TEXT);
            isTrue(!c.valid() && c.signatureValid(), "body: " + body.replace('\n', '|'));
        }
    }

    /** The ticket carries hashes and counts only, and stays small enough for a QR code. */
    @Test void carriesNoTextAndStaysSmall() {
        String secretWord = "Yelavle";
        String sealed = ticketFor("A note mentioning " + secretWord + ".").seal(Signer.ephemeral());
        String payload = new String(Base64.getUrlDecoder().decode(sealed.split("\\.")[0]), StandardCharsets.US_ASCII);
        isTrue(!payload.contains(secretWord), "the text is not inside the ticket");
        isTrue(sealed.length() <= 420, "sealed length " + sealed.length());
        isTrue(sealed.matches("[A-Za-z0-9_.-]+"), "safe to paste anywhere: URL-safe characters only");
    }
}
