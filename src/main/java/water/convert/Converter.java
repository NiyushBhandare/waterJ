package water.convert;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Turns what people actually keep (PDFs, Word and OpenDocument files, e-books, web pages) into
 * plain Markdown that the rest of Water can index. Every converter here is written from scratch
 * on the JDK alone, and every one treats its input as hostile: sizes, counts, nesting and
 * decompression are all bounded, XML never resolves entities or fetches anything, and nothing is
 * ever written to disk.
 *
 * <p>The format is decided by the file's own bytes, not its name, except for HTML, which is text
 * and can only be told apart by its markup or its name.
 */
public final class Converter {

    /** Largest file accepted for conversion. Text files keep Water's own, smaller limit. */
    public static final int MAX_SOURCE_BYTES = 32 << 20;

    /** Largest Markdown a conversion may produce. */
    public static final int MAX_TEXT_CHARS = 8 << 20;

    /** A file Water cannot turn into text. The message is safe to show and says what to do. */
    public static final class Unsupported extends Exception {
        private static final long serialVersionUID = 1L;
        public Unsupported(String message) { super(message); }
    }

    /**
     * The result. {@code format}: text, pdf, docx, odt, epub or html. {@code utf8}: the text to
     * index; for plain text these are the original bytes, untouched, so the document's hash still
     * matches the file. {@code notes}: anything the person should know (pages without text, say).
     */
    public record Converted(String format, byte[] utf8, List<String> notes) {
        public boolean converted() { return !format.equals("text"); }
    }

    private Converter() {}

    /** The file extensions worth picking up when scanning a folder. */
    public static boolean looksSupported(String fileName) {
        String n = fileName.toLowerCase(Locale.ROOT);
        for (String ext : EXTENSIONS) if (n.endsWith(ext)) return true;
        return false;
    }

    static final List<String> EXTENSIONS = List.of(".md", ".markdown", ".txt", ".text", ".pdf", ".docx", ".odt",
            ".epub", ".html", ".htm", ".xhtml");

    public static Converted convert(String name, byte[] bytes) throws Unsupported {
        if (bytes.length > MAX_SOURCE_BYTES) throw new Unsupported("larger than " + (MAX_SOURCE_BYTES >> 20) + " MB");
        String lower = name == null ? "" : name.toLowerCase(Locale.ROOT);
        List<String> notes = new ArrayList<>();

        if (indexOf(bytes, PDF, 1024) >= 0) return done("pdf", PdfText.markdown(Pdf.read(bytes), notes), notes);
        if (startsWith(bytes, ZIP)) return zipped(bytes, notes);
        if (startsWith(bytes, OLE)) throw new Unsupported("an old Word or Office file (.doc, .xls): save it as .docx and add it again");
        if (startsWith(bytes, RTF)) throw new Unsupported("an RTF file: save it as .docx or .txt and add it again");

        // UTF-16 text (what Windows Notepad saves as "Unicode") is re-encoded as UTF-8.
        if (startsWith(bytes, new byte[] {(byte) 0xFE, (byte) 0xFF}) || startsWith(bytes, new byte[] {(byte) 0xFF, (byte) 0xFE})) {
            String text = new String(bytes, StandardCharsets.UTF_16);
            notes.add("converted from UTF-16 text");
            return done(isHtml(lower, text) ? "html" : "text", isHtml(lower, text) ? Html.markdown(text, notes) : text, notes);
        }

        String head = new String(bytes, 0, Math.min(bytes.length, 512), StandardCharsets.UTF_8);
        if (isHtml(lower, head)) {
            String text = Utf8.decode(bytes);      // strict: malformed bytes are refused, not guessed
            return done("html", Html.markdown(text, notes), notes);
        }
        // Plain text stays byte-identical; add advisory hidden-text warnings if valid UTF-8.
        try {
            water.clean.HiddenText.addNotes(Utf8.decode(bytes), notes);
        } catch (Unsupported ignored) { /* Document.parse will report malformed UTF-8 */ }
        return new Converted("text", bytes, List.copyOf(notes));       // Document decodes and checks it
    }

    private static Converted zipped(byte[] bytes, List<String> notes) throws Unsupported {
        List<String> names = Zip.names(bytes);
        if (names.contains("word/document.xml")) return done("docx", Docx.markdown(bytes), notes);
        if (names.contains("META-INF/container.xml")) return done("epub", Epub.markdown(bytes, notes), notes);
        if (names.contains("content.xml")) {
            String mime = new String(Zip.read(bytes, "mimetype"), StandardCharsets.US_ASCII).strip();
            if (mime.equals("application/vnd.oasis.opendocument.text")) return done("odt", Odt.markdown(bytes), notes);
            throw new Unsupported("an OpenDocument file that is not a text document (" + Tidy.oneLine(mime, 60) + ")");
        }
        throw new Unsupported("a zip archive, not a document: unzip it and add the files inside");
    }

    private static Converted done(String format, String markdown, List<String> notes) throws Unsupported {
        String text = Tidy.markdown(markdown);
        if (text.length() > MAX_TEXT_CHARS) throw new Unsupported("its text is longer than " + (MAX_TEXT_CHARS >> 20) + " million characters");
        if (text.isEmpty()) {
            throw new Unsupported(format.equals("pdf")
                    ? "a PDF with no text in it: it is probably scanned images, which would need OCR"
                    : "a " + format + " file with no text in it");
        }
        water.clean.HiddenText.addNotes(text, notes);
        return new Converted(format, text.getBytes(StandardCharsets.UTF_8), List.copyOf(notes));
    }

    private static boolean isHtml(String lowerName, String head) {
        if (lowerName.endsWith(".html") || lowerName.endsWith(".htm") || lowerName.endsWith(".xhtml")) return true;
        String h = head.stripLeading().toLowerCase(Locale.ROOT);
        if (h.startsWith("\ufeff")) h = h.substring(1).stripLeading();
        return h.startsWith("<!doctype html") || h.startsWith("<html");
    }

    private static final byte[] PDF = "%PDF-".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] ZIP = {'P', 'K', 3, 4};
    private static final byte[] OLE = {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1};
    private static final byte[] RTF = "{\\rtf".getBytes(StandardCharsets.US_ASCII);

    static boolean startsWith(byte[] b, byte[] prefix) {
        return indexOf(b, prefix, 1) == 0;
    }

    /** First position < {@code within} where {@code needle} starts, or -1. */
    static int indexOf(byte[] b, byte[] needle, int within) {
        outer:
        for (int i = 0; i < Math.min(within, b.length - needle.length + 1); i++) {
            for (int j = 0; j < needle.length; j++) if (b[i + j] != needle[j]) continue outer;
            return i;
        }
        return -1;
    }
}
