package water.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import water.index.Trie.Suggestion;

/**
 * Compressed radix tree (Patricia trie) for top-k frequency-ranked autocomplete.
 *
 * <p>Compresses single-child character chains from {@link Trie} into multi-character edge labels,
 * reducing node count and pointer overhead dramatically on natural-language vocabularies while
 * returning bit-for-bit identical {@link Suggestion} rankings.
 *
 * <p>Every node maintains {@code best}, the maximum word count anywhere in its subtree, enabling
 * best-first priority-queue traversal that opens only branches that can still beat the top {@code k}.
 * Insert: {@code O(|word|)}. Query: {@code O(|prefix|)} to locate the prefix locus, then roughly
 * {@code k * depth} heap steps, independent of total vocabulary size.
 */
public final class RadixTrie {

    private static final class Node {
        String edge;                                     // compressed label from parent ("" at root)
        final Map<Character, Node> children = new HashMap<>(2);
        String word;                                     // non-null iff a word terminates here
        int count;
        int best;                                        // max count anywhere in this subtree

        Node(String edge) { this.edge = edge; }
    }

    private final Node root = new Node("");
    private int size;
    private int nodes = 1;

    /** Adds {@code count} occurrences of {@code word}. */
    public void add(String word, int count) {
        if (word == null || word.isEmpty()) throw new IllegalArgumentException("empty word");
        if (count <= 0) throw new IllegalArgumentException("count must be positive");

        Node cur = root;
        List<Node> path = new ArrayList<>(8);
        path.add(root);
        int pos = 0;
        int len = word.length();

        while (pos < len) {
            char first = word.charAt(pos);
            Node child = cur.children.get(first);
            if (child == null) {
                Node leaf = new Node(word.substring(pos));
                leaf.word = word;
                leaf.count = count;
                leaf.best = count;
                cur.children.put(first, leaf);
                nodes++;
                size++;
                for (Node n : path) n.best = Math.max(n.best, count);
                return;
            }

            String edge = child.edge;
            int common = commonPrefix(word, pos, edge);
            if (common == edge.length()) {
                // Full edge matched: keep descending.
                cur = child;
                path.add(cur);
                pos += common;
                continue;
            }

            // Partial edge match: split `child` into `mid` (shared prefix) + remainder of `child`.
            Node mid = new Node(edge.substring(0, common));
            mid.best = child.best;
            child.edge = edge.substring(common);
            mid.children.put(child.edge.charAt(0), child);
            cur.children.put(first, mid);
            nodes++;
            path.add(mid);
            pos += common;

            if (pos == len) {
                mid.word = word;
                mid.count = count;
                mid.best = Math.max(mid.best, count);
                size++;
                for (Node n : path) n.best = Math.max(n.best, mid.count);
                return;
            }

            Node leaf = new Node(word.substring(pos));
            leaf.word = word;
            leaf.count = count;
            leaf.best = count;
            mid.children.put(leaf.edge.charAt(0), leaf);
            nodes++;
            size++;
            for (Node n : path) n.best = Math.max(n.best, count);
            return;
        }

        // Exact match on an existing node.
        if (cur.word == null) {
            cur.word = word;
            size++;
        }
        cur.count = Math.addExact(cur.count, count);
        for (Node n : path) n.best = Math.max(n.best, cur.count);
    }

    /** Number of distinct words stored. */
    public int size() { return size; }

    /** Total internal + leaf nodes (significantly smaller than an uncompressed Trie). */
    public int nodeCount() { return nodes; }

    /** The top {@code k} words starting with {@code prefix}, ordered by count desc then word asc. */
    public List<Suggestion> top(String prefix, int k) {
        if (prefix == null) throw new IllegalArgumentException("null prefix");
        if (k < 0) throw new IllegalArgumentException("k must not be negative");
        List<Suggestion> out = new ArrayList<>(Math.min(k, 16));
        if (k == 0 || size == 0) return out;

        Node start = locate(prefix);
        if (start == null) return out;

        PriorityQueue<Item> heap = new PriorityQueue<>((a, b) -> {
            if (a.key != b.key) return Integer.compare(b.key, a.key);
            if (a.isSubtree() != b.isSubtree()) return a.isSubtree() ? -1 : 1;
            return a.isSubtree() ? 0 : a.word.compareTo(b.word);
        });
        heap.add(new Item(start.best, start, null));
        while (!heap.isEmpty() && out.size() < k) {
            Item top = heap.poll();
            if (top.isSubtree()) {
                Node node = top.subtree;
                if (node.word != null) heap.add(new Item(node.count, null, node.word));
                for (Node child : node.children.values()) heap.add(new Item(child.best, child, null));
            } else {
                out.add(new Suggestion(top.word, top.key));
            }
        }
        return out;
    }

    private Node locate(String prefix) {
        Node cur = root;
        int pos = 0, len = prefix.length();
        while (pos < len) {
            Node child = cur.children.get(prefix.charAt(pos));
            if (child == null) return null;
            int common = commonPrefix(prefix, pos, child.edge);
            pos += common;
            if (pos == len) return child;                // prefix ends at or inside child's edge
            if (common < child.edge.length()) return null; // diverged before edge ended
            cur = child;
        }
        return cur;
    }

    private static int commonPrefix(String s, int offset, String edge) {
        int max = Math.min(s.length() - offset, edge.length());
        int i = 0;
        while (i < max && s.charAt(offset + i) == edge.charAt(i)) i++;
        return i;
    }

    private record Item(int key, Node subtree, String word) {
        boolean isSubtree() { return subtree != null; }
    }
}
