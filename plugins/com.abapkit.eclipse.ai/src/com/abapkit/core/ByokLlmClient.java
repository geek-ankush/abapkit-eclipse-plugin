package com.abapkit.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Direct Bring-Your-Own-Key (BYOK) LLM client supporting Anthropic Claude,
 * OpenAI / OpenAI-compatible endpoints, and Google Gemini with tool calling.
 */
public final class ByokLlmClient {
    public record ToolCall(String id, String name, Map<String, Object> arguments, String thoughtSignature) {
        public ToolCall(String id, String name, Map<String, Object> arguments) {
            this(id, name, arguments, null);
        }
    }

    public record LlmMessage(
            String role,
            String text,
            List<ToolCall> toolCalls,
            String toolCallId,
            String toolName
    ) {
        public static LlmMessage user(String text) {
            return new LlmMessage("user", text, List.of(), null, null);
        }

        public static LlmMessage assistant(String text, List<ToolCall> toolCalls) {
            return new LlmMessage("assistant", text, toolCalls == null ? List.of() : toolCalls, null, null);
        }

        public static LlmMessage toolResult(String id, String name, String output) {
            return new LlmMessage("tool", output, List.of(), id, name);
        }
    }

    private final HttpClient http;
    private volatile CompletableFuture<?> activeRequest;

    public ByokLlmClient() {
        this.http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
    }

    public void cancelActiveRequest() {
        CompletableFuture<?> f = activeRequest;
        if (f != null && !f.isDone()) {
            f.cancel(true);
        }
    }

    /**
     * Extracts incremental text delta from a single SSE {@code data:} JSON payload line
     * for Anthropic, OpenAI/compatible, or Gemini streaming endpoints.
     */
    @SuppressWarnings("unchecked")
    public static String extractSseDelta(LlmProvider provider, String jsonPayload) {
        if (jsonPayload == null) return "";
        String trimmed = jsonPayload.trim();
        if (trimmed.isEmpty() || "[DONE]".equals(trimmed) || !trimmed.startsWith("{")) return "";
        Map<String, Object> obj;
        try {
            obj = Json.parseObject(trimmed);
        } catch (IllegalArgumentException ignored) {
            return "";
        }
        return switch (provider) {
            case ANTHROPIC -> {
                if ("content_block_delta".equals(obj.get("type"))
                        && obj.get("delta") instanceof Map<?, ?> dm
                        && "text_delta".equals(dm.get("type"))
                        && dm.get("text") != null) {
                    yield String.valueOf(dm.get("text"));
                }
                yield "";
            }
            case OPENAI_COMPATIBLE -> {
                if (obj.get("choices") instanceof List<?> choices && !choices.isEmpty()
                        && choices.get(0) instanceof Map<?, ?> c0
                        && c0.get("delta") instanceof Map<?, ?> delta
                        && delta.get("content") != null) {
                    yield String.valueOf(delta.get("content"));
                }
                yield "";
            }
            case GEMINI -> {
                if (obj.get("candidates") instanceof List<?> cands && !cands.isEmpty()
                        && cands.get(0) instanceof Map<?, ?> c0
                        && c0.get("content") instanceof Map<?, ?> content
                        && content.get("parts") instanceof List<?> parts) {
                    StringBuilder sb = new StringBuilder();
                    for (Object p : parts) {
                        if (p instanceof Map<?, ?> pm && pm.get("text") != null) {
                            sb.append(pm.get("text"));
                        }
                    }
                    yield sb.toString();
                }
                yield "";
            }
        };
    }

    /**
     * Streams incremental text deltas via SSE when {@code tools} is empty; falls back to
     * structured {@link #send} when tool definitions are attached so function calls and
     * Gemini {@code thoughtSignature} remain intact.
     */
    public LlmMessage sendStreaming(
            LlmConfig config,
            String systemPrompt,
            List<LlmMessage> history,
            List<McpTool> tools,
            Consumer<String> onDelta
    ) throws IOException, InterruptedException {
        if ((tools != null && !tools.isEmpty()) || onDelta == null) {
            LlmMessage msg = send(config, systemPrompt, history, tools);
            if (onDelta != null && msg.text() != null && !msg.text().isEmpty()) {
                onDelta.accept(msg.text());
            }
            return msg;
        }
        if ((config.apiKey() == null || config.apiKey().isBlank()) && config.provider() != LlmProvider.OPENAI_COMPATIBLE) {
            throw new IOException("API key is required for " + config.provider().label() + ". Configure it in AbapKit AI Preferences.");
        }
        HttpRequest req = buildStreamingRequest(config, systemPrompt, history);
        return executeStreaming(req, config.provider(), config.provider().label(), onDelta);
    }

    private HttpRequest buildStreamingRequest(LlmConfig config, String systemPrompt, List<LlmMessage> history) {
        return switch (config.provider()) {
            case ANTHROPIC -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", config.effectiveModel());
                body.put("max_tokens", 4096);
                body.put("stream", true);
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    body.put("system", systemPrompt);
                }
                List<Map<String, Object>> messages = new ArrayList<>();
                for (LlmMessage m : history) {
                    if ("user".equals(m.role())) {
                        messages.add(Map.of("role", "user", "content", m.text() == null ? "" : m.text()));
                    } else if ("assistant".equals(m.role())) {
                        messages.add(Map.of("role", "assistant", "content", m.text() == null ? "" : m.text()));
                    }
                }
                body.put("messages", messages);
                yield HttpRequest.newBuilder()
                        .uri(URI.create(config.effectiveBaseUrl() + "/v1/messages"))
                        .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .header("x-api-key", config.apiKey() == null ? "" : config.apiKey())
                        .header("anthropic-version", "2023-06-01")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)))
                        .build();
            }
            case OPENAI_COMPATIBLE -> {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("model", config.effectiveModel());
                body.put("stream", true);
                List<Map<String, Object>> messages = new ArrayList<>();
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    messages.add(Map.of("role", "system", "content", systemPrompt));
                }
                for (LlmMessage m : history) {
                    if ("user".equals(m.role())) {
                        messages.add(Map.of("role", "user", "content", m.text() == null ? "" : m.text()));
                    } else if ("assistant".equals(m.role())) {
                        messages.add(Map.of("role", "assistant", "content", m.text() == null ? "" : m.text()));
                    }
                }
                body.put("messages", messages);
                HttpRequest.Builder rb = HttpRequest.newBuilder()
                        .uri(URI.create(config.effectiveBaseUrl() + "/chat/completions"))
                        .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)));
                if (config.apiKey() != null && !config.apiKey().isBlank()) {
                    rb.header("Authorization", "Bearer " + config.apiKey().trim());
                }
                yield rb.build();
            }
            case GEMINI -> {
                Map<String, Object> body = new LinkedHashMap<>();
                if (systemPrompt != null && !systemPrompt.isBlank()) {
                    body.put("system_instruction", Map.of("parts", List.of(Map.of("text", systemPrompt))));
                }
                List<Map<String, Object>> contents = new ArrayList<>();
                for (LlmMessage m : history) {
                    if ("user".equals(m.role())) {
                        contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", m.text() == null ? "" : m.text()))));
                    } else if ("assistant".equals(m.role())) {
                        contents.add(Map.of("role", "model", "parts", List.of(Map.of("text", m.text() == null ? "" : m.text()))));
                    }
                }
                body.put("contents", contents);
                String url = config.effectiveBaseUrl()
                        + "/v1beta/models/" + config.effectiveModel()
                        + ":streamGenerateContent?alt=sse";
                yield HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .header("x-goog-api-key", config.apiKey() == null ? "" : config.apiKey().trim())
                        .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)))
                        .build();
            }
        };
    }

    private LlmMessage executeStreaming(
            HttpRequest req,
            LlmProvider provider,
            String providerLabel,
            Consumer<String> onDelta
    ) throws IOException, InterruptedException {
        int timeoutSec = req.timeout().map(d -> (int) Math.max(5, d.getSeconds())).orElse(20);
        CompletableFuture<HttpResponse<Stream<String>>> future = http.sendAsync(req, HttpResponse.BodyHandlers.ofLines());
        this.activeRequest = future;
        HttpResponse<Stream<String>> resp;
        try {
            resp = future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new IOException(providerLabel + " stream timed out after " + timeoutSec + "s");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof IOException ioe) throw ioe;
            throw new IOException(providerLabel + " stream failed: " + (cause == null ? ee.getMessage() : cause.getMessage()), cause);
        } catch (java.util.concurrent.CancellationException ce) {
            throw new InterruptedException("Request cancelled by user");
        }

        StringBuilder fullText = new StringBuilder();
        try (Stream<String> lines = resp.body()) {
            if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
                String errBody = String.join("\n", lines.toList());
                throw new IOException(providerLabel + " API returned HTTP " + resp.statusCode() + ": " + errBody);
            }
            var it = lines.iterator();
            while (it.hasNext()) {
                if (Thread.currentThread().isInterrupted() || future.isCancelled()) {
                    throw new InterruptedException("Request cancelled by user");
                }
                String line = it.next();
                if (line == null) continue;
                String trimmed = line.trim();
                if (!trimmed.startsWith("data:")) continue;
                String payload = trimmed.substring(5).trim();
                if ("[DONE]".equals(payload)) break;
                String delta = extractSseDelta(provider, payload);
                if (!delta.isEmpty()) {
                    fullText.append(delta);
                    onDelta.accept(delta);
                }
            }
        } finally {
            if (this.activeRequest == future) {
                this.activeRequest = null;
            }
        }
        return LlmMessage.assistant(fullText.toString(), List.of());
    }

    public LlmMessage send(LlmConfig config, String systemPrompt, List<LlmMessage> history, List<McpTool> tools)
            throws IOException, InterruptedException {
        if ((config.apiKey() == null || config.apiKey().isBlank()) && config.provider() != LlmProvider.OPENAI_COMPATIBLE) {
            throw new IOException("API key is required for " + config.provider().label() + ". Configure it in AbapKit AI Preferences.");
        }
        return switch (config.provider()) {
            case ANTHROPIC -> callAnthropic(config, systemPrompt, history, tools);
            case OPENAI_COMPATIBLE -> callOpenAi(config, systemPrompt, history, tools);
            case GEMINI -> callGemini(config, systemPrompt, history, tools);
        };
    }

    /** Output budget per Anthropic turn. 4096 was truncating long ABAP sources mid-tool-call. */
    static final int ANTHROPIC_MAX_TOKENS = 16000;

    private LlmMessage callAnthropic(LlmConfig config, String systemPrompt, List<LlmMessage> history, List<McpTool> tools)
            throws IOException, InterruptedException {
        Map<String, Object> body = buildAnthropicBody(config.effectiveModel(), systemPrompt, history, tools);

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(config.effectiveBaseUrl() + "/v1/messages"))
                .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("x-api-key", config.apiKey() == null ? "" : config.apiKey())
                .header("anthropic-version", "2023-06-01")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)))
                .build();

        Map<String, Object> resp = executeJson(req, "Anthropic");
        StringBuilder textOut = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        Object contentObj = resp.get("content");
        if (contentObj instanceof List<?> blocks) {
            for (Object item : blocks) {
                if (item instanceof Map<?, ?> bm) {
                    String type = String.valueOf(bm.get("type"));
                    if ("text".equals(type) && bm.get("text") != null) {
                        if (!textOut.isEmpty()) textOut.append('\n');
                        textOut.append(bm.get("text"));
                    } else if ("tool_use".equals(type)) {
                        String id = String.valueOf(bm.get("id"));
                        String name = String.valueOf(bm.get("name"));
                        Map<String, Object> input = bm.get("input") instanceof Map<?, ?> im
                                ? (Map<String, Object>) im
                                : Map.of();
                        calls.add(new ToolCall(id, name, input));
                    }
                }
            }
        }
        Object stopReason = resp.get("stop_reason");
        if ("max_tokens".equals(stopReason)) {
            textOut.append("\n\n[Response cut off at the output token limit. Reply 'continue' to resume.]");
        }
        return LlmMessage.assistant(textOut.toString(), calls);
    }

    /**
     * Builds the Anthropic Messages API request body.
     * Public so CoreSelfTest can verify the wire format offline.
     *
     * <ul>
     *   <li>System prompt and the last tool definition carry {@code cache_control} (prompt caching),
     *       so the large static prefix is billed at the cached rate on later turns.</li>
     *   <li>All tool_result blocks of one assistant turn, plus any follow-up user text, are merged into
     *       a single user message, as the Messages API requires.</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> buildAnthropicBody(String model, String systemPrompt, List<LlmMessage> history, List<McpTool> tools) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("max_tokens", ANTHROPIC_MAX_TOKENS);
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            body.put("system", List.of(Map.of(
                    "type", "text",
                    "text", systemPrompt,
                    "cache_control", Map.of("type", "ephemeral"))));
        }

        List<Map<String, Object>> messages = new ArrayList<>();
        for (LlmMessage m : history) {
            if ("user".equals(m.role())) {
                appendAnthropicBlock(messages, "user",
                        Map.of("type", "text", "text", m.text() == null || m.text().isBlank() ? "(empty)" : m.text()));
            } else if ("assistant".equals(m.role())) {
                List<Map<String, Object>> blocks = new ArrayList<>();
                if (m.text() != null && !m.text().isBlank()) {
                    blocks.add(Map.of("type", "text", "text", m.text()));
                }
                for (ToolCall tc : m.toolCalls()) {
                    Map<String, Object> b = new LinkedHashMap<>();
                    b.put("type", "tool_use");
                    b.put("id", tc.id());
                    b.put("name", tc.name());
                    b.put("input", tc.arguments());
                    blocks.add(b);
                }
                if (blocks.isEmpty()) {
                    blocks.add(Map.of("type", "text", "text", "(no output)"));
                }
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("role", "assistant");
                am.put("content", blocks);
                messages.add(am);
            } else if ("tool".equals(m.role())) {
                Map<String, Object> b = new LinkedHashMap<>();
                b.put("type", "tool_result");
                b.put("tool_use_id", m.toolCallId());
                b.put("content", m.text() == null ? "" : m.text());
                appendAnthropicBlock(messages, "user", b);
            }
        }
        body.put("messages", messages);

        if (tools != null && !tools.isEmpty()) {
            List<Map<String, Object>> toolDefs = new ArrayList<>();
            for (McpTool t : tools) {
                Map<String, Object> td = new LinkedHashMap<>();
                td.put("name", t.name());
                td.put("description", t.description());
                td.put("input_schema", t.inputSchema());
                toolDefs.add(td);
            }
            // Cache breakpoint after the full tool list (system + tools prefix is then cached as one block)
            toolDefs.get(toolDefs.size() - 1).put("cache_control", Map.of("type", "ephemeral"));
            body.put("tools", toolDefs);
        }
        return body;
    }

    /** Appends a content block, merging into the previous message when it has the same role. */
    @SuppressWarnings("unchecked")
    private static void appendAnthropicBlock(List<Map<String, Object>> messages, String role, Map<String, Object> block) {
        if (!messages.isEmpty()) {
            Map<String, Object> last = messages.get(messages.size() - 1);
            if (role.equals(last.get("role")) && last.get("content") instanceof List<?>) {
                ((List<Object>) last.get("content")).add(block);
                return;
            }
        }
        List<Object> content = new ArrayList<>();
        content.add(block);
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", role);
        msg.put("content", content);
        messages.add(msg);
    }

    @SuppressWarnings("unchecked")
    private LlmMessage callOpenAi(LlmConfig config, String systemPrompt, List<LlmMessage> history, List<McpTool> tools)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", config.effectiveModel());

        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            messages.add(Map.of("role", "system", "content", systemPrompt));
        }
        for (LlmMessage m : history) {
            if ("user".equals(m.role())) {
                messages.add(Map.of("role", "user", "content", m.text() == null ? "" : m.text()));
            } else if ("assistant".equals(m.role())) {
                Map<String, Object> am = new LinkedHashMap<>();
                am.put("role", "assistant");
                am.put("content", m.text() == null ? "" : m.text());
                if (!m.toolCalls().isEmpty()) {
                    List<Map<String, Object>> tcs = new ArrayList<>();
                    for (ToolCall tc : m.toolCalls()) {
                        tcs.add(Map.of(
                                "id", tc.id(),
                                "type", "function",
                                "function", Map.of(
                                        "name", tc.name(),
                                        "arguments", Json.stringify(tc.arguments())
                                )
                        ));
                    }
                    am.put("tool_calls", tcs);
                }
                messages.add(am);
            } else if ("tool".equals(m.role())) {
                Map<String, Object> tm = new LinkedHashMap<>();
                tm.put("role", "tool");
                tm.put("tool_call_id", m.toolCallId());
                tm.put("content", m.text() == null ? "" : m.text());
                messages.add(tm);
            }
        }
        body.put("messages", messages);

        if (tools != null && !tools.isEmpty()) {
            List<Map<String, Object>> toolDefs = new ArrayList<>();
            for (McpTool t : tools) {
                toolDefs.add(Map.of(
                        "type", "function",
                        "function", Map.of(
                                "name", t.name(),
                                "description", t.description(),
                                "parameters", t.inputSchema()
                        )
                ));
            }
            body.put("tools", toolDefs);
        }

        HttpRequest.Builder rb = HttpRequest.newBuilder()
                .uri(URI.create(config.effectiveBaseUrl() + "/chat/completions"))
                .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)));
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            rb.header("Authorization", "Bearer " + config.apiKey().trim());
        }

        Map<String, Object> resp = executeJson(rb.build(), "OpenAI");
        List<Object> choices = (List<Object>) resp.getOrDefault("choices", List.of());
        if (choices.isEmpty()) {
            return LlmMessage.assistant("", List.of());
        }
        Map<String, Object> first = (Map<String, Object>) choices.get(0);
        Map<String, Object> msg = (Map<String, Object>) first.getOrDefault("message", Map.of());
        String text = msg.get("content") == null ? "" : String.valueOf(msg.get("content"));

        List<ToolCall> calls = new ArrayList<>();
        Object tcObj = msg.get("tool_calls");
        if (tcObj instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof Map<?, ?> tm) {
                    String id = String.valueOf(tm.get("id"));
                    Map<String, Object> fn = (Map<String, Object>) tm.get("function");
                    String fnName = String.valueOf(fn.get("name"));
                    String argStr = fn.get("arguments") == null ? "{}" : String.valueOf(fn.get("arguments"));
                    Map<String, Object> parsedArgs = argStr.isBlank() ? Map.of() : Json.parseObject(argStr);
                    calls.add(new ToolCall(id, fnName, parsedArgs));
                }
            }
        }
        return LlmMessage.assistant(text, calls);
    }

    @SuppressWarnings("unchecked")
    private LlmMessage callGemini(LlmConfig config, String systemPrompt, List<LlmMessage> history, List<McpTool> tools)
            throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        if (systemPrompt != null && !systemPrompt.isBlank()) {
            body.put("system_instruction", Map.of("parts", List.of(Map.of("text", systemPrompt))));
        }

        List<Map<String, Object>> contents = new ArrayList<>();
        for (LlmMessage m : history) {
            if ("user".equals(m.role())) {
                contents.add(Map.of("role", "user", "parts", List.of(Map.of("text", m.text() == null ? "" : m.text()))));
            } else if ("assistant".equals(m.role())) {
                List<Map<String, Object>> parts = new ArrayList<>();
                if (m.text() != null && !m.text().isEmpty()) {
                    parts.add(Map.of("text", m.text()));
                }
                for (ToolCall tc : m.toolCalls()) {
                    Map<String, Object> part = new LinkedHashMap<>();
                    part.put("functionCall", Map.of("name", tc.name(), "args", tc.arguments()));
                    // Gemini 3.x requires thoughtSignature echoed back on functionCall parts
                    String sig = (tc.thoughtSignature() != null && !tc.thoughtSignature().isBlank())
                            ? tc.thoughtSignature()
                            : "skip_thought_signature_validator";
                    part.put("thoughtSignature", sig);
                    parts.add(part);
                }
                contents.add(Map.of("role", "model", "parts", parts));
            } else if ("tool".equals(m.role())) {
                contents.add(Map.of("role", "user", "parts", List.of(
                        Map.of("functionResponse", Map.of(
                                "name", m.toolName(),
                                "response", Map.of("result", m.text() == null ? "" : m.text())
                        ))
                )));
            }
        }
        body.put("contents", contents);

        if (tools != null && !tools.isEmpty()) {
            List<Map<String, Object>> decls = new ArrayList<>();
            for (McpTool t : tools) {
                decls.add(Map.of(
                        "name", t.name(),
                        "description", t.description(),
                        "parameters", sanitizeGeminiSchema(t.inputSchema())
                ));
            }
            body.put("tools", List.of(Map.of("functionDeclarations", decls)));
        }

        String url = config.effectiveBaseUrl()
                + "/v1beta/models/" + config.effectiveModel()
                + ":generateContent";

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(config.effectiveTimeoutSeconds()))
                .header("Content-Type", "application/json")
                .header("x-goog-api-key", config.apiKey() == null ? "" : config.apiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(Json.stringify(body)))
                .build();

        Map<String, Object> resp = executeJson(req, "Gemini");
        List<Object> candidates = (List<Object>) resp.getOrDefault("candidates", List.of());
        if (candidates.isEmpty()) {
            return LlmMessage.assistant("", List.of());
        }
        Map<String, Object> first = (Map<String, Object>) candidates.get(0);
        Map<String, Object> content = (Map<String, Object>) first.getOrDefault("content", Map.of());
        List<Object> parts = (List<Object>) content.getOrDefault("parts", List.of());

        StringBuilder textOut = new StringBuilder();
        List<ToolCall> calls = new ArrayList<>();
        int idx = 1;
        for (Object item : parts) {
            if (item instanceof Map<?, ?> pm) {
                if (pm.get("text") != null) {
                    if (!textOut.isEmpty()) textOut.append('\n');
                    textOut.append(pm.get("text"));
                } else if (pm.get("functionCall") instanceof Map<?, ?> fc) {
                    String fnName = String.valueOf(fc.get("name"));
                    Map<String, Object> args = fc.get("args") instanceof Map<?, ?> am
                            ? (Map<String, Object>) am
                            : Map.of();
                    String sig = pm.get("thoughtSignature") != null ? String.valueOf(pm.get("thoughtSignature")) : null;
                    calls.add(new ToolCall("gemini_call_" + (idx++), fnName, args, sig));
                }
            }
        }
        return LlmMessage.assistant(textOut.toString(), calls);
    }

    @SuppressWarnings("unchecked")
    public static Object sanitizeGeminiSchema(Object node) {
        return sanitizeGeminiSchema(node, false);
    }

    @SuppressWarnings("unchecked")
    private static Object sanitizeGeminiSchema(Object node, boolean inPropertiesMap) {
        if (node instanceof Map<?, ?> map) {
            Map<String, Object> clean = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String k = String.valueOf(e.getKey());
                if (inPropertiesMap) {
                    // Keys inside a "properties" map are parameter names (e.g. "title", "pattern", "default") — never strip them!
                    clean.put(k, sanitizeGeminiSchema(e.getValue(), false));
                    continue;
                }
                if ("additionalProperties".equals(k) || "$schema".equals(k)
                        || "default".equals(k) || "pattern".equals(k)
                        || "examples".equals(k) || "$defs".equals(k)
                        || "definitions".equals(k) || "title".equals(k)) {
                    continue;
                }
                if ("properties".equals(k)) {
                    clean.put(k, sanitizeGeminiSchema(e.getValue(), true));
                    continue;
                }
                if ("type".equals(k) && e.getValue() instanceof List<?> typeList) {
                    Object nonNull = null;
                    boolean nullable = false;
                    for (Object t : typeList) {
                        if ("null".equals(String.valueOf(t))) nullable = true;
                        else if (nonNull == null) nonNull = t;
                    }
                    clean.put("type", nonNull == null ? "string" : nonNull);
                    if (nullable) clean.put("nullable", true);
                    continue;
                }
                clean.put(k, sanitizeGeminiSchema(e.getValue(), false));
            }
            // Gemini rejects any required[] entry missing from sibling properties{}.
            if (!inPropertiesMap && clean.containsKey("required") && clean.get("required") instanceof List<?> reqList) {
                Map<?, ?> props = clean.get("properties") instanceof Map<?, ?> pm ? pm : Map.of();
                List<Object> validReq = new ArrayList<>();
                for (Object r : reqList) {
                    if (r != null && props.containsKey(String.valueOf(r))) {
                        validReq.add(r);
                    }
                }
                if (validReq.isEmpty()) {
                    clean.remove("required");
                } else {
                    clean.put("required", validReq);
                }
            }
            return clean;
        }
        if (node instanceof List<?> list) {
            List<Object> clean = new ArrayList<>(list.size());
            for (Object item : list) clean.add(sanitizeGeminiSchema(item, false));
            return clean;
        }
        return node;
    }

    /** Extracts inline &lt;think&gt;...&lt;/think&gt; reasoning blocks into [text, thinking]. */
    public static String[] parseInlineThinkTags(String raw) {
        if (raw == null || !raw.toLowerCase().contains("<think>")) {
            return new String[]{raw == null ? "" : raw, ""};
        }
        StringBuilder think = new StringBuilder();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("(?is)<think>([\\s\\S]*?)</think>").matcher(raw);
        StringBuffer out = new StringBuffer();
        while (m.find()) {
            String t = m.group(1).trim();
            if (!t.isEmpty()) {
                if (!think.isEmpty()) think.append("\n\n");
                think.append(t);
            }
            m.appendReplacement(out, "");
        }
        m.appendTail(out);
        return new String[]{out.toString().trim(), think.toString()};
    }

    private Map<String, Object> executeJson(HttpRequest req, String providerLabel)
            throws IOException, InterruptedException {
        int timeoutSec = req.timeout().map(d -> (int) Math.max(5, d.getSeconds())).orElse(20);
        CompletableFuture<HttpResponse<String>> future = http.sendAsync(req, HttpResponse.BodyHandlers.ofString());
        this.activeRequest = future;
        HttpResponse<String> resp;
        try {
            resp = future.get(timeoutSec, TimeUnit.SECONDS);
        } catch (TimeoutException te) {
            future.cancel(true);
            throw new IOException(providerLabel + " request timed out after " + timeoutSec + "s");
        } catch (ExecutionException ee) {
            Throwable cause = ee.getCause();
            if (cause instanceof IOException ioe) throw ioe;
            throw new IOException(providerLabel + " request failed: " + (cause == null ? ee.getMessage() : cause.getMessage()), cause);
        } catch (java.util.concurrent.CancellationException ce) {
            throw new InterruptedException("Request cancelled by user");
        } finally {
            if (this.activeRequest == future) {
                this.activeRequest = null;
            }
        }
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            throw new IOException(providerLabel + " API returned HTTP " + resp.statusCode() + ": " + resp.body());
        }
        return Json.parseObject(resp.body());
    }
}
