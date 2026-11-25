package water.compile;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.util.List;
import java.util.Random;
import water.Workspace;
import water.compile.AnswerCheck.Claim;
import water.compile.AnswerCheck.Kind;
import water.compile.AnswerCheck.Report;
import water.compile.AnswerCheck.Status;
import water.testkit.Test;

class AnswerCheckTest {

    private static final long SEED = 493L;

    private static Workspace sample() throws Exception {
        Workspace w = new Workspace();
        w.add("docs/syllabus.pdf", (
                "Unit 6 covers randomized algorithms including Bloom filters and Las Vegas versus Monte Carlo analysis.\n\n"
                + "A Bloom filter answers membership queries with one-sided error and zero false negatives.\n\n"
                + "The backup service uses api_key = sk-test-000000000000000000000000 for testing only.\n").getBytes(UTF_8));
        w.add("private.md", "Confidential salary ledger for executive team members in quarter four.\n".getBytes(UTF_8));
        w.setLocked(1, true);
        return w;
    }

    @Test void verifiesExactQuotesAndIgnoresCaseAndPunctuation() throws Exception {
        Workspace w = sample();
        String reply = """
                According to the course notes, "A Bloom filter answers membership queries with one-sided error!"
                However, it also claims "Bloom filters guarantee zero false positives under every possible load."
                """;
        Report r = w.checkAnswer(reply);
        equal(2, r.total(), "two quotes checked");
        equal(1, r.found(), "first quote found");
        equal(1, r.missing(), "second quote invented");
        equal(0, r.locked(), "no locked hits");

        Claim first = r.claims().get(0);
        equal(Kind.QUOTE, first.kind(), "kind");
        equal(Status.FOUND, first.status(), "status");
        equal(0, first.doc(), "doc 0");
        equal("syllabus.pdf", first.docName(), "short name");
        equal(1, first.paragraph(), "second paragraph (0-based)");

        Claim second = r.claims().get(1);
        equal(Status.MISSING, second.status(), "invented quote flagged");
    }

    @Test void verifiesFileParagraphCitations() throws Exception {
        Workspace w = sample();
        String reply = "See [syllabus.pdf \u00B61], [syllabus.pdf \u00B699], [ghost.pdf \u00B61], and [private.md \u00B61].";
        Report r = w.checkAnswer(reply);
        equal(4, r.total(), "four citations");
        equal(1, r.found(), "one valid unlocked citation");
        equal(2, r.missing(), "out-of-range paragraph + nonexistent file");
        equal(1, r.locked(), "locked file citation flagged");

        equal(Status.FOUND, r.claims().get(0).status(), "valid citation");
        equal(0, r.claims().get(0).paragraph(), "paragraph 0");
        equal(Status.MISSING, r.claims().get(1).status(), "paragraph 99 does not exist");
        equal(Status.MISSING, r.claims().get(2).status(), "ghost.pdf does not exist");
        equal(Status.LOCKED, r.claims().get(3).status(), "private.md is locked");
        equal("", r.claims().get(3).snippet(), "locked snippet is never exposed");
    }

    private static Workspace drafts() throws Exception {
        Workspace w = new Workspace();
        w.add("pricing-v1.md", "Pro plan pricing is $29/mo per seat with a target API latency of 500 ms.\n".getBytes(UTF_8));
        w.add("pricing-v2.md", ("Pro plan pricing is $49/mo per seat with a target API latency of 120 ms.\n\n"
                + "Sessions expire after 60 minutes of inactivity.\n").getBytes(UTF_8));
        return w;
    }

    @Test void aCitationIsOnlyFoundWhenTheParagraphSaysWhatTheClaimSays() throws Exception {
        Workspace w = drafts();
        Report right = w.checkAnswer("The Pro plan costs $49 per seat [pricing-v2.md \u00B61].");
        equal(Status.FOUND, right.claims().get(0).status(), "the paragraph says $49");

        Report wrong = w.checkAnswer("The Pro plan costs **$99** per seat [pricing-v2.md \u00B61].");
        Claim c = wrong.claims().get(0);
        equal(Status.CLOSE, c.status(), "$99 is not in the cited paragraph");
        equal(1, wrong.close(), "counted as altered");
        isTrue(c.detail().contains("does not say $99") && c.detail().contains("it says $49"), "names both numbers: " + c.detail());
        isTrue(!c.diff().isEmpty(), "carries a diff for the CLI and the page");

        Claim stale = w.checkAnswer("The latency target is 500 ms [pricing-v2.md \u00B61].").claims().get(0);
        equal(Status.CLOSE, stale.status(), "500 ms belongs to the older draft");
        isTrue(stale.detail().contains("it says 120 ms") && stale.detail().contains("pricing-v1.md \u00B61"),
                "points at the file that really has it: " + stale.detail());
    }

    @Test void eachCitationChecksOnlyTheWordsItBacks() throws Exception {
        Workspace w = drafts();
        Report both = w.checkAnswer("Pro is $49 [pricing-v2.md \u00B61] and was $29 [pricing-v1.md \u00B61].");
        equal(2, both.found(), "two citations in one sentence each own their half");

        equal(Status.FOUND, w.checkAnswer("Pro is $49 per seat. [pricing-v2.md \u00B61]").claims().get(0).status(),
                "a citation after the full stop backs the sentence before it");
        equal(Status.FOUND, w.checkAnswer("[pricing-v2.md \u00B62] Sessions end after 60 minutes.").claims().get(0).status(),
                "a citation that opens the line backs the words after it");
        equal(Status.FOUND, w.checkAnswer("The v2 spec raises the Pro price [pricing-v2.md \u00B61].").claims().get(0).status(),
                "a paraphrase with no numbers passes, and v2 is a name, not a number");
        equal(Status.FOUND, w.checkAnswer("Sessions time out after an hour, i.e. 60 min [pricing-v2.md \u00B62].").claims().get(0).status(),
                "60 min matches 60 minutes");
        equal(Status.FOUND, w.checkAnswer("It handles about 1k seats [pricing-v2.md \u00B61].").claims().get(0).status(),
                "a number with an unknown suffix is not treated as a claim");
    }

    @Test void aMismatchNeverRevealsASecret() throws Exception {
        Workspace w = sample();
        Claim c = w.checkAnswer("The backup service key ends in 4242 [syllabus.pdf \u00B63].").claims().get(0);
        equal(Status.CLOSE, c.status(), "4242 is not in the paragraph");
        isTrue(!c.detail().contains("0000") && !c.snippet().contains("sk-test-0000"), "no key digits in the detail: " + c.detail());
    }

    @Test void lockedQuotesAreFlaggedWithoutLeakingTextAndSecretsAreMasked() throws Exception {
        Workspace w = sample();
        int vocabBefore = w.state().vocabulary();
        String reply = """
                "Confidential salary ledger for executive team members"
                See [syllabus.pdf \u00B63].
                "completely nonexistent invented vocabulary zzyzxquux"
                """;
        Report r = w.checkAnswer(reply);
        equal(vocabBefore, w.state().vocabulary(), "checking an answer must never grow the vocabulary");
        equal(Status.LOCKED, r.claims().get(0).status(), "quote in locked file detected");
        equal("", r.claims().get(0).snippet(), "locked file snippet is empty");

        Claim secretCite = r.claims().get(1);
        equal(Status.FOUND, secretCite.status(), "paragraph exists");
        isTrue(!secretCite.snippet().contains("sk-test-0000"), "secret value must be masked in snippet: " + secretCite.snippet());
        equal(Status.MISSING, r.claims().get(2).status(), "unknown words flagged missing");
    }

    @Test void edgeCasesAndLimitsAreEnforced() throws Exception {
        Workspace w = sample();
        equal(0, w.checkAnswer("").total(), "empty reply");
        equal(0, w.checkAnswer("   ").total(), "blank reply");
        equal(0, w.checkAnswer("Short \"two words\" quote is ignored.").total(), "short quote ignored");
        throwsA(IllegalArgumentException.class,
                () -> w.checkAnswer("a".repeat(AnswerCheck.MAX_REPLY_CHARS + 1)),
                "reply over max chars refused");
    }

    /** Brute-force oracle: every random substring of >= 4 words from unlocked docs must be FOUND. */
    @Test void agreesWithBruteForceOnRandomQuotes() throws Exception {
        Random rng = new Random(SEED);
        Workspace w = new Workspace();
        String[] words = {"alpha", "beta", "gamma", "delta", "epsilon", "zeta", "eta", "theta", "iota", "kappa"};
        StringBuilder docText = new StringBuilder();
        String[] seq = new String[200];
        for (int i = 0; i < seq.length; i++) {
            seq[i] = words[rng.nextInt(words.length)];
            docText.append(seq[i]).append(i % 25 == 24 ? ".\n\n" : " ");
        }
        w.add("random.txt", docText.toString().getBytes(UTF_8));

        for (int trial = 0; trial < 40; trial++) {
            int len = 4 + rng.nextInt(5);
            int start = rng.nextInt(seq.length - len);
            StringBuilder q = new StringBuilder();
            for (int j = 0; j < len; j++) {
                if (j > 0) q.append(' ');
                q.append(seq[start + j]);
            }
            Report r = w.checkAnswer("The notes say \"" + q + "\".");
            equal(1, r.found(), "trial " + trial + " real slice must be found: " + q);
        }
        Report fake = w.checkAnswer("The notes say \"alpha beta gamma omega_missing_token\".");
        equal(1, fake.missing(), "fabricated token must be missing");
    }

    @Test void formatBriefingGroupsByFileAndPlacesQuestionLast() throws Exception {
        Workspace w = sample();
        Workspace.CompileReport cr = w.compile(500, 30, 0.5, "What are Bloom filters?", false);
        String formatted = w.formatBriefing(cr);
        isTrue(formatted.contains("## syllabus.pdf"), "grouped under file heading");
        isTrue(formatted.contains("[syllabus.pdf \u00B61]") || formatted.contains("[syllabus.pdf \u00B62]"), "carries [file ¶n] labels");
        isTrue(formatted.endsWith("Question: What are Bloom filters?"), "places user question last");

        String xml = w.formatBriefing(cr, ModelProfile.Format.XML);
        isTrue(xml.startsWith("<documents>") && xml.contains("<document name=\"syllabus.pdf\">"), "XML document wrapper for Claude");
        isTrue(xml.endsWith("<question>What are Bloom filters?</question>"), "XML question last");

        w.setCarryOver("We already confirmed Bloom filters use k hash functions.");
        String withCarryAndSafe = w.formatBriefing(cr, ModelProfile.Format.MARKDOWN, true);
        isTrue(withCarryAndSafe.startsWith(AnswerCheck.ASK_SAFELY_INSTRUCTION), "ask-safely instruction first");
        isTrue(withCarryAndSafe.indexOf("## Where we are") < withCarryAndSafe.indexOf("## syllabus.pdf"), "carry-over placed before documents");
        isTrue(withCarryAndSafe.endsWith("Question: What are Bloom filters?"), "question remains last");

        String xmlCarry = w.formatBriefing(cr, ModelProfile.Format.XML, true);
        isTrue(xmlCarry.startsWith("<instructions>"), "XML instructions first");
        isTrue(xmlCarry.indexOf("<context_note>") < xmlCarry.indexOf("<documents>"), "XML carry-over before documents");
    }

    @Test void catchesCloseMisquotesWithWordLevelDiffAndNeverLeaksLockedOrSecrets() throws Exception {
        Workspace w = sample();
        // AI alters "zero false negatives" -> "zero false positives" (1 word substituted).
        String reply = """
                The notes state "A Bloom filter answers membership queries with one-sided error and zero false positives."
                It also misquotes locked text "Confidential salary ledger for executive board members in quarter four."
                """;
        Report r = w.checkAnswer(reply);
        equal(2, r.total(), "two quotes checked");
        equal(0, r.found(), "neither is exact");
        equal(1, r.close(), "unlocked misquote caught as CLOSE");
        equal(1, r.missing(), "locked misquote never revealed as CLOSE");

        Claim altered = r.claims().get(0);
        equal(Status.CLOSE, altered.status(), "status CLOSE");
        equal("syllabus.pdf", altered.docName(), "points to source file");
        equal(1, altered.paragraph(), "points to paragraph 2");
        isTrue(!altered.diff().isEmpty(), "diff populated");
        String deleted = String.join("", altered.diff().stream().filter(s -> s.op() == Diff.Op.DELETE).map(Diff.Segment::text).toList());
        String inserted = String.join("", altered.diff().stream().filter(s -> s.op() == Diff.Op.INSERT).map(Diff.Segment::text).toList());
        isTrue(deleted.toLowerCase().contains("negatives"), "deleted shows original word: " + deleted);
        isTrue(inserted.toLowerCase().contains("positives"), "inserted shows altered word: " + inserted);
    }
}
