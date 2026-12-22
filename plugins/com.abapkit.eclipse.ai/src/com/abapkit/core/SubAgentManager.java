package com.abapkit.core;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Thread-safe sub-agent manager allowing the main agent to spawn background
 * verification, review, and research sub-agents with read-only tool filtering
 * and recursion protection.
 */
public final class SubAgentManager {
    public enum Status { RUNNING, COMPLETED, FAILED, CANCELLED }

    public static final class AgentRun {
        public final String id;
        public final String role;
        public final String task;
        public final boolean readOnly;
        public final Instant startedAt;
        public volatile Instant finishedAt;
        public volatile Status status = Status.RUNNING;
        public volatile String result = "";
        public volatile String error;
        final CompletableFuture<String> future = new CompletableFuture<>();
        final AgentOrchestrator orchestrator;

        AgentRun(String id, String role, String task, boolean readOnly, AgentOrchestrator orchestrator) {
            this.id = id;
            this.role = role;
            this.task = task;
            this.readOnly = readOnly;
            this.startedAt = Instant.now();
            this.orchestrator = orchestrator;
        }
    }

    public static final Set<String> SUB_AGENT_TOOL_NAMES = Set.of(
            "spawn_agent", "list_agents", "get_agent_result", "wait_for_agent", "wait_for_agents"
    );

    private static final String[] MUTATING_PREFIXES = {
            "Create", "Modify", "SmartModify", "Patch", "Delete", "Activate",
            "Release", "ProposeAndDeploy", "RunClass", "ApplyHelperUpgrade",
            "Contribute"
    };

    private final ByokLlmClient llmClient;
    private final McpStdioClient mcpClient;
    private final AtomicInteger counter = new AtomicInteger(1);
    private final ConcurrentHashMap<String, AgentRun> runs = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "abapkit-subagent-" + System.nanoTime());
        t.setDaemon(true);
        return t;
    });

    public SubAgentManager(ByokLlmClient llmClient, McpStdioClient mcpClient) {
        this.llmClient = llmClient;
        this.mcpClient = mcpClient;
    }

    public static List<McpTool> subAgentToolDefinitions() {
        List<McpTool> list = new ArrayList<>();

        list.add(new McpTool(
                "spawn_agent",
                "Spawn a background sub-agent to verify, review, or research work done (e.g. role='verifier', 'reviewer', 'researcher', or custom). Read-only by default so checker agents cannot modify SAP objects.",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "role", Map.of("type", "string", "description", "Sub-agent role: verifier, reviewer, researcher, or custom label"),
                                "task", Map.of("type", "string", "description", "Specific instructions and what to check/return"),
                                "readonly", Map.of("type", "boolean", "description", "Restrict sub-agent to read-only inspection tools (default: true)")
                        ),
                        "required", List.of("role", "task")
                )
        ));

        list.add(new McpTool(
                "list_agents",
                "List all spawned sub-agents with their id, role, read-only flag, status, and elapsed time.",
                Map.of("type", "object", "properties", Map.of())
        ));

        list.add(new McpTool(
                "get_agent_result",
                "Retrieve the current status or final report of a spawned sub-agent without blocking.",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "agent_id", Map.of("type", "string", "description", "ID returned by spawn_agent")
                        ),
                        "required", List.of("agent_id")
                )
        ));

        list.add(new McpTool(
                "wait_for_agent",
                "Wait for a spawned sub-agent to finish and return its final verification/review report.",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "agent_id", Map.of("type", "string", "description", "ID returned by spawn_agent"),
                                "timeout_seconds", Map.of("type", "integer", "description", "Maximum seconds to wait (default: 120)")
                        ),
                        "required", List.of("agent_id")
                )
        ));

        list.add(new McpTool(
                "wait_for_agents",
                "Wait for several spawned sub-agents at once and return every report. Use after spawning independent agents in the same reply. Shares one timeout across all of them.",
                Map.of(
                        "type", "object",
                        "properties", Map.of(
                                "agent_ids", Map.of("type", "array", "items", Map.of("type", "string"),
                                        "description", "IDs returned by spawn_agent"),
                                "timeout_seconds", Map.of("type", "integer", "description", "Shared maximum seconds to wait (default: 120)")
                        ),
                        "required", List.of("agent_ids")
                )
        ));

        return list;
    }

    public static boolean isSubAgentTool(String name) {
        return name != null && SUB_AGENT_TOOL_NAMES.contains(name);
    }

    public static boolean isReadOnlyTool(McpTool tool) {
        String name = tool.name();
        if (isSubAgentTool(name)) return false;
        if ("CallSapTool".equals(name)) return false;
        for (String prefix : MUTATING_PREFIXES) {
            if (name.startsWith(prefix)) return false;
        }
        return true;
    }

    public static String systemPromptForRole(String role, boolean readOnly) {
        String normalized = role == null ? "verifier" : role.trim().toLowerCase(Locale.ROOT);
        String base = switch (normalized) {
            case "verifier", "checker", "qa" ->
                    "You are an AbapKit Verification Sub-Agent. Independently verify the work done: "
                            + "check syntax, active vs inactive state, object existence, field/type consistency, and edge cases. "
                            + "Whenever you see a custom Z* or Y* object referenced, use WhereUsed, CodeSearch, or SearchObject "
                            + "to check its definition and system-wide references when needed. "
                            + "Report concrete PASS/FAIL findings with evidence.";
            case "reviewer", "auditor" ->
                    "You are an AbapKit Code Review Sub-Agent. Audit ABAP/CDS/RAP code for performance, "
                            + "Clean ABAP style, security/authorization gaps, locking, and exception handling. "
                            + "When a custom Z* or Y* object is involved, look up its references with WhereUsed or CodeSearch "
                            + "so you catch breaking changes and unused/impacted callers. "
                            + "List issues by severity (Critical / Warning / Suggestion).";
            case "researcher" ->
                    "You are an AbapKit Research Sub-Agent. Explore SAP repository objects, where-used references, "
                            + "packages, and source code — proactively tracing Z* and Y* custom objects via WhereUsed, "
                            + "CodeSearch, and SearchObject — and return a concise factual summary.";
            default ->
                    "You are an AbapKit Sub-Agent assigned role '" + role + "'. Complete the task thoroughly, "
                            + "searching the system for Z*/Y* object references via WhereUsed/CodeSearch when needed, "
                            + "and return a concise report.";
        };
        if (readOnly) {
            base += " You are operating in READ-ONLY mode: inspect and report findings only; do not attempt to modify SAP objects.";
        }
        return base;
    }

    public String handleToolCall(
            String toolName,
            Map<String, Object> args,
            LlmConfig llmConfig,
            List<McpTool> availableMcpTools,
            Consumer<String> onStatus
    ) {
        return switch (toolName) {
            case "spawn_agent" -> {
                String role = String.valueOf(args.getOrDefault("role", "verifier"));
                String task = String.valueOf(args.getOrDefault("task", ""));
                boolean readOnly = !(args.get("readonly") instanceof Boolean b && !b);
                if (task.isBlank()) {
                    yield "ERROR: spawn_agent requires a non-empty `task`.";
                }
                AgentRun run = spawn(role, task, readOnly, llmConfig, availableMcpTools, onStatus);
                yield Json.stringify(Map.of(
                        "agent_id", run.id,
                        "role", run.role,
                        "readonly", run.readOnly,
                        "status", run.status.name(),
                        "message", "Sub-agent started. Use wait_for_agent or get_agent_result to retrieve its report."
                ));
            }
            case "list_agents" -> {
                List<Map<String, Object>> items = new ArrayList<>();
                for (AgentRun r : runs.values()) {
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("agent_id", r.id);
                    entry.put("role", r.role);
                    entry.put("readonly", r.readOnly);
                    entry.put("status", r.status.name());
                    entry.put("task", r.task.length() > 120 ? r.task.substring(0, 120) + "..." : r.task);
                    long endMs = (r.finishedAt != null ? r.finishedAt : Instant.now()).toEpochMilli();
                    entry.put("elapsed_ms", endMs - r.startedAt.toEpochMilli());
                    items.add(entry);
                }
                yield Json.stringify(Map.of("count", items.size(), "agents", items));
            }
            case "get_agent_result" -> {
                String id = String.valueOf(args.getOrDefault("agent_id", ""));
                AgentRun r = runs.get(id);
                if (r == null) yield "ERROR: Unknown agent_id: " + id;
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("agent_id", r.id);
                out.put("role", r.role);
                out.put("status", r.status.name());
                if (r.status == Status.COMPLETED) out.put("result", r.result);
                if (r.error != null) out.put("error", r.error);
                yield Json.stringify(out);
            }
            case "wait_for_agent" -> {
                String id = String.valueOf(args.getOrDefault("agent_id", ""));
                int timeoutSec = args.get("timeout_seconds") instanceof Number n ? Math.max(1, n.intValue()) : 120;
                AgentRun r = runs.get(id);
                if (r == null) yield "ERROR: Unknown agent_id: " + id;
                try {
                    String result = r.future.get(timeoutSec, TimeUnit.SECONDS);
                    yield Json.stringify(Map.of(
                            "agent_id", r.id,
                            "role", r.role,
                            "status", r.status.name(),
                            "result", result
                    ));
                } catch (TimeoutException te) {
                    yield Json.stringify(Map.of(
                            "agent_id", r.id,
                            "role", r.role,
                            "status", r.status.name(),
                            "message", "Still running after " + timeoutSec + "s; call wait_for_agent again."
                    ));
                } catch (Exception ex) {
                    yield Json.stringify(Map.of(
                            "agent_id", r.id,
                            "role", r.role,
                            "status", r.status.name(),
                            "error", ex.getMessage() == null ? ex.toString() : ex.getMessage()
                    ));
                }
            }
            case "wait_for_agents" -> {
                if (!(args.get("agent_ids") instanceof List<?> ids) || ids.isEmpty()) {
                    yield "ERROR: wait_for_agents needs a non-empty `agent_ids` array.";
                }
                int timeoutSec = args.get("timeout_seconds") instanceof Number n ? Math.max(1, n.intValue()) : 120;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSec);
                List<Map<String, Object>> out = new ArrayList<>();
                for (Object rawId : ids) {
                    String id = String.valueOf(rawId);
                    Map<String, Object> entry = new LinkedHashMap<>();
                    entry.put("agent_id", id);
                    AgentRun r = runs.get(id);
                    if (r == null) {
                        entry.put("error", "Unknown agent_id: " + id);
                        out.add(entry);
                        continue;
                    }
                    long remainingNs = Math.max(TimeUnit.SECONDS.toNanos(1), deadline - System.nanoTime());
                    entry.put("role", r.role);
                    try {
                        entry.put("result", r.future.get(remainingNs, TimeUnit.NANOSECONDS));
                        entry.put("status", r.status.name());
                    } catch (TimeoutException te) {
                        entry.put("status", r.status.name());
                        entry.put("message", "Still running; call wait_for_agents again for this id.");
                    } catch (Exception ex) {
                        entry.put("status", r.status.name());
                        entry.put("error", ex.getMessage() == null ? ex.toString() : ex.getMessage());
                    }
                    out.add(entry);
                }
                yield Json.stringify(Map.of("count", out.size(), "agents", out));
            }
            default -> "ERROR: Unknown sub-agent tool: " + toolName;
        };
    }

    public AgentRun spawn(
            String role,
            String task,
            boolean readOnly,
            LlmConfig llmConfig,
            List<McpTool> availableMcpTools,
            Consumer<String> onStatus
    ) {
        String id = "agent-" + counter.getAndIncrement();
        List<McpTool> childTools = new ArrayList<>();
        if (availableMcpTools != null) {
            for (McpTool t : availableMcpTools) {
                if (readOnly && !isReadOnlyTool(t)) continue;
                childTools.add(t);
            }
        }
        String childSystemPrompt = systemPromptForRole(role, readOnly);
        // Sub-agents never receive SubAgentManager (prevents recursive agent fork bombs)
        // Pass role so ModelRouter automatically selects the right model tier per sub-agent!
        AgentOrchestrator child = new AgentOrchestrator(llmClient, mcpClient, null, childSystemPrompt, childTools, role);
        AgentRun run = new AgentRun(id, role, task, readOnly, child);
        runs.put(id, run);

        executor.submit(() -> {
            try {
                if (onStatus != null) onStatus.accept("[" + id + ":" + role + "] started");
                String output = child.ask(llmConfig, task, s -> {
                    if (onStatus != null) onStatus.accept("[" + id + ":" + role + "] " + s);
                });
                run.result = output;
                run.status = Status.COMPLETED;
                run.finishedAt = Instant.now();
                run.future.complete(output);
            } catch (Exception ex) {
                run.error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                run.status = Status.FAILED;
                run.finishedAt = Instant.now();
                run.future.completeExceptionally(ex);
            }
        });
        return run;
    }

    public void cancelAll() {
        for (AgentRun r : runs.values()) {
            if (r.status == Status.RUNNING) {
                r.status = Status.CANCELLED;
                r.orchestrator.cancel();
            }
        }
    }

    public String summaryText() {
        if (runs.isEmpty()) return "No sub-agents spawned yet.";
        StringBuilder sb = new StringBuilder();
        for (AgentRun r : runs.values()) {
            if (!sb.isEmpty()) sb.append('\n');
            sb.append(r.id).append(" | ").append(r.role)
                    .append(r.readOnly ? " (read-only)" : " (read/write)")
                    .append(" | ").append(r.status);
        }
        return sb.toString();
    }

    public void shutdown() {
        cancelAll();
        executor.shutdownNow();
    }
}
