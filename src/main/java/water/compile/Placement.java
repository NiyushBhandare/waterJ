package water.compile;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.ToDoubleFunction;

/**
 * Paragraph placement strategies for compiled briefings (Phase 6 experiment).
 *
 * <ul>
 *   <li>{@link Mode#DOCUMENT_ORDER}: preserves natural document and paragraph order (default —
 *       easiest for humans to skim and preserves local narrative flow).</li>
 *   <li>{@link Mode#U_CURVE}: places the highest-relevance paragraphs at both ends of the context
 *       (best first, second-best last, third-best second, ...) to test "lost-in-the-middle"
 *       attention effects on long briefings.</li>
 * </ul>
 */
public final class Placement {

    public enum Mode {
        DOCUMENT_ORDER,
        U_CURVE;

        public static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) return DOCUMENT_ORDER;
            String s = raw.strip().toLowerCase(Locale.ROOT);
            return switch (s) {
                case "u-curve", "ucurve", "u_curve", "edges", "ends" -> U_CURVE;
                case "doc", "document", "document_order", "document-order", "default" -> DOCUMENT_ORDER;
                default -> throw new IllegalArgumentException("unknown placement mode: " + raw + " (use doc or u-curve)");
            };
        }
    }

    private Placement() {}

    /**
     * Reorders {@code items} according to {@code mode}. Never mutates the input list.
     * Ties in relevance score are broken deterministically by original list index.
     */
    public static <T> List<T> order(List<T> items, ToDoubleFunction<T> relevanceScore, Mode mode) {
        if (items == null || items.size() <= 2 || mode == null || mode == Mode.DOCUMENT_ORDER) {
            return items == null ? List.of() : List.copyOf(items);
        }
        int n = items.size();
        Integer[] idx = new Integer[n];
        double[] scores = new double[n];
        for (int i = 0; i < n; i++) {
            idx[i] = i;
            scores[i] = relevanceScore.applyAsDouble(items.get(i));
        }
        java.util.Arrays.sort(idx, Comparator
                .comparingDouble((Integer i) -> scores[i]).reversed()
                .thenComparingInt(Integer::intValue));

        @SuppressWarnings("unchecked")
        T[] placed = (T[]) new Object[n];
        int left = 0;
        int right = n - 1;
        for (int k = 0; k < n; k++) {
            if ((k & 1) == 0) placed[left++] = items.get(idx[k]);
            else placed[right--] = items.get(idx[k]);
        }
        List<T> out = new ArrayList<>(n);
        for (T item : placed) out.add(item);
        return List.copyOf(out);
    }
}
