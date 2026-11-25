package water;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;
import static water.testkit.Check.throwsA;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import water.clean.OllamaEmbedder;
import water.clean.SemanticScorer;
import water.cli.Cli;
import water.compile.DeltaCompiler;
import water.compile.ModelProfile;
import water.compile.Optimizer;
import water.compile.Placement;
import water.seal.MerkleTree;
import water.seal.Ticket;
import water.testkit.Test;

public final class Phase6Test {

    @Test
    public void semanticScorerBridgesParaphrasesAndMorphology() throws Exception {
        Workspace w = new Workspace();
        w.add("billing.md", (
                "Checkout API endpoints require a billing idempotency key so retried payments never double-bill.\n\n"
                + "Botanical gardens catalog alpine moss and cedar seedlings every autumn.\n").getBytes(UTF_8));
        w.add("secrets.md", "Payment webhook signing secret: sk-live0000000000000000000000000000.\n".getBytes(UTF_8));

        ModelProfile claude = ModelProfile.of(ModelProfile.Family.CLAUDE);
        String paraphrase = "how do we stop charging customers twice?";
        var opts = new Workspace.CompileOptions(200, 30, 0.5, paraphrase, false, true, false,
                0.65, Optimizer.TopicWeighting.IDF, claude, false);

        Workspace.CompileV2Report lex = w.compileV2(opts, Workspace.Phase6Options.off());
        Workspace.CompileV2Report sem = w.compileV2(opts, Workspace.Phase6Options.semanticLocal());
        Workspace.CompileV2Report sem2 = w.compileV2(opts, Workspace.Phase6Options.semanticLocal());

        isTrue(lex.base().picks().isEmpty(), "lexical BM25 misses pure paraphrase");
        isTrue(!sem.base().picks().isEmpty(), "hybrid semantic mode rescues paraphrase match");
        isTrue(sem.base().text().contains("idempotency"), "rescued paragraph is the billing idempotency note");
        isTrue(!sem.base().text().contains("sk-live"), "semantic mode must still hold back secrets");
        equal(sem.base().text(), sem2.base().text(), "local semantic scoring is 100% deterministic");
    }

    @Test
    public void ollamaEmbedderRejectsNonLoopbackAndFallsBackCleanly() {
        throwsA(IllegalArgumentException.class, () -> new OllamaEmbedder("https://api.example.com", "all-minilm"),
                "rejects external https host");
        throwsA(IllegalArgumentException.class, () -> new OllamaEmbedder("http://10.0.0.4:11434", "all-minilm"),
                "rejects LAN IP host");
        throwsA(IllegalArgumentException.class, () -> new OllamaEmbedder("ftp://127.0.0.1:11434", "all-minilm"),
                "rejects non-http scheme");
        throwsA(IllegalArgumentException.class, () -> new OllamaEmbedder("http://127.0.0.1:11434", "   "),
                "rejects blank model");

        OllamaEmbedder offline = new OllamaEmbedder("http://127.0.0.1:1", "all-minilm");
        SemanticScorer scorer = SemanticScorer.fit(List.of(
                "Glaciers carve U-shaped valleys over centuries.",
                "Database connection pools recycle idle sockets."), offline);
        isTrue(!scorer.usedNeural(), "offline loopback embedder falls back to pure-Java vectors");
        double[] scores = scorer.score("glaciation valley carving", offline);
        isTrue(scores[0] > scores[1], "subword fallback still ranks glaciation above databases");
    }

    @Test
    public void deltaCompilerMaintainsByteIdenticalPrefixAndCompacts() {
        List<DeltaCompiler.Entry> base = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            base.add(DeltaCompiler.Entry.of("note" + i + ".md", 0, "Stable paragraph body number " + i + "."));
        }
        DeltaCompiler.Result r0 = DeltaCompiler.compile(null, base, "overview", ModelProfile.Format.MARKDOWN);
        isTrue(r0.compacted(), "first compile creates clean base snapshot");

        List<DeltaCompiler.Entry> edit1 = new ArrayList<>(base);
        edit1.set(1, DeltaCompiler.Entry.of("note1.md", 0, "Updated paragraph body number 1."));
        DeltaCompiler.Result r1 = DeltaCompiler.compile(r0.snapshot(), edit1, "overview", ModelProfile.Format.MARKDOWN);
        isTrue(!r1.compacted(), "small edit stays append-only");
        isTrue(Math.abs(1.0 - r1.prefixStability()) < 1e-9, "base prefix is 100% byte-identical");
        isTrue(r1.rendered().startsWith(r0.snapshot().basePrefix()), "rendered text starts with exact prior base");
        isTrue(r1.rendered().contains("[UPDATED note1.md \u00B61]"), "updated entry appears in patch tail");

        List<DeltaCompiler.Entry> edit2 = new ArrayList<>(edit1);
        edit2.set(2, DeltaCompiler.Entry.of("note2.md", 0, "Changed 2."));
        edit2.set(3, DeltaCompiler.Entry.of("note3.md", 0, "Changed 3."));
        edit2.remove(5);
        DeltaCompiler.Result r2 = DeltaCompiler.compile(r1.snapshot(), edit2, "overview", ModelProfile.Format.XML);
        isTrue(r2.compacted(), "high churn triggers LSM compaction");
        isTrue(!r2.rendered().contains("<context_updates>"), "compacted output has no stale patch tail");
    }

    @Test
    public void placementUCurveAnchorsTopParagraphsAtBothEnds() {
        record Scored(String id, double score) {}
        List<Scored> items = List.of(
                new Scored("a", 1.0),
                new Scored("b", 9.0),
                new Scored("c", 3.0),
                new Scored("d", 7.0),
                new Scored("e", 5.0));

        List<Scored> docOrder = Placement.order(items, Scored::score, Placement.Mode.DOCUMENT_ORDER);
        equal(items, docOrder, "document order preserves input sequence");

        List<Scored> uCurve = Placement.order(items, Scored::score, Placement.Mode.U_CURVE);
        equal("b", uCurve.get(0).id(), "highest score placed first");
        equal("d", uCurve.get(4).id(), "second-highest score placed last");
        equal("e", uCurve.get(1).id(), "third-highest placed second");
        equal("c", uCurve.get(3).id(), "fourth-highest placed second-to-last");
        equal("a", uCurve.get(2).id(), "lowest score placed in middle");
    }

    @Test
    public void merkleTreeProvesInclusionExclusionAndRejectsTampering() {
        MerkleTree empty = MerkleTree.of(List.of());
        MerkleTree.ExclusionProof emptyExc = empty.proveExclusion("any.md \u00B61");
        isTrue(MerkleTree.verifyExclusion(empty.rootHex(), emptyExc), "empty tree exclusion verifies");

        List<MerkleTree.Leaf> leaves = List.of(
                new MerkleTree.Leaf("c.md \u00B61", Ticket.sha256("c1")),
                new MerkleTree.Leaf("a.md \u00B62", Ticket.sha256("a2")),
                new MerkleTree.Leaf("e.md \u00B61", Ticket.sha256("e1")),
                new MerkleTree.Leaf("b.md \u00B61", Ticket.sha256("b1")),
                new MerkleTree.Leaf("d.md \u00B63", Ticket.sha256("d3")));
        MerkleTree tree = MerkleTree.of(leaves);
        equal(5L, tree.size(), "five unique sorted leaves");

        for (MerkleTree.Leaf l : leaves) {
            MerkleTree.InclusionProof p = tree.proveInclusion(l.key());
            isTrue(p != null && MerkleTree.verifyInclusion(tree.rootHex(), p), "inclusion verifies for " + l.key());
            isTrue(tree.proveExclusion(l.key()) == null, "included key cannot produce exclusion proof");
        }

        for (String absent : List.of("0.md \u00B61", "b.md \u00B62", "z.md \u00B69")) {
            MerkleTree.ExclusionProof exc = tree.proveExclusion(absent);
            isTrue(exc != null && MerkleTree.verifyExclusion(tree.rootHex(), exc), "exclusion verifies for " + absent);
        }

        MerkleTree.InclusionProof real = tree.proveInclusion("c.md \u00B61");
        MerkleTree.InclusionProof tamperedLeaf = new MerkleTree.InclusionProof(
                real.rootHex(), real.index(), real.leafCount(),
                new MerkleTree.Leaf("c.md \u00B61", Ticket.sha256("forged")), real.path());
        isTrue(!MerkleTree.verifyInclusion(tree.rootHex(), tamperedLeaf), "forged leaf hash rejected");

        MerkleTree.InclusionProof wrongRoot = new MerkleTree.InclusionProof(
                Ticket.sha256("fake-root"), real.index(), real.leafCount(), real.leaf(), real.path());
        isTrue(!MerkleTree.verifyInclusion(Ticket.sha256("fake-root"), wrongRoot), "forged root rejected");

        MerkleTree.InclusionProof pA = tree.proveInclusion("a.md \u00B62");
        MerkleTree.InclusionProof pC = tree.proveInclusion("c.md \u00B61");
        MerkleTree.ExclusionProof nonAdjacent = new MerkleTree.ExclusionProof(tree.rootHex(), "b.md \u00B61", pA, pC);
        isTrue(!MerkleTree.verifyExclusion(tree.rootHex(), nonAdjacent), "non-adjacent neighbors cannot forge exclusion");
    }

    @Test
    public void cliSupportsSemanticPlacementAndProveSubcommand() throws Exception {
        Path tmp = Files.createTempDirectory("waterj-p6-cli");
        Path home = tmp.resolve("home");
        Path docs = tmp.resolve("docs");
        Files.createDirectories(docs);
        Files.writeString(docs.resolve("billing.md"),
                "Checkout API uses a billing idempotency key so retried payments never double-bill.\n", UTF_8);
        Files.writeString(docs.resolve("secret.md"),
                "Production token: sk-prod0000000000000000000000000000 do not leak.\n", UTF_8);

        ByteArrayOutputStream out1 = new ByteArrayOutputStream();
        ByteArrayOutputStream err1 = new ByteArrayOutputStream();
        Cli cli1 = new Cli(home, tmp, new ByteArrayInputStream(new byte[0]),
                new PrintStream(out1, true, UTF_8), new PrintStream(err1, true, UTF_8));
        int rc1 = cli1.run(new String[] {docs.toString(), "stop charging twice", "--semantic", "--placement", "u-curve", "--merkle", "--json"});
        equal(0L, rc1, "semantic + u-curve + merkle compile exits 0");
        String json1 = out1.toString(UTF_8);
        isTrue(json1.contains("\"semantic\":true"), "JSON records semantic mode");
        isTrue(json1.contains("\"merkleRoot\""), "JSON includes merkleRoot");
        isTrue(json1.contains("idempotency"), "semantic CLI finds billing idempotency note");

        ByteArrayOutputStream out2 = new ByteArrayOutputStream();
        ByteArrayOutputStream err2 = new ByteArrayOutputStream();
        Cli cli2 = new Cli(home, tmp, new ByteArrayInputStream(new byte[0]),
                new PrintStream(out2, true, UTF_8), new PrintStream(err2, true, UTF_8));
        int rc2 = cli2.run(new String[] {"prove", "billing.md \u00B61", docs.toString(), "--semantic", "-q", "stop charging twice", "--json"});
        equal(0L, rc2, "prove inclusion exits 0");
        isTrue(out2.toString(UTF_8).contains("\"kind\":\"inclusion\"") && out2.toString(UTF_8).contains("\"verified\":true"),
                "CLI verifies inclusion proof");

        ByteArrayOutputStream out3 = new ByteArrayOutputStream();
        ByteArrayOutputStream err3 = new ByteArrayOutputStream();
        Cli cli3 = new Cli(home, tmp, new ByteArrayInputStream(new byte[0]),
                new PrintStream(out3, true, UTF_8), new PrintStream(err3, true, UTF_8));
        int rc3 = cli3.run(new String[] {"prove", "secret.md \u00B61", docs.toString(), "--semantic", "-q", "stop charging twice", "--json"});
        equal(0L, rc3, "prove exclusion exits 0");
        isTrue(out3.toString(UTF_8).contains("\"kind\":\"exclusion\"") && out3.toString(UTF_8).contains("\"verified\":true"),
                "CLI verifies cryptographic exclusion of withheld secret paragraph");
    }

    @Test
    public void bigCorpusStreamsLeanAndTexFilesDeterministically() throws Exception {
        Path tmp = Files.createTempDirectory("waterj-bigcorpus-test");
        Files.writeString(tmp.resolve("RiemannMain.lean"),
                "theorem riemann_hypothesis : AllNontrivialZerosOnCriticalLine := by exact weil_inertia_proof\n", UTF_8);
        Files.writeString(tmp.resolve("notes.tex"),
                "\\section{Sylvester Inertia} Using Weil Hermitian form compression.\n", UTF_8);
        Files.writeString(tmp.resolve("distractor.lean"),
                "def alpine_botany : Nat := 42\n", UTF_8);

        Workspace w = new Workspace();
        BigCorpus.Stats st = BigCorpus.loadSmart(w, List.of(tmp), "riemann hypothesis weil inertia", 2, 1 << 20);
        equal(3L, st.loadedFiles(), "standard small dir loads all 3 readable .lean and .tex files");
        isTrue(w.state().docs().stream().anyMatch(d -> d.name().endsWith(".lean")), ".lean files are ingested");
        isTrue(w.state().docs().stream().anyMatch(d -> d.name().endsWith(".tex")), ".tex files are ingested");
    }
}
