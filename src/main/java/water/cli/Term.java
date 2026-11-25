package water.cli;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Zero-dependency terminal primitives. The voice is a calm one: default text for what matters,
 * one grey for everything secondary, one water-blue accent, and green / amber / red only for
 * verdicts. Actions are {@code ⏺ Title  detail}, results hang under them on {@code ⎿}, and the
 * few boxes there are have rounded corners. True colour when the terminal says it has it
 * ({@code COLORTERM=truecolor}, as Ghostty, iTerm2 and WezTerm do), 256 colours otherwise, and
 * plain text when piped or when {@code NO_COLOR} is set.
 *
 * <p>The block numerals, bar spectrum and meters below are kept for the {@code /dash} view.
 */
public final class Term {

    private static final char[] BLOCKS = {' ', '\u2581', '\u2582', '\u2583', '\u2584', '\u2585', '\u2586', '\u2587', '\u2588'};

    private final PrintStream out;
    private final boolean color;
    private final boolean truecolor;

    public Term(PrintStream out, boolean color) {
        this.out = out;
        this.color = color;
        String ct = System.getenv("COLORTERM");
        this.truecolor = ct != null && (ct.contains("truecolor") || ct.contains("24bit"));
    }

    public static boolean supportsColor(PrintStream stream) {
        if (System.getenv("NO_COLOR") != null) return false;
        if ((stream == System.out || stream == System.err) && "1".equals(System.getenv("FORCE_COLOR"))) return true;
        String term = System.getenv("TERM");
        if ("dumb".equalsIgnoreCase(term)) return false;
        return (stream == System.out || stream == System.err) && System.console() != null;
    }

    public boolean color() { return color; }

    public String ansi(String code, String s) { return color ? "\u001B[" + code + "m" + s + "\u001B[0m" : s; }

    /** A colour as 24-bit RGB when the terminal has it, else the nearest of the 256. */
    private String rgb(int fallback256, int r, int g, int b, String s) {
        return ansi(truecolor ? "38;2;" + r + ";" + g + ";" + b : "38;5;" + fallback256, s);
    }

    public String bold(String s) { return ansi("1", s); }
    public String dim(String s) { return rgb(245, 139, 144, 153, s); }          // everything secondary
    public String border(String s) { return rgb(239, 74, 79, 88, s); }          // box edges, guides
    public String activeBorder(String s) { return accent(s); }
    public String accent(String s) { return rgb(111, 122, 184, 255, s); }       // water: the one accent
    public String cyan(String s) { return rgb(153, 178, 210, 245, s); }         // names of things: files, commands
    public String ice(String s) { return rgb(255, 236, 239, 244, s); }          // emphasised plain text
    public String lavender(String s) { return dim(s); }                         // labels read as secondary
    public String green(String s) { return rgb(114, 127, 199, 154, s); }        // verdict: fine
    public String yellow(String s) { return rgb(179, 229, 181, 103, s); }       // verdict: look at this
    public String red(String s) { return rgb(167, 229, 120, 109, s); }          // verdict: wrong or held

    public PrintStream out() { return out; }

    /** Prints an action line: {@code ⏺ Title  detail}, the dot coloured by how it went. */
    public void bullet(String dotColor, String title, String detail) {
        String glyph = color ? "\u23FA" : "*";
        String dot = switch (dotColor) {
            case "green" -> green(glyph);
            case "yellow" -> yellow(glyph);
            case "red" -> red(glyph);
            case "cyan", "dim" -> dim(glyph);
            default -> accent(glyph);
        };
        if (detail == null || detail.isEmpty()) out.println(dot + " " + bold(title));
        else out.println(dot + " " + bold(title) + "  " + dim(detail));
    }

    /** A result hanging under the action above it: {@code   ⎿  text}. */
    public void branch(String text) { out.println("  " + dim(color ? "\u23BF" : "|") + "  " + text); }
    public void cont(String text) { out.println("     " + text); }

    /**
     * A rounded box ({@code ╭─╮ │ │ ╰─╯}) whose rows are already styled; {@code width} is the
     * inside width. Used for the welcome card and the prompt, nowhere else.
     */
    public List<String> roundBox(List<String> rows, int width, boolean accentEdge) {
        java.util.function.UnaryOperator<String> e = accentEdge ? this::accent : this::border;
        List<String> lines = new ArrayList<>(rows.size() + 2);
        lines.add(e.apply("\u256D" + "\u2500".repeat(width + 2) + "\u256E"));
        for (String r : rows) {
            String fitted = truncateVisible(r, width);
            lines.add(e.apply("\u2502") + " " + fitted + " ".repeat(Math.max(0, width - visibleLength(fitted))) + " " + e.apply("\u2502"));
        }
        lines.add(e.apply("\u2570" + "\u2500".repeat(width + 2) + "\u256F"));
        return lines;
    }

    /** The terminal's width in columns: $COLUMNS, then {@code stty size}, then 80. Clamped to [40, 200]. */
    public static int width() {
        try {
            String env = System.getenv("COLUMNS");
            if (env != null && !env.isBlank()) return clampWidth(Integer.parseInt(env.strip()));
        } catch (NumberFormatException ignored) { }
        try {
            Process p = new ProcessBuilder("sh", "-c", "stty size < /dev/tty").redirectErrorStream(true).start();
            String o = new String(p.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
            if (p.waitFor() == 0) {
                String[] parts = o.split("\\s+");
                if (parts.length == 2) return clampWidth(Integer.parseInt(parts[1]));
            }
        } catch (Exception ignored) { }
        return 80;
    }

    private static int clampWidth(int w) { return Math.max(40, Math.min(200, w)); }

    /** Renders a crisp sharp-cornered widget panel ({@code ┌─┐}) with active or subtle slate border. */
    public List<String> renderBox(String title, String rightBadge, List<String> rows, int innerWidth, boolean active) {
        int inner = Math.max(20, innerWidth);
        List<String> lines = new ArrayList<>(rows.size() + 2);
        java.util.function.UnaryOperator<String> b = active ? this::activeBorder : this::border;

        String leftHead = (title == null || title.isEmpty()) ? "" : " " + (active ? ice(bold(title)) : bold(title)) + " ";
        String rightHead = (rightBadge == null || rightBadge.isEmpty()) ? "" : " " + rightBadge + " ";
        int fill = Math.max(1, inner - visibleLength(leftHead) - visibleLength(rightHead));
        lines.add(b.apply("\u256D\u2500") + leftHead + b.apply("\u2500".repeat(fill)) + rightHead + b.apply("\u2500\u256E"));

        for (String r : rows) {
            String fitted = truncateVisible(r, inner);
            int pad = Math.max(0, inner - visibleLength(fitted));
            lines.add(b.apply("\u2502") + " " + fitted + " ".repeat(pad) + " " + b.apply("\u2502"));
        }
        lines.add(b.apply("\u2570" + "\u2500".repeat(inner + 2) + "\u256F"));
        return lines;
    }

    public List<String> renderBox(String title, String rightBadge, List<String> rows, int innerWidth) {
        return renderBox(title, rightBadge, rows, innerWidth, false);
    }

    public void card(String title, String rightBadge, List<String> rows, int innerWidth, boolean active) {
        for (String line : renderBox(title, rightBadge, rows, innerWidth, active)) out.println(line);
    }

    public void card(String title, String rightBadge, List<String> rows, int innerWidth) {
        card(title, rightBadge, rows, innerWidth, false);
    }

    /** Tiles two widget panels side-by-side with equal vertical height (pads shorter panel cleanly). */
    public void tile(List<String> leftBox, List<String> rightBox, int gap) {
        int leftW = leftBox.isEmpty() ? 0 : visibleLength(leftBox.get(0));
        int h = Math.max(leftBox.size(), rightBox.size());
        String spacer = " ".repeat(Math.max(1, gap));
        for (int i = 0; i < h; i++) {
            String l = i < leftBox.size() ? leftBox.get(i) : " ".repeat(leftW);
            String r = i < rightBox.size() ? rightBox.get(i) : "";
            out.println(l + spacer + r);
        }
    }

    /** Pads a list of content rows to {@code targetRows} with empty lines so tiled cards align at the bottom. */
    public static List<String> padRows(List<String> rows, int targetRows) {
        List<String> out = new ArrayList<>(Math.max(rows.size(), targetRows));
        out.addAll(rows);
        while (out.size() < targetRows) out.add("");
        return out;
    }

    /** Centers a styled string inside {@code width} visible columns. */
    public String center(String s, int width) {
        int vis = visibleLength(s);
        if (vis >= width) return truncateVisible(s, width);
        int left = (width - vis) / 2;
        return " ".repeat(left) + s;
    }

    /** Renders a {@code cava}-style vertical bar spectrum ({@code height} rows tall) in ice-blue. */
    public List<String> verticalBars(List<Double> values, int height, int barCount) {
        double[] sampled = new double[barCount];
        double max = 0.0;
        if (values != null && !values.isEmpty()) {
            for (int i = 0; i < barCount; i++) {
                int idx = Math.min(values.size() - 1, (int) ((long) i * values.size() / barCount));
                sampled[i] = Math.max(0.0, values.get(idx));
                if (sampled[i] > max) max = sampled[i];
            }
        }
        List<String> rows = new ArrayList<>(height);
        for (int r = height - 1; r >= 0; r--) {
            StringBuilder line = new StringBuilder();
            for (int i = 0; i < barCount; i++) {
                if (i > 0) line.append(' ');
                double norm = max > 0 ? (sampled[i] / max) * height : 0.0;
                double cell = norm - r;
                if (cell >= 1.0) line.append(r >= height - 1 ? ice("\u2588") : cyan("\u2588"));
                else if (cell <= 0.0) line.append(r == 0 ? border("\u2581") : " ");
                else {
                    int lvl = Math.max(1, Math.min(8, (int) Math.round(cell * 8)));
                    line.append(cyan(String.valueOf(BLOCKS[lvl])));
                }
            }
            rows.add(line.toString());
        }
        return rows;
    }

    /** Renders compact 3-line bold block numerals (digits, {@code %}, {@code :}, {@code k}, {@code .}) like the clock widget. */
    public List<String> bigMetric(String text, int width) {
        StringBuilder r0 = new StringBuilder(), r1 = new StringBuilder(), r2 = new StringBuilder();
        for (int i = 0; i < text.length(); i++) {
            if (i > 0) { r0.append(' '); r1.append(' '); r2.append(' '); }
            String[] g = glyph(text.charAt(i));
            r0.append(g[0]); r1.append(g[1]); r2.append(g[2]);
        }
        return List.of(
                center(ice(bold(r0.toString())), width),
                center(cyan(bold(r1.toString())), width),
                center(lavender(r2.toString()), width));
    }

    private static String[] glyph(char c) {
        return switch (c) {
            case '0' -> new String[] {"\u2588\u2580\u2588", "\u2588 \u2588", "\u2580\u2580\u2580"};
            case '1' -> new String[] {"\u2580\u2588 ", " \u2588 ", "\u2580\u2580\u2580"};
            case '2' -> new String[] {"\u2580\u2580\u2588", "\u2588\u2580\u2580", "\u2580\u2580\u2580"};
            case '3' -> new String[] {"\u2580\u2580\u2588", " \u2580\u2588", "\u2580\u2580\u2580"};
            case '4' -> new String[] {"\u2588 \u2588", "\u2580\u2580\u2588", "  \u2580"};
            case '5' -> new String[] {"\u2588\u2580\u2580", "\u2580\u2580\u2588", "\u2580\u2580\u2580"};
            case '6' -> new String[] {"\u2588\u2580\u2580", "\u2588\u2580\u2588", "\u2580\u2580\u2580"};
            case '7' -> new String[] {"\u2580\u2580\u2588", "  \u2588", "  \u2580"};
            case '8' -> new String[] {"\u2588\u2580\u2588", "\u2588\u2580\u2588", "\u2580\u2580\u2580"};
            case '9' -> new String[] {"\u2588\u2580\u2588", "\u2580\u2580\u2588", "\u2580\u2580\u2580"};
            case '%' -> new String[] {"\u2580 \u2571", " \u2571 ", "\u2571 \u2584"};
            case ':' -> new String[] {" ", "\u25AA", "\u25AA"};
            case '.' -> new String[] {" ", " ", "\u2584"};
            case 'k' -> new String[] {"\u2588 \u2584", "\u2588\u2580 ", "\u2580 \u2580"};
            default  -> new String[] {"   ", "   ", "   "};
        };
    }

    /** Crisp 6-swatch Nordic color bar (matching the bottom of the {@code fastfetch} widget). */
    public String paletteBar() {
        if (!color) return "\u2588\u2588\u2588\u2588\u2588\u2588";
        return ansi("38;5;239", "\u2588\u2588") + ansi("38;5;67", "\u2588\u2588")
                + ansi("38;5;75", "\u2588\u2588") + ansi("38;5;111", "\u2588\u2588")
                + ansi("38;5;153", "\u2588\u2588") + ansi("38;5;195", "\u2588\u2588");
    }

    /** Subtle 7-line Nordic ASCII water ripple / droplet emblem for the fastfetch-style hero panel. */
    public List<String> waterArt() {
        return List.of(
                dim("      .::.      "),
                lavender("    .:/++\\:.    "),
                cyan("   :/++++++\\:   "),
                accent("  :+++\u224B\u224B\u224B\u224B+++:  "),
                ice("  :++\u224B\u224B\u224B\u224B\u224B\u224B++:  "),
                cyan("   '\\++++++/'   "),
                dim("     '::::'     "));
    }

    /** Sleek thin-line gauge widget: {@code ━━━━━━━━╸───────}. */
    public String meter(double ratio, int width) {
        double clamped = Math.max(0.0, Math.min(1.0, ratio));
        int filled = (int) Math.round(clamped * width);
        if (filled <= 0) return border("\u2500".repeat(width));
        if (filled >= width) return cyan("\u2501".repeat(width));
        return cyan("\u2501".repeat(filled - 1) + "\u2578") + border("\u2500".repeat(width - filled));
    }

    /** Multi-source proportional bar using cool Nordic shades. */
    public String multiBar(List<Long> weights, int width) {
        long total = 0;
        for (long w : weights) total += Math.max(0, w);
        if (total == 0 || width <= 0) return border("\u2500".repeat(Math.max(1, width)));
        String[] palette = {"38;5;75", "38;5;111", "38;5;153", "38;5;108", "38;5;110", "38;5;67"};
        StringBuilder sb = new StringBuilder();
        int used = 0;
        for (int i = 0; i < weights.size(); i++) {
            int seg = i == weights.size() - 1
                    ? Math.max(0, width - used)
                    : Math.max(1, (int) Math.round((double) weights.get(i) / total * width));
            if (used + seg > width) seg = Math.max(0, width - used);
            if (seg > 0) {
                sb.append(ansi(palette[i % palette.length], "\u2501".repeat(seg)));
                used += seg;
            }
        }
        if (used < width) sb.append(border("\u2500".repeat(width - used)));
        return sb.toString();
    }

    /** Truncates a possibly ANSI-styled string to at most {@code maxVisible} visible columns. */
    public String truncateVisible(String s, int maxVisible) {
        if (visibleLength(s) <= maxVisible) return s;
        StringBuilder sb = new StringBuilder();
        int vis = 0;
        boolean esc = false;
        boolean sawAnsi = false;
        int limit = Math.max(1, maxVisible - 1);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u001B') { esc = true; sawAnsi = true; sb.append(c); continue; }
            if (esc) { sb.append(c); if (c == 'm') esc = false; continue; }
            if (vis >= limit) break;
            sb.append(c);
            vis++;
        }
        sb.append('\u2026');
        if (sawAnsi && color) sb.append("\u001B[0m");
        return sb.toString();
    }

    /** Strips ANSI escape codes to measure visible column width. */
    public static int visibleLength(String s) {
        int len = 0;
        boolean esc = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\u001B') { esc = true; continue; }
            if (esc) { if (c == 'm') esc = false; continue; }
            len++;
        }
        return len;
    }
}
