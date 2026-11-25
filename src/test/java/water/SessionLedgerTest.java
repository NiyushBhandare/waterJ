package water;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import water.SessionLedger.LastInjection;
import water.SessionLedger.PickExplanation;
import water.SessionLedger.SkipExplanation;
import water.SessionLedger.Status;
import water.testkit.Test;

class SessionLedgerTest {

    @Test void tracksNewSeenAndUpdatedParagraphsAndLastWhy() throws Exception {
        Path dir = Files.createTempDirectory("waterj-ledger-test");
        SessionLedger ledger = new SessionLedger(dir);

        Map<String, String> sent = ledger.loadSent("chat-1");
        equal(Status.NEW, SessionLedger.classify(sent, "notes.md", 0, "hashA"), "unseen is NEW");
        SessionLedger.recordSent(sent, "notes.md", 0, "hashA");
        ledger.saveSent("chat-1", sent);

        Map<String, String> reloaded = ledger.loadSent("chat-1");
        equal(Status.SEEN, SessionLedger.classify(reloaded, "notes.md", 0, "hashA"), "unchanged hash is SEEN");
        equal(Status.UPDATED, SessionLedger.classify(reloaded, "notes.md", 0, "hashB"), "modified hash is UPDATED");
        equal(Status.NEW, SessionLedger.classify(reloaded, "notes.md", 1, "hashC"), "other paragraph is NEW");

        LastInjection why = new LastInjection(1000L, "chat-1", "rate limit", 120L, 1,
                List.of(new PickExplanation("notes.md", 0, 120, 2.5, "NEW")),
                List.of(new SkipExplanation("already sent", 2)), "injected");
        ledger.saveLastInjection(why);
        LastInjection got = ledger.loadLastInjection();
        isTrue(got != null, "why loaded");
        equal("rate limit", got.question(), "question preserved");
        equal(1, got.picks().size(), "picks preserved");
        equal("already sent", got.skipped().get(0).reason(), "skips preserved");

        ledger.saveLastCompile("hello compiled context");
        equal("hello compiled context", ledger.loadLastCompile(), "last compile round-trip");
    }

    @Test void auditLogAppendsReadsAndWipesCleanly() throws Exception {
        Path file = Files.createTempDirectory("waterj-audit-test").resolve("audit.jsonl");
        AuditLog log = new AuditLog(file);
        equal(0, log.recent(10).size(), "empty initially");

        log.append(new AuditLog.Entry(100L, "cli", "bloom filters", 320L, 2, List.of("notes.md"), "abc123"));
        log.append(new AuditLog.Entry(200L, "hook", "rate limits", 180L, 1, List.of("api.md"), "def456"));
        List<AuditLog.Entry> entries = log.recent(10);
        equal(2, entries.size(), "two entries");
        equal("hook", entries.get(1).channel(), "order preserved");
        isTrue(log.wipe(), "wipe deletes file");
        equal(0, log.recent(10).size(), "empty after wipe");
    }
}
