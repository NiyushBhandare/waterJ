package water.convert;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * E-books (.epub): the chapters in reading order. {@code META-INF/container.xml} names the
 * package file; its spine lists the chapters, each an XHTML file converted like a web page. The
 * table-of-contents page is skipped, since it only repeats chapter titles.
 */
final class Epub {
    private Epub() {}

    static final int MAX_CHAPTERS = 2_000;

    static String markdown(byte[] zip, List<String> notes) throws Converter.Unsupported {
        String opfPath = rootFile(Zip.read(zip, "META-INF/container.xml"));
        if (opfPath == null) throw new Converter.Unsupported("an e-book without a package file");
        String base = opfPath.contains("/") ? opfPath.substring(0, opfPath.lastIndexOf('/') + 1) : "";

        Map<String, String[]> manifest = new HashMap<>();        // id -> {href, media-type, properties}
        List<String> spine = new ArrayList<>();
        XMLStreamReader r = Xml.reader(Zip.read(zip, opfPath));
        try {
            while (r.hasNext()) {
                if (r.next() != XMLStreamConstants.START_ELEMENT) continue;
                if (r.getLocalName().equals("item")) {
                    manifest.put(String.valueOf(Docx.attr(r, "id")), new String[] {Docx.attr(r, "href"), Docx.attr(r, "media-type"),
                            String.valueOf(Docx.attr(r, "properties"))});
                } else if (r.getLocalName().equals("itemref") && spine.size() < MAX_CHAPTERS) {
                    spine.add(String.valueOf(Docx.attr(r, "idref")));
                }
            }
        } catch (XMLStreamException e) {
            throw new Converter.Unsupported("an e-book with a damaged package file");
        }

        StringBuilder out = new StringBuilder();
        int missing = 0;
        for (String id : spine) {
            String[] item = manifest.get(id);
            if (item == null || item[0] == null || item[2].contains("nav")) continue;
            byte[] chapter = Zip.readOrNull(zip, resolve(base, item[0]));
            if (chapter == null) { missing++; continue; }
            String md = Html.markdown(new String(chapter, StandardCharsets.UTF_8));
            if (md.isBlank()) continue;
            if (out.length() > 0) out.append("\n\n");
            out.append(md);
        }
        if (missing > 0) notes.add(missing + (missing == 1 ? " chapter was" : " chapters were") + " missing from the book");
        return out.toString();
    }

    private static String rootFile(byte[] containerXml) throws Converter.Unsupported {
        XMLStreamReader r = Xml.reader(containerXml);
        try {
            while (r.hasNext()) {
                if (r.next() == XMLStreamConstants.START_ELEMENT && r.getLocalName().equals("rootfile")) return Docx.attr(r, "full-path");
            }
        } catch (XMLStreamException e) {
            throw new Converter.Unsupported("an e-book with a damaged container file");
        }
        return null;
    }

    /**
     * An href inside the book, relative to the package folder: percent-decoded, fragment dropped,
     * ".." resolved. The result is only ever compared with entry names, never opened as a file.
     */
    static String resolve(String base, String href) {
        int hash = href.indexOf('#');
        if (hash >= 0) href = href.substring(0, hash);
        Deque<String> parts = new ArrayDeque<>();
        for (String part : (base + percentDecode(href)).split("/")) {
            if (part.isEmpty() || part.equals(".")) continue;
            if (part.equals("..")) { if (!parts.isEmpty()) parts.removeLast(); }
            else parts.addLast(part);
        }
        return String.join("/", parts);
    }

    private static String percentDecode(String s) {
        if (s.indexOf('%') < 0) return s;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        for (int i = 0; i < b.length; i++) {
            if (b[i] == '%' && i + 2 < b.length && Character.digit(b[i + 1], 16) >= 0 && Character.digit(b[i + 2], 16) >= 0) {
                out.write(Character.digit(b[i + 1], 16) * 16 + Character.digit(b[i + 2], 16));
                i += 2;
            } else out.write(b[i]);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
