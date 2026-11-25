package water.convert;

import static java.nio.charset.StandardCharsets.UTF_16LE;
import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Random;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import water.testkit.Test;

/**
 * Every format against real files made by real writers (pandoc, LibreOffice, Chromium,
 * ReportLab), all from one Markdown source, and every converter against hostile input.
 */
class ConvertTest {

    static byte[] fixture(String name) {
        try (InputStream in = ConvertTest.class.getResourceAsStream("/convert/" + name)) {
            if (in == null) throw new AssertionError("missing fixture " + name);
            return in.readAllBytes();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    /** The Markdown every fixture was made from. */
    static String source() { return Tidy.markdown(new String(fixture("source.md"), UTF_8)); }

    static String text(String name) throws Converter.Unsupported {
        return new String(Converter.convert(name, fixture(name)).utf8(), UTF_8);
    }

    static String refusal(String name, byte[] bytes) {
        try {
            Converter.convert(name, bytes);
        } catch (Converter.Unsupported e) {
            return e.getMessage();
        }
        throw new AssertionError(name + " should have been refused");
    }

    // ---- formats ----

    @Test void wordAndOpenDocumentComeBackAsTheirSource() throws Exception {
        equal(source(), text("pandoc.docx"), "docx: headings, list items, curly quotes and accents, exactly");
        equal(source(), text("pandoc.odt"), "odt: the same");
        equal("docx", Converter.convert("x", fixture("pandoc.docx")).format(), "format told by the bytes, not the name");
    }

    @Test void webPagesAndEbooksKeepTheirStructure() throws Exception {
        String withTitle = "# Glaciers\n\n" + source();          // pandoc prints the title as a heading
        equal(withTitle, text("pandoc.html"), "html: head, scripts and styles dropped; structure kept");
        equal(withTitle, text("pandoc.epub"), "epub: chapters in spine order, the table of contents skipped");
    }

    @Test void pdfsFromThreeDifferentWritersAllRead() throws Exception {
        // LibreOffice: TrueType subsets with ToUnicode maps. Its heading is only a little larger: level 2.
        equal(source().replaceFirst("^# ", "## "), text("office.pdf"), "LibreOffice PDF, exactly");
        // Chromium: CID fonts, Identity-H, no list markers in the text layer.
        String chrome = text("chrome.pdf");
        equal("# Glaciers\n\n" + source().replace("- Moraines", "Moraines").replace("\n- Cirques", "\n\nCirques"), chrome,
                "Chromium PDF: the same, except the list bullets, which it draws as shapes rather than text");
        // ReportLab: a standard font with no widths and no ToUnicode; a word hyphenated across lines.
        equal("Glaciers and valleys\n\nA glacier is a river of ice. Snow that falls in the mountains is pressed down until it "
                + "turns into solid ice.\n\nThe caf\u00e9 sells \u201chot chocolate\u201d \u2014 cheap.\n\nSecond page: moraines are ridges of rock.",
                text("type1.pdf"), "WinAnsi Type 1 PDF, hyphenation joined, two pages");
        equal(chrome, text("objstm.pdf"), "the same PDF with compressed object streams reads the same");
    }

    @Test void plainTextPassesThroughUntouched() throws Exception {
        byte[] md = "# Notes\r\n\r\nSome  text\u200b here.".getBytes(UTF_8);
        Converter.Converted c = Converter.convert("notes.md", md);
        equal("text", c.format(), "plain text is not converted");
        isTrue(c.utf8() == md, "the very same bytes, so the hash still matches the file");
        isTrue(!c.converted(), "and it says so");

        byte[] utf16 = new byte[] {(byte) 0xFF, (byte) 0xFE};
        byte[] body = "Hello, Notepad.".getBytes(UTF_16LE);
        byte[] both = new byte[utf16.length + body.length];
        System.arraycopy(utf16, 0, both, 0, 2);
        System.arraycopy(body, 0, both, 2, body.length);
        equal("Hello, Notepad.", new String(Converter.convert("n.txt", both).utf8(), UTF_8), "UTF-16 with a byte-order mark becomes UTF-8");

        equal("# Hi\n\nthere", new String(Converter.convert("page", "\ufeff<!DOCTYPE html><h1>Hi</h1><p>there".getBytes(UTF_8)).utf8(), UTF_8),
                "html recognised by its markup, even without a name");
    }

    @Test void htmlInTheWild() throws Exception {
        String page = "<html><head><title>T</title><style>p{}</style><script>var a='<p>no</p>';</script></head>"
                + "<body><nav><a>Home</a> <a>About</a></nav><h2>Rivers &amp; lakes</h2><p>Water&nbsp;flows &mdash; always&#8230; &#x263A;"
                + "<!-- hidden <p>comment</p> --><br>new line</p><ul><li>one<li>two</ul><table><tr><th>A<th>B<tr><td>1<td>2</table>"
                + "<pre>  code\n  kept</pre><p>a < b and &unknown; stays</p></body></html>";
        equal("## Rivers & lakes\n\nWater flows \u2014 always\u2026 \u263a\nnew line\n\n- one\n- two\n\n| A | B |\n| --- | --- |\n| 1 | 2 |"
                + "\n\ncode\nkept\n\na < b and &unknown; stays", Tidy.markdown(Html.markdown(page)),
                "scripts, comments and navigation gone; entities decoded; lists, tables, pre kept");
        equal("x", Tidy.markdown(Html.markdown("<body><p>x</p><div><nav><nav>menu</nav></nav>")), "nested ignored containers");
        equal("", Tidy.markdown(Html.markdown("<script>never closed <p>text")), "an unclosed script hides the rest, as browsers do");
    }

    @Test void tidyRemovesWhatHidesInText() {
        equal("fine fish", Tidy.markdown("\ufb01ne \ufb01sh"), "ligatures spelled out");
        equal("ab", Tidy.markdown("a\u200bb\u202e"), "zero-width and direction-override characters removed");
        equal("a b\n\nc", Tidy.markdown("  a \u00a0\t b  \r\n\n\n\n c \u0007"), "spaces collapsed, one blank line, controls dropped");
        equal("e\u0301".length() == 2 ? "\u00e9" : "", Tidy.markdown("e\u0301"), "NFC");
    }

    // ---- refusals say what to do ----

    @Test void unsupportedFilesAreRefusedWithAFix() {
        isTrue(refusal("p.pdf", fixture("encrypted.pdf")).contains("password"), "an encrypted PDF names the fix");
        isTrue(refusal("a.doc", new byte[] {(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0, (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1, 0})
                .contains(".docx"), "old .doc: save as .docx");
        isTrue(refusal("r.rtf", "{\\rtf1 hello}".getBytes(UTF_8)).contains("RTF"), "RTF");
        isTrue(refusal("z.zip", zip("readme.txt", "hi".getBytes(UTF_8))).contains("unzip"), "a plain zip");
        isTrue(refusal("s.ods", zip("mimetype", "application/vnd.oasis.opendocument.spreadsheet".getBytes(UTF_8),
                "content.xml", "<x/>".getBytes(UTF_8))).contains("not a text document"), "an OpenDocument spreadsheet");
        isTrue(refusal("scan.pdf", PdfTest.pdf(PdfTest.HELVETICA, "0 0 m 10 10 l S")).contains("OCR"), "a PDF with only drawings");
        isTrue(refusal("big.pdf", new byte[Converter.MAX_SOURCE_BYTES + 1]).contains("MB"), "over the size limit");
        isTrue(refusal("e.docx", docx("<w:document xmlns:w=\"" + Docx.W + "\"><w:body><w:p/></w:body></w:document>"))
                .contains("no text"), "an empty document");
    }

    // ---- attacks ----

    @Test void zipBombsAreRefusedWithoutInflatingThem() throws Exception {
        // 200 MB of spaces deflates to about 200 KB. The reader counts real bytes, not declared sizes.
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(raw)) {
            z.putNextEntry(new ZipEntry("word/document.xml"));
            byte[] spaces = new byte[1 << 20];
            java.util.Arrays.fill(spaces, (byte) ' ');
            for (int i = 0; i < 200; i++) z.write(spaces);
        }
        long t0 = System.nanoTime();
        isTrue(refusal("bomb.docx", raw.toByteArray()).contains("expands"), "refused");
        isTrue(System.nanoTime() - t0 < 5_000_000_000L, "quickly");
    }

    @Test void xmlNeverExpandsEntitiesOrReadsFiles() {
        String laughs = "<?xml version=\"1.0\"?><!DOCTYPE d [<!ENTITY a \"aaaaaaaaaa\"><!ENTITY b \"&a;&a;&a;&a;&a;&a;&a;&a;&a;&a;\">"
                + "<!ENTITY c \"&b;&b;&b;&b;&b;&b;&b;&b;&b;&b;\"><!ENTITY d \"&c;&c;&c;&c;&c;&c;&c;&c;&c;&c;\">]>"
                + "<w:document xmlns:w=\"" + Docx.W + "\"><w:body><w:p><w:r><w:t>&d;&d;&d;&d;&d;</w:t></w:r></w:p></w:body></w:document>";
        String xxe = "<?xml version=\"1.0\"?><!DOCTYPE d [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<w:document xmlns:w=\"" + Docx.W + "\"><w:body><w:p><w:r><w:t>see &x;</w:t></w:r></w:p></w:body></w:document>";
        for (String xml : new String[] {laughs, xxe}) {
            String out;
            try {
                out = new String(Converter.convert("a.docx", docx(xml)).utf8(), UTF_8);
            } catch (Converter.Unsupported e) {
                out = "";
            }
            isTrue(!out.contains("aaaa") && !out.contains("root:"), "no expansion and no file contents: " + out);
        }
    }

    @Test void corruptedFilesNeverCrashOrHang() {
        Random rng = new Random(7);
        String[] names = {"office.pdf", "chrome.pdf", "type1.pdf", "objstm.pdf", "pandoc.docx", "pandoc.odt", "pandoc.epub", "pandoc.html"};
        long slowest = 0;
        for (String name : names) {
            byte[] base = fixture(name);
            for (int round = 0; round < 60; round++) {
                byte[] b = base.clone();
                for (int m = 1 + rng.nextInt(12); m > 0; m--) {
                    int at = rng.nextInt(b.length);
                    switch (rng.nextInt(3)) {
                        case 0 -> b[at] = (byte) rng.nextInt(256);
                        case 1 -> b = java.util.Arrays.copyOf(b, Math.max(8, at));
                        default -> {
                            byte[] junk = (rng.nextBoolean() ? "[[[[<<((((" : " 99999999 0 R /Length 2147483647 ").getBytes(UTF_8);
                            for (int k = 0; k < junk.length && at + k < b.length; k++) b[at + k] = junk[k];
                        }
                    }
                }
                long t0 = System.nanoTime();
                try {
                    Converter.convert(name, b);
                } catch (Converter.Unsupported expected) {
                    // refusing is fine; anything else escaping is a bug
                }
                slowest = Math.max(slowest, System.nanoTime() - t0);
            }
        }
        isTrue(slowest < 2_000_000_000L, "no corrupted file takes seconds: " + slowest / 1_000_000 + " ms");
    }

    @Test void folderScansPickUpDocumentsOnly() {
        for (String yes : new String[] {"a.md", "B.PDF", "c.docx", "notes.txt", "book.epub", "page.html", "x.odt"})
            isTrue(Converter.looksSupported(yes), yes);
        for (String no : new String[] {"photo.jpg", "a.zip", "song.mp3", "Makefile", "a.doc"})
            isTrue(!Converter.looksSupported(no), no);
    }

    @Test void epubPathsResolveInsideTheBook() {
        equal("OEBPS/text/ch 1.xhtml", Epub.resolve("OEBPS/", "text/ch%201.xhtml#top"), "percent-decoded, fragment dropped");
        equal("ch.xhtml", Epub.resolve("OEBPS/", "../../../ch.xhtml"), "cannot climb out: names are only compared, never opened");
    }

    // ---- helpers ----

    static byte[] zip(Object... nameThenBytes) {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        try (ZipOutputStream z = new ZipOutputStream(raw)) {
            for (int i = 0; i < nameThenBytes.length; i += 2) {
                z.putNextEntry(new ZipEntry((String) nameThenBytes[i]));
                z.write((byte[]) nameThenBytes[i + 1]);
            }
        } catch (IOException e) {
            throw new AssertionError(e);
        }
        return raw.toByteArray();
    }

    static byte[] docx(String documentXml) {
        return zip("[Content_Types].xml", "<Types/>".getBytes(UTF_8), "word/document.xml", documentXml.getBytes(UTF_8));
    }
}
