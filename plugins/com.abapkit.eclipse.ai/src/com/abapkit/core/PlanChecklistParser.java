package com.abapkit.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts structured plan checklist items from assistant responses so the UI
 * can render a compact live checklist card ([x], [/], [ ]).
 */
public final class PlanChecklistParser {
    private static final Pattern NUMBERED = Pattern.compile("^\\s*\\d+\\.\\s+(.*)$");
    private static final Pattern CHECKBOX = Pattern.compile("^\\s*[-*]\\s+\\[([ xX/])\\]\\s+(.*)$");

    public record PlanItem(String text, boolean done, boolean inProgress) {}

    private PlanChecklistParser() {}

    public static List<PlanItem> extractItems(String markdown, int maxItems) {
        if (markdown == null || markdown.isBlank()) return List.of();
        List<PlanItem> out = new ArrayList<>();
        boolean inCodeFence = false;
        for (String line : markdown.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("```")) {
                inCodeFence = !inCodeFence;
                continue;
            }
            if (inCodeFence) continue;
            Matcher cb = CHECKBOX.matcher(line);
            if (cb.matches()) {
                String mark = cb.group(1);
                String label = cleanLabel(cb.group(2));
                if (!label.isEmpty()) {
                    out.add(new PlanItem(label, "x".equalsIgnoreCase(mark), "/".equals(mark)));
                }
            } else {
                Matcher nm = NUMBERED.matcher(line);
                if (nm.matches()) {
                    String label = cleanLabel(nm.group(1));
                    if (!label.isEmpty() && label.length() <= 140) {
                        out.add(new PlanItem(label, false, false));
                    }
                }
            }
            if (out.size() >= maxItems) break;
        }
        return out.size() >= 2 ? out : List.of();
    }

    private static String cleanLabel(String raw) {
        return raw.replaceAll("\\*\\*|`", "").trim();
    }
}
