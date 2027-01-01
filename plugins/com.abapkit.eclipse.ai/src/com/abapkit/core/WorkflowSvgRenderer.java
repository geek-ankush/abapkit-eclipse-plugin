package com.abapkit.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Generates self-contained inline SVG workflow flowcharts (zero external dependencies)
 * from execution traces or explicit node/edge specs.
 * Inspired by microsoft/vscode-copilotstudio's Workflow Visualizer.
 */
public final class WorkflowSvgRenderer {
    public record WorkflowNode(String id, String label, String kind) {}
    public record WorkflowEdge(String from, String to, String label) {}
    public record WorkflowSpec(String title, List<WorkflowNode> nodes, List<WorkflowEdge> edges) {}

    public record TraceEvent(long timestampMs, String kind, String name, long durationMs, String detail) {}

    private WorkflowSvgRenderer() {}

    public static WorkflowSpec fromTrace(String title, List<TraceEvent> trace) {
        List<WorkflowNode> nodes = new ArrayList<>();
        if (trace != null) {
            int start = Math.max(0, trace.size() - 16);
            for (int i = start; i < trace.size(); i++) {
                TraceEvent t = trace.get(i);
                String kind = switch (t.kind() == null ? "step" : t.kind()) {
                    case "prompt" -> "start";
                    case "error" -> "error";
                    case "tool_call" -> "tool";
                    case "hook" -> "decision";
                    default -> "step";
                };
                String dur = t.durationMs() > 0 ? String.format(" (%.1fs)", t.durationMs() / 1000.0) : "";
                nodes.add(new WorkflowNode("n" + i, t.name() + dur, kind));
            }
        }
        if (!nodes.isEmpty() && !"error".equals(nodes.get(nodes.size() - 1).kind())) {
            nodes.add(new WorkflowNode("done", "Completed", "end"));
        }
        return new WorkflowSpec(title == null || title.isBlank() ? "Agent Workflow" : title, nodes, List.of());
    }

    public static String renderSvg(WorkflowSpec spec) {
        List<WorkflowNode> nodes = spec == null || spec.nodes() == null ? List.of() : spec.nodes();
        if (nodes.isEmpty()) {
            return "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"340\" height=\"72\" viewBox=\"0 0 340 72\">"
                    + "<rect width=\"340\" height=\"72\" rx=\"10\" fill=\"#191B21\" stroke=\"#343946\"/>"
                    + "<text x=\"170\" y=\"41\" text-anchor=\"middle\" fill=\"#949CAE\" font-family=\"Segoe UI,sans-serif\" font-size=\"12\">No workflow steps yet</text></svg>";
        }
        int count = Math.min(nodes.size(), 24);
        int nodeW = 280;
        int nodeH = 46;
        int gapY = 26;
        int padX = 28;
        int padTop = 40;
        int width = nodeW + padX * 2;
        int height = padTop + count * nodeH + Math.max(0, count - 1) * gapY + 24;

        Map<String, int[]> pos = new LinkedHashMap<>();
        for (int i = 0; i < count; i++) {
            pos.put(nodes.get(i).id(), new int[]{padX, padTop + i * (nodeH + gapY)});
        }

        List<WorkflowEdge> edges = spec.edges() != null && !spec.edges().isEmpty()
                ? spec.edges()
                : defaultEdges(nodes, count);

        StringBuilder sb = new StringBuilder();
        sb.append("<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"").append(width).append("\" height=\"").append(height)
                .append("\" viewBox=\"0 0 ").append(width).append(' ').append(height).append("\">");
        sb.append("<defs><marker id=\"akArr\" markerWidth=\"8\" markerHeight=\"6\" refX=\"7\" refY=\"3\" orient=\"auto\">")
                .append("<polygon points=\"0 0, 8 3, 0 6\" fill=\"#6B7280\"/></marker></defs>");
        sb.append("<rect x=\"0.5\" y=\"0.5\" width=\"").append(width - 1).append("\" height=\"").append(height - 1)
                .append("\" rx=\"10\" fill=\"#14161A\" stroke=\"#343946\"/>");
        sb.append("<text x=\"").append(padX).append("\" y=\"24\" fill=\"#EEF1F6\" font-family=\"Segoe UI,sans-serif\" font-size=\"13\" font-weight=\"700\">")
                .append(esc(truncate(spec.title(), 36))).append("</text>");

        for (WorkflowEdge e : edges) {
            int[] a = pos.get(e.from());
            int[] b = pos.get(e.to());
            if (a == null || b == null) continue;
            int x1 = a[0] + nodeW / 2;
            int y1 = a[1] + nodeH;
            int x2 = b[0] + nodeW / 2;
            int y2 = b[1];
            if (y2 >= y1) {
                sb.append("<line x1=\"").append(x1).append("\" y1=\"").append(y1)
                        .append("\" x2=\"").append(x2).append("\" y2=\"").append(y2 - 2)
                        .append("\" stroke=\"#6B7280\" stroke-width=\"1.5\" marker-end=\"url(#akArr)\"/>");
                if (e.label() != null && !e.label().isBlank()) {
                    sb.append("<text x=\"").append(x1 + 6).append("\" y=\"").append((y1 + y2) / 2 + 3)
                            .append("\" fill=\"#949CAE\" font-family=\"Segoe UI,sans-serif\" font-size=\"9.5\">")
                            .append(esc(truncate(e.label(), 20))).append("</text>");
                }
            } else {
                int rx = width - 10;
                sb.append("<path d=\"M ").append(a[0] + nodeW).append(' ').append(a[1] + nodeH / 2)
                        .append(" C ").append(rx).append(' ').append(a[1] + nodeH / 2).append(", ")
                        .append(rx).append(' ').append(b[1] + nodeH / 2).append(", ")
                        .append(b[0] + nodeW + 2).append(' ').append(b[1] + nodeH / 2)
                        .append("\" fill=\"none\" stroke=\"#FBBF24\" stroke-width=\"1.3\" stroke-dasharray=\"4 2\" marker-end=\"url(#akArr)\"/>");
            }
        }

        for (int i = 0; i < count; i++) {
            WorkflowNode n = nodes.get(i);
            int[] p = pos.get(n.id());
            String[] theme = colorsFor(n.kind());
            sb.append("<rect x=\"").append(p[0]).append("\" y=\"").append(p[1])
                    .append("\" width=\"").append(nodeW).append("\" height=\"").append(nodeH)
                    .append("\" rx=\"8\" fill=\"").append(theme[0]).append("\" stroke=\"").append(theme[1]).append("\" stroke-width=\"1.4\"/>");
            sb.append("<text x=\"").append(p[0] + 10).append("\" y=\"").append(p[1] + 16)
                    .append("\" fill=\"").append(theme[1]).append("\" font-family=\"Segoe UI,sans-serif\" font-size=\"9\" font-weight=\"700\">")
                    .append(theme[2]).append("</text>");
            sb.append("<text x=\"").append(p[0] + 10).append("\" y=\"").append(p[1] + 34)
                    .append("\" fill=\"#EEF1F6\" font-family=\"Segoe UI,sans-serif\" font-size=\"11.5\">")
                    .append(esc(truncate(n.label(), 34))).append("</text>");
        }
        sb.append("</svg>");
        return sb.toString();
    }

    private static List<WorkflowEdge> defaultEdges(List<WorkflowNode> nodes, int count) {
        List<WorkflowEdge> out = new ArrayList<>();
        for (int i = 0; i < count - 1; i++) {
            out.add(new WorkflowEdge(nodes.get(i).id(), nodes.get(i + 1).id(), null));
        }
        return out;
    }

    private static String[] colorsFor(String kind) {
        return switch (kind == null ? "step" : kind) {
            case "start" -> new String[]{"#182C4A", "#3B82F6", "START"};
            case "end" -> new String[]{"#16352B", "#34D399", "DONE"};
            case "tool" -> new String[]{"#21242C", "#60A5FA", "TOOL"};
            case "decision" -> new String[]{"#3A2E16", "#FBBF24", "CHECK"};
            case "error" -> new String[]{"#401A1E", "#F87171", "ERROR"};
            default -> new String[]{"#1D1F26", "#6B7280", "STEP"};
        };
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() > max ? s.substring(0, max - 1) + "…" : s;
    }

    private static String esc(String s) {
        return s == null ? "" : s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
