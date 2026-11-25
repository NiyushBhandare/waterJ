package water.ingest;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import water.clean.Sensitive;
import water.ingest.Tokenizer.Tokens;

/**
 * One ingested document: the text exactly as received, its SHA-256, tokens and paragraphs.
 *
 * <p>The hash is taken over the original bytes, so it matches {@code sha256sum} of the file
 * the user uploaded. That is the provenance record: anyone can check which file this was.
 */
public record Document(int id, String name, String sha256, String text, Tokens tokens, List<Paragraph> paragraphs,
                       List<Sensitive.Finding> findings) {

    /** A block of non-blank lines: [start, end) in characters, [tokenStart, tokenEnd) in tokens. */
    public record Paragraph(int start, int end, int tokenStart, int tokenEnd) {
        public int tokens() { return tokenEnd - tokenStart; }
    }

    public static final class InvalidText extends Exception {
        private static final long serialVersionUID = 1L;
        InvalidText(String message) { super(message); }
    }

    /**
     * Decodes strictly: malformed UTF-8 is rejected rather than silently replaced, and NUL
     * characters are refused because they mean the upload is binary, not text.
     */
    public static Document parse(int id, String name, byte[] utf8, Vocabulary vocabulary) throws InvalidText {
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(utf8)).toString();
        } catch (CharacterCodingException e) {
            throw new InvalidText("not valid UTF-8 text");
        }
        if (text.indexOf('\0') >= 0) throw new InvalidText("contains NUL characters: looks like a binary file");

        Tokens tokens = Tokenizer.tokenize(text, vocabulary::intern);
        return new Document(id, cleanName(name), sha256(utf8), text, tokens, paragraphs(text, tokens), Sensitive.scan(text));
    }

    /** The same document under a new id and vocabulary (used when another document is removed). */
    public Document rebuild(int newId, Vocabulary vocabulary) {
        Tokens fresh = Tokenizer.tokenize(text, vocabulary::intern);
        return new Document(newId, name, sha256, text, fresh, paragraphs(text, fresh), findings);
    }

    /** How many findings of {@code level} overlap the character range [start, end). */
    public int findings(Sensitive.Level level, int start, int end) {
        int n = 0;
        for (Sensitive.Finding f : findings) if (f.level() == level && f.start() < end && f.end() > start) n++;
        return n;
    }

    /** A display label only. It is never used as a file path. */
    static String cleanName(String name) {
        String cleaned = oneLine(name, 120);
        return cleaned.isEmpty() ? "untitled" : cleaned;
    }

    /**
     * Free text from outside, made safe to show on one line: line breaks and tabs become spaces,
     * other control characters and invisible formatting characters (such as text-direction
     * overrides) are dropped, and the result is trimmed to at most {@code max} characters.
     */
    public static String oneLine(String s, int max) {
        StringBuilder out = new StringBuilder();
        if (s != null) {
            s.codePoints()
                    .filter(cp -> Character.getType(cp) != Character.FORMAT && (!Character.isISOControl(cp) || Character.isWhitespace(cp)))
                    .map(cp -> Character.isWhitespace(cp) ? ' ' : cp)
                    .limit(max)
                    .forEach(out::appendCodePoint);
        }
        return out.toString().strip();
    }

    static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);    // every Java platform must provide SHA-256
        }
    }

    /** Paragraphs are runs of non-blank lines, separated by blank lines, without outer whitespace. */
    static List<Paragraph> paragraphs(String text, Tokens tokens) {
        List<Paragraph> out = new ArrayList<>();
        int n = text.length(), tok = 0;
        int paraStart = -1, paraEnd = -1;
        for (int lineStart = 0; lineStart <= n; ) {
            int lineEnd = lineStart;
            while (lineEnd < n && text.charAt(lineEnd) != '\n') lineEnd++;
            int first = lineStart, last = lineEnd;           // the line without surrounding whitespace
            while (first < lineEnd && Character.isWhitespace(text.charAt(first))) first++;
            while (last > first && Character.isWhitespace(text.charAt(last - 1))) last--;
            boolean blank = first == last;
            if (!blank) {
                if (paraStart < 0) paraStart = first;
                paraEnd = last;
            }
            if ((blank || lineEnd == n) && paraStart >= 0) {
                int firstToken = tok;
                while (tok < tokens.size() && tokens.start()[tok] < paraEnd) tok++;
                out.add(new Paragraph(paraStart, paraEnd, firstToken, tok));
                paraStart = -1;
            }
            lineStart = lineEnd + 1;
        }
        return out;
    }
}
