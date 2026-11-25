package water.convert;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads the text off PDF pages and puts it back together as Markdown.
 *
 * <p>A PDF does not store paragraphs, or even words: it stores instructions to draw glyphs at
 * positions. So this runs each page's content stream, tracking the text and transformation
 * matrices exactly as a viewer would, and records where each piece of text lands. Pieces on one
 * baseline form a line; a horizontal gap wider than a sixth of the font size is a space.
 *
 * <p>Lines become paragraphs by layout: a gap clearly larger than the page's normal line pitch,
 * a change of font size, an indented first line or a short last line ends one. Larger text
 * becomes a heading, lines starting with a bullet become list items, words hyphenated across a
 * line are joined, and page numbers and running headers repeated on many pages are dropped.
 */
final class PdfText {

    static final long MAX_OPERATORS = 50_000_000;

    record Line(int page, String text, double size, double x, double endX, double y) {}

    private static final class State {
        double[] ctm = {1, 0, 0, 1, 0, 0};
        PdfFont font;
        double size, charSpace, wordSpace, scale = 1, leading, rise;
        boolean fillWhite;
        int renderMode;

        State copy() {
            State s = new State();
            s.ctm = ctm.clone();
            s.font = font;
            s.size = size;
            s.charSpace = charSpace;
            s.wordSpace = wordSpace;
            s.scale = scale;
            s.leading = leading;
            s.rise = rise;
            s.fillWhite = fillWhite;
            s.renderMode = renderMode;
            return s;
        }
    }

    private final Pdf pdf;
    private final Map<Object, PdfFont> fonts = new IdentityHashMap<>();
    private final PdfFont fallback = new PdfFont();
    private final List<Line> lines = new ArrayList<>();
    private final List<PdfFont.Glyph> glyphs = new ArrayList<>();
    private final Deque<State> stack = new ArrayDeque<>();
    private State g = new State();
    private double[] tm = identity(), tlm = identity();
    private long operators, undecodable;
    private int page;
    private int whiteTextCount, tinyTextCount, invisibleTextCount, offPageCount;
    private int whiteFirstPage = -1, tinyFirstPage = -1, invisibleFirstPage = -1, offPageFirstPage = -1;

    private StringBuilder cur;           // the line being built
    private double curX, curY, curSize, endX;

    private PdfText(Pdf pdf) { this.pdf = pdf; }

    static String markdown(Pdf pdf, List<String> notes) throws Converter.Unsupported {
        PdfText t = new PdfText(pdf);
        List<Pdf.Page> pages = pdf.pages();
        int blank = 0;
        for (int i = 0; i < pages.size(); i++) {
            t.page = i;
            t.g = new State();
            t.stack.clear();
            int before = t.lines.size();
            t.run(pdf.contents(pages.get(i)), pages.get(i).resources(), 0);
            t.finishLine();
            if (t.lines.size() == before) blank++;
        }
        if (pages.size() >= Pdf.MAX_PAGES) notes.add("only the first " + Pdf.MAX_PAGES + " pages were read");
        if (blank > 0 && blank < pages.size())
            notes.add(blank + " of " + pages.size() + " pages had no text, probably scanned images (would need OCR)");
        if (t.undecodable > 0) notes.add(t.undecodable + " characters could not be read: a font in this PDF has no character map");
        if (t.whiteTextCount > 0) notes.add("Hidden-text warning: white-on-white text detected on page " + (t.whiteFirstPage + 1) + " (" + t.whiteTextCount + " run(s))");
        if (t.tinyTextCount > 0) notes.add("Hidden-text warning: sub-2pt micro-text detected on page " + (t.tinyFirstPage + 1) + " (" + t.tinyTextCount + " run(s))");
        if (t.invisibleTextCount > 0) notes.add("Hidden-text warning: invisible render-mode text (Tr=3) on page " + (t.invisibleFirstPage + 1) + " (" + t.invisibleTextCount + " run(s))");
        if (t.offPageCount > 0) notes.add("Hidden-text warning: off-page text detected on page " + (t.offPageFirstPage + 1) + " (" + t.offPageCount + " run(s))");
        return assemble(t.lines);
    }

    // ---- running a content stream ----

    private void run(byte[] content, Map<?, ?> resources, int depth) throws Converter.Unsupported {
        Pdf.Lexer lx = new Pdf.Lexer(content, 0, content.length, false);
        List<Object> operands = new ArrayList<>();
        while (true) {
            int before = lx.pos;
            Object t;
            try {
                t = lx.next();
            } catch (Pdf.Malformed e) {
                lx.pos = Math.max(before + 1, lx.pos);
                operands.clear();
                continue;
            }
            if (t == Pdf.EOF) return;
            if (!(t instanceof Pdf.Keyword k)) {
                if (operands.size() < 64) operands.add(t);
                continue;
            }
            if (++operators > MAX_OPERATORS) throw new Converter.Unsupported("a PDF too complex to read (over 50 million drawing steps)");
            if (k.value().equals("BI")) lx.skipInlineImage();
            else operator(k.value(), operands, resources, depth);
            operands.clear();
        }
    }

    private void operator(String op, List<Object> o, Map<?, ?> resources, int depth) throws Converter.Unsupported {
        switch (op) {
            case "q" -> { if (stack.size() < 256) stack.push(g.copy()); }
            case "Q" -> { if (!stack.isEmpty()) g = stack.pop(); }
            case "cm" -> { if (o.size() >= 6) g.ctm = mul(matrix(o), g.ctm); }
            case "BT" -> { tm = identity(); tlm = identity(); }
            case "Tf" -> {
                if (o.size() >= 2) {
                    g.font = font(resources, o.get(o.size() - 2));
                    g.size = num(o, o.size() - 1);
                }
            }
            case "Tc" -> g.charSpace = num(o, 0);
            case "Tw" -> g.wordSpace = num(o, 0);
            case "Tz" -> g.scale = num(o, 0) / 100;
            case "TL" -> g.leading = num(o, 0);
            case "Ts" -> g.rise = num(o, 0);
            case "Tr" -> g.renderMode = (int) Math.round(num(o, 0));
            case "g" -> g.fillWhite = num(o, 0) >= 0.97;
            case "rg" -> g.fillWhite = o.size() >= 3 && num(o, o.size() - 3) >= 0.97
                    && num(o, o.size() - 2) >= 0.97 && num(o, o.size() - 1) >= 0.97;
            case "k" -> g.fillWhite = o.size() >= 4 && num(o, o.size() - 4) <= 0.03
                    && num(o, o.size() - 3) <= 0.03 && num(o, o.size() - 2) <= 0.03 && num(o, o.size() - 1) <= 0.03;
            case "Td" -> moveLine(num(o, 0), num(o, 1));
            case "TD" -> { g.leading = -num(o, 1); moveLine(num(o, 0), num(o, 1)); }
            case "Tm" -> { if (o.size() >= 6) { tlm = matrix(o); tm = tlm.clone(); } }
            case "T*" -> moveLine(0, -g.leading);
            case "Tj" -> { if (!o.isEmpty() && o.get(o.size() - 1) instanceof Pdf.Str s) show(s.bytes()); }
            case "'" -> { moveLine(0, -g.leading); if (!o.isEmpty() && o.get(o.size() - 1) instanceof Pdf.Str s) show(s.bytes()); }
            case "\"" -> {
                if (o.size() >= 3) { g.wordSpace = num(o, 0); g.charSpace = num(o, 1); }
                moveLine(0, -g.leading);
                if (!o.isEmpty() && o.get(o.size() - 1) instanceof Pdf.Str s) show(s.bytes());
            }
            case "TJ" -> {
                if (o.isEmpty() || !(o.get(o.size() - 1) instanceof List<?> parts)) break;
                for (Object part : parts) {
                    if (part instanceof Pdf.Str s) show(s.bytes());
                    else if (part instanceof Long || part instanceof Double) {
                        double n = ((Number) part).doubleValue();
                        if (Double.isFinite(n)) tm = mul(new double[] {1, 0, 0, 1, -n / 1000 * g.size * g.scale, 0}, tm);
                    }
                }
            }
            case "Do" -> {
                if (o.isEmpty() || !(o.get(o.size() - 1) instanceof Pdf.Name name) || depth >= 8) break;
                Object x = pdf.resolve(pdf.dict(resources.get("XObject")).get(name.value()));
                if (!(x instanceof Pdf.Stream form) || !Pdf.isName(form.dict().get("Subtype"), "Form")) break;
                byte[] data = pdf.decode(form);
                if (data == null) break;
                State saved = g.copy();
                double[] savedTm = tm, savedTlm = tlm;
                List<?> m = pdf.array(form.dict().get("Matrix"));
                if (m.size() == 6) g.ctm = mul(matrix(new ArrayList<>(m)), g.ctm);
                Object res = form.dict().get("Resources");
                run(data, res != null ? pdf.dict(res) : resources, depth + 1);
                g = saved;
                tm = savedTm;
                tlm = savedTlm;
            }
            default -> { }
        }
    }

    private PdfFont font(Map<?, ?> resources, Object nameObject) throws Converter.Unsupported {
        if (!(nameObject instanceof Pdf.Name name)) return fallback;
        Object f = pdf.resolve(pdf.dict(resources.get("Font")).get(name.value()));
        if (!(f instanceof Map<?, ?> dict)) return fallback;
        PdfFont known = fonts.get(f);
        if (known == null) {
            known = new PdfFont(pdf, dict);
            fonts.put(f, known);
        }
        return known;
    }

    private void moveLine(double tx, double ty) {
        tlm = mul(new double[] {1, 0, 0, 1, tx, ty}, tlm);
        tm = tlm.clone();
    }

    private void show(byte[] bytes) {
        PdfFont font = g.font == null ? fallback : g.font;
        font.decode(bytes, glyphs);
        double[] m = mul(tm, g.ctm);
        double x = g.rise * m[2] + m[4], y = g.rise * m[3] + m[5];
        double size = Math.abs(g.size) * Math.hypot(m[2], m[3]);
        boolean hasVisibleChar = false;
        for (PdfFont.Glyph glyph : glyphs) {
            if (glyph.text() != null && !glyph.text().isBlank()) { hasVisibleChar = true; break; }
        }
        if (hasVisibleChar) {
            if (g.fillWhite) { whiteTextCount++; if (whiteFirstPage < 0) whiteFirstPage = page; }
            if (size > 0 && size < 2.0) { tinyTextCount++; if (tinyFirstPage < 0) tinyFirstPage = page; }
            if (g.renderMode == 3) { invisibleTextCount++; if (invisibleFirstPage < 0) invisibleFirstPage = page; }
            if (x < -100 || y < -100 || x > 5000 || y > 5000) { offPageCount++; if (offPageFirstPage < 0) offPageFirstPage = page; }
        }
        place(x, y, size > 0 && Double.isFinite(size) ? size : 1);
        for (PdfFont.Glyph glyph : glyphs) {
            if (glyph.text() != null) {
                for (int i = 0; i < glyph.text().length(); i++) {
                    char c = glyph.text().charAt(i);
                    cur.append(c == '\n' || c == '\r' || c == '\t' ? ' ' : c);
                }
            } else if (!font.decodable()) undecodable++;
            double tx = (glyph.width() / 1000 * g.size + g.charSpace + (glyph.space() ? g.wordSpace : 0)) * g.scale;
            tm = mul(new double[] {1, 0, 0, 1, tx, 0}, tm);
        }
        m = mul(tm, g.ctm);
        endX = g.rise * m[2] + m[4];
    }

    /** Decides whether text drawn at (x, y) continues the current line, and with or without a space. */
    private void place(double x, double y, double size) {
        if (cur != null) {
            double ref = Math.max(size, curSize);
            if (Math.abs(y - curY) <= ref * 0.45) {
                double gap = x - endX;
                boolean spaced = cur.length() > 0 && cur.charAt(cur.length() - 1) == ' ';
                if (!spaced && (gap > size * 0.17 || gap < -ref * 1.5)) cur.append(' ');
                curSize = Math.max(curSize, size);
                return;
            }
            finishLine();
        }
        cur = new StringBuilder();
        curX = x;
        curY = y;
        curSize = size;
        endX = x;
    }

    private void finishLine() {
        if (cur != null) {
            String text = cur.toString().strip();
            if (!text.isEmpty()) lines.add(new Line(page, text, curSize, curX, endX, curY));
        }
        cur = null;
    }

    // ---- matrices: [a b c d e f], row-vector convention, as in the PDF specification ----

    private static double[] identity() { return new double[] {1, 0, 0, 1, 0, 0}; }

    static double[] mul(double[] a, double[] b) {
        return new double[] {
            a[0] * b[0] + a[1] * b[2], a[0] * b[1] + a[1] * b[3],
            a[2] * b[0] + a[3] * b[2], a[2] * b[1] + a[3] * b[3],
            a[4] * b[0] + a[5] * b[2] + b[4], a[4] * b[1] + a[5] * b[3] + b[5]};
    }

    private static double[] matrix(List<?> o) {
        double[] m = new double[6];
        for (int i = 0; i < 6; i++) m[i] = num(o, o.size() - 6 + i);
        return m;
    }

    private static double num(List<?> o, int i) {
        if (i < 0 || i >= o.size()) return 0;
        Object v = o.get(i);
        double d = v instanceof Long l ? l : v instanceof Double x ? x : 0;
        return Double.isFinite(d) ? d : 0;
    }

    // ---- lines to Markdown ----

    private static final Pattern BULLET = Pattern.compile("^(?:[\u2022\u25e6\u25aa\u2023\u25cf\u25cb\u25a0\u25a1\u2043\u00b7\uf0b7]|[-*\u2013](?=\\s))\\s*");
    private static final Pattern PAGE_NUMBER = Pattern.compile("(?i)^(?:page\\s*)?[0-9ivxlc]{1,6}(?:\\s*(?:/|of)\\s*\\d{1,5})?$");
    private static final Pattern SENTENCE_END = Pattern.compile("[.!?:;\"\u201d)\\]]$");

    static String assemble(List<Line> all) {
        List<Line> lines = withoutFurniture(all);
        if (lines.isEmpty()) return "";
        double body = bodySize(lines), pitch = linePitch(lines, body);
        Map<Integer, Double> right = new HashMap<>(), left = new HashMap<>();
        for (Line l : lines) {
            right.merge(l.page(), l.endX(), Math::max);
            left.merge(l.page(), l.x(), Math::min);
        }

        StringBuilder out = new StringBuilder();
        Line prev = null;
        boolean prevHeading = false, inList = false;             // inList: the last line belongs to a list item
        for (Line line : lines) {
            String text = line.text();
            Matcher bullet = BULLET.matcher(text);
            boolean item = bullet.find() && bullet.end() < text.length();
            if (item) text = "- " + text.substring(bullet.end());
            boolean heading = !item && line.size() >= body * 1.12 && text.length() <= 150;

            String join;
            if (prev == null) join = "";
            else if (heading != prevHeading || (heading && Math.abs(line.size() - prev.size()) > 0.5)) join = "\n\n";
            else if (line.page() != prev.page()) join = continues(prev.text(), text) && !item ? " " : "\n\n";
            else {
                double gap = prev.y() - line.y(), ref = Math.max(prev.size(), line.size());
                boolean bigGap = gap < -ref * 0.5 || gap > Math.max(pitch * 1.35, ref * 1.1);
                boolean sizeChange = Math.abs(prev.size() - line.size()) > 0.15 * ref;
                boolean ended = SENTENCE_END.matcher(prev.text()).find();
                boolean shortLast = ended && prev.endX() < right.get(prev.page()) - 4 * ref;
                boolean indented = ended && line.x() - left.get(line.page()) > 0.8 * ref && prev.x() - left.get(prev.page()) < 0.4 * ref;
                if (item && inList && !bigGap && !sizeChange) join = "\n";       // the next item of the same list
                else if (bigGap || sizeChange || (!heading && (shortLast || indented))) join = "\n\n";
                else if (item) join = "\n";
                else join = " ";
            }
            if (heading && !join.equals(" ")) text = "#".repeat(line.size() >= body * 1.6 ? 1 : 2) + " " + text;
            if (join.equals(" ") && out.length() >= 2 && out.charAt(out.length() - 1) == '-'
                    && Character.isLetter(out.charAt(out.length() - 2)) && !text.isEmpty() && Character.isLowerCase(text.charAt(0))) {
                out.setLength(out.length() - 1);              // a word hyphenated across lines: "moun-" + "tains"
                join = "";
            }
            out.append(join).append(text);
            prev = line;
            prevHeading = heading;
            inList = item || (inList && join.equals(" ")) || (inList && join.isEmpty());
        }
        return out.toString();
    }

    private static boolean continues(String previous, String next) {
        return !SENTENCE_END.matcher(previous).find() && !next.isEmpty() && Character.isLowerCase(next.charAt(0));
    }

    /** Drops page numbers, and running headers or footers that repeat at the top or bottom of many pages. */
    private static List<Line> withoutFurniture(List<Line> lines) {
        Map<Integer, int[]> ends = new HashMap<>();                       // page -> {first index, last index}
        for (int i = 0; i < lines.size(); i++) {
            int index = i;
            ends.merge(lines.get(i).page(), new int[] {i, i}, (a, b) -> new int[] {a[0], index});
        }
        Map<String, Integer> repeats = new HashMap<>();
        for (int[] e : ends.values()) {
            repeats.merge(furnitureKey(lines.get(e[0]).text()), 1, Integer::sum);
            if (e[1] != e[0]) repeats.merge(furnitureKey(lines.get(e[1]).text()), 1, Integer::sum);
        }
        int pages = ends.size();
        List<Line> out = new ArrayList<>();
        for (int i = 0; i < lines.size(); i++) {
            Line l = lines.get(i);
            int[] e = ends.get(l.page());
            boolean edge = i == e[0] || i == e[1];
            boolean furniture = edge && (PAGE_NUMBER.matcher(l.text().strip()).matches()
                    || (pages >= 3 && repeats.getOrDefault(furnitureKey(l.text()), 0) >= Math.max(3, (pages + 1) / 2)));
            if (!furniture) out.add(l);
        }
        return out;
    }

    private static String furnitureKey(String text) {
        return text.replaceAll("\\d+", "#").strip().toLowerCase(Locale.ROOT);
    }

    /** The most common font size, weighted by how much text is set in it. */
    private static double bodySize(List<Line> lines) {
        Map<Long, Integer> weight = new HashMap<>();
        for (Line l : lines) weight.merge(Math.round(l.size() * 2), l.text().length(), Integer::sum);
        long best = 0;
        int most = -1;
        for (Map.Entry<Long, Integer> e : weight.entrySet()) if (e.getValue() > most) { most = e.getValue(); best = e.getKey(); }
        return best / 2.0;
    }

    /**
     * The usual distance between consecutive lines of body text: the lower quartile of the gaps,
     * since lines within paragraphs outnumber the breaks between them, except in very short texts.
     */
    private static double linePitch(List<Line> lines, double body) {
        List<Double> gaps = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            Line a = lines.get(i - 1), b = lines.get(i);
            double gap = a.y() - b.y();
            if (a.page() == b.page() && Math.abs(a.size() - body) < 0.6 && Math.abs(b.size() - body) < 0.6 && gap > 0 && gap < body * 3) gaps.add(gap);
        }
        if (gaps.isEmpty()) return body * 1.2;
        gaps.sort(null);
        return gaps.get(gaps.size() / 4);
    }
}
