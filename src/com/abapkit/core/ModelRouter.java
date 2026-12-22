package com.abapkit.core;

import com.abapkit.core.ModelCatalogService.ModelInfo;
import com.abapkit.core.ModelCatalogService.Tier;
import java.util.List;
import java.util.Locale;

/**
 * Smart task-based model router (similar to Antigravity Auto mode).
 * Picks FAST, BALANCED, or REASONING tier from discovered models based on prompt complexity
 * or sub-agent role.
 */
public final class ModelRouter {
    public record RoutingDecision(String modelId, Tier tier, String reason, boolean autoSelected) {}

    private static final java.util.concurrent.ConcurrentHashMap<String, Long> MODEL_COOLDOWN_UNTIL_MS =
            new java.util.concurrent.ConcurrentHashMap<>();

    private ModelRouter() {}

    /** Marks a model temporarily unavailable (429/503) or dead for the session (404). */
    public static void markModelUnavailable(String modelId, String errorMessage) {
        if (modelId == null || modelId.isBlank()) return;
        String m = errorMessage == null ? "" : errorMessage.toLowerCase(Locale.ROOT);
        long durationMs = m.contains("http 404") || m.contains("multiturn")
                ? 24L * 60 * 60 * 1000 // dead for this session
                : 60L * 1000;          // 60s cooldown for 429/503
        MODEL_COOLDOWN_UNTIL_MS.put(modelId, System.currentTimeMillis() + durationMs);
    }

    public static boolean isModelHealthy(String modelId) {
        Long until = MODEL_COOLDOWN_UNTIL_MS.get(modelId);
        if (until == null) return true;
        if (System.currentTimeMillis() >= until) {
            MODEL_COOLDOWN_UNTIL_MS.remove(modelId);
            return true;
        }
        return false;
    }

    public static void clearCooldowns() {
        MODEL_COOLDOWN_UNTIL_MS.clear();
    }

    public static RoutingDecision selectForTask(
            LlmConfig config,
            String prompt,
            String subAgentRole,
            List<ModelInfo> availableModels
    ) {
        if (!config.autoModel()) {
            String fixed = config.effectiveModel();
            return new RoutingDecision(fixed, ModelCatalogService.classifyTier(fixed), "manual selection", false);
        }

        List<ModelInfo> catalog = (availableModels == null || availableModels.isEmpty())
                ? ModelCatalogService.getCachedOrFallback(config.provider(), config.effectiveBaseUrl())
                : availableModels;

        List<ModelInfo> healthy = new java.util.ArrayList<>();
        for (ModelInfo m : catalog) {
            if (!ModelCatalogService.isNonChatModel(m.id()) && isModelHealthy(m.id())) {
                healthy.add(m);
            }
        }
        List<ModelInfo> pool = healthy.isEmpty() ? catalog : healthy;

        TierDecision desired = inferTier(prompt, subAgentRole);
        String chosen = pickModelForTier(pool, desired.tier(), config.effectiveModel());
        return new RoutingDecision(chosen, desired.tier(), desired.reason(), true);
    }

    public static List<String> fallbackCandidates(
            LlmConfig config,
            String primaryModel,
            Tier preferredTier,
            List<ModelInfo> availableModels
    ) {
        List<ModelInfo> catalog = (availableModels == null || availableModels.isEmpty())
                ? ModelCatalogService.getCachedOrFallback(config.provider(), config.effectiveBaseUrl())
                : availableModels;
        List<ModelInfo> sorted = new java.util.ArrayList<>(catalog);
        sorted.sort((a, b) -> {
            int aPref = a.tier() == preferredTier ? 1000 : 0;
            int bPref = b.tier() == preferredTier ? 1000 : 0;
            return Integer.compare(
                    bPref + ModelCatalogService.modelQualityScore(b.id()),
                    aPref + ModelCatalogService.modelQualityScore(a.id())
            );
        });
        List<String> out = new java.util.ArrayList<>();
        for (ModelInfo m : sorted) {
            if (!m.id().equals(primaryModel)
                    && !ModelCatalogService.isNonChatModel(m.id())
                    && isModelHealthy(m.id())
                    && !out.contains(m.id())) {
                out.add(m.id());
            }
        }
        return out;
    }

    private record TierDecision(Tier tier, String reason) {}

    private static TierDecision inferTier(String prompt, String subAgentRole) {
        if (subAgentRole != null && !subAgentRole.isBlank()) {
            String role = subAgentRole.trim().toLowerCase(Locale.ROOT);
            if (role.contains("review") || role.contains("audit") || role.contains("architect") || role.contains("security")) {
                return new TierDecision(Tier.REASONING, role + " sub-agent");
            }
            if (role.contains("research") || role.contains("search") || role.contains("lookup")) {
                return new TierDecision(Tier.FAST, role + " sub-agent");
            }
            if (role.contains("verif") || role.contains("check") || role.contains("qa")) {
                return new TierDecision(Tier.BALANCED, role + " sub-agent");
            }
        }

        String p = prompt == null ? "" : prompt.trim().toLowerCase(Locale.ROOT);
        int len = p.length();

        // Exact short greetings / pings -> FAST
        if (p.matches("^(hi|hello|hey|yo|ping|test|ok|okay|thanks|thank you|help)[!.?\\s]*$")) {
            return new TierDecision(Tier.FAST, "quick greeting / ping");
        }

        // Deep reasoning / architecture / hard debugging / multi-object tasks
        if (len > 900
                || containsAny(p, "architect", "design", "refactor", "security audit", "short dump",
                "st22", "root cause", "race condition", "deadlock", "behavior implementation",
                "rap bo", "draft", "end-to-end", "migration", "performance bottleneck",
                "review this", "fix this")) {
            return new TierDecision(Tier.REASONING, "complex reasoning / deep analysis");
        }

        // Fast lookups, lists, searches, quick checks
        if (len < 160 && containsAny(p, "search ", "find ", "list ", "where used", "whereused",
                "show ", "describe ", "preview ", "query ", "get table", "what is", "ping",
                "hello", "status", "count", "check syntax")) {
            return new TierDecision(Tier.FAST, "quick lookup / search");
        }

        return new TierDecision(Tier.BALANCED, "general ABAP coding task");
    }

    private static String pickModelForTier(List<ModelInfo> catalog, Tier target, String fallback) {
        // Always prefer flagship families (gemini/claude/gpt) over sidecar models (gemma) across tiers
        ModelInfo preferred = findBestFlagship(catalog, target);
        if (preferred != null) return preferred.id();

        String match = findFirst(catalog, target);
        if (match != null) return match;

        // Graceful fallback order between tiers
        Tier[] order = switch (target) {
            case REASONING -> new Tier[]{Tier.BALANCED, Tier.FAST};
            case FAST -> new Tier[]{Tier.BALANCED, Tier.REASONING};
            case BALANCED -> new Tier[]{Tier.REASONING, Tier.FAST};
        };
        for (Tier t : order) {
            match = findFirst(catalog, t);
            if (match != null) return match;
        }
        return fallback;
    }

    private static ModelInfo findBestFlagship(List<ModelInfo> catalog, Tier target) {
        ModelInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (ModelInfo m : catalog) {
            String lower = m.id().toLowerCase(Locale.ROOT);
            if (lower.startsWith("gemma-")) continue;
            int tierBonus = m.tier() == target ? 25 : 0;
            int score = ModelCatalogService.modelQualityScore(m.id()) + tierBonus;
            if (score > bestScore) {
                bestScore = score;
                best = m;
            }
        }
        return best;
    }

    private static String findFirst(List<ModelInfo> catalog, Tier tier) {
        ModelInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (ModelInfo m : catalog) {
            if (m.tier() == tier) {
                int s = ModelCatalogService.modelQualityScore(m.id());
                if (s > bestScore) {
                    bestScore = s;
                    best = m;
                }
            }
        }
        return best == null ? null : best.id();
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }
}
