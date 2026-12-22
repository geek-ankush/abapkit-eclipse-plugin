package com.abapkit.core;

public enum LlmProvider {
    ANTHROPIC("Anthropic Claude", "https://api.anthropic.com", "claude-sonnet-4-20250514"),
    OPENAI_COMPATIBLE("OpenAI / Compatible (LiteLLM, Ollama, etc.)", "https://api.openai.com/v1", "gpt-4.1"),
    GEMINI("Google Gemini", "https://generativelanguage.googleapis.com", "gemini-2.5-pro");

    private final String label;
    private final String defaultBaseUrl;
    private final String defaultModel;

    LlmProvider(String label, String defaultBaseUrl, String defaultModel) {
        this.label = label;
        this.defaultBaseUrl = defaultBaseUrl;
        this.defaultModel = defaultModel;
    }

    public String label() {
        return label;
    }

    public String defaultBaseUrl() {
        return defaultBaseUrl;
    }

    public String defaultModel() {
        return defaultModel;
    }

    public static LlmProvider fromName(String raw) {
        if (raw == null || raw.isBlank()) return ANTHROPIC;
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException ignored) {
            return ANTHROPIC;
        }
    }
}
