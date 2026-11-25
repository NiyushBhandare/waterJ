package water.compile;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import water.seal.Ticket;

/**
 * Append-only delta compiler for prefix-stable multi-turn prompts (Phase 6 LSM experiment).
 *
 * <p>When a single document changes between turns, recompiling from scratch shifts bytes in the
 * middle of the prompt, invalidating LLM prompt-cache prefixes. {@code DeltaCompiler} keeps the
 * previous compiled base prefix byte-for-byte identical and appends a compact patch block
 * ({@code [ADDED]}, {@code [UPDATED]}, {@code [REMOVED]}) at the tail until tombstones/updates
 * exceed {@link #DEFAULT_COMPACT_RATIO}, at which point it compacts back to a clean base snapshot.
 */
public final class DeltaCompiler {

    public static final double DEFAULT_COMPACT_RATIO = 0.35;

    /** One canonical paragraph entry participating in a compiled snapshot. */
    public record Entry(String ref, String sha256, String text) {
        public static Entry of(String docName, int paraIndexZeroBased, String text) {
            String safeDoc = docName == null || docName.isBlank() ? "document" : docName;
            String body = text == null ? "" : text;
            String ref = safeDoc + " \u00B6" + (paraIndexZeroBased + 1);
            return new Entry(ref, Ticket.sha256(body), body);
        }
    }

    /** Immutable state saved between consecutive delta compiles. */
    public record Snapshot(String basePrefix, List<Entry> activeEntries, int cumulativePatches) {}

    /** Result of one compile step, including exact measured byte-identical prefix stability. */
    public record Result(String rendered, Snapshot snapshot, boolean compacted,
                         int added, int updated, int removed, double prefixStability) {}

    private DeltaCompiler() {}

    /** Compiles a fresh base snapshot or appends an LSM-style delta patch onto {@code previous}. */
    public static Result compile(Snapshot previous, List<Entry> currentEntries, String question,
                                 ModelProfile.Format format) {
        return compile(previous, currentEntries, question, format, DEFAULT_COMPACT_RATIO);
    }

    public static Result compile(Snapshot previous, List<Entry> currentEntries, String question,
                                 ModelProfile.Format format, double compactRatio) {
        List<Entry> current = currentEntries == null ? List.of() : List.copyOf(currentEntries);
        ModelProfile.Format fmt = format == null ? ModelProfile.Format.MARKDOWN : format;
        double ratio = Double.isFinite(compactRatio) && compactRatio > 0.0 ? compactRatio : DEFAULT_COMPACT_RATIO;

        if (previous == null || previous.activeEntries().isEmpty()) {
            String base = renderBase(current, fmt);
            String full = appendQuestion(base, question, fmt);
            return new Result(full, new Snapshot(base, current, 0), true, current.size(), 0, 0, 0.0);
        }

        Map<String, Entry> prevByRef = new LinkedHashMap<>();
        for (Entry e : previous.activeEntries()) prevByRef.put(e.ref(), e);

        Map<String, Entry> curByRef = new LinkedHashMap<>();
        for (Entry e : current) curByRef.put(e.ref(), e);

        List<Entry> added = new ArrayList<>();
        List<Entry> updated = new ArrayList<>();
        List<String> removed = new ArrayList<>();

        for (Entry e : current) {
            Entry old = prevByRef.get(e.ref());
            if (old == null) added.add(e);
            else if (!old.sha256().equals(e.sha256())) updated.add(e);
        }
        for (String ref : prevByRef.keySet()) {
            if (!curByRef.containsKey(ref)) removed.add(ref);
        }

        int newPatchOps = added.size() + updated.size() + removed.size();
        int totalPatches = previous.cumulativePatches() + newPatchOps;
        double churn = (double) totalPatches / Math.max(1, previous.activeEntries().size());

        // Compact back to a clean base when patch overhead exceeds the threshold.
        if (churn > ratio && newPatchOps > 0) {
            String base = renderBase(current, fmt);
            String full = appendQuestion(base, question, fmt);
            double stab = prefixStability(previous.basePrefix(), base);
            return new Result(full, new Snapshot(base, current, 0), true,
                    added.size(), updated.size(), removed.size(), stab);
        }

        // Preserve exact byte-identical basePrefix and append only the patch tail.
        String nextPrefix = previous.basePrefix();
        if (newPatchOps > 0) {
            nextPrefix = nextPrefix + "\n\n" + renderPatch(added, updated, removed, fmt);
        }
        String full = appendQuestion(nextPrefix, question, fmt);
        double stab = prefixStability(previous.basePrefix(), nextPrefix);
        return new Result(full, new Snapshot(nextPrefix, current, totalPatches), false,
                added.size(), updated.size(), removed.size(), stab);
    }

    /** Exact fraction of UTF-8 bytes in {@code previous} that remain byte-identical at the start of {@code next}. */
    public static double prefixStability(String previous, String next) {
        if (previous == null || previous.isEmpty() || next == null || next.isEmpty()) return 0.0;
        byte[] a = previous.getBytes(StandardCharsets.UTF_8);
        byte[] b = next.getBytes(StandardCharsets.UTF_8);
        int lim = Math.min(a.length, b.length);
        int common = 0;
        while (common < lim && a[common] == b[common]) common++;
        return (double) common / a.length;
    }

    private static String renderBase(List<Entry> entries, ModelProfile.Format fmt) {
        StringBuilder sb = new StringBuilder();
        if (fmt == ModelProfile.Format.XML) {
            sb.append("<documents>\n");
            for (Entry e : entries) {
                sb.append("  <paragraph ref=\"").append(xmlAttr(e.ref())).append("\">")
                        .append(xmlText(e.text())).append("</paragraph>\n");
            }
            sb.append("</documents>");
        } else {
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append("\n\n");
                sb.append('[').append(entries.get(i).ref()).append("] ").append(entries.get(i).text());
            }
        }
        return sb.toString();
    }

    private static String renderPatch(List<Entry> added, List<Entry> updated, List<String> removed,
                                      ModelProfile.Format fmt) {
        StringBuilder sb = new StringBuilder();
        if (fmt == ModelProfile.Format.XML) {
            sb.append("<context_updates>\n");
            for (String r : removed) {
                sb.append("  <removed ref=\"").append(xmlAttr(r)).append("\"/>\n");
            }
            for (Entry u : updated) {
                sb.append("  <updated ref=\"").append(xmlAttr(u.ref())).append("\">")
                        .append(xmlText(u.text())).append("</updated>\n");
            }
            for (Entry a : added) {
                sb.append("  <added ref=\"").append(xmlAttr(a.ref())).append("\">")
                        .append(xmlText(a.text())).append("</added>\n");
            }
            sb.append("</context_updates>");
        } else {
            sb.append("## Context Updates");
            for (String r : removed) sb.append("\n- [REMOVED ").append(r).append(']');
            for (Entry u : updated) sb.append("\n- [UPDATED ").append(u.ref()).append("] ").append(u.text());
            for (Entry a : added) sb.append("\n- [ADDED ").append(a.ref()).append("] ").append(a.text());
        }
        return sb.toString();
    }

    private static String appendQuestion(String body, String question, ModelProfile.Format fmt) {
        if (question == null || question.isBlank()) return body;
        if (fmt == ModelProfile.Format.XML) {
            return body + "\n\n<question>" + xmlText(question.strip()) + "</question>";
        }
        return body + "\n\n---\nQuestion: " + question.strip();
    }

    private static String xmlAttr(String s) {
        return xmlText(s).replace("\"", "&quot;");
    }

    private static String xmlText(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
