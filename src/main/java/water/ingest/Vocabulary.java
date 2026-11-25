package water.ingest;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Words to dense integer ids and back, with occurrence counts. */
public final class Vocabulary {

    private final Map<String, Integer> ids = new HashMap<>();
    private final List<String> words = new ArrayList<>();
    private int[] counts = new int[1024];

    /** Id for {@code word}, creating it if new, and counting one occurrence. */
    public int intern(String word) {
        Integer id = ids.get(word);
        if (id == null) {
            id = words.size();
            ids.put(word, id);
            words.add(word);
            if (id == counts.length) counts = Arrays.copyOf(counts, counts.length * 2);
        }
        counts[id]++;
        return id;
    }

    /** Id for {@code word}, or -1. Never grows the vocabulary: use this for queries. */
    public int lookup(String word) {
        return ids.getOrDefault(word, -1);
    }

    public String word(int id) { return words.get(id); }

    public int count(int id) { return counts[id]; }

    public int size() { return words.size(); }
}
