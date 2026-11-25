package water.convert;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Word documents (.docx): the text of {@code word/document.xml}, in reading order. Headings
 * become {@code #} lines (from the paragraph style, looked up in {@code styles.xml}, or its
 * outline level), list paragraphs become {@code -} items and tables become Markdown rows.
 * Tracked deletions, superseded formatting and duplicate fallback content are skipped, so the
 * text is what the document shows.
 */
final class Docx {
    private Docx() {}

    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    static final String W_STRICT = "http://purl.oclc.org/ooxml/wordprocessingml/main";
    static final String MC = "http://schemas.openxmlformats.org/markup-compatibility/2006";

    private static final Pattern HEADING = Pattern.compile("(?i)heading\\s*([1-9])");

    static String markdown(byte[] zip) throws Converter.Unsupported {
        Map<String, Integer> headings = headingStyles(Zip.readOrNull(zip, "word/styles.xml"));
        XMLStreamReader r = Xml.reader(Zip.read(zip, "word/document.xml"));
        Md md = new Md();
        Deque<String> path = new ArrayDeque<>();       // local names of open Word elements
        int skip = 0;                                   // depth inside content that is not shown
        try {
            while (r.hasNext()) {
                int ev = r.next();
                if (ev == XMLStreamConstants.START_ELEMENT) {
                    String ns = r.getNamespaceURI(), name = r.getLocalName();
                    boolean word = W.equals(ns) || W_STRICT.equals(ns);
                    if (skip > 0 || (MC.equals(ns) && name.equals("Fallback"))
                            || (word && (name.equals("del") || name.equals("pPrChange") || name.equals("rPrChange")
                                         || name.equals("instrText") || name.equals("delInstrText")))) {
                        skip++;
                        continue;
                    }
                    if (!word) { path.push("?"); continue; }
                    String parent = path.isEmpty() ? "" : path.peek();
                    path.push(name);
                    switch (name) {
                        case "p" -> md.open();
                        case "pStyle" -> {
                            Integer level = headings.get(attr(r, "val"));
                            if (level == null) level = levelFromId(attr(r, "val"));
                            if (level != null && md.current() != null && parent.equals("pPr")) md.current().heading = level;
                        }
                        case "outlineLvl" -> {
                            Integer level = number(attr(r, "val"));
                            if (level != null && level < 6 && md.current() != null && md.current().heading == 0) md.current().heading = level + 1;
                        }
                        case "numPr" -> { if (md.current() != null && parent.equals("pPr")) md.current().item = true; }
                        case "tab" -> { if (parent.equals("r")) md.text(" "); }
                        case "br", "cr" -> { if (!"page".equals(attr(r, "type"))) md.text("\n"); }
                        case "noBreakHyphen" -> md.text("-");
                        case "tr" -> md.rowStart();
                        case "tc" -> md.cellStart();
                        default -> { }
                    }
                } else if (ev == XMLStreamConstants.END_ELEMENT) {
                    if (skip > 0) { skip--; continue; }
                    String name = path.isEmpty() ? "" : path.pop();
                    switch (name) {
                        case "p" -> md.close();
                        case "tr" -> md.rowEnd();
                        case "tbl" -> md.tableEnd();
                        default -> { }
                    }
                } else if (ev == XMLStreamConstants.CHARACTERS && skip == 0 && "t".equals(path.peek())) {
                    md.text(r.getText());
                }
            }
        } catch (XMLStreamException e) {
            throw new Converter.Unsupported("a Word document with damaged XML inside");
        }
        return md.text();
    }

    /** styleId -> heading level, for paragraph styles named "heading N" or "Title", or with an outline level. */
    static Map<String, Integer> headingStyles(byte[] stylesXml) throws Converter.Unsupported {
        Map<String, Integer> out = new HashMap<>();
        if (stylesXml == null) return out;
        XMLStreamReader r = Xml.reader(stylesXml);
        String id = null;
        try {
            while (r.hasNext()) {
                if (r.next() != XMLStreamConstants.START_ELEMENT) continue;
                switch (r.getLocalName()) {
                    case "style" -> id = "paragraph".equals(attr(r, "type")) ? attr(r, "styleId") : null;
                    case "name" -> {
                        if (id == null) break;
                        String n = attr(r, "val") == null ? "" : attr(r, "val").toLowerCase(Locale.ROOT);
                        Matcher m = HEADING.matcher(n);
                        if (n.equals("title")) out.put(id, 1);
                        else if (m.matches()) out.put(id, Math.min(6, Integer.parseInt(m.group(1))));
                    }
                    case "outlineLvl" -> {
                        Integer level = number(attr(r, "val"));
                        if (id != null && level != null && level < 6) out.putIfAbsent(id, level + 1);
                    }
                    default -> { }
                }
            }
        } catch (XMLStreamException e) {
            return out;           // headings are a nicety: without styles, the text still comes through
        }
        return out;
    }

    private static Integer levelFromId(String styleId) {
        if (styleId == null) return null;
        if (styleId.equalsIgnoreCase("Title")) return 1;
        Matcher m = HEADING.matcher(styleId);
        return m.matches() ? Integer.parseInt(m.group(1)) : null;
    }

    /** An attribute by local name, whatever its namespace prefix. */
    static String attr(XMLStreamReader r, String local) {
        for (int i = 0; i < r.getAttributeCount(); i++) if (r.getAttributeLocalName(i).equals(local)) return r.getAttributeValue(i);
        return null;
    }

    static Integer number(String s) {
        if (s == null || s.isEmpty() || s.length() > 6 || !s.chars().allMatch(Character::isDigit)) return null;
        return Integer.parseInt(s);
    }
}
