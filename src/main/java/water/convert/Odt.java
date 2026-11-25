package water.convert;

import java.util.ArrayDeque;
import java.util.Deque;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * OpenDocument text (.odt, from LibreOffice, Google Docs exports and others): the text of
 * {@code content.xml}. Headings keep their outline level, list items become {@code -} items,
 * tables become rows. Footnote bodies, comments and the tracked-changes log are skipped, so
 * the text reads as the document does.
 */
final class Odt {
    private Odt() {}

    static final String TEXT = "urn:oasis:names:tc:opendocument:xmlns:text:1.0";
    static final String TABLE = "urn:oasis:names:tc:opendocument:xmlns:table:1.0";
    static final String OFFICE = "urn:oasis:names:tc:opendocument:xmlns:office:1.0";

    static String markdown(byte[] zip) throws Converter.Unsupported {
        XMLStreamReader r = Xml.reader(Zip.read(zip, "content.xml"));
        Md md = new Md();
        Deque<String> open = new ArrayDeque<>();
        int skip = 0;
        boolean inBody = false, pendingItem = false;
        try {
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String ns = r.getNamespaceURI(), name = r.getLocalName();
                    if (skip > 0 || (TEXT.equals(ns) && (name.equals("note") || name.equals("tracked-changes")))
                            || (OFFICE.equals(ns) && name.equals("annotation"))) {
                        skip++;
                        continue;
                    }
                    open.push(ns + " " + name);
                    if (OFFICE.equals(ns) && name.equals("body")) inBody = true;
                    if (!inBody) continue;
                    if (TEXT.equals(ns)) {
                        switch (name) {
                            case "h" -> {
                                Md.Para p = md.open();
                                Integer level = Docx.number(Docx.attr(r, "outline-level"));
                                p.heading = level == null ? 1 : Math.max(1, Math.min(6, level));
                            }
                            case "p" -> {
                                Md.Para p = md.open();
                                if (pendingItem) { p.item = true; pendingItem = false; }
                            }
                            case "list-item" -> pendingItem = true;
                            case "s" -> {
                                Integer c = Docx.number(Docx.attr(r, "c"));
                                md.text(" ".repeat(c == null ? 1 : Math.min(c, 64)));
                            }
                            case "tab" -> md.text(" ");
                            case "line-break" -> md.text("\n");
                            default -> { }
                        }
                    } else if (TABLE.equals(ns)) {
                        if (name.equals("table-row")) md.rowStart();
                        else if (name.equals("table-cell")) md.cellStart();
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    if (skip > 0) { skip--; continue; }
                    String key = open.isEmpty() ? "" : open.pop();
                    switch (key) {
                        case TEXT + " h", TEXT + " p" -> md.close();
                        case TEXT + " list" -> { pendingItem = false; md.endGroup(); }
                        case TABLE + " table-row" -> md.rowEnd();
                        case TABLE + " table" -> md.tableEnd();
                        case OFFICE + " body" -> inBody = false;
                        default -> { }
                    }
                } else if (ev == XMLStreamConstants.CHARACTERS && skip == 0 && inBody) {
                    md.text(r.getText());
                }
            }
        } catch (XMLStreamException e) {
            throw new Converter.Unsupported("an OpenDocument file with damaged XML inside");
        }
        return md.text();
    }
}
