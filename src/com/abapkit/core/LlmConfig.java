package com.abapkit.core;

public record LlmConfig(
        LlmProvider provider,
        String apiKey,
        String baseUrl,
        String model,
        int maxToolSteps,
        int timeoutSeconds,
        boolean autoModel
) {
    /** Convenience constructor preserving backwards compatibility (autoModel = false). */
    public LlmConfig(
            LlmProvider provider,
            String apiKey,
            String baseUrl,
            String model,
            int maxToolSteps,
            int timeoutSeconds
    ) {
        this(provider, apiKey, baseUrl, model, maxToolSteps, timeoutSeconds, false);
    }

    public LlmConfig withModel(String overrideModel, boolean overrideAuto) {
        return new LlmConfig(provider, apiKey, baseUrl, overrideModel, maxToolSteps, timeoutSeconds, overrideAuto);
    }

    public LlmConfig withModelAndTimeout(String overrideModel, boolean overrideAuto, int overrideTimeoutSeconds) {
        return new LlmConfig(provider, apiKey, baseUrl, overrideModel, maxToolSteps, overrideTimeoutSeconds, overrideAuto);
    }

    public String effectiveBaseUrl() {
        String raw = (baseUrl == null || baseUrl.isBlank()) ? provider.defaultBaseUrl() : baseUrl.trim();
        return raw.replaceAll("/+$", "");
    }

    public String effectiveModel() {
        return (model == null || model.isBlank()) ? provider.defaultModel() : model.trim();
    }

    /** Returns the configured step cap, or {@link Integer#MAX_VALUE} when {@code maxToolSteps <= 0} (unlimited). */
    public int effectiveMaxToolSteps() {
        return maxToolSteps <= 0 ? Integer.MAX_VALUE : maxToolSteps;
    }

    public int effectiveTimeoutSeconds() {
        return timeoutSeconds <= 0 ? 120 : timeoutSeconds;
    }
}
