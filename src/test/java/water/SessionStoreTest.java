package water;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import water.testkit.Test;

class SessionStoreTest {

    @Test void saveRestoreAndForgetRoundTripsExactWorkspaceState() throws Exception {
        Path dir = Files.createTempDirectory("waterj-session-test").resolve("session");
        SessionStore store = new SessionStore(dir);
        isTrue(!store.exists(), "no session yet");

        Workspace w1 = new Workspace();
        w1.add("a.md", "Glaciers carve deep valleys.\n\nRivers carry fresh water.\n".getBytes(UTF_8));
        w1.add("secret.md", "Private budget figures for next year.\n".getBytes(UTF_8));
        w1.setLocked(1, true);
        w1.edit(0, 1, "Rivers carry fresh glacial water to the sea.");
        w1.mark(0, 0, "pin");
        w1.setCarryOver("We decided to focus on glacial erosion only.");

        store.save(w1.snapshot("how do glaciers carve valleys?", 450));
        isTrue(store.exists(), "session persisted");

        Workspace w2 = new Workspace();
        SessionStore.Data restored = store.load();
        w2.restore(restored);

        equal("how do glaciers carve valleys?", restored.purpose(), "purpose restored");
        equal(450L, restored.budget(), "budget restored");
        equal("We decided to focus on glacial erosion only.", restored.carryOver(), "carry-over restored in data");
        equal("We decided to focus on glacial erosion only.", w2.carryOver(), "carry-over restored in workspace");
        equal(2, w2.state().docs().size(), "both docs restored");
        equal(true, w2.state().docs().get(1).locked(), "lock flag restored");
        equal(true, w2.state().docs().get(0).edited(), "sandbox edit restored");
        isTrue(w2.text(0).contains("glacial water"), "edited text restored");
        isTrue(w2.originalText(0).contains("Rivers carry fresh water."), "original text preserved");
        equal(1, w2.state().pinned(), "pin restored");
        equal(w1.compile(450, 30, 0.5, restored.purpose(), false).text(),
                w2.compile(450, 30, 0.5, restored.purpose(), false).text(),
                "compiled output is byte-identical after restart");

        isTrue(store.forget(), "forget deletes session");
        isTrue(!store.exists(), "session gone");
        isTrue(!Files.exists(dir), "session directory removed");
        equal(0, store.load().docs().size(), "loading after forget returns empty");
    }
}
