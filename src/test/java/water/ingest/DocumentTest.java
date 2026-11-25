package water.ingest;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import water.ingest.Document.Paragraph;
import water.testkit.Test;

class DocumentTest {

    private static Document parse(String text) throws Document.InvalidText {
        return Document.parse(0, "t.txt", text.getBytes(UTF_8), new Vocabulary());
    }

    private static List<String> paragraphTexts(String text) throws Document.InvalidText {
        Document d = parse(text);
        return d.paragraphs().stream().map(p -> text.substring(p.start(), p.end())).toList();
    }

    @Test void paragraphsSplitOnBlankLines() throws Exception {
        equal(List.of("one\ntwo", "three"), paragraphTexts("one\ntwo\n\nthree\n"), "basic");
        equal(List.of("a", "b"), paragraphTexts("\n\n  a\n \t \n\n\nb"), "leading, repeated and whitespace-only blank lines");
        equal(List.of("a\r\nb", "c"), paragraphTexts("a\r\nb\r\n\r\nc\r\n"), "Windows line endings, no trailing \\r");
        equal(List.of(), paragraphTexts(""), "empty");
        equal(List.of(), paragraphTexts("\n \n\n"), "only blank lines");
        equal(List.of("no newline at end"), paragraphTexts("no newline at end"), "single line");
    }

    @Test void everyTokenBelongsToExactlyOneParagraph() throws Exception {
        Document d = parse("Alpha beta.\nGamma\n\n***\n\nDelta epsilon zeta\n\n");
        int next = 0;
        for (Paragraph p : d.paragraphs()) {
            equal(next, p.tokenStart(), "paragraphs tile the token array");
            for (int t = p.tokenStart(); t < p.tokenEnd(); t++)
                isTrue(d.tokens().start()[t] >= p.start() && d.tokens().end()[t] <= p.end(), "token " + t + " inside its paragraph");
            next = p.tokenEnd();
        }
        equal(d.tokens().size(), next, "all tokens assigned");
        equal(0, d.paragraphs().get(1).tokens(), "a paragraph of asterisks has no tokens");
    }

    /** NIST test vector: SHA-256("abc"). The hash is of the bytes as uploaded. */
    @Test void sha256MatchesKnownVector() throws Exception {
        equal("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", parse("abc").sha256(), "sha256");
    }

    @Test void rejectsWhatIsNotText() {
        byte[][] bad = {
            {(byte) 0xff, (byte) 0xfe, 'a'},                      // not UTF-8 at all
            {'a', (byte) 0xc3},                                   // truncated 2-byte sequence
            {(byte) 0xc0, (byte) 0xaf},                           // overlong encoding of '/'
            {(byte) 0xed, (byte) 0xa0, (byte) 0x80},              // UTF-16 surrogate encoded as UTF-8
            {'a', 0, 'b'},                                        // NUL: binary data
        };
        for (int i = 0; i < bad.length; i++) {
            byte[] bytes = bad[i];
            boolean rejected = false;
            try {
                Document.parse(0, "x", bytes, new Vocabulary());
            } catch (Document.InvalidText e) {
                rejected = true;
            }
            isTrue(rejected, "case " + i + " should be rejected");
        }
    }

    @Test void namesAreOnlyLabels() {
        equal("untitled", Document.cleanName(null), "null");
        equal("untitled", Document.cleanName(" \n\t "), "blank");
        equal("../../etc/passwd", Document.cleanName("../../etc/passwd"), "kept as a label; it is never opened as a path");
        equal("ab", Document.cleanName("a\u0000\u001b\u202eb"), "control and bidi-override characters removed");
        equal(120, Document.cleanName("x".repeat(5000)).length(), "length capped");
    }

    @Test void oneLineFlattensOutsideText() {
        equal("a b c", Document.oneLine("a\nb\tc", 50), "line breaks and tabs become spaces");
        equal("ab", Document.oneLine("a\u0000\u0007b", 50), "other control characters are dropped");
        equal("left right", Document.oneLine("left \u202eright\u200b", 50), "direction overrides and zero-width characters are dropped");
        equal("", Document.oneLine(null, 50), "null");
        equal("", Document.oneLine(" \n ", 50), "only blank space");
        equal(3, Document.oneLine("\ud83c\udf0a\ud83c\udf0a\ud83c\udf0a\ud83c\udf0a", 3).codePointCount(0, 6), "the cap counts characters, never half of one");
    }

    @Test void rebuildKeepsTheContentUnderANewId() throws Exception {
        Vocabulary first = new Vocabulary();
        first.intern("padding");                                   // so ids differ between the two vocabularies
        Document d = Document.parse(5, "t.txt", "Water finds its level. Mail a@b.co".getBytes(UTF_8), first);
        Vocabulary second = new Vocabulary();
        Document r = d.rebuild(0, second);
        equal(0, r.id(), "new id");
        equal(d.sha256(), r.sha256(), "same fingerprint: it is the same file");
        equal(d.text(), r.text(), "same text");
        equal(d.paragraphs(), r.paragraphs(), "same paragraphs");
        equal(d.findings(), r.findings(), "same findings");
        equal(0, r.tokens().ids()[0], "tokens renumbered in the new vocabulary");
        equal(1, d.tokens().ids()[0], "the original is untouched");
        equal(8, second.size(), "the new vocabulary holds exactly this document's eight distinct words");
    }

    @Test void findingsAreCountedByRange() throws Exception {
        Document d = Document.parse(0, "t", "Mail a@b.co now.\n\nThen mail c@d.co and e@f.co later.".getBytes(UTF_8), new Vocabulary());
        equal(3, d.findings(water.clean.Sensitive.Level.PERSONAL, 0, d.text().length()), "whole document");
        equal(1, d.findings(water.clean.Sensitive.Level.PERSONAL, d.paragraphs().get(0).start(), d.paragraphs().get(0).end()), "first paragraph");
        equal(2, d.findings(water.clean.Sensitive.Level.PERSONAL, d.paragraphs().get(1).start(), d.paragraphs().get(1).end()), "second paragraph");
        equal(0, d.findings(water.clean.Sensitive.Level.SECRET, 0, d.text().length()), "no credentials here");
    }
}
