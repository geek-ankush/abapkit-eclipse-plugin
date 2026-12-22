package com.abapkit.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Structured, replannable task plan for one chat session.
 *
 * <p>The model calls {@code update_plan} with the full step list. Each call replaces the plan.
 * When the titles change after a plan already existed, the call counts as a replan and may carry a
 * {@code replan_reason}. The plan is local state only; it never touches SAP.
 */
public final class PlanState {
    public static final String TOOL_NAME = "update_plan";
    public static final int MAX_STEPS = 20;
    static final int MAX_TITLE_CHARS = 160;

    public enum Status {
        PENDING("pending"), IN_PROGRESS("in_progress"), DONE("done"), BLOCKED("blocked");

        private final String wire;

        Status(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        static Status parse(Object raw) {
            String s = raw == null ? "pending" : String.valueOf(raw).trim().toLowerCase(Locale.ROOT).replace('-', '_');
            for (Status st : values()) {
                if (st.wire.equals(s)) return st;
            }
            return null;
        }
    }

    public record Step(String id, String title, Status status) {}

    private List<Step> steps = new ArrayList<>();
    private int replans = 0;
    private String lastReason = "";

    public static McpTool toolDefinition() {
        return new McpTool(
                TOOL_NAME,
                "Create or replace the task plan for this request. Call it first for any task with 3 or more steps, "
                        + "mark one step in_progress, and call it again as steps finish. Call it again with replan_reason when a "
                        + "check fails or the request changes. Local only; it does not change SAP.",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "steps", Map.of(
                                        "type", "array",
                                        "description", "The complete ordered plan (replaces the previous plan).",
                                        "items", Map.of(
                                                "type", "object",
                                                "properties", Map.of(
                                                        "id", Map.of("type", "string"),
                                                        "title", Map.of("type", "string"),
                                                        "status", Map.of("type", "string",
                                                                "enum", List.of("pending", "in_progress", "done", "blocked"))
                                                ),
                                                "required", List.of("title")
                                        )
                                ),
                                "replan_reason", Map.of("type", "string",
                                        "description", "Why the plan changed (required when replanning after a failure).")
                        ),
                        "required", List.of("steps")
                )
        );
    }

    /** Applies a plan update. Returns the text the model sees; errors start with "ERROR:". */
    public synchronized String apply(Map<String, Object> args) {
        Object rawSteps = args == null ? null : args.get("steps");
        if (!(rawSteps instanceof List<?> list) || list.isEmpty()) {
            return "ERROR: update_plan needs a non-empty `steps` array.";
        }
        if (list.size() > MAX_STEPS) {
            return "ERROR: a plan may have at most " + MAX_STEPS + " steps; got " + list.size() + ".";
        }
        List<Step> next = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        int inProgress = 0;
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> m)) {
                return "ERROR: step " + (i + 1) + " must be an object with `title` and `status`.";
            }
            Object rawTitle = m.get("title");
            String title = rawTitle == null ? "" : String.valueOf(rawTitle).trim();
            if (title.isEmpty()) return "ERROR: step " + (i + 1) + " has no title.";
            if (title.length() > MAX_TITLE_CHARS) title = title.substring(0, MAX_TITLE_CHARS);
            Status status = Status.parse(m.get("status"));
            if (status == null) return "ERROR: step " + (i + 1) + " has an unknown status: " + m.get("status");
            if (status == Status.IN_PROGRESS) inProgress++;
            String id = m.get("id") == null || String.valueOf(m.get("id")).isBlank() ? "s" + (i + 1) : String.valueOf(m.get("id")).trim();
            if (!ids.add(id)) return "ERROR: duplicate step id: " + id;
            next.add(new Step(id, title, status));
        }
        if (inProgress > 1) return "ERROR: at most one step may be in_progress (found " + inProgress + ").";

        String reason = args.get("replan_reason") == null ? "" : String.valueOf(args.get("replan_reason")).trim();
        boolean hadPlan = !steps.isEmpty();
        boolean changed = hadPlan && !sameTitles(steps, next);
        if (changed) {
            replans++;
            lastReason = reason.isEmpty() ? "plan revised" : reason;
        }
        steps = next;

        StringBuilder out = new StringBuilder("Plan saved: ").append(progressLine());
        if (changed) out.append(" [REPLAN #").append(replans).append(": ").append(lastReason).append(']');
        out.append('\n').append(render());
        return out.toString().trim();
    }

    public synchronized List<Step> steps() {
        return List.copyOf(steps);
    }

    public synchronized int replanCount() {
        return replans;
    }

    public synchronized boolean isEmpty() {
        return steps.isEmpty();
    }

    /** One line for the status bar, e.g. "2/5 done · now: Write ZCL_X". */
    public synchronized String progressLine() {
        if (steps.isEmpty()) return "no plan";
        long done = steps.stream().filter(s -> s.status() == Status.DONE).count();
        String now = steps.stream()
                .filter(s -> s.status() == Status.IN_PROGRESS)
                .map(Step::title)
                .findFirst()
                .orElse("");
        String base = done + "/" + steps.size() + " done";
        return now.isEmpty() ? base : base + " · now: " + now;
    }

    /** Checklist rendering used in tool results and the sub-agent context. */
    public synchronized String render() {
        StringBuilder sb = new StringBuilder();
        for (Step s : steps) {
            String box = switch (s.status()) {
                case DONE -> "[x]";
                case IN_PROGRESS -> "[/]";
                case BLOCKED -> "[!]";
                case PENDING -> "[ ]";
            };
            sb.append("- ").append(box).append(' ').append(s.title()).append(" (").append(s.id()).append(")\n");
        }
        return sb.toString().trim();
    }

    private static boolean sameTitles(List<Step> a, List<Step> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!a.get(i).title().equals(b.get(i).title())) return false;
        }
        return true;
    }
}
