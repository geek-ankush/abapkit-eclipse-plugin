package com.abapkit.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tracks session token estimates, cache tokens, latency, per-tool calls,
 * and structured TraceEvents (local-only, for SVG Workflow Visualizer & Diagnostics).
 */
public final class SessionTelemetry {
    private final AtomicInteger turns = new AtomicInteger();
    private final AtomicInteger inputTokensEst = new AtomicInteger();
    private final AtomicInteger outputTokensEst = new AtomicInteger();
    private final AtomicInteger cacheReadTokens = new AtomicInteger();
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicInteger toolErrors = new AtomicInteger();
    private final AtomicLong totalLatencyMs = new AtomicLong();
    private final Map<String, AtomicInteger> toolCounts = new ConcurrentHashMap<>();
    private final List<WorkflowSvgRenderer.TraceEvent> trace = new CopyOnWriteArrayList<>();

    public void recordTurn(int inTok, int outTok, long latencyMs) {
        recordTurn(inTok, outTok, 0, latencyMs);
    }

    public void recordTurn(int inTok, int outTok, int cacheRead, long latencyMs) {
        turns.incrementAndGet();
        inputTokensEst.addAndGet(Math.max(0, inTok));
        outputTokensEst.addAndGet(Math.max(0, outTok));
        cacheReadTokens.addAndGet(Math.max(0, cacheRead));
        totalLatencyMs.addAndGet(Math.max(0, latencyMs));
    }

    public void recordToolCall(String toolName, boolean error) {
        toolCalls.incrementAndGet();
        if (error) toolErrors.incrementAndGet();
        if (toolName != null && !toolName.isBlank()) {
            toolCounts.computeIfAbsent(toolName, k -> new AtomicInteger()).incrementAndGet();
        }
    }

    public void recordTrace(String kind, String name, long durationMs, String detail) {
        String safeDetail = detail == null ? "" : (detail.length() > 180 ? detail.substring(0, 180) : detail);
        trace.add(new WorkflowSvgRenderer.TraceEvent(System.currentTimeMillis(), kind, name, Math.max(0, durationMs), safeDetail));
        while (trace.size() > 300) {
            trace.remove(0);
        }
    }

    public List<WorkflowSvgRenderer.TraceEvent> getTrace() {
        return Collections.unmodifiableList(new ArrayList<>(trace));
    }

    public String exportTraceJson() {
        List<Map<String, Object>> arr = new ArrayList<>();
        for (var e : trace) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("timestampMs", e.timestampMs());
            m.put("kind", e.kind());
            m.put("name", e.name());
            m.put("durationMs", e.durationMs());
            m.put("detail", e.detail());
            arr.add(m);
        }
        return Json.stringify(Map.of("events", arr));
    }

    public void reset() {
        turns.set(0);
        inputTokensEst.set(0);
        outputTokensEst.set(0);
        cacheReadTokens.set(0);
        toolCalls.set(0);
        toolErrors.set(0);
        totalLatencyMs.set(0);
        toolCounts.clear();
        trace.clear();
    }

    public int totalTokensEst() {
        return inputTokensEst.get() + outputTokensEst.get();
    }

    public String compactBadge(int currentContextTokens) {
        if (currentContextTokens >= 1000) {
            return String.format("~%.1fk tok", currentContextTokens / 1000.0);
        }
        return "~" + currentContextTokens + " tok";
    }

    public String formatSummary(int currentContextTokens) {
        StringBuilder sb = new StringBuilder();
        sb.append("Turns: ").append(turns.get()).append('\n');
        sb.append("Current context: ").append(compactBadge(currentContextTokens)).append('\n');
        sb.append("Cumulative est. tokens: ~").append(inputTokensEst.get())
                .append(" in / ~").append(outputTokensEst.get()).append(" out");
        if (cacheReadTokens.get() > 0) sb.append(" (cache read: ").append(cacheReadTokens.get()).append(')');
        sb.append('\n');
        sb.append("Total latency: ").append(String.format("%.1fs", totalLatencyMs.get() / 1000.0)).append('\n');
        sb.append("Tool calls: ").append(toolCalls.get())
                .append(" (errors: ").append(toolErrors.get()).append(")\n");
        if (!toolCounts.isEmpty()) {
            sb.append("By tool:\n");
            toolCounts.entrySet().stream()
                    .sorted((a, b) -> Integer.compare(b.getValue().get(), a.getValue().get()))
                    .limit(12)
                    .forEach(e -> sb.append("- ").append(e.getKey()).append(": ").append(e.getValue().get()).append('\n'));
        }
        return sb.toString().trim();
    }
}
