package water.compile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import water.Workspace;
import water.clean.DriftRadar;
import water.clean.NumericConflict;
import water.clean.Pseudonymizer;
import water.clean.SemanticScorer;
import water.ingest.Tokenizer;
import water.seal.MerkleTree;
import water.seal.Ticket;

/**
 * Strict, deterministic structured output engine ({@code water dossier} / {@code compile_dossier}).
 *
 * <p>Produces a tight, high-signal Evidence Dossier with zero broken equation stubs or table walls:
 * <ol>
 *   <li><b>Verification &amp; Compression Proof</b> (compression %, coverage %, ms, Merkle root, SHA-256).</li>
 *   <li><b>Top Grounded Evidence</b> (substantive passages ranked by relevance — stubs &amp; bibliography noise filtered out).</li>
 *   <li><b>Formal Structural Claims</b> (complete Theorems, Lemmas, Propositions, Decisions, Risks).</li>
 *   <li><b>Key Quantitative Bounds</b> (readable prose-backed figures, percentages, fractions, inequalities).</li>
 *   <li><b>Concept Network &amp; Integrity Audit</b> (clean word themes, NPMI links, cross-file conflicts, secrets, hidden text).</li>
 * </ol>
 */
public final class Dossier {

    public static final int MAX_ANCHORS = 10;
    public static final int MAX_BOUNDS = 10;
    public static final int MAX_EVIDENCE = 8;
    private static final int MAX_ALERTS_SHOWN = 10;

    public record Anchor(String kind, String label, String ref, String summary) {}

    public record Bound(String metric, String ref, String context) {}

    public record Integrity(int exactDuplicates, int mostlyRepeated, int draftConflicts,
                            int numericConflicts, int secretsHeldBack, int secretsSealed,
                            int hiddenWarnings, List<String> alerts) {}

    public record Report(String title, String question, int files, int totalParagraphs,
                         long originalTokens, long compiledTokens, double cutPct,
                         double coveragePct, double ms, String merkleRoot, String contentSha256,
                         List<Workspace.Theme> themes, List<Workspace.RelatedWord> links,
                         List<Anchor> anchors, List<Bound> bounds, Integrity integrity,
                         List<Evidence> evidence) {}

    public record Evidence(int rank, String ref, int tokens, double score, String text) {}

    public record CrossLink(String ref, String topic) {}

    private static final Pattern ANCHOR_PATTERN = Pattern.compile(
            "(?i)^(?:\\s*#{1,4}\\s*)?(?:\\d{1,2}\\.\\d{0,2}\\s+)?"
            + "(Theorem|Lemma|Proposition|Corollary|Definition|Conjecture|Remark|Decision|Requirement|Risk|SLA|Invariant)"
            + "(?:\\s+(\\d{1,3}(?:\\.\\d{1,3}){0,2}|[A-Z](?:\\([ivx]+\\))?|[A-Za-z_][A-Za-z0-9_.']{2,64}))?"
            + "(?:\\s*\\(([^()\\r\\n]{1,65})\\))?"
            + "\\s*[.:\\u2014\\-]\\s+");

    private static final Pattern BIB_ENTRY = Pattern.compile("^\\[[A-Za-z]{2,8}\\d{2,4}[a-z]?\\]\\s+");

    private static final Pattern BOUND_PATTERN = Pattern.compile(
            "(?i)(?<![A-Za-z0-9_\\^\\-\\u2212])"
            + "(?:(?:>=|<=|\\u2265|\\u2264|>|<|at\\s+least|at\\s+most|more\\s+than|less\\s+than)\\s+)?"
            + "(?:\\$\\d{1,9}(?:,\\d{3})*(?:\\.\\d{1,2})?(?:/[a-z]{1,6})?"
            + "|\\d{1,6}(?:\\.\\d{1,4})?\\s*%"
            + "|(?:>=|<=|\\u2265|\\u2264|>|<)\\s*0\\.\\d{2,5}"
            + "|(?<![\\d.])\\b[1-9]\\d?\\s*/\\s*[2-9]\\d?\\b(?![\\d.])"
            + "|\\d{1,9}(?:,\\d{3})*(?:\\.\\d{1,3})?\\s*(?:ms|seconds?|minutes?|hours?|days?|kb|mb|gb|tb|tokens?|req/min|rpm)(?!\\s*\\())");

    private Dossier() {}

    /** Builds a tight, high-signal deterministic dossier from {@code workspace}. */
    public static Report build(Workspace workspace, String question, long budget,
                               ModelProfile profile, boolean semantic, boolean seal,
                               Placement.Mode placement) {
        long t0 = System.nanoTime();
        Workspace.State st = workspace.state();
        ModelProfile prof = profile != null ? profile : ModelProfile.of(ModelProfile.Family.CLAUDE);
        String q = question == null ? "" : question.strip();

        var opts = new Workspace.CompileOptions(budget, 30, 0.5, q, seal, true, false,
                0.65, Optimizer.TopicWeighting.IDF, prof, false);
        var p6 = new Workspace.Phase6Options(semantic, SemanticScorer.DEFAULT_ALPHA, null,
                placement == null ? Placement.Mode.DOCUMENT_ORDER : placement);
        Workspace.CompileV2Report compiled = workspace.compileV2(opts, p6);
        Workspace.CompileReport base = compiled.base();

        List<Workspace.DocInfo> docs = st.docs();

        // Filter out broken equation stubs, mid-sentence fragments, and bare bibliography lines,
        // then rank by relevance score (when focused) so the reader sees the exact answer FIRST.
        List<Workspace.Pick> filtered = new ArrayList<>();
        for (Workspace.Pick p : base.picks()) {
            if (isReadableEvidence(p.text())) filtered.add(p);
        }
        if (filtered.isEmpty()) filtered.addAll(base.picks());
        if (!q.isEmpty()) {
            filtered.sort(Comparator.comparingDouble(Workspace.Pick::score).reversed()
                    .thenComparingInt(Workspace.Pick::doc)
                    .thenComparingInt(Workspace.Pick::paragraph));
        }
        if (filtered.size() > MAX_EVIDENCE) filtered = filtered.subList(0, MAX_EVIDENCE);

        List<Evidence> evidence = new ArrayList<>(filtered.size());
        int sealedTotal = 0;
        long evidenceTokens = 0;
        StringBuilder canonicalBody = new StringBuilder();
        for (int i = 0; i < filtered.size(); i++) {
            Workspace.Pick p = filtered.get(i);
            String name = p.doc() >= 0 && p.doc() < docs.size()
                    ? AnswerCheck.shortName(docs.get(p.doc()).name()) : "document";
            String ref = name + " \u00B6" + (p.paragraph() + 1);
            String txt = p.text();
            if (seal) {
                Pseudonymizer.Sealed s = workspace.sealText(txt, true);
                txt = s.text();
                sealedTotal += s.secretsSealed() + s.personalSealed();
            }
            evidenceTokens += p.tokens();
            evidence.add(new Evidence(i + 1, ref, p.tokens(), p.score(), txt));
            if (canonicalBody.length() > 0) canonicalBody.append("\n\n");
            canonicalBody.append('[').append(ref).append("] ").append(txt);
        }

        // Full unlocked scan for clean anchors, readable bounds, and word-only themes.
        Workspace.CompileReport fullScan = workspace.compile(10_000_000, 30, 0.5, "", false);

        List<Anchor> anchors = new ArrayList<>();
        List<Bound> bounds = new ArrayList<>();
        Set<String> seenAnchorKeys = new LinkedHashSet<>();
        Map<String, Integer> metricCounts = new HashMap<>();

        List<Workspace.Pick> allPicks = fullScan.picks();
        for (int i = 0; i < allPicks.size(); i++) {
            Workspace.Pick p = allPicks.get(i);
            String name = p.doc() >= 0 && p.doc() < docs.size()
                    ? AnswerCheck.shortName(docs.get(p.doc()).name()) : "document";
            String ref = name + " \u00B6" + (p.paragraph() + 1);
            String txt = seal ? workspace.sealText(p.text(), true).text() : p.text();
            if (anchors.size() < MAX_ANCHORS) extractAnchor(ref, txt, anchors, seenAnchorKeys);
            if (bounds.size() < MAX_BOUNDS) extractBounds(ref, txt, bounds, metricCounts);
        }

        List<Workspace.Theme> cleanThemes = computeWordThemes(allPicks, 8);

        Workspace.DriftReport drift = workspace.drift();
        List<NumericConflict.Conflict> numConflicts = workspace.numericConflicts();
        List<String> alerts = new ArrayList<>();
        int crossDocConflicts = 0;
        for (DriftRadar.Pair p : drift.pairs()) {
            if (p.kind() != DriftRadar.Kind.CONFLICT || p.docA() == p.docB()) continue;
            crossDocConflicts++;
            if (alerts.size() < MAX_ALERTS_SHOWN) {
                String nA = p.docA() >= 0 && p.docA() < docs.size() ? AnswerCheck.shortName(docs.get(p.docA()).name()) : "doc";
                String nB = p.docB() >= 0 && p.docB() < docs.size() ? AnswerCheck.shortName(docs.get(p.docB()).name()) : "doc";
                alerts.add("DRAFT CONFLICT: " + nA + " \u00B6" + (p.paraA() + 1) + " vs " + nB + " \u00B6" + (p.paraB() + 1)
                        + " (" + Math.round(p.jaccard() * 100) + "% similar, " + p.changedWords() + " words differ)");
            }
        }
        for (NumericConflict.Conflict c : numConflicts) {
            if (alerts.size() >= MAX_ALERTS_SHOWN) break;
            String u = c.unit() == null || c.unit().isEmpty() ? "" : " " + c.unit();
            alerts.add("NUMERIC CONFLICT [" + c.subject() + "]: "
                    + AnswerCheck.shortName(c.a().docName()) + " = " + c.a().value() + u
                    + " vs " + AnswerCheck.shortName(c.b().docName()) + " = " + c.b().value() + u);
        }
        int hiddenCount = 0;
        for (Workspace.DocInfo d : docs) {
            for (String note : d.notes()) {
                if (note.startsWith("Hidden-text warning")) {
                    hiddenCount++;
                    if (alerts.size() < MAX_ALERTS_SHOWN) {
                        alerts.add("HIDDEN TEXT [" + AnswerCheck.shortName(d.name()) + "]: " + note);
                    }
                }
            }
        }
        for (Workspace.SecretHint s : workspace.secretLocations()) {
            if (alerts.size() >= MAX_ALERTS_SHOWN) break;
            alerts.add("SECRET [" + AnswerCheck.shortName(s.docName()) + ":" + s.line() + "]: " + s.kind()
                    + (seal ? " (pseudonymized in RAM)" : " (held back)"));
        }

        Integrity integrity = new Integrity(base.exactDuplicates(), base.mostlyRepeated(),
                crossDocConflicts, numConflicts.size(), base.heldBack(), sealedTotal,
                hiddenCount, List.copyOf(alerts));

        // Merkle root over the exact emitted evidence passages.
        List<MerkleTree.Leaf> leaves = new ArrayList<>(evidence.size());
        for (Evidence ev : evidence) leaves.add(new MerkleTree.Leaf(ev.ref(), Ticket.sha256(ev.text())));
        MerkleTree tree = MerkleTree.of(leaves);

        long origTok = Math.max(base.tokensOriginal(), st.tokens());
        long compTok = evidenceTokens > 0 ? evidenceTokens : compiled.usedTokens();
        double cutPct = origTok > 0 ? Math.max(0.0, (1.0 - (double) compTok / origTok) * 100.0) : 0.0;
        double covPct = base.totalWeight() > 0 ? Math.min(100.0, (double) base.coveredWeight() * 100.0 / base.totalWeight()) : 0.0;
        String title = docs.size() == 1 ? AnswerCheck.shortName(docs.get(0).name())
                : docs.size() + "-Document Corpus Dossier";
        double ms = Math.round((System.nanoTime() - t0) / 1e4) / 100.0;

        List<Workspace.RelatedWord> cleanLinks = base.related().stream()
                .filter(rw -> isRealWord(rw.word()) && isRealWord(rw.via()))
                .toList();

        return new Report(title, q, docs.size(), st.paragraphs(), origTok, compTok,
                round1(cutPct), round1(covPct), ms, tree.rootHex(),
                Ticket.sha256(Ticket.canonical(canonicalBody.toString())),
                cleanThemes, cleanLinks, List.copyOf(anchors), List.copyOf(bounds),
                integrity, List.copyOf(evidence));
    }

    /** Renders a crisp, clean, scannable Markdown Evidence Dossier (for files, piping, or AI input). */
    public static String renderMarkdown(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append("# WATER DOSSIER — ").append(r.title()).append("\n\n");
        if (!r.question().isEmpty()) {
            sb.append("> **Focus:** ").append(r.question()).append("\n\n");
        }
        sb.append("**Compression:** ").append(r.originalTokens()).append(" words -> **")
                .append(r.compiledTokens()).append(" tokens** (**").append(r.cutPct()).append("% cut**) · ")
                .append(r.ms()).append(" ms · Merkle `").append(r.merkleRoot().substring(0, 16)).append("`\n\n");

        // Put the Answer / Evidence FIRST — readers want signal immediately, with interconnected cross-links.
        List<List<CrossLink>> xlinks = crossLinks(r.evidence());
        sb.append("## Key Evidence (").append(r.evidence().size()).append(" passages, ranked by relevance)\n\n");
        for (int i = 0; i < r.evidence().size(); i++) {
            Evidence ev = r.evidence().get(i);
            sb.append("- **[").append(ev.ref()).append("]** ");
            if (ev.score() > 0) sb.append("_(score ").append(String.format(Locale.ROOT, "%.1f", ev.score())).append(")_ ");
            sb.append(ev.text().replace('\n', ' ').replaceAll("\\s+", " ").strip());
            if (!xlinks.get(i).isEmpty()) {
                sb.append("\n  - *Connected to:* ");
                for (int k = 0; k < xlinks.get(i).size(); k++) {
                    if (k > 0) sb.append(" · ");
                    CrossLink xl = xlinks.get(i).get(k);
                    sb.append("`[").append(xl.ref()).append("]` (`").append(xl.topic()).append("`)");
                }
            }
            sb.append("\n\n");
        }

        if (!r.anchors().isEmpty()) {
            sb.append("## Formal Claims & Theorems (").append(r.anchors().size()).append(")\n\n");
            for (Anchor a : r.anchors()) {
                sb.append("- **").append(a.kind()).append(' ').append(a.label()).append("** `[")
                        .append(a.ref()).append("]` — ").append(a.summary()).append("\n");
            }
            sb.append("\n");
        }

        if (!r.bounds().isEmpty()) {
            sb.append("## Key Quantitative Bounds (").append(r.bounds().size()).append(")\n\n");
            for (Bound b : r.bounds()) {
                sb.append("- **`").append(b.metric()).append("`** `[").append(b.ref()).append("]` — ")
                        .append(b.context()).append("\n");
            }
            sb.append("\n");
        }

        sb.append("## Concepts & Integrity\n\n");
        if (!r.themes().isEmpty()) {
            sb.append("- **Themes:** ");
            for (int i = 0; i < r.themes().size(); i++) {
                if (i > 0) sb.append(" · ");
                sb.append('`').append(r.themes().get(i).word()).append("` (").append(r.themes().get(i).paragraphs()).append(")");
            }
            sb.append("\n");
        }
        if (!r.links().isEmpty()) {
            sb.append("- **Concept links:** ");
            for (int i = 0; i < r.links().size(); i++) {
                if (i > 0) sb.append(" · ");
                Workspace.RelatedWord rw = r.links().get(i);
                sb.append(rw.via()).append(" <-> ").append(rw.word());
            }
            sb.append("\n");
        }
        Integrity ig = r.integrity();
        sb.append("- **Integrity:** ").append(ig.exactDuplicates()).append(" dup stripped · ")
                .append(ig.draftConflicts()).append(" draft conflicts · ")
                .append(ig.numericConflicts()).append(" numeric conflicts · ")
                .append(ig.secretsHeldBack()).append(" secrets held · ")
                .append(ig.hiddenWarnings()).append(" hidden warnings\n");
        for (String a : ig.alerts()) sb.append("  - ").append(a).append("\n");

        if (!r.question().isEmpty()) {
            sb.append("\n---\n")
                    .append(AnswerCheck.ASK_SAFELY_INSTRUCTION).append("\n")
                    .append("Question: ").append(r.question()).append("\n");
        }
        return sb.toString();
    }

    /** Renders the dossier in strict Claude XML tags. */
    public static String renderXml(Report r) {
        StringBuilder sb = new StringBuilder();
        sb.append("<water_dossier title=\"").append(xmlAttr(r.title()))
                .append("\" merkle_root=\"").append(xmlAttr(r.merkleRoot()))
                .append("\" tokens=\"").append(r.compiledTokens())
                .append("\" cut_pct=\"").append(r.cutPct()).append("\">\n");
        sb.append("  <instructions>").append(xmlText(AnswerCheck.ASK_SAFELY_INSTRUCTION)).append("</instructions>\n");
        if (!r.anchors().isEmpty()) {
            sb.append("  <structural_claims count=\"").append(r.anchors().size()).append("\">\n");
            for (Anchor a : r.anchors()) {
                sb.append("    <claim kind=\"").append(xmlAttr(a.kind()))
                        .append("\" label=\"").append(xmlAttr(a.label()))
                        .append("\" ref=\"").append(xmlAttr(a.ref())).append("\">")
                        .append(xmlText(a.summary())).append("</claim>\n");
            }
            sb.append("  </structural_claims>\n");
        }
        if (!r.bounds().isEmpty()) {
            sb.append("  <quantitative_bounds count=\"").append(r.bounds().size()).append("\">\n");
            for (Bound b : r.bounds()) {
                sb.append("    <bound value=\"").append(xmlAttr(b.metric()))
                        .append("\" ref=\"").append(xmlAttr(b.ref())).append("\">")
                        .append(xmlText(b.context())).append("</bound>\n");
            }
            sb.append("  </quantitative_bounds>\n");
        }
        if (!r.integrity().alerts().isEmpty()) {
            sb.append("  <integrity_alerts>\n");
            for (String a : r.integrity().alerts()) {
                sb.append("    <alert>").append(xmlText(a)).append("</alert>\n");
            }
            sb.append("  </integrity_alerts>\n");
        }
        sb.append("  <evidence count=\"").append(r.evidence().size()).append("\">\n");
        for (Evidence ev : r.evidence()) {
            sb.append("    <paragraph ref=\"").append(xmlAttr(ev.ref())).append("\">")
                    .append(xmlText(ev.text())).append("</paragraph>\n");
        }
        sb.append("  </evidence>\n");
        if (!r.question().isEmpty()) {
            sb.append("  <question>").append(xmlText(r.question())).append("</question>\n");
        }
        sb.append("</water_dossier>");
        return sb.toString();
    }

    /** Rejects tiny equation fragments, mid-sentence continuations, and bare bibliography entries. */
    private static boolean isReadableEvidence(String raw) {
        if (raw == null) return false;
        String t = raw.strip();
        if (t.length() < 55) return false;
        if (BIB_ENTRY.matcher(t).find()) return false;
        char first = t.charAt(0);
        if (first == ',' || first == ';' || first == ')' || first == ']' || Character.isLowerCase(first)) {
            return false;
        }
        int alphaWords = 0;
        String[] parts = t.split("\\s+");
        for (String w : parts) {
            if (countLetters(w) >= 3) alphaWords++;
        }
        return alphaWords >= 7;
    }

    private static int countLetters(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) if (Character.isLetter(s.charAt(i))) n++;
        return n;
    }

    private static List<Workspace.Theme> computeWordThemes(List<Workspace.Pick> picks, int limit) {
        Map<String, Integer> df = new HashMap<>();
        for (Workspace.Pick p : picks) {
            Set<String> seen = new LinkedHashSet<>();
            Tokenizer.tokenize(p.text(), word -> {
                String topic = English.topic(word);
                if (topic != null && isRealWord(topic)) seen.add(topic);
                return 0;
            });
            for (String t : seen) df.merge(t, 1, Integer::sum);
        }
        return df.entrySet().stream()
                .filter(e -> e.getValue() >= 2)
                .sorted(Map.Entry.<String, Integer>comparingByValue().reversed().thenComparing(Map.Entry::getKey))
                .limit(limit)
                .map(e -> new Workspace.Theme(e.getKey(), e.getValue()))
                .toList();
    }

    private static boolean isRealWord(String s) {
        return s != null && s.length() >= 3 && countLetters(s) >= 3;
    }

    private static void extractAnchor(String ref, String text, List<Anchor> out, Set<String> seen) {
        if (text == null || text.isBlank() || out.size() >= MAX_ANCHORS) return;
        String stripped = text.stripLeading();
        Matcher m = ANCHOR_PATTERN.matcher(stripped);
        if (!m.find()) return;
        String tail = stripped.substring(m.end(), Math.min(stripped.length(), m.end() + 260))
                .replace('\n', ' ').replaceAll("\\s+", " ").strip();
        // Reject truncated display-math stubs like "For all z ∈ C, X" or "trP ≤ N(I) + O("
        if (tail.length() < 32 || tail.endsWith("(") || tail.endsWith(" X") || countLetters(tail) < 16) return;
        String kind = capitalize(m.group(1));
        String num = m.group(2) != null ? m.group(2).strip() : "";
        String paren = m.group(3) != null ? m.group(3).strip() : "";
        String label = num.isEmpty() ? (paren.isEmpty() ? "\u2014" : paren)
                : (paren.isEmpty() ? num : num + " (" + paren + ")");
        if (!seen.add(kind + "|" + label + "|" + ref)) return;
        if (tail.length() > 165) tail = tail.substring(0, 162) + "...";
        out.add(new Anchor(kind, label, ref, tail));
    }

    private static void extractBounds(String ref, String text, List<Bound> out, Map<String, Integer> metricCounts) {
        if (text == null || text.isBlank() || out.size() >= MAX_BOUNDS) return;
        if (BIB_ENTRY.matcher(text.stripLeading()).find()) return;
        // Require real prose around the bound so bare equation lines ("≥ 0.92919") are skipped.
        if (countLetters(text) < 28) return;
        Matcher m = BOUND_PATTERN.matcher(text);
        while (m.find() && out.size() < MAX_BOUNDS) {
            String metric = m.group(0).replaceAll("\\s+", " ").strip();
            // Skip date fragments like 10/19/26 (where a slash fraction touches another '/').
            if (metric.contains("/") && ((m.start() > 0 && text.charAt(m.start() - 1) == '/')
                    || (m.end() < text.length() && text.charAt(m.end()) == '/'))) {
                continue;
            }
            String norm = metric.replace(" ", "").toLowerCase(Locale.ROOT);
            if (norm.equals("0/0") || norm.equals("1/1") || norm.equals("1/2")) continue;
            int prevCount = metricCounts.getOrDefault(norm, 0);
            if (prevCount >= 1) continue;
            int lo = Math.max(0, m.start() - 50);
            int hi = Math.min(text.length(), m.end() + 75);
            String snippet = text.substring(lo, hi).replace('\n', ' ').replaceAll("\\s+", " ").strip();
            if (countLetters(snippet) < 24) continue;
            metricCounts.put(norm, prevCount + 1);
            if (lo > 0) snippet = "..." + snippet;
            if (hi < text.length()) snippet = snippet + "...";
            out.add(new Bound(metric, ref, snippet));
        }
    }

    /** Links each evidence passage to up to 2 related passages sharing rare domain concepts. */
    public static List<List<CrossLink>> crossLinks(List<Evidence> evidence) {
        int n = evidence.size();
        List<List<CrossLink>> out = new ArrayList<>(n);
        if (n < 2) {
            for (int i = 0; i < n; i++) out.add(List.of());
            return out;
        }
        List<Set<String>> vocab = new ArrayList<>(n);
        Map<String, Integer> df = new HashMap<>();
        for (Evidence ev : evidence) {
            Set<String> s = new LinkedHashSet<>();
            Tokenizer.tokenize(ev.text(), w -> {
                String t = English.topic(w);
                if (t != null && t.length() >= 4 && isRealWord(t)) s.add(t);
                return 0;
            });
            vocab.add(s);
            for (String t : s) df.merge(t, 1, Integer::sum);
        }
        for (int i = 0; i < n; i++) {
            record Cand(int j, double score, String term) {}
            List<Cand> cands = new ArrayList<>();
            for (int j = 0; j < n; j++) {
                if (i == j) continue;
                double sc = 0.0, bestIdf = 0.0;
                String bestTerm = "";
                for (String t : vocab.get(i)) {
                    if (!vocab.get(j).contains(t)) continue;
                    int d = df.getOrDefault(t, 1);
                    if (d > Math.max(2, n / 2 + 1)) continue;
                    double idf = Math.log((n + 1.0) / (d + 0.5));
                    sc += idf;
                    if (idf > bestIdf) { bestIdf = idf; bestTerm = t; }
                }
                if (sc > 0 && !bestTerm.isEmpty()) cands.add(new Cand(j, sc, bestTerm));
            }
            cands.sort(Comparator.comparingDouble(Cand::score).reversed().thenComparingInt(Cand::j));
            List<CrossLink> row = new ArrayList<>(2);
            for (int k = 0; k < Math.min(2, cands.size()); k++) {
                Cand c = cands.get(k);
                row.add(new CrossLink(evidence.get(c.j()).ref(), c.term()));
            }
            out.add(row);
        }
        return out;
    }

    private static String capitalize(String s) {
        if (s == null || s.isEmpty()) return "";
        return Character.toUpperCase(s.charAt(0)) + s.substring(1).toLowerCase(Locale.ROOT);
    }

    private static String xmlAttr(String s) { return xmlText(s).replace("\"", "&quot;"); }

    private static String xmlText(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    private static double round1(double v) { return Math.round(v * 10.0) / 10.0; }
}
