package com.abapkit.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Auto-detects LLM provider from API key prefix, discovers available models
 * live from provider endpoints, classifies models into speed/capability tiers,
 * and caches results for instant UI dropdown rendering.
 */
public final class ModelCatalogService {
    public enum Tier { FAST, BALANCED, REASONING }

    public record DetectedProvider(LlmProvider provider, String baseUrl, String label) {}

    public record ModelInfo(String id, Tier tier) {}

    private static final ConcurrentHashMap<String, List<ModelInfo>> CACHE = new ConcurrentHashMap<>();
    private final HttpClient http;

    public ModelCatalogService() {
        this.http = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(15))
                .build();
    }

    /**
     * Infers the LLM provider and default base URL from an API key prefix.
     * Returns null when the key does not match a known prefix.
     */
    public static DetectedProvider detectFromApiKey(String rawKey) {
        if (rawKey == null) return null;
        String key = rawKey.trim();
        if (key.isEmpty()) return null;

        if (key.startsWith("sk-ant-")) {
            return new DetectedProvider(LlmProvider.ANTHROPIC, "https://api.anthropic.com", "Anthropic Claude");
        }
        if (key.startsWith("AIza")) {
            return new DetectedProvider(LlmProvider.GEMINI, "https://generativelanguage.googleapis.com", "Google Gemini");
        }
        if (key.startsWith("sk-or-")) {
            return new DetectedProvider(LlmProvider.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", "OpenRouter");
        }
        if (key.startsWith("gsk_")) {
            return new DetectedProvider(LlmProvider.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", "Groq");
        }
        if (key.startsWith("xai-")) {
            return new DetectedProvider(LlmProvider.OPENAI_COMPATIBLE, "https://api.x.ai/v1", "xAI Grok");
        }
        if (key.startsWith("sk-")) {
            return new DetectedProvider(LlmProvider.OPENAI_COMPATIBLE, "https://api.openai.com/v1", "OpenAI");
        }
        return null;
    }

    public record ProviderPreset(String id, String label, LlmProvider provider, String baseUrl, boolean requiresKey) {}

    public static List<ProviderPreset> providerPresets() {
        return List.of(
                new ProviderPreset("anthropic", "Anthropic Claude", LlmProvider.ANTHROPIC, "https://api.anthropic.com", true),
                new ProviderPreset("gemini", "Google Gemini", LlmProvider.GEMINI, "https://generativelanguage.googleapis.com", true),
                new ProviderPreset("openai", "OpenAI", LlmProvider.OPENAI_COMPATIBLE, "https://api.openai.com/v1", true),
                new ProviderPreset("openrouter", "OpenRouter", LlmProvider.OPENAI_COMPATIBLE, "https://openrouter.ai/api/v1", true),
                new ProviderPreset("groq", "Groq", LlmProvider.OPENAI_COMPATIBLE, "https://api.groq.com/openai/v1", true),
                new ProviderPreset("xai", "xAI Grok", LlmProvider.OPENAI_COMPATIBLE, "https://api.x.ai/v1", true),
                new ProviderPreset("azure", "Azure OpenAI", LlmProvider.OPENAI_COMPATIBLE, "https://<resource>.openai.azure.com/openai/deployments/<deployment>", true),
                new ProviderPreset("ollama", "Ollama (Local)", LlmProvider.OPENAI_COMPATIBLE, "http://localhost:11434/v1", false),
                new ProviderPreset("custom", "Custom OpenAI-Compatible", LlmProvider.OPENAI_COMPATIBLE, "http://localhost:8000/v1", false)
        );
    }

    public static int estimateContextWindow(String modelId) {
        String m = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        if (m.contains("gemini-2.5") || m.contains("gemini-2.0") || m.contains("gemini-1.5-pro")) return 1_000_000;
        if (m.contains("gemini")) return 256_000;
        if (m.contains("claude")) return 200_000;
        if (m.contains("gpt-4.1") || m.contains("gpt-5")) return 400_000;
        if (m.contains("grok")) return 131_072;
        if (m.contains("llama") || m.contains("qwen") || m.contains("deepseek")) return 65_536;
        return 128_000;
    }

    public static Tier classifyTier(String modelId) {
        String m = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);

        // Reasoning / flagship deep-analysis models
        if (m.contains("opus")
                || m.contains("thinking")
                || m.contains("reasoner")
                || m.contains("-r1")
                || m.startsWith("r1")
                || m.matches(".*\\bo[134](?:[-_].*)?$")
                || m.contains("gpt-5")
                || m.contains("gemini-2.5-pro")
                || m.contains("gemini-3")
                || m.contains("deepseek-r1")) {
            return Tier.REASONING;
        }

        // Fast / lightweight / low-cost models
        if (m.contains("haiku")
                || m.contains("mini")
                || m.contains("nano")
                || m.contains("flash")
                || m.contains("lite")
                || m.contains("instant")
                || m.contains("8b")
                || m.contains("turbo")
                || m.contains("small")) {
            return Tier.FAST;
        }

        return Tier.BALANCED;
    }

    public static List<ModelInfo> fallbackModels(LlmProvider provider) {
        return switch (provider) {
            case ANTHROPIC -> List.of(
                    new ModelInfo("claude-haiku-5-5", Tier.FAST),
                    new ModelInfo("claude-sonnet-5-6", Tier.BALANCED),
                    new ModelInfo("claude-opus-5-6", Tier.REASONING)
            );
            case OPENAI_COMPATIBLE -> List.of(
                    new ModelInfo("gpt-4.1-mini", Tier.FAST),
                    new ModelInfo("gpt-4.1", Tier.BALANCED),
                    new ModelInfo("o3", Tier.REASONING)
            );
            case GEMINI -> List.of(
                    new ModelInfo("gemini-2.5-flash", Tier.FAST),
                    new ModelInfo("gemini-2.5-pro", Tier.REASONING)
            );
        };
    }

    public static List<ModelInfo> getCachedModels(LlmProvider provider, String baseUrl) {
        String key = cacheKey(provider, baseUrl);
        List<ModelInfo> cached = CACHE.get(key);
        return (cached != null && !cached.isEmpty()) ? cached : List.of();
    }

    public static void clearCache() {
        CACHE.clear();
    }

    public static List<ModelInfo> getCachedOrFallback(LlmProvider provider, String baseUrl) {
        List<ModelInfo> cached = getCachedModels(provider, baseUrl);
        return !cached.isEmpty() ? cached : fallbackModels(provider);
    }

    public static void putCache(LlmProvider provider, String baseUrl, List<ModelInfo> models) {
        if (models != null && !models.isEmpty()) {
            CACHE.put(cacheKey(provider, baseUrl), List.copyOf(models));
        }
    }

    public List<ModelInfo> fetchLiveModels(LlmProvider provider, String apiKey, String baseUrl)
            throws IOException, InterruptedException {
        String effectiveBase = (baseUrl == null || baseUrl.isBlank())
                ? provider.defaultBaseUrl()
                : baseUrl.trim().replaceAll("/+$", "");

        List<ModelInfo> models = switch (provider) {
            case ANTHROPIC -> fetchAnthropicModels(effectiveBase, apiKey);
            case OPENAI_COMPATIBLE -> fetchOpenAiCompatibleModels(effectiveBase, apiKey);
            case GEMINI -> fetchGeminiModels(effectiveBase, apiKey);
        };

        if (!models.isEmpty()) {
            putCache(provider, effectiveBase, models);
        }
        return models;
    }

    @SuppressWarnings("unchecked")
    private List<ModelInfo> fetchAnthropicModels(String baseUrl, String apiKey)
            throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1/models?limit=100"))
                .timeout(Duration.ofSeconds(20))
                .header("x-api-key", apiKey == null ? "" : apiKey.trim())
                .header("anthropic-version", "2023-06-01")
                .GET()
                .build();
        Map<String, Object> resp = executeJson(req, "Anthropic models");
        Set<String> ids = new LinkedHashSet<>();
        Object data = resp.get("data");
        if (data instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && m.get("id") != null) {
                    ids.add(String.valueOf(m.get("id")));
                }
            }
        }
        return toModelInfos(ids);
    }

    private static final String[] NON_CHAT_TOKENS = {
            "embedding", "embed", "whisper", "tts", "audio", "transcrib",
            "dall-e", "imagen", "-image", "image-gen", "image-", "veo", "lyria",
            "moderation", "babbage", "davinci", "aqa", "robotics", "computer-use",
            "deep-research", "realtime", "native-audio", "live", "antigravity"
    };

    public static boolean isNonChatModel(String modelId) {
        String lower = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        for (String tok : NON_CHAT_TOKENS) {
            if (lower.contains(tok)) return true;
        }
        return false;
    }

    /** Higher score = preferred by Auto mode within the same tier. */
    public static int modelQualityScore(String modelId) {
        String m = modelId == null ? "" : modelId.toLowerCase(Locale.ROOT);
        int score = 0;
        // Prefer flagship families over open-weights sidecars when both exist
        if (m.startsWith("gemini-")) score += 50;
        else if (m.startsWith("claude-")) score += 50;
        else if (m.startsWith("gpt-4") || m.startsWith("gpt-5") || m.matches("^o[134].*")) score += 50;
        else if (m.startsWith("gemma-")) score -= 40;

        // Prefer newer generations
        if (m.contains("2.5") || m.contains("gemini-3") || m.contains("claude-5") || m.contains("claude-fable") || m.contains("claude-4") || m.contains("claude-sonnet-4") || m.contains("claude-opus-4") || m.contains("gpt-5") || m.contains("gpt-4.1")) {
            score += 20;
        } else if (m.contains("2.0") || m.contains("3-7") || m.contains("3-5") || m.contains("gpt-4o")) {
            score += 10;
        }

        // Prefer stable over preview/exp/latest-beta builds
        if (!m.contains("preview") && !m.contains("exp") && !m.contains("beta") && !m.contains("001")) {
            score += 12;
        }
        return score;
    }

    private List<ModelInfo> fetchOpenAiCompatibleModels(String baseUrl, String apiKey)
            throws IOException, InterruptedException {
        HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/models"))
                .timeout(Duration.ofSeconds(20))
                .GET();
        if (apiKey != null && !apiKey.isBlank()) {
            rb.header("Authorization", "Bearer " + apiKey.trim());
        }
        Map<String, Object> resp = executeJson(rb.build(), "OpenAI-compatible models");
        Set<String> ids = new LinkedHashSet<>();
        Object data = resp.get("data");
        if (data instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && m.get("id") != null) {
                    String id = String.valueOf(m.get("id"));
                    if (isNonChatModel(id)) continue;
                    ids.add(id);
                }
            }
        }
        return toModelInfos(ids);
    }

    private List<ModelInfo> fetchGeminiModels(String baseUrl, String apiKey)
            throws IOException, InterruptedException {
        String key = apiKey == null ? "" : apiKey.trim();
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + "/v1beta/models"))
                .timeout(Duration.ofSeconds(20))
                .header("x-goog-api-key", key)
                .GET()
                .build();
        Map<String, Object> resp = executeJson(req, "Gemini models");
        Set<String> ids = new LinkedHashSet<>();
        Object listObj = resp.get("models");
        if (listObj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && m.get("name") != null) {
                    Object methods = m.get("supportedGenerationMethods");
                    if (methods instanceof List<?> ml && !ml.contains("generateContent")) {
                        continue;
                    }
                    String rawName = String.valueOf(m.get("name"));
                    String clean = rawName.startsWith("models/") ? rawName.substring("models/".length()) : rawName;
                    if (isNonChatModel(clean)) continue;
                    ids.add(clean);
                }
            }
        }
        return toModelInfos(ids);
    }

    private Map<String, Object> executeJson(HttpRequest req, String label)
            throws IOException, InterruptedException {
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() == 401 || resp.statusCode() == 403) {
            throw new IOException("Invalid or unauthorized API key (HTTP " + resp.statusCode() + ").");
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException(label + " failed (HTTP " + resp.statusCode() + ").");
        }
        return Json.parseObject(resp.body());
    }

    private static List<ModelInfo> toModelInfos(Set<String> ids) {
        List<ModelInfo> out = new ArrayList<>(ids.size());
        for (String id : ids) {
            out.add(new ModelInfo(id, classifyTier(id)));
        }
        out.sort((a, b) -> Integer.compare(modelQualityScore(b.id()), modelQualityScore(a.id())));
        return out;
    }

    private static String cacheKey(LlmProvider provider, String baseUrl) {
        String b = baseUrl == null ? "" : baseUrl.trim().replaceAll("/+$", "").toLowerCase(Locale.ROOT);
        return provider.name() + "|" + b;
    }
}
