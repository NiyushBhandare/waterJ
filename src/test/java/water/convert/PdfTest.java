package water.convert;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.zip.Deflater;
import water.testkit.Test;

/** The PDF reader on small, hand-built files: each one isolates one rule of the format or one attack. */
class PdfTest {

    static final String HELVETICA = "<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>";

    /** A PDF with one font (F1) and one page per content stream. No cross-reference table: the reader never needs one. */
    static byte[] pdf(String font, String... pages) {
        return build(font, "", List.of(pages).stream().map(p -> p.getBytes(ISO_8859_1)).toList(), "");
    }

    static byte[] build(String font, String extraObjects, List<byte[]> contents, String contentFilter) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        StringBuilder kids = new StringBuilder();
        for (int i = 0; i < contents.size(); i++) kids.append(10 + 2 * i).append(" 0 R ");
        out.writeBytes(("%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n"
                + "2 0 obj << /Type /Pages /Kids [" + kids + "] /Count " + contents.size() + " >> endobj\n"
                + "3 0 obj " + font + " endobj\n" + extraObjects + "\n").getBytes(ISO_8859_1));
        for (int i = 0; i < contents.size(); i++) {
            out.writeBytes(((10 + 2 * i) + " 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 612 842] "
                    + "/Resources << /Font << /F1 3 0 R >> /XObject << /X1 50 0 R >> >> /Contents " + (11 + 2 * i) + " 0 R >> endobj\n")
                    .getBytes(ISO_8859_1));
            out.writeBytes(stream(11 + 2 * i, contentFilter, contents.get(i)));
        }
        out.writeBytes("trailer << /Root 1 0 R >>\n%%EOF\n".getBytes(ISO_8859_1));
        return out.toByteArray();
    }

    static byte[] stream(int num, String dictExtra, byte[] data) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes((num + " 0 obj << /Length " + data.length + " " + dictExtra + " >>\nstream\n").getBytes(ISO_8859_1));
        out.writeBytes(data);
        out.writeBytes("\nendstream\nendobj\n".getBytes(ISO_8859_1));
        return out.toByteArray();
    }

    static String read(byte[] pdf) throws Converter.Unsupported {
        return new String(Converter.convert("t.pdf", pdf).utf8(), UTF_8);
    }

    static List<String> notes(byte[] pdf) throws Converter.Unsupported {
        return Converter.convert("t.pdf", pdf).notes();
    }

    // ---- text from positions ----

    @Test void spacesComeFromPositionsNotCharacters() throws Exception {
        equal("Hello world", read(pdf(HELVETICA, "BT /F1 12 Tf 72 700 Td [(Hel) -20 (lo) -300 (world)] TJ ET")),
                "a small kern joins, a wide gap is a space");
        equal("Water", read(pdf(HELVETICA, "BT /F1 12 Tf 72 700 Td [(Wa) 80 (ter)] TJ ET")), "a positive kern pulls letters together");
        equal("left right", read(pdf(HELVETICA, "BT /F1 12 Tf 72 700 Td (left) Tj 100 0 Td (right) Tj ET")), "two pieces on one baseline");
        equal("up down", read(pdf(HELVETICA, "BT /F1 12 Tf 1 0 0 1 72 700 Tm (up) Tj ET BT /F1 12 Tf 1 0 0 1 72 680 Tm (down) Tj ET")),
                "two lines of one paragraph join with a space");
        equal("scaled text", read(pdf(HELVETICA, "q 2 0 0 2 0 0 cm BT /F1 6 Tf 36 350 Td (scaled) Tj 30 0 Td (text) Tj ET Q")),
                "the transformation matrix scales positions and sizes alike");
    }

    @Test void layoutBecomesParagraphs() throws Exception {
        String content = "BT /F1 12 Tf 14 TL 72 700 Td (A river carves a val-) Tj T* (ley over time.) Tj 0 -40 Td (A new paragraph starts) Tj T*"
                + " (after a wide gap.) Tj ET";
        equal("A river carves a valley over time.\n\nA new paragraph starts after a wide gap.", read(pdf(HELVETICA, content)),
                "hyphenated word joined, wide gap is a paragraph break");
        String indents = "BT /F1 12 Tf 14 TL 72 700 Td (First paragraph ends here.) Tj 20 -14 Td (Indented start of the second) Tj -20 -14 Td"
                + " (continues on.) Tj ET";
        equal("First paragraph ends here.\n\nIndented start of the second continues on.", read(pdf(HELVETICA, indents)),
                "an indented first line after a finished sentence starts a paragraph");
    }

    @Test void headingsAndListsKeepTheirShape() throws Exception {
        String content = "BT /F1 24 Tf 72 760 Td (Big Title) Tj ET BT /F1 14 Tf 72 720 Td (Smaller heading) Tj ET"
                + " BT /F1 12 Tf 14 TL 72 690 Td (Body text sits here.) Tj T* (\\225 first item) Tj T* (\\225 second item) Tj ET";
        equal("# Big Title\n\n## Smaller heading\n\nBody text sits here.\n- first item\n- second item", read(pdf(HELVETICA, content)),
                "two heading levels by size; bullets become list items");
    }

    @Test void pageNumbersAndRunningHeadersAreDropped() throws Exception {
        List<String> pages = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            pages.add("BT /F1 9 Tf 72 800 Td (Glacier Report) Tj ET BT /F1 12 Tf 72 700 Td (Body of page " + i + ".) Tj ET"
                    + " BT /F1 9 Tf 300 40 Td (" + i + ") Tj ET");
        }
        equal("Body of page 1.\n\nBody of page 2.\n\nBody of page 3.\n\nBody of page 4.", read(pdf(HELVETICA, pages.toArray(String[]::new))),
                "furniture gone, content kept");
        equal("the river runs on and on", read(pdf(HELVETICA, "BT /F1 12 Tf 72 700 Td (the river runs on) Tj ET",
                "BT /F1 12 Tf 72 780 Td (and on) Tj ET")), "a sentence continued across a page break is joined");
    }

    // ---- fonts ----

    @Test void simpleFontsDecodeByEncodingAndGlyphNames() throws Exception {
        String font = "<< /Type /Font /Subtype /Type1 /BaseFont /Times-Roman /Encoding << /Type /Encoding /BaseEncoding /WinAnsiEncoding "
                + "/Differences [ 1 /eacute /quoteright /fi /uni2014 /f_l /a.sc ] >> >>";
        equal("caf\u00e9 it\u2019s fine \u2014 flat a", read(pdf(font, "BT /F1 12 Tf 72 700 Td (caf\\001 it\\002s \\003ne \\004 \\005at \\006) Tj ET")),
                "Differences by Adobe glyph name, uniXXXX, ligature and suffixed names");
        equal("\u2019quoted\u2018", read(pdf("<< /Type /Font /Subtype /Type1 /BaseFont /Times-Roman >>", "BT /F1 12 Tf 72 700 Td ('quoted`) Tj ET")),
                "StandardEncoding quotes when no encoding is given");
    }

    @Test void compositeFontsDecodeThroughToUnicode() throws Exception {
        String cmap = "/CIDInit /ProcSet findresource begin 12 dict begin begincmap 1 begincodespacerange <0000> <FFFF> endcodespacerange"
                + " 2 beginbfchar <0001> <0047> <0009> <00660069> endbfchar"
                + " 2 beginbfrange <0002> <0004> <006C> <0005> <0006> [<0063> <0069>] endbfrange endcmap end end";
        String font = "<< /Type /Font /Subtype /Type0 /BaseFont /X /Encoding /Identity-H /DescendantFonts [51 0 R] /ToUnicode 52 0 R >>";
        String extra = "51 0 obj << /Type /Font /Subtype /CIDFontType2 /BaseFont /X /DW 500 /W [1 [600 300] 5 6 450] >> endobj\n"
                + new String(stream(52, "", cmap.getBytes(ISO_8859_1)), ISO_8859_1);
        // codes: 0001=G 0002..0004 = l m n (incrementing), 0005..0006 = c i (array), 0009 = "fi" ligature
        byte[] pdf = build(font, extra, List.of("BT /F1 12 Tf 72 700 Td <00010002000300040005000600090009> Tj ET".getBytes(ISO_8859_1)), "");
        equal("Glmncififi", read(pdf), "bfchar, incrementing bfrange, array bfrange, multi-character targets");

        String noMap = "<< /Type /Font /Subtype /Type0 /BaseFont /X /Encoding /Identity-H /DescendantFonts [51 0 R] >>";
        byte[] mixed = build(noMap, extra, List.of("BT /F1 12 Tf 72 700 Td <00010002> Tj ET".getBytes(ISO_8859_1),
                "BT /F2 12 Tf 72 700 Td (readable) Tj ET".getBytes(ISO_8859_1)), "");
        isTrue(notes(mixed).stream().anyMatch(n -> n.contains("could not be read")), "glyph numbers without a map are reported, not guessed");
    }

    // ---- filters ----

    @Test void compressedContentDecodes() throws Exception {
        byte[] content = "BT /F1 12 Tf 72 700 Td (compressed words) Tj ET".getBytes(ISO_8859_1);
        equal("compressed words", read(build(HELVETICA, "", List.of(deflate(content)), "/Filter /FlateDecode")), "Flate");
        equal("compressed words", read(build(HELVETICA, "", List.of(ascii85(deflate(content))), "/Filter [/ASCII85Decode /FlateDecode]")),
                "a filter chain: ASCII85 then Flate");
        equal("compressed words", read(build(HELVETICA, "", List.of(hex(content)), "/Filter /AHx")), "ASCIIHex, abbreviated name");
        equal("compressed words", read(build(HELVETICA, "", List.of(java.util.Arrays.copyOfRange(deflate(content), 2, deflate(content).length - 4)),
                "/Filter /FlateDecode")), "raw deflate without the zlib header");

        // The LZW example from the PDF specification (7.4.4.2): "-----A---B".
        Pdf any = Pdf.read(pdf(HELVETICA, "BT ET"));
        byte[] lzw = {(byte) 0x80, 0x0B, 0x60, 0x50, 0x22, 0x0C, 0x0C, (byte) 0x85, 0x01};
        equal("-----A---B", new String(any.decode(new Pdf.Stream(Map.of("Filter", new Pdf.Name("LZWDecode")), lzw)), ISO_8859_1), "LZW");
    }

    @Test void inlineImagesAndFormsAreHandled() throws Exception {
        byte[] image = "q BI /W 4 /H 1 /CS /G /BPC 8 ID \u00ff(ET)\u0000 EI Q BT /F1 12 Tf 72 700 Td (after the image) Tj ET".getBytes(ISO_8859_1);
        equal("after the image", read(build(HELVETICA, "", List.of(image), "")), "binary image data never read as text");

        String form = new String(stream(50, "/Type /XObject /Subtype /Form /BBox [0 0 600 800] /Resources << /Font << /F1 3 0 R >> >>",
                "BT /F1 12 Tf 72 700 Td (inside a form) Tj ET".getBytes(ISO_8859_1)), ISO_8859_1);
        equal("inside a form", read(build(HELVETICA, form, List.of("/X1 Do".getBytes(ISO_8859_1)), "")), "form XObjects are drawn");

        String loop = new String(stream(50, "/Type /XObject /Subtype /Form /BBox [0 0 600 800] /Resources << /XObject << /X1 50 0 R >> /Font << /F1 3 0 R >> >>",
                "BT /F1 12 Tf 72 700 Td (x) Tj ET /X1 Do /X1 Do".getBytes(ISO_8859_1)), ISO_8859_1);
        long t0 = System.nanoTime();
        isTrue(read(build(HELVETICA, loop, List.of("/X1 Do".getBytes(ISO_8859_1)), "")).startsWith("x"), "a form that draws itself");
        isTrue(System.nanoTime() - t0 < 3_000_000_000L, "stops at a fixed depth");
    }

    // ---- attacks and damage ----

    @Test void hostileStructuresAreBounded() throws Exception {
        String deep = "[".repeat(100_000);
        equal("still here", read(pdf(HELVETICA, deep + " BT /F1 12 Tf 72 700 Td (still here) Tj ET")), "deep nesting in content");
        isTrue(Pdf.read(("%PDF-1.4\n5 0 obj " + deep + " endobj\n").getBytes(ISO_8859_1)) != null, "deep nesting in an object");

        byte[] cycle = ("%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n2 0 obj << /Type /Pages /Kids [2 0 R 3 0 R 2 0 R] >> endobj\n"
                + "3 0 obj << /Type /Page /Parent 2 0 R /Resources << /Font << /F1 9 0 R >> >> /Contents 4 0 R >> endobj\n"
                + "9 0 obj " + HELVETICA + " endobj\n" + new String(stream(4, "", "BT /F1 12 Tf 72 700 Td (one page) Tj ET".getBytes(ISO_8859_1)), ISO_8859_1)
                + "6 0 obj 7 0 R endobj 7 0 obj 6 0 R endobj\ntrailer << /Root 1 0 R /Info 6 0 R >>").getBytes(ISO_8859_1);
        equal("one page", read(cycle), "a page tree that contains itself, and a reference loop");

        String lies = "%PDF-1.4\n1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj 2 0 obj << /Type /Pages /Kids [3 0 R] >> endobj\n"
                + "3 0 obj << /Type /Page /Resources << /Font << /F1 9 0 R >> >> /Contents 4 0 R >> endobj 9 0 obj " + HELVETICA + " endobj\n"
                + "4 0 obj << /Length 999999999 >>\nstream\nBT /F1 12 Tf 72 700 Td (wrong length) Tj ET\nendstream\nendobj\ntrailer << /Root 1 0 R >>";
        equal("wrong length", read(lies.getBytes(ISO_8859_1)), "a /Length that lies is checked against endstream");
        equal("no end", read(("garbage before the header\n" + lies.replace("(wrong length) Tj ET\nendstream\nendobj\ntrailer << /Root 1 0 R >>", "(no end) Tj ET"))
                .getBytes(ISO_8859_1)), "junk before %PDF and a stream that never ends");

        byte[] noTree = ("%PDF-1.4\n3 0 obj << /Type /Page /Resources << /Font << /F1 9 0 R >> >> /Contents 4 0 R >> endobj 9 0 obj " + HELVETICA
                + " endobj\n" + new String(stream(4, "", "BT /F1 12 Tf 72 700 Td (found anyway) Tj ET".getBytes(ISO_8859_1)), ISO_8859_1)).getBytes(ISO_8859_1);
        equal("found anyway", read(noTree), "no catalog or trailer: pages are found by type");
    }

    @Test void decompressionBombsAreRefused() {
        byte[] zeros = new byte[40 << 20];                       // 40 MB of zeros deflates to about 40 KB
        byte[] bomb = build(HELVETICA, "", List.of(deflate(zeros)), "/Filter /FlateDecode");
        isTrue(bomb.length < 1 << 20, "a small file");
        try {
            Converter.convert("bomb.pdf", bomb);
            throw new AssertionError("should be refused");
        } catch (Converter.Unsupported e) {
            isTrue(e.getMessage().contains("MB"), e.getMessage());
        }
    }

    @Test void matricesComposeAsTheSpecificationSays() {
        double[] scale = {2, 0, 0, 2, 0, 0}, move = {1, 0, 0, 1, 10, 20};
        equal("[2.0, 0.0, 0.0, 2.0, 20.0, 40.0]", java.util.Arrays.toString(PdfText.mul(move, scale)), "translate, then scale");
        equal("[2.0, 0.0, 0.0, 2.0, 10.0, 20.0]", java.util.Arrays.toString(PdfText.mul(scale, move)), "scale, then translate");
    }

    @Test void glyphNamesResolve() {
        equal("\u00e9", Glyphs.unicode("eacute"), "derived accent names");
        equal("\u017e", Glyphs.unicode("zcaron"), "Latin Extended-A");
        equal("\u00d8", Glyphs.unicode("Oslash"), "listed");
        equal("ffi", Glyphs.unicode("f_f_i"), "underscore ligatures");
        equal("A", Glyphs.unicode("A.sc"), "suffixes");
        equal("\ud83d\ude00", Glyphs.unicode("u1F600"), "uXXXXX");
        equal(null, Glyphs.unicode("g123"), "unknown names give nothing, not junk");
    }

    // ---- encoders for the tests ----

    static byte[] deflate(byte[] in) {
        Deflater d = new Deflater(9);
        d.setInput(in);
        d.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        while (!d.finished()) out.write(buf, 0, d.deflate(buf));
        d.end();
        return out.toByteArray();
    }

    static byte[] ascii85(byte[] in) {
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < in.length; i += 4) {
            int n = Math.min(4, in.length - i);
            long v = 0;
            for (int k = 0; k < 4; k++) v = (v << 8) | (k < n ? in[i + k] & 0xff : 0);
            if (v == 0 && n == 4) { out.append('z'); continue; }
            char[] c = new char[5];
            for (int k = 4; k >= 0; k--) { c[k] = (char) ('!' + v % 85); v /= 85; }
            out.append(c, 0, n + 1);
        }
        return out.append("~>").toString().getBytes(ISO_8859_1);
    }

    static byte[] hex(byte[] in) {
        return (java.util.HexFormat.of().formatHex(in) + ">").getBytes(ISO_8859_1);
    }
}
