package water;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import water.testkit.Test;

class BriefingStoreTest {

    @Test void saveListLoadAndDeleteRoundTrip() throws Exception {
        Path dir = Files.createTempDirectory("waterj-briefings-test").resolve("briefings");
        BriefingStore store = new BriefingStore(dir);
        equal(0, store.list().size(), "empty initially");

        BriefingStore.Briefing saved = store.save("Exam Prep!", "Bloom filters and LCP arrays", 450, "claude", true);
        equal("exam-prep", saved.slug(), "safe slug generated");
        equal("Exam Prep!", saved.name(), "display name preserved");
        equal("Bloom filters and LCP arrays", saved.purpose(), "purpose preserved");
        equal(450L, saved.budget(), "budget preserved");
        equal("claude", saved.model(), "model preserved");
        equal(true, saved.askSafely(), "askSafely preserved");

        store.save("Debug Auth", "@auth.java why does token expire?", 600, "gpt", false);
        List<BriefingStore.Briefing> list = store.list();
        equal(2, list.size(), "two saved briefings");
        equal("Debug Auth", list.get(0).name(), "sorted case-insensitively");
        equal("Exam Prep!", list.get(1).name(), "second item");

        BriefingStore.Briefing loaded = store.load("exam-prep");
        isTrue(loaded != null, "loads by slug");
        equal(saved.purpose(), loaded.purpose(), "loaded purpose matches");

        isTrue(store.delete("Exam Prep!"), "deletes by display name");
        equal(1, store.list().size(), "one remains");
        equal(null, store.load("exam-prep"), "deleted briefing gone");
    }

    @Test void rejectsInvalidNamesAndPathTraversal() throws Exception {
        Path dir = Files.createTempDirectory("waterj-briefings-sec").resolve("briefings");
        BriefingStore store = new BriefingStore(dir);
        for (String bad : List.of("", "!!!", "a".repeat(BriefingStore.MAX_NAME_CHARS + 1))) {
            boolean rejected = false;
            try {
                store.save(bad, "q", 300, "claude", false);
            } catch (IllegalArgumentException e) {
                rejected = true;
            }
            isTrue(rejected, "invalid name rejected: " + bad.length());
        }

        // Path traversal characters are stripped cleanly into a safe slug inside root.
        BriefingStore.Briefing b = store.save("../../etc/passwd", "q", 300, "claude", false);
        equal("etc-passwd", b.slug(), "traversal flattened into safe slug");
        isTrue(Files.exists(dir.resolve("etc-passwd.properties")), "stored strictly inside root");
        isTrue(store.delete("etc-passwd") || !Files.exists(dir.resolve("etc-passwd.properties")), "cleanable");
    }

    @Test void ignoresNonExistentDelete() throws IOException {
        Path dir = Files.createTempDirectory("waterj-briefings-empty").resolve("briefings");
        BriefingStore store = new BriefingStore(dir);
        equal(false, store.delete("missing"), "deleting absent briefing returns false");
    }
}
