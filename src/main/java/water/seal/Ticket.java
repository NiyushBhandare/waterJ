package water.seal;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/**
 * A signed receipt for one compiled context. It carries fingerprints and counts, never the text:
 * the SHA-256 of what was shared, a digest of which source files it came from, and how much.
 *
 * <p>Sealed form: {@code base64url(payload).base64url(public key).base64url(signature)}. The
 * payload is seven plain lines, so reading it back needs a split, not a parser. Around 400
 * characters: short enough for a QR code.
 *
 * <p>What a valid ticket proves: this exact text is what the ticket was issued for, and the
 * ticket has not been changed since the key holder signed it. What it does not prove: who that
 * key holder is (compare the fingerprint with one you trust), or what anyone did with the text.
 */
public record Ticket(long issuedAt, String textSha256, String sourcesSha256, long words, int paragraphs, int sources) {

    static final String VERSION = "waterj1";
    static final int MAX_SEALED_CHARS = 1024;

    /** The result of checking a sealed ticket against a text. Counts are zero unless the signature holds. */
    public record Check(boolean valid, String reason, boolean signatureValid, boolean textMatches,
                        String signer, long issuedAt, long words, int paragraphs, int sources) {}

    public String seal(Signer signer) {
        byte[] payload = String.join("\n", VERSION, Long.toString(issuedAt), textSha256, sourcesSha256,
                Long.toString(words), Integer.toString(paragraphs), Integer.toString(sources)).getBytes(StandardCharsets.US_ASCII);
        Base64.Encoder b64 = Base64.getUrlEncoder().withoutPadding();
        return b64.encodeToString(payload) + "." + b64.encodeToString(signer.publicKey()) + "." + b64.encodeToString(signer.sign(payload));
    }

    /** Never throws: anything malformed is simply not a valid ticket. Nothing is trusted before the signature. */
    public static Check check(String sealed, String text) {
        if (sealed == null || sealed.length() > MAX_SEALED_CHARS) return invalid("not a Water ticket", "");
        String[] parts = sealed.strip().split("\\.", -1);
        if (parts.length != 3) return invalid("not a Water ticket", "");
        byte[] payload, publicKey, signature;
        try {
            Base64.Decoder b64 = Base64.getUrlDecoder();
            payload = b64.decode(parts[0]);
            publicKey = b64.decode(parts[1]);
            signature = b64.decode(parts[2]);
        } catch (IllegalArgumentException e) {
            return invalid("not a Water ticket", "");
        }
        // One ticket, one spelling. Base64 lets a few different final characters decode to the
        // same bytes; re-encoding and comparing rejects those look-alikes.
        Base64.Encoder canonicalForm = Base64.getUrlEncoder().withoutPadding();
        if (!canonicalForm.encodeToString(payload).equals(parts[0]) || !canonicalForm.encodeToString(publicKey).equals(parts[1])
                || !canonicalForm.encodeToString(signature).equals(parts[2])) return invalid("not a Water ticket", "");
        String signer = Signer.fingerprint(publicKey);
        if (!Signer.verify(publicKey, payload, signature))
            return invalid("the signature does not match: this ticket was altered or is not genuine", signer);

        String[] f = new String(payload, StandardCharsets.US_ASCII).split("\n", -1);
        Ticket t;
        try {
            if (f.length != 7 || !f[0].equals(VERSION)) throw new NumberFormatException();
            t = new Ticket(Long.parseLong(f[1]), f[2], f[3], Long.parseLong(f[4]), Integer.parseInt(f[5]), Integer.parseInt(f[6]));
        } catch (NumberFormatException e) {
            return new Check(false, "signed, but not a ticket format this version understands", true, false, signer, 0, 0, 0, 0);
        }
        boolean matches = MessageDigest.isEqual(t.textSha256.getBytes(StandardCharsets.US_ASCII),
                sha256(canonical(text == null ? "" : text)).getBytes(StandardCharsets.US_ASCII));
        String reason = matches ? "genuine: this is exactly the text the ticket was issued for"
                : "the ticket is genuine, but this text is not what it was issued for";
        return new Check(matches, reason, true, matches, signer, t.issuedAt, t.words, t.paragraphs, t.sources);
    }

    /**
     * The form of a text that gets hashed: line endings as LF, no leading or trailing blank
     * space. Copying text through a browser or an editor changes exactly these things, and a
     * receipt that broke on a trailing newline would be useless.
     */
    public static String canonical(String text) {
        return text.replace("\r\n", "\n").replace('\r', '\n').strip();
    }

    public static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Check invalid(String reason, String signer) {
        return new Check(false, reason, false, false, signer, 0, 0, 0, 0);
    }
}
