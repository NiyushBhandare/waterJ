package water.compile;

import java.util.Locale;
import java.util.Map;
import water.compile.ModelProfile.Family;

/**
 * Deterministic target detection from explicit override, environment variables, or MCP client name.
 *
 * <p>Honest boundary: MCP's handshake names the <em>client</em> (e.g. {@code claude-code}), not
 * necessarily the active model, so explicit overrides always win and the detected source is always
 * reported back transparently.
 */
public final class ModelDetector {

    public record Detected(ModelProfile profile, String source) {}

    private static final String[] ENV_KEYS = {
            "WATER_MODEL", "CLAUDE_CODE_MODEL", "ANTHROPIC_MODEL", "OPENAI_MODEL", "GEMINI_MODEL", "OLLAMA_MODEL", "LLM_MODEL"
    };

    private ModelDetector() {}

    public static Detected detect(String explicitModel, String mcpClientName) {
        return detect(explicitModel, mcpClientName, System.getenv());
    }

    /** Testable overload accepting an explicit environment map. */
    public static Detected detect(String explicitModel, String mcpClientName, Map<String, String> env) {
        Family family = ModelProfile.parseFamily(explicitModel);
        if (family != null) return new Detected(ModelProfile.of(family), "explicit");

        if (mcpClientName != null && !mcpClientName.isBlank()) {
            family = fromMcpClient(mcpClientName);
            if (family != null) return new Detected(ModelProfile.of(family), "client:" + mcpClientName.strip());
        }

        if (env != null) {
            for (String key : ENV_KEYS) {
                Family parsed = ModelProfile.parseFamily(env.get(key));
                if (parsed != null) return new Detected(ModelProfile.of(parsed), "env:" + key);
            }
        }

        return new Detected(ModelProfile.of(Family.CLAUDE), "default");
    }

    static Family fromMcpClient(String clientName) {
        String s = clientName.strip().toLowerCase(Locale.ROOT);
        if (s.contains("claude")) return Family.CLAUDE;
        if (s.contains("antigravity") || s.contains("gemini")) return Family.GEMINI;
        if (s.contains("codex") || s.contains("chatgpt") || s.contains("openai")) return Family.GPT;
        if (s.contains("ollama") || s.contains("sglang") || s.contains("lmstudio")) return Family.LOCAL;
        return null;
    }
}
