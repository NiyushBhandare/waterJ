package water.convert;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Writes Markdown blocks: headings, paragraphs, list items and table rows. Consecutive list items
 * (and table rows) stay together as one block; everything else is separated by a blank line,
 * which is where Water splits paragraphs.
 *
 * <p>{@link Para} and the row stack let tree-shaped formats (DOCX, ODT) nest paragraphs inside
 * table cells or text boxes without losing the text or scrambling the order.
 */
final class Md {

    static final class Para {
        final StringBuilder text = new StringBuilder();
        int heading;        // 1..6, or 0 for none
        boolean item;
    }

    private final StringBuilder out = new StringBuilder();
    private String last;                                       // kind of the last block written
    private final Deque<Para> paras = new ArrayDeque<>();
    private final Deque<List<StringBuilder>> rows = new ArrayDeque<>();

    void heading(int level, String text) { block("h", "#".repeat(Math.max(1, Math.min(6, level))) + " ", text); }

    void paragraph(String text) { block("p", "", text); }

    void item(String text) { block("li", "- ", text); }

    void code(String text) {
        if (text.isBlank()) return;
        if (out.length() > 0) out.append("\n\n");
        out.append(text.strip());
        last = "code";
    }

    void row(List<String> cells) {
        List<String> clean = cells.stream().map(Md::collapse).toList();
        if (clean.stream().allMatch(String::isEmpty)) return;
        boolean first = !"row".equals(last);
        block("row", "| ", String.join(" | ", clean) + " |");
        if (first) out.append("\n|").append(" --- |".repeat(clean.size()));
    }

    /** Ends a run of list items or table rows, so the next one starts a new block. */
    void endGroup() { last = null; }

    // ---- nested paragraphs and table rows, for DOCX and ODT ----

    Para open() {
        Para p = new Para();
        paras.push(p);
        return p;
    }

    Para current() { return paras.peek(); }

    void text(String s) {
        if (!paras.isEmpty()) paras.peek().text.append(s);
    }

    void close() {
        if (paras.isEmpty()) return;
        Para p = paras.pop();
        String t = p.text.toString();
        if (!rows.isEmpty()) appendToCell(t);
        else if (p.heading > 0) heading(p.heading, t);
        else if (p.item) item(t);
        else {
            endGroup();
            paragraph(t);
        }
    }

    void rowStart() { rows.push(new ArrayList<>()); }

    void cellStart() {
        if (!rows.isEmpty()) rows.peek().add(new StringBuilder());
    }

    void rowEnd() {
        if (rows.isEmpty()) return;
        List<StringBuilder> cells = rows.pop();
        if (!rows.isEmpty()) appendToCell(String.join(" ", cells));      // a table inside a table cell
        else row(cells.stream().map(StringBuilder::toString).toList());
    }

    void tableEnd() {
        if (rows.isEmpty()) endGroup();
    }

    private void appendToCell(String t) {
        List<StringBuilder> row = rows.peek();
        if (row.isEmpty()) row.add(new StringBuilder());
        StringBuilder cell = row.get(row.size() - 1);
        String clean = collapse(t);
        if (clean.isEmpty()) return;
        if (cell.length() > 0) cell.append(' ');
        cell.append(clean);
    }

    String text() { return out.toString(); }

    private void block(String kind, String prefix, String text) {
        String clean = collapse(text);
        if (clean.isEmpty()) return;
        boolean together = kind.equals(last) && (kind.equals("li") || kind.equals("row"));
        if (out.length() > 0) out.append(together ? "\n" : "\n\n");
        out.append(prefix).append(clean);
        last = kind;
    }

    /** Runs of spaces and tabs become one space; line breaks stay; the ends are trimmed. */
    static String collapse(String s) {
        StringBuilder b = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                while (b.length() > 0 && b.charAt(b.length() - 1) == ' ') b.setLength(b.length() - 1);
                if (b.length() > 0 && b.charAt(b.length() - 1) != '\n') b.append('\n');
            } else if (Character.isWhitespace(c) || c == '\u00a0') {
                if (b.length() > 0 && b.charAt(b.length() - 1) != ' ' && b.charAt(b.length() - 1) != '\n') b.append(' ');
            } else b.append(c);
        }
        return b.toString().strip();
    }
}
