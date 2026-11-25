package water.index;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;

/**
 * A trie for autocomplete: the k most frequent words that start with a prefix.
 *
 * <p>Every node remembers the highest count anywhere below it. A best-first search uses that
 * as a bound, so it reads only the branches that can still contain a top-k word instead of the
 * whole subtree. Results come out in exact order: count descending, then word ascending.
 *
 * <p>Insert: O(|word|). Query: O(|prefix|) to walk down, then roughly k * depth * branching
 * heap operations, independent of how many words share the prefix.
 */
public final class Trie {

    public record Suggestion(String word, int count) {}

    private static final class Node {
        final Map<Character, Node> children = new HashMap<>(2);
        String word;       // non-null iff a word ends here
        int count;         // that word's count
        int best;          // max count in this subtree (counts only grow, so max is easy to keep)
    }

    private final Node root = new Node();
    private int size;

    /** Adds {@code count} occurrences of {@code word}. */
    public void add(String word, int count) {
        if (word.isEmpty()) throw new IllegalArgumentException("empty word");
        if (count <= 0) throw new IllegalArgumentException("count must be positive");
        Node node = root;
        List<Node> path = new ArrayList<>(word.length() + 1);
        path.add(root);
        for (int i = 0; i < word.length(); i++) {
            node = node.children.computeIfAbsent(word.charAt(i), c -> new Node());
            path.add(node);
        }
        if (node.word == null) { node.word = word; size++; }
        node.count = Math.addExact(node.count, count);
        for (Node n : path) n.best = Math.max(n.best, node.count);
    }

    public int size() { return size; }

    /** The top {@code k} words starting with {@code prefix}. The empty prefix means all words. */
    public List<Suggestion> top(String prefix, int k) {
        if (k < 0) throw new IllegalArgumentException("k must not be negative");
        List<Suggestion> out = new ArrayList<>(Math.min(k, 16));
        Node start = root;
        for (int i = 0; i < prefix.length() && start != null; i++) start = start.children.get(prefix.charAt(i));
        if (start == null || k == 0) return out;

        // Heap entries are either a subtree (key = its best count) or one finished word.
        // On equal keys subtrees go first: a subtree might still hold an equal-count word that
        // sorts earlier, so no word may be emitted until every tied subtree has been opened.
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

    /** Exactly one of {@code subtree} and {@code word} is set. */
    private record Item(int key, Node subtree, String word) {
        boolean isSubtree() { return subtree != null; }
    }
}
