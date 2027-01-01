package com.abapkit.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Execution modes (Ask / Edit / Plan / Agent) and user permission guard for SAP & local mutations.
 * Parity with microsoft/vscode-copilot-chat's modes, tool approval combinations, and destructive guards.
 */
public final class PermissionPolicy {
    public enum ChatMode {
        ASK("Ask", "Read-only: explains, searches, and traces references (blocks all writes)."),
        EDIT_CONFIRM("Edit", "Asks your approval before every SAP/local create, edit, activate, run, or delete."),
        PLAN("Plan", "Read-only planning: researches, asks clarifying questions, and outputs a structured plan."),
        AGENT_AUTO("Agent", "Auto-approves normal edits/activates; still asks before destructive actions & shell commands.");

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

    public enum UserResponse { ALLOW_ONCE, ALLOW_SESSION, ALLOW_ALWAYS, DENY }

    @FunctionalInterface
    public interface ApprovalHandler {
        UserResponse requestApproval(String toolName, Map<String, Object> arguments, boolean destructive);
    }

    private static final Set<String> READ_ONLY_GUI_AND_CONFIG = Set.of(
            "GuiBridgeStatus", "GuiListSessions", "GuiGetScreen", "GuiVerifyFields",
            "ConfigGetPolicyStatus", "ConfigListPackages", "ConfigVerifyAudit"
    );

    private static final String[] MUTATING_PREFIXES = {
            "Create", "Modify", "SmartModify", "Patch", "Delete", "Activate",
            "Release", "ProposeAndDeploy", "RunClass", "ApplyHelperUpgrade",
            "Contribute", "Publish", "Unpublish", "LocalEdit", "LocalReplace",
            "LocalMultiReplace", "LocalInsert", "LocalApplyPatch", "LocalDelete",
            "LocalRunCommand", "Gui", "ConfigPropose", "ConfigStart", "ConfigCheckpoint",
            "ConfigEnd", "CleanupInactive"
    };

    private static final Set<String> DESTRUCTIVE_TOOLS = Set.of(
            "DeleteObject", "DeleteServiceBinding", "DeleteTransport",
            "ReleaseTransport", "LocalDeleteFile", "LocalRunCommand"
    );

    private static final Set<String> PLAN_ALLOWED_TOOLS = Set.of(
            "CreatePlan", "AskQuestions", "ManageTodoList", "VisualizeWorkflow",
            "ToolSearch", "MemoryTool", "SwitchMode"
    );

    private final Set<String> sessionAllowedTools = ConcurrentHashMap.newKeySet();
    private final Set<String> alwaysAllowedTools = ConcurrentHashMap.newKeySet();

    public static boolean isMutatingTool(String toolName) {
        if (toolName == null || toolName.isBlank()) return false;
        if (PLAN_ALLOWED_TOOLS.contains(toolName) || READ_ONLY_GUI_AND_CONFIG.contains(toolName)) return false;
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

    public void allowAlways(String toolName) {
        if (toolName != null && !toolName.isBlank()) {
            alwaysAllowedTools.add(toolName);
        }
    }

    public void setAlwaysAllowed(List<String> tools) {
        alwaysAllowedTools.clear();
        if (tools != null) {
            for (String t : tools) {
                if (t != null && !t.isBlank()) alwaysAllowedTools.add(t);
            }
        }
    }

    public List<String> getAlwaysAllowed() {
        return new ArrayList<>(alwaysAllowedTools);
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
            if (!(innerName instanceof String s) || s.isBlank()) break;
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
        if (PLAN_ALLOWED_TOOLS.contains(name)) return Decision.ALLOW;
        if (!isMutatingTool(name)) return Decision.ALLOW;
        if (mode == ChatMode.ASK || mode == ChatMode.PLAN) return Decision.DENY;
        if (isDestructiveTool(name)) return Decision.ASK_USER;
        if (alwaysAllowedTools.contains(name) || sessionAllowedTools.contains(name)) return Decision.ALLOW;
        if (mode == ChatMode.AGENT_AUTO) return Decision.ALLOW;
        return Decision.ASK_USER;
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args) {
        return formatPermissionSummary(toolName, args, null, null);
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args, String expectedPackage) {
        return formatPermissionSummary(toolName, args, expectedPackage, null);
    }

    public String formatPermissionSummary(String toolName, Map<String, Object> args, String expectedPackage, String diffPreview) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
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
        if ("LocalRunCommand".equals(toolName) && safeArgs.get("command") != null) {
            String cmd = String.valueOf(safeArgs.get("command"));
            if (cmd.matches("(?i).*\\b(rm\\s+-rf|rmdir\\s+/s|format\\s+[a-z]:|del\\s+/f|git\\s+push\\s+--force|drop\\s+table)\\b.*")) {
                sb.append("⚠ HIGH-RISK COMMAND DETECTED — verify carefully before approving!\n");
            }
            sb.append("Command: ").append(cmd);
            return sb.toString();
        }
        String argJson = Json.stringify(safeArgs);
        if (argJson.length() > 360) argJson = argJson.substring(0, 360) + "...";
        sb.append(toolName).append("  ").append(argJson);
        if (diffPreview != null && !diffPreview.isBlank()) {
            sb.append("\n\n--- Proposed Diff ---\n").append(diffPreview);
        }
        return sb.toString();
    }
}
