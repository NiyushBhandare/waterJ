package water.compile;

import java.util.List;
import java.util.Locale;

/**
 * Honest, deterministic target profile for an LLM: documented context size, minimum prefix
 * caching threshold, and preferred document framing (XML tags for Claude per Anthropic's
 * long-context guide; Markdown elsewhere).
 *
 * <p>No invented per-model magic multipliers or hidden state: every field corresponds to a
 * documented platform specification and can be overridden locally.
 */
public record ModelProfile(
        String id,
        Family family,
        Format format,
        long contextTokens,
        long defaultAutoCapTokens,
        int minCachePrefixTokens,
        String note) {

    public enum Family { CLAUDE, GPT, GEMINI, LOCAL }

    public enum Format { MARKDOWN, XML }

    public static ModelProfile of(Family family) {
        Family f = family == null ? Family.CLAUDE : family;
        return switch (f) {
            case CLAUDE -> new ModelProfile(
                    "claude", f, Format.XML, 200_000, 8_000, 1_024,
                    "XML document tags; 200k context; 1,024-token prompt cache floor");
            case GPT -> new ModelProfile(
                    "gpt", f, Format.MARKDOWN, 128_000, 8_000, 1_024,
                    "Markdown headers; 128k context; 1,024-token prompt cache floor");
            case GEMINI -> new ModelProfile(
                    "gemini", f, Format.MARKDOWN, 1_000_000, 16_000, 2_048,
                    "Markdown headers; 1M context; 2,048-token prompt cache floor");
            case LOCAL -> new ModelProfile(
                    "local", f, Format.MARKDOWN, 8_192, 3_072, 64,
                    "Markdown headers; 8k local context budget");
        };
    }

    /** Parses a family alias ("claude", "sonnet", "gpt", "gemini", "ollama", "local"). */
    public static Family parseFamily(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.strip().toLowerCase(Locale.ROOT);
        if (s.contains("claude") || s.contains("sonnet") || s.contains("opus") || s.contains("haiku") || s.contains("anthropic"))
            return Family.CLAUDE;
        if (s.contains("gpt") || s.contains("openai") || s.contains("codex") || s.startsWith("o1") || s.startsWith("o3") || s.startsWith("o4"))
            return Family.GPT;
        if (s.contains("gemini") || s.contains("google") || s.contains("antigravity"))
            return Family.GEMINI;
        if (s.contains("local") || s.contains("ollama") || s.contains("sglang") || s.contains("vllm")
                || s.contains("llama") || s.contains("qwen") || s.contains("mistral") || s.contains("deepseek"))
            return Family.LOCAL;
        return null;
    }

    /** Reports whether {@code tokens} comfortably fits inside this target's context window (leaving headroom for reply). */
    public boolean fits(long tokens) {
        return tokens <= (contextTokens * 3) / 4;
    }

    public static List<ModelProfile> defaults() {
        return List.of(of(Family.CLAUDE), of(Family.GPT), of(Family.GEMINI), of(Family.LOCAL));
    }
}
