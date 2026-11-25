package water.compile;

import static water.testkit.Check.equal;
import static water.testkit.Check.isTrue;

import java.util.Map;
import water.compile.ModelProfile.Family;
import water.testkit.Test;

class ModelProfileTest {

    @Test void profilesEncodeDocumentedSpecsAndFitsCheck() {
        ModelProfile claude = ModelProfile.of(Family.CLAUDE);
        ModelProfile gpt = ModelProfile.of(Family.GPT);
        ModelProfile gemini = ModelProfile.of(Family.GEMINI);
        ModelProfile local = ModelProfile.of(Family.LOCAL);

        equal(ModelProfile.Format.XML, claude.format(), "Claude prefers XML");
        equal(ModelProfile.Format.MARKDOWN, gpt.format(), "GPT uses Markdown");
        isTrue(gemini.contextTokens() > claude.contextTokens(), "Gemini has larger context window");
        isTrue(claude.fits(10_000) && !local.fits(10_000), "10k tokens fits Claude, too big for 8k local");
        equal(1_024, claude.minCachePrefixTokens(), "Claude prompt cache minimum");
    }

    @Test void detectorIsDeterministicWithClearPrecedence() {
        var d1 = ModelDetector.detect("gpt-5", "claude-code", Map.of("GEMINI_MODEL", "gemini-2.5"));
        equal(Family.GPT, d1.profile().family(), "explicit model wins");
        equal("explicit", d1.source(), "source");

        var d2 = ModelDetector.detect(null, "claude-code", Map.of("OPENAI_MODEL", "gpt-4o"));
        equal(Family.CLAUDE, d2.profile().family(), "MCP client name maps honestly");
        isTrue(d2.source().startsWith("client:"), "source notes client, not model");

        var d3 = ModelDetector.detect(null, null, Map.of("OLLAMA_MODEL", "qwen2.5"));
        equal(Family.LOCAL, d3.profile().family(), "env OLLAMA_MODEL maps to local");

        var d4 = ModelDetector.detect(null, null, Map.of());
        equal(Family.CLAUDE, d4.profile().family(), "default fallback");
        equal("default", d4.source(), "source");
    }
}
