package com.abapkit.core;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * VS Code Copilot-style execution modes and user permission guard for SAP mutations.
 * Protects live SAP systems from unintended creates, edits, activations, runs, or deletions.
 */
public final class PermissionPolicy {
    public enum ChatMode {
        ASK("Ask", "Read-only: explains, searches, and traces references (blocks all writes)."),
        EDIT_CONFIRM("Edit", "Asks your approval before every SAP create/edit/activate/run/delete."),
        AGENT_AUTO("Agent", "Auto-approves normal edits/activates; still asks before DeleteObject.");

        private final String label;
        private final String description;

        ChatMode(String label, String description) {
            this.label = label;
            this.description = description;
        }

        public String label() { return label; }
        public String description() { return description; }
    }

    public enum Decision { ALLOW, DENY, ASK_USER }

    public enum UserResponse { ALLOW_ONCE, ALLOW_SESSION, DENY }

    @FunctionalInterface
    public interface ApprovalHandler {
        UserResponse requestApproval(String toolName, Map<String, Object> arguments, boolean destructive);
    }

    private static final String[] MUTATING_PREFIXES = {
            "Create", "Modify", "SmartModify", "Patch", "Delete", "Activate",
            "Release", "ProposeAndDeploy", "RunClass", "ApplyHelperUpgrade",
            "Contribute", "Publish", "Unpublish", "LocalEdit"
    };

    private static final Set<String> DESTRUCTIVE_TOOLS = Set.of("DeleteObject", "DeleteServiceBinding");

    private final Set<String> sessionAllowedTools = ConcurrentHashMap.newKeySet();

    public static boolean isMutatingTool(String toolName) {
        if (toolName == null || toolName.isBlank()) return false;
        if ("CallSapTool".equals(toolName)) return true;
        for (String prefix : MUTATING_PREFIXES) {
            if (toolName.startsWith(prefix)) return true;
        }
        return false;
    }

    public static boolean isDestructiveTool(String toolName) {
        return toolName != null && DESTRUCTIVE_TOOLS.contains(toolName);
    }

    public void allowForSession(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            sessionAllowedTools.add(toolName);
        }
    }

    public void resetSessionApprovals() {
        sessionAllowedTools.clear();
    }

    public record ResolvedCall(String toolName, Map<String, Object> arguments) {}

    /**
     * Unwraps CallSapTool{name, args} recursively so permission checks and
     * approval dialogs always inspect the actual inner tool (prevents bypass).
     */
    @SuppressWarnings("unchecked")
    public static ResolvedCall unwrap(String toolName, Map<String, Object> arguments) {
        String currentName = toolName == null ? "" : toolName;
        Map<String, Object> currentArgs = arguments == null ? Map.of() : arguments;
        int guard = 0;
        while ("CallSapTool".equalsIgnoreCase(currentName) && guard++ < 5) {
            Object innerName = currentArgs.get("name");
            if (!(innerName instanceof String s) || s.isBlank()) {
                break;
            }
            Object innerArgs = currentArgs.get("args");
            currentName = s.trim();
            currentArgs = (innerArgs instanceof Map<?, ?> m) ? (Map<String, Object>) m : Map.of();
        }
        return new ResolvedCall(currentName, currentArgs);
    }

    public Decision evaluate(ChatMode mode, String toolName) {
        return evaluate(mode, toolName, Map.of());
    }

    public Decision evaluate(ChatMode mode, String toolName, Map<String, Object> arguments) {
        ResolvedCall resolved = unwrap(toolName, arguments);
        String name = resolved.toolName();
        if (!isMutatingTool(name)) {
            return Decision.ALLOW;
        }
        if (mode == ChatMode.ASK) {
            return Decision.DENY;
        }
        if (isDestructiveTool(name)) {
            return Decision.ASK_USER;
        }
        if (sessionAllowedTools.contains(name)) {
            return Decision.ALLOW;
        }
        if (mode == ChatMode.AGENT_AUTO) {
            return Decision.ALLOW;
        }
        return Decision.ASK_USER;
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args) {
        return formatPermissionSummary(toolName, args, null);
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args, String expectedPackage) {
        return formatPermissionSummary(toolName, args, expectedPackage, null);
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args, String expectedPackage, String diffPreview) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        String argJson = Json.stringify(safeArgs);
        if (argJson.length() > 320) argJson = argJson.substring(0, 320) + "...";
        StringBuilder sb = new StringBuilder();
        if (expectedPackage != null && !expectedPackage.isBlank()) {
            Object rawPkg = safeArgs.get("package");
            if (rawPkg instanceof String p && !p.isBlank() && !p.trim().equalsIgnoreCase(expectedPackage.trim())) {
                sb.append("⚠ PACKAGE MISMATCH: expected ")
                        .append(expectedPackage.trim().toUpperCase())
                        .append(", tool requests ")
                        .append(p.trim().toUpperCase())
                        .append("!\n");
            }
        }
        sb.append(toolName).append("  ").append(argJson);
        if (diffPreview != null && !diffPreview.isBlank()) {
            sb.append("\n\n--- Proposed Diff ---\n").append(diffPreview);
        }
        return sb.toString();
    }
}
