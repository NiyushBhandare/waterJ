package water.bench;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Zero-dependency SVG chart generator for {@link Bench} scaling curves and {@link EvalHarness}
 * Pareto comparisons. Every number plotted comes directly from measured runs on this machine.
 */
public final class SvgCharts {

    private SvgCharts() {}

    public static void main(String[] args) throws IOException {
        Path benchMd = args.length > 0 ? Path.of(args[0]) : Path.of("results/bench.md");
        Path outDir = args.length > 1 ? Path.of(args[1]) : Path.of("results");
        writeBenchCharts(benchMd, outDir);
    }

    /** Generates a Tokens vs Multi-Hop Recall Pareto SVG chart from {@link EvalHarness} rows. */
    public static void writeEvalPareto(Path file, List<EvalHarness.StrategyRow> rows) throws IOException {
        int w = 720, h = 400;
        int ml = 72, mr = 36, mt = 56, mb = 64;
        int pw = w - ml - mr, ph = h - mt - mb;
        double maxTok = rows.stream().mapToDouble(EvalHarness.StrategyRow::avgTokens).max().orElse(1000) * 1.1;

        StringBuilder svg = startSvg(w, h, "Context Strategy Pareto: Tokens vs Evidence Recall",
                "Measured on 14-doc multi-hop benchmark vault (seed 493) — lower tokens & higher recall is better");
        drawGrid(svg, ml, mt, pw, ph, maxTok, 100.0, "Average tokens sent", "Fact recall (%)");

        String[] colors = {"#94a3b8", "#f59e0b", "#38bdf8", "#818cf8", "#0ea5e9", "#0284c7", "#10b981"};
        for (int i = 0; i < rows.size(); i++) {
            EvalHarness.StrategyRow r = rows.get(i);
            double x = ml + (r.avgTokens() / maxTok) * pw;
            double y = mt + ph - r.factRecall() * ph;
            String color = colors[i % colors.length];
            svg.append(String.format(Locale.ROOT,
                    "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"6.5\" fill=\"%s\" stroke=\"#0f172a\" stroke-width=\"1.5\"/>\n",
                    x, y, color));
            double lx = x + (x > w - 210 ? -10 : 10);
            String anchor = x > w - 210 ? "end" : "start";
            double ly = y + (i % 2 == 0 ? -10 : 16);
            svg.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"%s\" font-size=\"11\" fill=\"#e2e8f0\">%s (%.0ft, %.0f%%)</text>\n",
                    lx, Math.max(mt + 12, Math.min(mt + ph - 4, ly)), anchor,
                    esc(r.name()), r.avgTokens(), r.factRecall() * 100));
        }
        svg.append("</svg>\n");
        Files.writeString(file, svg.toString(), StandardCharsets.UTF_8);
    }

    /** Parses the CSV block from {@code results/bench.md} and writes scaling bar/line SVG charts. */
    public static void writeBenchCharts(Path benchMd, Path outDir) throws IOException {
        if (!Files.isRegularFile(benchMd)) return;
        List<String> lines = Files.readAllLines(benchMd, StandardCharsets.UTF_8);
        boolean inCsv = false;
        // experiment -> method -> (n -> median_ms)
        Map<String, Map<String, Map<Long, Double>>> data = new LinkedHashMap<>();
        for (String line : lines) {
            if (line.equals("experiment,input,n,method,median_ms")) { inCsv = true; continue; }
            if (!inCsv || line.isBlank()) continue;
            String[] p = line.split(",");
            if (p.length < 5) continue;
            String exp = p[0] + ":" + p[1];
            long n = Long.parseLong(p[2]);
            String method = p[3];
            double ms = Double.parseDouble(p[4]);
            data.computeIfAbsent(exp, k -> new LinkedHashMap<>())
                    .computeIfAbsent(method, k -> new LinkedHashMap<>())
                    .put(n, ms);
        }
        Files.createDirectories(outDir);
        writeSeriesChart(outDir.resolve("scaling-search.svg"),
                "Phrase Search: Suffix Array vs KMP Scan (200 queries)",
                "Median ms (lower is better)", data.get("search:random-4"));
        writeSeriesChart(outDir.resolve("scaling-minhash.svg"),
                "Near-Duplicate Detection: MinHash LSH vs All-Pairs O(P²)",
                "Median ms (lower is better)", data.get("minhash:near-dups"));
        writeSeriesChart(outDir.resolve("scaling-sa.svg"),
                "Suffix Array Build: Prefix Doubling vs Naive Sort (random-26)",
                "Median ms (lower is better)", data.get("sa:random-26"));
    }

    private static void writeSeriesChart(Path file, String title, String subtitle,
                                         Map<String, Map<Long, Double>> series) throws IOException {
        if (series == null || series.isEmpty()) return;
        int w = 720, h = 380;
        int ml = 76, mr = 36, mt = 58, mb = 64;
        int pw = w - ml - mr, ph = h - mt - mb;

        List<Long> xs = series.values().stream().flatMap(m -> m.keySet().stream()).distinct().sorted().toList();
        double maxY = series.values().stream().flatMap(m -> m.values().stream()).mapToDouble(Double::doubleValue).max().orElse(1.0) * 1.15;
        if (maxY <= 0) maxY = 1.0;

        StringBuilder svg = startSvg(w, h, title, subtitle);
        drawGrid(svg, ml, mt, pw, ph, xs.isEmpty() ? 1 : xs.get(xs.size() - 1), maxY, "Input size (n)", "Median time (ms)");

        String[] colors = {"#38bdf8", "#f97316", "#10b981", "#a78bfa"};
        int sIdx = 0;
        for (Map.Entry<String, Map<Long, Double>> e : series.entrySet()) {
            String color = colors[sIdx % colors.length];
            StringBuilder poly = new StringBuilder();
            for (int i = 0; i < xs.size(); i++) {
                Long n = xs.get(i);
                Double ms = e.getValue().get(n);
                if (ms == null) continue;
                double x = xs.size() == 1 ? ml + pw / 2.0 : ml + (double) i / (xs.size() - 1) * pw;
                double y = mt + ph - (ms / maxY) * ph;
                if (poly.length() > 0) poly.append(' ');
                poly.append(String.format(Locale.ROOT, "%.1f,%.1f", x, y));
                svg.append(String.format(Locale.ROOT,
                        "<circle cx=\"%.1f\" cy=\"%.1f\" r=\"4.5\" fill=\"%s\"/>\n"
                        + "<text x=\"%.1f\" y=\"%.1f\" text-anchor=\"middle\" font-size=\"10\" fill=\"#cbd5e1\">%.1f</text>\n",
                        x, y, color, x, Math.max(mt + 12, y - 9), ms));
            }
            svg.append(String.format(Locale.ROOT,
                    "<polyline fill=\"none\" stroke=\"%s\" stroke-width=\"2.5\" points=\"%s\"/>\n", color, poly));
            // Legend pill at top-right
            double lx = w - mr - 170;
            double ly = mt + 14 + sIdx * 18;
            svg.append(String.format(Locale.ROOT,
                    "<rect x=\"%.1f\" y=\"%.1f\" width=\"10\" height=\"10\" rx=\"2\" fill=\"%s\"/>\n"
                    + "<text x=\"%.1f\" y=\"%.1f\" font-size=\"11\" fill=\"#e2e8f0\">%s</text>\n",
                    lx, ly - 9, color, lx + 15, ly, esc(e.getKey())));
            sIdx++;
        }
        // X-axis tick labels at actual plotted positions
        for (int i = 0; i < xs.size(); i++) {
            double x = xs.size() == 1 ? ml + pw / 2.0 : ml + (double) i / (xs.size() - 1) * pw;
            svg.append(String.format(Locale.ROOT,
                    "<text x=\"%.1f\" y=\"%d\" text-anchor=\"middle\" font-size=\"11\" fill=\"#94a3b8\">%,d</text>\n",
                    x, mt + ph + 20, xs.get(i)));
        }
        svg.append("</svg>\n");
        Files.writeString(file, svg.toString(), StandardCharsets.UTF_8);
    }

    private static StringBuilder startSvg(int w, int h, String title, String subtitle) {
        StringBuilder svg = new StringBuilder(2048);
        svg.append(String.format(Locale.ROOT,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %d %d\" font-family=\"ui-monospace, SFMono-Regular, Menlo, monospace\">\n"
                + "<rect width=\"%d\" height=\"%d\" rx=\"8\" fill=\"#0f172a\"/>\n"
                + "<text x=\"24\" y=\"28\" font-size=\"15\" font-weight=\"bold\" fill=\"#f8fafc\">%s</text>\n"
                + "<text x=\"24\" y=\"45\" font-size=\"11\" fill=\"#94a3b8\">%s</text>\n",
                w, h, w, h, esc(title), esc(subtitle)));
        return svg;
    }

    private static void drawGrid(StringBuilder svg, int ml, int mt, int pw, int ph,
                                 double maxX, double maxY, String xLabel, String yLabel) {
        for (int i = 0; i <= 4; i++) {
            double y = mt + ph - (i / 4.0) * ph;
            double val = (i / 4.0) * maxY;
            svg.append(String.format(Locale.ROOT,
                    "<line x1=\"%d\" y1=\"%.1f\" x2=\"%d\" y2=\"%.1f\" stroke=\"#1e293b\" stroke-width=\"1\"/>\n"
                    + "<text x=\"%d\" y=\"%.1f\" text-anchor=\"end\" font-size=\"10\" fill=\"#94a3b8\">%.0f</text>\n",
                    ml, y, ml + pw, y, ml - 8, y + 4, val));
        }
        svg.append(String.format(Locale.ROOT,
                "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#475569\" stroke-width=\"1.2\"/>\n"
                + "<line x1=\"%d\" y1=\"%d\" x2=\"%d\" y2=\"%d\" stroke=\"#475569\" stroke-width=\"1.2\"/>\n"
                + "<text x=\"%d\" y=\"%d\" text-anchor=\"middle\" font-size=\"11\" fill=\"#cbd5e1\">%s</text>\n"
                + "<text x=\"18\" y=\"%d\" text-anchor=\"middle\" font-size=\"11\" fill=\"#cbd5e1\" transform=\"rotate(-90 18 %d)\">%s</text>\n",
                ml, mt, ml, mt + ph, ml, mt + ph, ml + pw, mt + ph,
                ml + pw / 2, mt + ph + 44, esc(xLabel), mt + ph / 2, mt + ph / 2, esc(yLabel)));
    }

    private static String esc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
