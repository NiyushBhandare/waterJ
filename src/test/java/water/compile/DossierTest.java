package water.compile;

import static java.nio.charset.StandardCharsets.UTF_8;
import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.List;
import water.Workspace;
import water.api.Json;
import water.testkit.Test;

public final class DossierTest {

    @Test
    public void extractsTheoremsBoundsConflictsAndMerkleRootDeterministically() throws Exception {
        Workspace w = new Workspace();
        w.add("zeta-paper.md", (
                "Theorem 1 (Critical Line Density): More than 2/3 of the non-trivial zeros of the Riemann zeta function are simple and on the critical line, with an optimized bound of >= 67.2%.\n\n"
                + "Lemma 2.1 (Rank-Trace Inequality): Applying Sylvester's law of inertia to a finite compression of Weil's Hermitian form handles off-line zero pairs without assuming RH.\n\n"
                + "Corollary 3: At least 5/6 of the non-trivial zeros of zeta are distinct across the critical strip.\n\n"
                + "Staging credential leak: api_key = sk-dossiertest000000000000000000000000 must never leak.\n").getBytes(UTF_8));
        w.add("notes-v1.md", "Target latency is 500 ms for full proof compilation.\n".getBytes(UTF_8));
        w.add("notes-v2.md", "Target latency is 120 ms for full proof compilation.\n".getBytes(UTF_8));

        Dossier.Report r1 = Dossier.build(w, "how does the proof bound simple zeros on the critical line?",
                600, ModelProfile.of(ModelProfile.Family.CLAUDE), true, false, Placement.Mode.DOCUMENT_ORDER);
        Dossier.Report r2 = Dossier.build(w, "how does the proof bound simple zeros on the critical line?",
                600, ModelProfile.of(ModelProfile.Family.CLAUDE), true, false, Placement.Mode.DOCUMENT_ORDER);

        equal(r1.merkleRoot(), r2.merkleRoot(), "dossier Merkle root is 100% deterministic");
        isTrue(r1.anchors().size() >= 3, "extracted Theorem, Lemma, and Corollary: " + r1.anchors());
        isTrue(r1.anchors().stream().anyMatch(a -> a.kind().equals("Theorem") && a.label().contains("1")), "Theorem 1 extracted");
        isTrue(r1.anchors().stream().anyMatch(a -> a.kind().equals("Lemma") && a.label().contains("2.1")), "Lemma 2.1 extracted");
        isTrue(r1.bounds().stream().anyMatch(b -> b.metric().contains("2/3")), "2/3 bound extracted");
        isTrue(r1.bounds().stream().anyMatch(b -> b.metric().contains("67.2%")), "67.2% bound extracted");
        isTrue(r1.bounds().stream().anyMatch(b -> b.metric().contains("5/6")), "5/6 bound extracted");
        isTrue(r1.integrity().numericConflicts() >= 1, "numeric latency conflict surfaced");
        equal(1L, r1.integrity().secretsHeldBack(), "secret held back");

        String md = Dossier.renderMarkdown(r1);
        isTrue(md.contains("# WATER DOSSIER"), "Markdown dossier header");
        isTrue(md.contains("Theorem") && md.contains("67.2%"), "Markdown contains extracted table rows");
        isTrue(!md.contains("sk-dossiertest"), "Markdown dossier never leaks secret");

        String xml = Dossier.renderXml(r1);
        isTrue(xml.contains("<water_dossier") && xml.contains("<structural_claims") && xml.contains("<quantitative_bounds"),
                "XML dossier renders structured sections");

        String json = Json.write(r1);
        isTrue(json.contains("\"merkleRoot\"") && json.contains("\"anchors\"") && json.contains("\"bounds\""),
                "JSON dossier serializes all structured records");
    }
}
