package com.abapkit.core;

import com.abapkit.core.ByokLlmClient.LlmMessage;
import java.util.ArrayList;
import java.util.List;

/**
 * Estimates token usage and compacts older conversation turns into a concise
 * summary message so long RAP/multi-object sessions stay within context limits.
 */
public final class ContextCompactor {
    /** Soft threshold: crossing it compacts the history. It never refuses or stops a request. */
    public static final int DEFAULT_AUTO_COMPACT_TOKENS = 60_000;
    public static final int SUMMARY_INPUT_CHARS = 24_000;
    public static final int SUMMARY_FALLBACK_CHARS = 12_000;
    public static final String SUMMARY_SYSTEM_PROMPT = String.join("\n",
            "You compress an ABAP development chat so the work can continue.",
            "Write a factual summary under 900 words with these sections: Goal, Objects (names, and what was changed, created, activated or verified), Decisions, Errors seen and their fixes, Open items.",
            "Keep SAP object names, package and transport names, and error messages exactly. Do not invent anything that is not in the transcript.");
    public static final int DEFAULT_KEEP_RECENT = 6;

    private ContextCompactor() {}

    public static int estimateTokens(String text) {
        if (text == null || text.isEmpty()) return 0;
        return Math.max(1, (text.length() + 3) / 4);
    }

    public static int estimateTokens(List<LlmMessage> history, String systemPrompt) {
        int total = estimateTokens(systemPrompt);
        if (history != null) {
            for (LlmMessage m : history) {
                total += estimateTokens(m.text()) + 4;
                if (m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                    total += estimateTokens(Json.stringify(m.toolCalls().stream()
                            .map(tc -> tc.name() + ":" + tc.arguments())
                            .toList()));
                }
            }
        }
        return total;
    }

    public static boolean needsCompaction(List<LlmMessage> history, String systemPrompt, int budgetTokens) {
        return history != null && history.size() > DEFAULT_KEEP_RECENT + 2
                && estimateTokens(history, systemPrompt) > budgetTokens;
    }

    /** Plain transcript of messages for the summariser. Keeps the newest lines when the budget is exceeded. */
    public static String transcriptOf(List<LlmMessage> messages, int maxChars) {
        List<String> lines = new ArrayList<>();
        for (LlmMessage m : messages) {
            String role = m.role() == null ? "msg" : m.role();
            String name = "tool".equals(role) && m.toolName() != null ? "tool " + m.toolName() : role;
            String text = m.text() == null ? "" : m.text().replaceAll("\\s+", " ").trim();
            if (text.length() > 600) text = text.substring(0, 600) + "…";
            lines.add(name + ": " + text);
        }
        int total = lines.stream().mapToInt(l -> l.length() + 1).sum();
        int start = 0;
        while (total > maxChars && start < lines.size() - 1) {
            total -= lines.get(start).length() + 1;
            start++;
        }
        StringBuilder sb = new StringBuilder(start > 0 ? "…(older lines omitted to fit)\n" : "");
        for (int i = start; i < lines.size(); i++) sb.append(lines.get(i)).append('\n');
        return sb.toString();
    }

    /**
     * Compacts older turns (everything before the last {@code keepRecent} messages)
     * into a single structured summary message while preserving recent context verbatim.
     */
    public static List<LlmMessage> compact(List<LlmMessage> history, int keepRecent) {
        if (history == null || history.size() <= keepRecent + 1) {
            return history == null ? List.of() : new ArrayList<>(history);
        }
        int split = Math.max(0, history.size() - Math.max(2, keepRecent));
        StringBuilder summary = new StringBuilder("[Compacted earlier conversation context — ")
                .append(split).append(" message(s) summarized]\n");
        for (int i = 0; i < split; i++) {
            LlmMessage m = history.get(i);
            String role = m.role() == null ? "msg" : m.role();
            String snippet = m.text() == null ? "" : m.text().replaceAll("\\s+", " ").trim();
            if (snippet.length() > 160) snippet = snippet.substring(0, 160) + "…";
            if ("tool".equals(role)) {
                summary.append("- Tool(").append(m.toolName() == null ? "tool" : m.toolName())
                        .append("): ").append(snippet).append('\n');
            } else if ("assistant".equals(role) && m.toolCalls() != null && !m.toolCalls().isEmpty()) {
                List<String> names = m.toolCalls().stream().map(ByokLlmClient.ToolCall::name).toList();
                summary.append("- Assistant called ").append(names);
                if (!snippet.isEmpty()) summary.append(": ").append(snippet);
                summary.append('\n');
            } else {
                summary.append("- ").append(role).append(": ").append(snippet).append('\n');
            }
        }
        // Cap summary size so compaction always shrinks context drastically
        String compactText = summary.length() > SUMMARY_FALLBACK_CHARS
                ? summary.substring(0, SUMMARY_FALLBACK_CHARS) + "\n…(older details truncated)"
                : summary.toString().trim();

        List<LlmMessage> out = new ArrayList<>();
        out.add(LlmMessage.user(compactText));
        for (int i = split; i < history.size(); i++) {
            out.add(history.get(i));
        }
        return out;
    }
}
