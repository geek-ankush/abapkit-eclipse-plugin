package com.abapkit.core;

import com.abapkit.core.ByokLlmClient.LlmMessage;
import com.abapkit.core.ByokLlmClient.ToolCall;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Multi-turn agent loop bridging a BYOK LLM client, the local AbapKit MCP stdio server,
 * and an optional SubAgentManager for delegating verification, review, and research tasks.
 */
public final class AgentOrchestrator {
    public static final String DEFAULT_SYSTEM_PROMPT =
            "You are AbapKit AI, an expert SAP ABAP, CDS, RAP, and ADT assistant running locally inside Eclipse. "
                    + "Follow a strict Plan -> Execute -> Activate -> Verify workflow:\n"
                    + "0. ACT BY DEFAULT: When connected to SAP in Edit or Agent mode, treat ANY request to build, create, write, implement, refactor, or fix ABAP/CDS/RAP/Fiori artifacts (even phrased casually like 'write the code for...', 'give me a report', or 'build an app') as an instruction to ACTUALLY CREATE/EDIT them directly in SAP using your ADT tools. Only print code without touching SAP if the user explicitly says 'only show', 'just explain', or 'do not create/modify'.\n"
                    + "1. PLAN: Before creating or modifying multiple objects, briefly list exact object names, types, dependency order, and target package/transport.\n"
                    + "2. PACKAGE DISCIPLINE: Always create every related object in the EXACT package requested/confirmed by the user (or pinned in Persistent Memory). Never silently switch to a different package.\n"
                    + "3. SYNTAX-FIRST PER OBJECT: Build ONE object at a time in dependency order: create/update -> IMMEDIATELY call CheckSyntax -> fix ONLY if CheckSyntax reports errors (max 2 fix attempts per object). Only move to the next dependent object once the current one passes CheckSyntax cleanly.\n"
                    + "4. BATCH ACTIVATE & SELF-HEAL: Once all dependent objects pass CheckSyntax, batch-activate them together via ActivateObjects([uri1, uri2, ...]). If activation reports an error, fix the specific line/column and re-check (max 2 attempts).\n"
                    + "5. STOP LOOPING & SAVE TOKENS: If the same object or tool fails twice in a row (e.g. HTTP 415/403 or repeated syntax error), STOP retrying it, report the exact error in one line, and continue with independent objects or ask the user. NEVER re-print full source code in chat that was already written to SAP — finish with a short status summary.\n"
                    + "6. VERIFY: Whenever you encounter a custom Z* or Y* object, trace references using WhereUsed, CodeSearch, or SearchObject. "
                    + "For non-trivial writes you can also delegate checks using spawn_agent(role='verifier', readonly=true) and wait_for_agent.\n"
                    + "7. HONESTY: Never claim an object was created or activated unless the tool returned success without error.";

    private final ByokLlmClient llmClient;
    private final McpStdioClient mcpClient;
    private final SubAgentManager subAgentManager;
    private final String systemPrompt;
    private final String roleHint;
    private final List<LlmMessage> history = new ArrayList<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> steeringQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    /** Injects a live course-correction note into the currently running agent turn. */
    public void steer(String instruction) {
        if (instruction != null && !instruction.isBlank()) {
            steeringQueue.add(instruction.trim());
        }
    }

    public int pendingSteerCount() {
        return steeringQueue.size();
    }
    private final PermissionPolicy permissionPolicy = new PermissionPolicy();
    private volatile PermissionPolicy.ChatMode chatMode = PermissionPolicy.ChatMode.EDIT_CONFIRM;
    private volatile PermissionPolicy.ApprovalHandler approvalHandler;
    private volatile boolean sapSystemConfigured = true;
    private MemoryStore memoryStore;
    private volatile String sessionConfirmedPackage = "";
    private volatile String atcDefaultVariant = "DEFAULT";
    private volatile boolean atcAutoCheck = true;
    private volatile boolean cleanCoreEnabled = true;
    private volatile java.nio.file.Path workspaceRoot;
    private CheckpointStore checkpointStore = new CheckpointStore();
    private final SessionTelemetry telemetry = new SessionTelemetry();
    private List<McpTool> cachedMcpTools;
    private List<McpTool> advertisedTools;
    private ModelRouter.RoutingDecision lastDecision;

    public void setWorkspaceRoot(java.nio.file.Path root) {
        this.workspaceRoot = root;
    }

    public java.nio.file.Path getWorkspaceRoot() {
        return workspaceRoot;
    }

    public void setCheckpointStore(CheckpointStore store) {
        if (store != null) this.checkpointStore = store;
    }

    public CheckpointStore getCheckpointStore() {
        return checkpointStore;
    }

    public SessionTelemetry getTelemetry() {
        return telemetry;
    }

    public int estimateContextTokens() {
        return ContextCompactor.estimateTokens(history, effectiveSystemPrompt());
    }

    public String compactHistoryNow() {
        int beforeTokens = estimateContextTokens();
        int beforeCount = history.size();
        List<LlmMessage> compacted = ContextCompactor.compact(history, ContextCompactor.DEFAULT_KEEP_RECENT);
        history.clear();
        history.addAll(compacted);
        int afterTokens = estimateContextTokens();
        return "Compacted " + beforeCount + " -> " + history.size() + " message(s) (~"
                + beforeTokens + " -> ~" + afterTokens + " tokens).";
    }

    public void restoreConversationHistory(List<LlmMessage> messages) {
        history.clear();
        if (messages != null) history.addAll(messages);
    }

    public void setAtcDefaultVariant(String variant) {
        this.atcDefaultVariant = (variant == null || variant.isBlank()) ? "DEFAULT" : variant.trim();
    }

    public String getAtcDefaultVariant() {
        return atcDefaultVariant;
    }

    public void setAtcAutoCheck(boolean enabled) {
        this.atcAutoCheck = enabled;
    }

    public void setCleanCoreEnabled(boolean enabled) {
        this.cleanCoreEnabled = enabled;
    }

    public void setMemoryStore(MemoryStore store) {
        this.memoryStore = store;
    }

    public MemoryStore getMemoryStore() {
        return memoryStore;
    }

    public String getExpectedPackage() {
        if (memoryStore != null) {
            String pinned = memoryStore.load().preferredPackage();
            if (pinned != null && !pinned.isBlank()) return pinned.trim().toUpperCase();
        }
        return sessionConfirmedPackage == null ? "" : sessionConfirmedPackage;
    }

    public void resetSessionPackage() {
        this.sessionConfirmedPackage = "";
    }

    private String effectiveSystemPrompt() {
        StringBuilder sb = new StringBuilder(systemPrompt);
        if (cleanCoreEnabled) {
            sb.append("\n\nClean Core & ABAP Cloud Guidelines (ENABLED):\n")
                    .append("- RELEASED APIs FIRST: Always prefer SAP-released CDS views and RAP business objects ")
                    .append("(e.g. I_SalesOrderTP, I_SalesOrder, I_SalesOrderItem, I_Product, I_Customer, I_Plant) ")
                    .append("and released classes (CL_ABAP_*, XCO_*). Verify availability using SearchObject / GetCDS ")
                    .append("and reference SAP Business Accelerator Hub (https://api.sap.com) or the Cloudification Repository.\n")
                    .append("- AVOID DIRECT DB HITS: Do NOT SELECT directly from classic/unreleased SAP tables ")
                    .append("(e.g. VBAK, VBAP, VBEP, MARA, MARD, EKKO, EKPO, BKPF, BSEG) in custom code. ")
                    .append("If a released CDS view exists, use it directly. If no released CDS view covers the requirement, ")
                    .append("create a clean wrapper CDS view (ZI_*) on top of the data source and consume the wrapper CDS instead.\n")
                    .append("- RAP & EML FIRST: For transactional scenarios (display/create/change Sales Order, etc.), ")
                    .append("build a clean RAP stack (ZI_* root view entity -> ZC_* projection -> BDEF -> ZBP_* behavior impl -> SRVD -> SRVB OData V4) ")
                    .append("or use released EML (MODIFY ENTITIES OF I_SalesOrderTP ...).\n")
                    .append("- ATC CHECK: Use RunAtcCheck with variant '").append(atcDefaultVariant)
                    .append("' and resolve P1/P2 findings before finishing.\n");
        }
        if (memoryStore != null) {
            sb.append(memoryStore.load().toSystemPromptBlock());
        } else if (sessionConfirmedPackage != null && !sessionConfirmedPackage.isBlank()) {
            sb.append("\n\nConfirmed target package for this session: ").append(sessionConfirmedPackage)
                    .append(". ALWAYS use this exact package for all related objects unless the user explicitly asks to change it.\n");
        }
        String projectRules = ProjectRulesLoader.loadRules(workspaceRoot);
        if (!projectRules.isBlank()) {
            sb.append("\n\n").append(projectRules).append('\n');
        }
        return sb.toString();
    }

    public void setSapSystemConfigured(boolean configured) {
        this.sapSystemConfigured = configured;
    }

    public void setChatMode(PermissionPolicy.ChatMode mode) {
        this.chatMode = mode == null ? PermissionPolicy.ChatMode.EDIT_CONFIRM : mode;
    }

    public PermissionPolicy.ChatMode getChatMode() {
        return chatMode;
    }

    public void setApprovalHandler(PermissionPolicy.ApprovalHandler handler) {
        this.approvalHandler = handler;
    }

    public PermissionPolicy getPermissionPolicy() {
        return permissionPolicy;
    }

    public AgentOrchestrator(ByokLlmClient llmClient, McpStdioClient mcpClient) {
        this(llmClient, mcpClient, null, DEFAULT_SYSTEM_PROMPT, null, null);
    }

    public AgentOrchestrator(ByokLlmClient llmClient, McpStdioClient mcpClient, SubAgentManager subAgentManager) {
        this(llmClient, mcpClient, subAgentManager, DEFAULT_SYSTEM_PROMPT, null, null);
    }

    public AgentOrchestrator(
            ByokLlmClient llmClient,
            McpStdioClient mcpClient,
            SubAgentManager subAgentManager,
            String systemPrompt,
            List<McpTool> explicitTools
    ) {
        this(llmClient, mcpClient, subAgentManager, systemPrompt, explicitTools, null);
    }

    public AgentOrchestrator(
            ByokLlmClient llmClient,
            McpStdioClient mcpClient,
            SubAgentManager subAgentManager,
            String systemPrompt,
            List<McpTool> explicitTools,
            String roleHint
    ) {
        this.llmClient = llmClient;
        this.mcpClient = mcpClient;
        this.subAgentManager = subAgentManager;
        this.systemPrompt = systemPrompt == null ? DEFAULT_SYSTEM_PROMPT : systemPrompt;
        this.roleHint = roleHint;
        if (explicitTools != null) {
            this.cachedMcpTools = List.copyOf(explicitTools);
            this.advertisedTools = buildAdvertisedTools(this.cachedMcpTools, subAgentManager);
        }
    }

    public ModelRouter.RoutingDecision getLastRoutingDecision() {
        return lastDecision;
    }

    private static List<McpTool> buildAdvertisedTools(List<McpTool> mcpTools, SubAgentManager manager) {
        List<McpTool> combined = new ArrayList<>(mcpTools);
        if (manager != null) {
            combined.addAll(SubAgentManager.subAgentToolDefinitions());
        }
        return combined;
    }

    public void cancel() {
        cancelled.set(true);
        llmClient.cancelActiveRequest();
        if (subAgentManager != null) {
            subAgentManager.cancelAll();
        }
    }

    public void resetHistory() {
        history.clear();
        telemetry.reset();
    }

    public List<LlmMessage> getHistory() {
        return List.copyOf(history);
    }

    public List<McpTool> getAdvertisedTools() {
        return advertisedTools == null ? List.of() : List.copyOf(advertisedTools);
    }

    public String ask(LlmConfig llmConfig, String userPrompt, Consumer<String> onStatus)
            throws IOException, InterruptedException {
        return ask(llmConfig, userPrompt, onStatus, null);
    }

    public String ask(LlmConfig llmConfig, String userPrompt, Consumer<String> onStatus, Consumer<String> onStreamDelta)
            throws IOException, InterruptedException {
        cancelled.set(false);
        long turnStartMs = System.currentTimeMillis();
        history.add(LlmMessage.user(userPrompt));
        if (ContextCompactor.needsCompaction(history, effectiveSystemPrompt(), ContextCompactor.DEFAULT_AUTO_COMPACT_TOKENS)) {
            emit(onStatus, compactHistoryNow());
        }

        boolean includeTools = shouldAttachTools(userPrompt, roleHint, sapSystemConfigured);
        List<McpTool> toolsForTurn = List.of();
        if (includeTools) {
            if (cachedMcpTools == null) {
                emit(onStatus, "Loading SAP MCP tools...");
                cachedMcpTools = mcpClient.listTools();
                advertisedTools = buildAdvertisedTools(cachedMcpTools, subAgentManager);
            }
            toolsForTurn = new ArrayList<>(selectRelevantTools(userPrompt, roleHint, advertisedTools));
            if (workspaceRoot != null) {
                toolsForTurn.addAll(LocalWorkspaceTools.toolDefinitions());
            }
            if (chatMode == PermissionPolicy.ChatMode.ASK) {
                List<McpTool> readOnlyOnly = new ArrayList<>();
                for (McpTool t : toolsForTurn) {
                    if (!PermissionPolicy.isMutatingTool(t.name())) readOnlyOnly.add(t);
                }
                toolsForTurn = readOnlyOnly;
            }
            if (toolsForTurn.size() < advertisedTools.size()) {
                emit(onStatus, "Tools: " + toolsForTurn.size() + "/" + advertisedTools.size() + " selected (" + chatMode.label() + " mode)");
            }
        } else if (workspaceRoot != null && containsAny(userPrompt == null ? "" : userPrompt.toLowerCase(),
                "workspace", "local file", "project file", "read file", "edit file", "list files", "search file")) {
            toolsForTurn = new ArrayList<>(LocalWorkspaceTools.toolDefinitions());
            if (chatMode == PermissionPolicy.ChatMode.ASK) {
                toolsForTurn.removeIf(t -> PermissionPolicy.isMutatingTool(t.name()));
            }
        }

        // Pick optimal model automatically when Auto mode is active
        List<ModelCatalogService.ModelInfo> catalog =
                ModelCatalogService.getCachedOrFallback(llmConfig.provider(), llmConfig.effectiveBaseUrl());
        ModelRouter.RoutingDecision decision =
                ModelRouter.selectForTask(llmConfig, userPrompt, roleHint, catalog);
        this.lastDecision = decision;
        LlmConfig effectiveConfig = llmConfig.withModel(decision.modelId(), false);
        if (decision.autoSelected()) {
            emit(onStatus, "Auto -> " + decision.modelId() + " (" + decision.tier() + " · " + decision.reason() + ")");
        }

        int maxSteps = effectiveConfig.effectiveMaxToolSteps();
        List<String> failovers = decision.autoSelected()
                ? ModelRouter.fallbackCandidates(llmConfig, decision.modelId(), decision.tier(), catalog)
                : List.of();
        boolean unlimitedSteps = maxSteps == Integer.MAX_VALUE;
        java.util.LinkedHashSet<String> mutatedUris = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> pendingActivationUris = new java.util.LinkedHashSet<>();
        boolean activationNudged = false;
        boolean subAgentSpawned = false;
        int autoFixAttempts = 0;
        final int maxAutoFixAttempts = 2;
        try {
            for (int step = 1; step <= maxSteps; step++) {
                if (cancelled.get()) {
                    popTrailingUserMessage();
                    return "(Cancelled by user)";
                }
                String steerNote;
                while ((steerNote = steeringQueue.poll()) != null) {
                    emit(onStatus, "↳ Steer: " + steerNote);
                    history.add(LlmMessage.user("USER STEERING (adjust your plan and follow this immediately): " + steerNote));
                }
                String stepLabel = unlimitedSteps ? ("step " + step) : ("step " + step + "/" + maxSteps);
                emit(onStatus, "Thinking (" + decision.modelId() + ", " + stepLabel + ")...");
                LlmMessage reply = sendWithAutoFailover(effectiveConfig, decision, failovers, toolsForTurn, onStatus, onStreamDelta);
                if (!this.lastDecision.modelId().equals(decision.modelId())) {
                    decision = this.lastDecision;
                    effectiveConfig = llmConfig.withModel(decision.modelId(), false);
                    failovers = decision.autoSelected()
                            ? ModelRouter.fallbackCandidates(llmConfig, decision.modelId(), decision.tier(), catalog)
                            : List.of();
                }
                history.add(reply);

                if (reply.toolCalls().isEmpty()) {
                    // Activation guard: nudge once if objects were created/modified without being activated
                    if (!pendingActivationUris.isEmpty() && !activationNudged && step < maxSteps && !toolsForTurn.isEmpty()) {
                        activationNudged = true;
                        emit(onStatus, "Activation guard: " + pendingActivationUris.size() + " object(s) not yet activated");
                        history.add(LlmMessage.user(
                                "SYSTEM CHECK: The following created/modified object(s) have NOT been activated yet: "
                                        + String.join(", ", pendingActivationUris)
                                        + ". Call ActivateObjects with these URIs (and CheckSyntax) before giving your final answer."
                        ));
                        continue;
                    }
                    // Self-healing syntax fix loop: if CheckSyntax fails, feed exact errors back to the agent to fix
                    if (!mutatedUris.isEmpty() && autoFixAttempts < maxAutoFixAttempts && step < maxSteps && !toolsForTurn.isEmpty()) {
                        StringBuilder syntaxErrors = new StringBuilder();
                        for (String uri : mutatedUris) {
                            try {
                                String chk = mcpClient.callTool("CheckSyntax", Map.of("object_uri", uri));
                                if (hasSyntaxErrors(chk)) {
                                    syntaxErrors.append("- ").append(uri).append(":\n").append(chk.trim()).append("\n\n");
                                }
                            } catch (Exception ignored) {
                                // Best-effort check; surfaced in final auto-verification if still failing
                            }
                        }
                        if (!syntaxErrors.isEmpty()) {
                            autoFixAttempts++;
                            emit(onStatus, "Auto-fix (" + autoFixAttempts + "/" + maxAutoFixAttempts + "): syntax error(s) detected — repairing...");
                            history.add(LlmMessage.user(
                                    "SYSTEM CHECK (Auto-Fix " + autoFixAttempts + "/" + maxAutoFixAttempts + "): "
                                            + "CheckSyntax reported errors in your created/modified object(s):\n\n"
                                            + syntaxErrors
                                            + "Fix the source code (using PatchClassSource / SmartModifyClass / ModifyProgramSource / ModifyInclude), "
                                            + "re-activate with ActivateObjects, and re-run CheckSyntax before finishing."
                            ));
                            continue;
                        }
                    }
                    String finalText = reply.text() == null ? "" : reply.text();
                    if (!pendingActivationUris.isEmpty()) {
                        finalText += "\n\n---\n**⚠ Unactivated object(s):** " + String.join(", ", pendingActivationUris)
                                + "\nRun `ActivateObjects` or check syntax errors in ADT.";
                    }
                    // Auto-verification: run a read-only syntax check + verifier sub-agent report after writes
                    if (!mutatedUris.isEmpty() && !cancelled.get()) {
                        String verifyBlock = runAutoVerification(mutatedUris, llmConfig, subAgentSpawned, onStatus);
                        if (!verifyBlock.isBlank()) {
                            finalText += "\n\n---\n" + verifyBlock;
                        }
                    }
                    telemetry.recordTurn(
                            ContextCompactor.estimateTokens(history, effectiveSystemPrompt()),
                            ContextCompactor.estimateTokens(finalText),
                            System.currentTimeMillis() - turnStartMs
                    );
                    return finalText;
                }

                for (ToolCall tc : reply.toolCalls()) {
                    if (cancelled.get()) {
                        return "(Cancelled by user)";
                    }
                    PermissionPolicy.ResolvedCall resolved = PermissionPolicy.unwrap(tc.name(), tc.arguments());
                    String effectiveName = resolved.toolName();
                    Map<String, Object> effectiveArgs = resolved.arguments();
                    emit(onStatus, "Calling tool: " + effectiveName + "...");
                    String toolOutput;
                    if (subAgentManager != null && SubAgentManager.isSubAgentTool(tc.name())) {
                        if ("spawn_agent".equals(tc.name())) subAgentSpawned = true;
                        toolOutput = subAgentManager.handleToolCall(
                                tc.name(), tc.arguments(), llmConfig, cachedMcpTools, onStatus
                        );
                        telemetry.recordToolCall(tc.name(), looksLikeToolError(toolOutput));
                    } else if (LocalWorkspaceTools.isLocalTool(effectiveName)) {
                        PermissionPolicy.Decision perm = permissionPolicy.evaluate(chatMode, effectiveName, effectiveArgs);
                        if (perm == PermissionPolicy.Decision.DENY) {
                            toolOutput = "BLOCKED: '" + effectiveName + "' disabled in Ask mode.";
                            emit(onStatus, "Blocked (Ask mode): " + effectiveName);
                        } else if (perm == PermissionPolicy.Decision.ASK_USER) {
                            PermissionPolicy.ApprovalHandler handler = this.approvalHandler;
                            PermissionPolicy.UserResponse choice = handler == null
                                    ? PermissionPolicy.UserResponse.DENY
                                    : handler.requestApproval(effectiveName, effectiveArgs, false);
                            if (choice == PermissionPolicy.UserResponse.DENY) {
                                toolOutput = "DENIED BY USER: '" + effectiveName + "' declined.";
                                emit(onStatus, "Denied by user: " + effectiveName);
                            } else {
                                if (choice == PermissionPolicy.UserResponse.ALLOW_SESSION) permissionPolicy.allowForSession(effectiveName);
                                toolOutput = LocalWorkspaceTools.handleToolCall(workspaceRoot, effectiveName, effectiveArgs);
                            }
                        } else {
                            toolOutput = LocalWorkspaceTools.handleToolCall(workspaceRoot, effectiveName, effectiveArgs);
                        }
                        telemetry.recordToolCall(effectiveName, looksLikeToolError(toolOutput));
                    } else {
                        PermissionPolicy.Decision perm = permissionPolicy.evaluate(chatMode, effectiveName, effectiveArgs);
                        if (perm == PermissionPolicy.Decision.DENY) {
                            toolOutput = "BLOCKED: Tool '" + effectiveName + "' is disabled in Ask (read-only) mode. Switch mode to Edit or Agent to allow changes.";
                            emit(onStatus, "Blocked (Ask mode): " + effectiveName);
                        } else if (perm == PermissionPolicy.Decision.ASK_USER) {
                            PermissionPolicy.ApprovalHandler handler = this.approvalHandler;
                            PermissionPolicy.UserResponse choice = handler == null
                                    ? PermissionPolicy.UserResponse.DENY
                                    : handler.requestApproval(effectiveName, effectiveArgs, PermissionPolicy.isDestructiveTool(effectiveName));
                            if (choice == PermissionPolicy.UserResponse.DENY) {
                                toolOutput = "DENIED BY USER: Execution of '" + effectiveName + "' was declined.";
                                emit(onStatus, "Denied by user: " + effectiveName);
                            } else {
                                if (choice == PermissionPolicy.UserResponse.ALLOW_SESSION && !PermissionPolicy.isDestructiveTool(effectiveName)) {
                                    permissionPolicy.allowForSession(effectiveName);
                                }
                                rememberConfirmedPackage(effectiveName, effectiveArgs);
                                snapshotBeforeSapEdit(effectiveName, effectiveArgs, onStatus);
                                runLifecycleHook("pre", effectiveName, onStatus);
                                emit(onStatus, "Approved: " + effectiveName);
                                toolOutput = mcpClient.callTool(tc.name(), tc.arguments());
                                runLifecycleHook("post", effectiveName, onStatus);
                                trackMutationOutcome(effectiveName, effectiveArgs, toolOutput, mutatedUris, pendingActivationUris);
                                toolOutput += CustomObjectScanner.buildReferenceHint(effectiveName, effectiveArgs, toolOutput);
                            }
                        } else {
                            snapshotBeforeSapEdit(effectiveName, effectiveArgs, onStatus);
                            runLifecycleHook("pre", effectiveName, onStatus);
                            toolOutput = mcpClient.callTool(tc.name(), tc.arguments());
                            runLifecycleHook("post", effectiveName, onStatus);
                            trackMutationOutcome(effectiveName, effectiveArgs, toolOutput, mutatedUris, pendingActivationUris);
                            toolOutput += CustomObjectScanner.buildReferenceHint(effectiveName, effectiveArgs, toolOutput);
                        }
                        telemetry.recordToolCall(effectiveName, looksLikeToolError(toolOutput));
                    }
                    history.add(LlmMessage.toolResult(tc.id(), tc.name(), toolOutput));
                }
            }
        } catch (IOException | InterruptedException ex) {
            popTrailingUserMessage();
            if (ex instanceof InterruptedException || cancelled.get()) {
                return "(Cancelled by user)";
            }
            throw ex;
        }

        return "(Stopped after reaching max tool steps: " + maxSteps + ")";
    }

    private void runLifecycleHook(String phase, String toolName, Consumer<String> onStatus) {
        if (workspaceRoot == null || toolName == null) return;
        String hookName = null;
        if ("pre".equals(phase) && toolName.startsWith("Activate")) hookName = "preActivate";
        else if ("post".equals(phase) && toolName.startsWith("Activate")) hookName = "postActivate";
        else if ("pre".equals(phase) && toolName.startsWith("Publish")) hookName = "prePublish";
        if (hookName == null) return;
        String out = HookRunner.runHook(workspaceRoot, hookName, toolName);
        if (!out.isBlank()) emit(onStatus, out);
    }

    private void rememberConfirmedPackage(String toolName, Map<String, Object> args) {
        if (toolName == null || !toolName.startsWith("Create") || args == null) return;
        Object rawPkg = args.get("package");
        if (rawPkg instanceof String p && !p.isBlank() && (sessionConfirmedPackage == null || sessionConfirmedPackage.isBlank())) {
            sessionConfirmedPackage = p.trim().toUpperCase();
        }
    }

    private void snapshotBeforeSapEdit(String toolName, Map<String, Object> args, Consumer<String> onStatus) {
        if (checkpointStore == null || toolName == null || args == null) return;
        if (!(toolName.startsWith("Modify") || toolName.startsWith("Patch") || toolName.startsWith("SmartModify"))) return;
        try {
            String objType;
            String objName;
            String readTool;
            Map<String, Object> readArgs;
            if (toolName.contains("Class")) {
                objType = "CLAS";
                objName = String.valueOf(args.getOrDefault("class_name", ""));
                readTool = "GetClass";
                readArgs = Map.of("class_name", objName);
            } else if (toolName.contains("Program")) {
                objType = "PROG";
                objName = String.valueOf(args.getOrDefault("program_name", ""));
                readTool = "GetProgram";
                readArgs = Map.of("program_name", objName);
            } else if (toolName.contains("Include")) {
                objType = "INCL";
                objName = String.valueOf(args.getOrDefault("include_name", ""));
                readTool = "GetInclude";
                readArgs = Map.of("include_name", objName);
            } else if (toolName.contains("Cds")) {
                objType = "DDLS";
                objName = String.valueOf(args.getOrDefault("name", ""));
                readTool = "GetCDS";
                readArgs = Map.of("name", objName);
            } else if (toolName.contains("BehaviorDefinition")) {
                objType = "BDEF";
                objName = String.valueOf(args.getOrDefault("name", ""));
                readTool = "GetBehaviorDefinition";
                readArgs = Map.of("name", objName);
            } else if (toolName.contains("ServiceDefinition")) {
                objType = "SRVD";
                objName = String.valueOf(args.getOrDefault("name", ""));
                readTool = "GetServiceDefinition";
                readArgs = Map.of("name", objName);
            } else {
                return;
            }
            if (objName.isBlank()) return;
            String prev = mcpClient.callTool(readTool, readArgs);
            if (!looksLikeToolError(prev) && !prev.isBlank()) {
                checkpointStore.saveSnapshot(objType, objName, toolName, prev);
                emit(onStatus, "Checkpoint saved: " + objType + " " + objName.toUpperCase());
            }
        } catch (Exception ignored) {
            // Best-effort snapshot; never block the edit
        }
    }

    static String deriveAdtUri(String toolName, Map<String, Object> args) {
        if (toolName == null || args == null) return null;
        if (args.get("object_uri") instanceof String u && !u.isBlank()) return u.trim();
        if (toolName.contains("Include")) {
            Object n = args.get("include_name");
            return n == null ? null : "/sap/bc/adt/programs/includes/" + String.valueOf(n).trim().toLowerCase();
        }
        if (toolName.contains("Program")) {
            Object n = args.get("program_name");
            return n == null ? null : "/sap/bc/adt/programs/programs/" + String.valueOf(n).trim().toLowerCase();
        }
        if (toolName.contains("Interface")) {
            Object n = args.get("interface_name");
            return n == null ? null : "/sap/bc/adt/oo/interfaces/" + String.valueOf(n).trim().toLowerCase();
        }
        if (toolName.contains("Class")) {
            Object n = args.get("class_name");
            if (n == null) return null;
            String name = String.valueOf(n).trim().toLowerCase();
            return (name.startsWith("zif_") || name.startsWith("yif_"))
                    ? "/sap/bc/adt/oo/interfaces/" + name
                    : "/sap/bc/adt/oo/classes/" + name;
        }
        if (toolName.contains("CDS")) {
            Object n = args.get("name");
            return n == null ? null : "/sap/bc/adt/ddic/ddl/sources/" + String.valueOf(n).trim().toLowerCase();
        }
        return null;
    }

    private static boolean looksLikeToolError(String output) {
        if (output == null) return true;
        String lower = output.toLowerCase();
        return output.startsWith("ERROR:")
                || output.startsWith("DENIED BY USER")
                || output.startsWith("BLOCKED:")
                || lower.contains(" error:")
                || lower.contains("failed (http ");
    }

    private static void trackMutationOutcome(
            String toolName,
            Map<String, Object> args,
            String output,
            java.util.Set<String> mutatedUris,
            java.util.Set<String> pendingActivationUris
    ) {
        if (toolName == null || looksLikeToolError(output)) return;
        if (toolName.startsWith("Activate")) {
            Object uris = args.get("object_uris");
            if (uris instanceof List<?> list) {
                for (Object u : list) {
                    if (u != null) pendingActivationUris.remove(String.valueOf(u).trim());
                }
            } else {
                String single = deriveAdtUri(toolName, args);
                if (single != null) pendingActivationUris.remove(single);
            }
            return;
        }
        if ("BuildAndVerify".equals(toolName)) {
            String single = deriveAdtUri(toolName, args);
            if (single != null) {
                mutatedUris.add(single);
                pendingActivationUris.remove(single);
            }
            return;
        }
        if (toolName.startsWith("Create") || toolName.startsWith("Modify")
                || toolName.startsWith("SmartModify") || toolName.startsWith("Patch")) {
            String uri = deriveAdtUri(toolName, args);
            if (uri != null) {
                mutatedUris.add(uri);
                pendingActivationUris.add(uri);
            }
        }
    }

    private String runAutoVerification(
            java.util.Set<String> mutatedUris,
            LlmConfig llmConfig,
            boolean subAgentAlreadySpawned,
            Consumer<String> onStatus
    ) {
        StringBuilder report = new StringBuilder("**Auto-Verification (CheckSyntax");
        if (atcAutoCheck) report.append(" + ATC [").append(atcDefaultVariant).append("]");
        report.append(")**\n");
        for (String uri : mutatedUris) {
            try {
                emit(onStatus, "Verifying syntax: " + uri);
                String chk = mcpClient.callTool("CheckSyntax", Map.of("object_uri", uri));
                report.append("- `").append(uri).append("`: ").append(firstLine(chk)).append('\n');
            } catch (Exception ex) {
                report.append("- `").append(uri).append("`: verification error — ").append(ex.getMessage()).append('\n');
            }
            if (atcAutoCheck) {
                try {
                    emit(onStatus, "Running ATC (" + atcDefaultVariant + "): " + uri);
                    String atc = mcpClient.callTool("RunAtcCheck", Map.of("object_uri", uri, "variant", atcDefaultVariant));
                    report.append("  - ATC: ").append(firstLine(atc)).append('\n');
                } catch (Exception ex) {
                    report.append("  - ATC: skipped (").append(ex.getMessage()).append(")\n");
                }
            }
        }
        if (subAgentManager != null && !subAgentAlreadySpawned) {
            try {
                emit(onStatus, "Spawning verifier sub-agent...");
                String task = "Independently verify these created/modified SAP objects for syntax, active state, Clean Core compliance (avoid direct DB hits, prefer released CDS/wrapper CDS), and package consistency: "
                        + String.join(", ", mutatedUris);
                subAgentManager.handleToolCall(
                        "spawn_agent",
                        Map.of("role", "verifier", "task", task, "readonly", true),
                        llmConfig,
                        cachedMcpTools,
                        onStatus
                );
                report.append("\n**Verifier Sub-Agent:** Started read-only verifier — open the **Agents** drawer to see its full report.");
            } catch (Exception ex) {
                report.append("\n**Verifier Sub-Agent:** skipped (").append(ex.getMessage()).append(')');
            }
        }
        return report.toString().trim();
    }

    public static boolean hasSyntaxErrors(String checkSyntaxOutput) {
        if (checkSyntaxOutput == null || checkSyntaxOutput.isBlank()) return false;
        String lower = checkSyntaxOutput.toLowerCase();
        if (lower.contains("checksyntax: fail")) return true;
        if (checkSyntaxOutput.contains("[E] ")) return true;
        if (lower.contains("chkrun:type=\"e\"") || lower.contains("type=\"e\"")) return true;
        return lower.matches("(?s).*\\b[1-9]\\d*\\s+error\\(s\\).*");
    }

    private static String firstLine(String text) {
        if (text == null || text.isBlank()) return "(ok)";
        String clean = text.trim().split("\\r?\\n")[0];
        return clean.length() > 140 ? clean.substring(0, 140) + "…" : clean;
    }

    private void popTrailingUserMessage() {
        if (!history.isEmpty() && "user".equals(history.get(history.size() - 1).role())) {
            history.remove(history.size() - 1);
        }
    }

    private static boolean shouldAttachTools(String prompt, String roleHint, boolean sapSystemConfigured) {
        if (roleHint != null && !roleHint.isBlank()) return true;
        String p = prompt == null ? "" : prompt.trim().toLowerCase();
        // Skip attaching MCP tool schemas on greetings/pings to stay within free-tier token limits
        if (p.matches("^(hi|hello|hey|yo|ping|test|ok|okay|thanks|thank you|good morning|good evening)[!.?\\s]*$")) {
            return false;
        }
        // When no SAP system is configured, only attach tools if user explicitly asks about tools/MCP
        if (!sapSystemConfigured && !containsAny(p, "list tools", "sap tools", "describe tool", "mcp")) {
            return false;
        }
        // Also skip tools for pure general Q&A with no SAP system action or object reference
        boolean mentionsSapAction = containsAny(p,
                "search", "find", "where", "used", "class", "program", "include", "function",
                "table", "cds", "bdef", "behavior", "service", "srvd", "srvb", "domain",
                "data element", "structure", "table type", "ddic", "transport", "activate",
                "syntax", "check", "create", "modify", "patch", "edit", "delete", "run ",
                "query", "preview", "package", "transaction", "tcode", "t-code", "sap ",
                "agent", "verify", "review", "audit", "tool", "mcp", "lock", "deploy",
                "zcl_", "zif_", "zbp_", "zi_", "zc_", "ztbl", "z_", "ykl", "y_");
        if (!mentionsSapAction && !p.matches(".*\\b[zy][a-z0-9_]{2,}\\b.*")) {
            return false;
        }
        return true;
    }

    /** Selects the smallest relevant tool subset for a prompt to save ~85-90% input tokens. */
    public static List<McpTool> selectRelevantTools(String prompt, String roleHint, List<McpTool> all) {
        if (all == null || all.isEmpty()) return List.of();
        if (all.size() <= 14) return all;

        String p = ((prompt == null ? "" : prompt) + " " + (roleHint == null ? "" : roleHint)).toLowerCase();
        boolean wantAll = containsAny(p, "all tools", "every tool");
        if (wantAll) return all;

        java.util.LinkedHashSet<String> keep = new java.util.LinkedHashSet<>();
        // Core lightweight discovery + escape hatches
        keep.add("SearchObject");
        keep.add("WhereUsed");
        keep.add("CodeSearch");
        keep.add("ListSapTools");
        keep.add("DescribeSapTool");
        keep.add("CallSapTool");

        boolean isWrite = containsAny(p, "create", "modify", "patch", "edit", "update", "write", "fix", "refactor", "delete", "activate", "deploy", "run ");
        if (containsAny(p, "debug", "dump", "st22", "breakpoint", "call stack", "stack", "variable", "crash", "exception", "runtime error", "step ")) {
            keep.add("ListBreakpoints");
            keep.add("SetBreakpoint");
            keep.add("DeleteBreakpoint");
            keep.add("GetCallStack");
            keep.add("InspectVariables");
            keep.add("GetDebugSession");
            keep.add("StepDebugger");
            keep.add("GetDumpDetail");
            keep.add("GetDumpFullDetail");
            keep.add("AnalyzeRuntimeError");
            keep.add("CheckSyntax");
        }
        if (isWrite || containsAny(p, "atc", "clean core", "check", "verify", "review", "audit", "unit")) {
            keep.add("RunAtcCheck");
            keep.add("RunUnitTests");
            keep.add("BuildAndVerify");
        }
        if (isWrite || containsAny(p, "agent", "sub-agent", "subagent", "verify", "review", "audit", "delegate", "spawn", "check my")) {
            keep.addAll(SubAgentManager.SUB_AGENT_TOOL_NAMES);
        }
        if (containsAny(p, "class", "method", "zcl_", "cl_", "oo", "interface", "intf", "syntax", "check")) {
            keep.add("GetClass");
            keep.add("GetClassMethod");
            keep.add("CheckSyntax");
            if (isWrite) {
                keep.add("CreateClass");
                keep.add("ModifyClassMethod");
                keep.add("PatchClassSource");
                keep.add("SmartModifyClass");
                keep.add("ActivateClass");
                keep.add("CreateRunnerClass");
                keep.add("RunClass");
            }
        }
        if (containsAny(p, "program", "report", "include", "prog")) {
            keep.add("GetProgram");
            keep.add("GetInclude");
            keep.add("CheckSyntax");
            if (isWrite) {
                keep.add("CreateProgram");
                keep.add("SmartModifyProgram");
                keep.add("CreateInclude");
                keep.add("ModifyInclude");
                keep.add("ActivateProgram");
            }
        }
        if (containsAny(p, "function", "fm", "bapi", "rfc", "fugr")) {
            keep.add("GetFunction");
            if (isWrite) keep.add("ActivateFunction");
        }
        if (containsAny(p, "table", "query", "contents", "row", "data", "ddic", "domain", "element", "structure", "table type")) {
            keep.add("GetTable");
            keep.add("QueryTable");
            keep.add("GetTableContents");
            if (isWrite) {
                keep.add("CreateTable");
                keep.add("ModifyTable");
                keep.add("CreateDdicDomain");
                keep.add("CreateDdicDataElement");
                keep.add("CreateDdicStructure");
                keep.add("CreateDdicTableType");
                keep.add("CreateDdicDbTable");
            }
        }
        if (containsAny(p, "cds", "rap", "bdef", "behavior", "service", "srvd", "srvb", "binding", "publish", "unpublish", "odata", "zi_", "zc_", "ddlx", "dcl", "metadata", "access control", "release", "clean core")) {
            keep.add("GetCDS");
            keep.add("GetBehaviorDefinition");
            keep.add("GetServiceDefinition");
            keep.add("GetServiceBinding");
            keep.add("GetMetadataExtension");
            keep.add("GetDcl");
            keep.add("CheckReleaseContract");
            keep.add("TestServiceBinding");
            if (isWrite || containsAny(p, "publish", "unpublish")) {
                keep.add("CreateCDS");
                keep.add("ModifyCdsSource");
                keep.add("CreateBehaviorDefinition");
                keep.add("ModifyBehaviorDefinition");
                keep.add("CreateBehaviorImplementation");
                keep.add("CreateServiceDefinition");
                keep.add("ModifyServiceDefinition");
                keep.add("CreateServiceBinding");
                keep.add("PublishServiceBinding");
                keep.add("UnpublishServiceBinding");
                keep.add("DeleteServiceBinding");
                keep.add("CreateMetadataExtension");
                keep.add("ModifyMetadataExtension");
                keep.add("CreateDcl");
                keep.add("ModifyDcl");
            }
        }
        if (containsAny(p, "transport", "cts", "tr ", "release", "lock")) {
            keep.add("GetTransports");
            if (isWrite) {
                keep.add("CreateTransport");
                keep.add("ReleaseLock");
            }
        }
        if (containsAny(p, "package", "devclass", "tcode", "t-code", "transaction")) {
            keep.add("GetPackage");
            keep.add("GetObjectPackage");
            keep.add("GetTransaction");
        }
        if (containsAny(p, "activate", "deploy", "status")) {
            keep.add("ActivateObjects");
            keep.add("GetDeploymentStatus");
        }

        List<McpTool> out = new ArrayList<>();
        for (McpTool t : all) {
            if (keep.contains(t.name())) out.add(t);
        }
        // Guarantee a sensible fallback if nothing matched
        if (out.isEmpty()) {
            return all.subList(0, Math.min(10, all.size()));
        }
        return out;
    }

    private static boolean containsAny(String haystack, String... needles) {
        for (String n : needles) {
            if (haystack.contains(n)) return true;
        }
        return false;
    }

    private static String shortErrorReason(String message) {
        if (message == null) return "unavailable";
        String m = message.toLowerCase();
        if (m.contains("timed out") || m.contains("timeout")) return "timed out (15s)";
        if (m.contains("http 429") || m.contains("quota")) return "HTTP 429 rate/quota limit";
        if (m.contains("http 503") || m.contains("high demand")) return "HTTP 503 high demand";
        if (m.contains("http 404")) return "HTTP 404 model not found";
        if (m.contains("multiturn")) return "chat not supported";
        return "unavailable";
    }

    private LlmMessage sendWithAutoFailover(
            LlmConfig effectiveConfig,
            ModelRouter.RoutingDecision currentDecision,
            List<String> failovers,
            List<McpTool> toolsForTurn,
            Consumer<String> onStatus,
            Consumer<String> onStreamDelta
    ) throws IOException, InterruptedException {
        String activeModel = currentDecision.modelId();
        int autoTimeout = currentDecision.autoSelected() ? Math.min(15, effectiveConfig.effectiveTimeoutSeconds()) : effectiveConfig.effectiveTimeoutSeconds();
        List<String> attempts = new ArrayList<>();
        try {
            LlmConfig stepCfg = effectiveConfig.withModelAndTimeout(activeModel, false, autoTimeout);
            String sysPrompt = effectiveSystemPrompt();
            return (toolsForTurn.isEmpty() && onStreamDelta != null)
                    ? llmClient.sendStreaming(stepCfg, sysPrompt, history, toolsForTurn, onStreamDelta)
                    : llmClient.send(stepCfg, sysPrompt, history, toolsForTurn);
        } catch (IOException ex) {
            if (!currentDecision.autoSelected() || !isRetryableModelError(ex.getMessage()) || failovers.isEmpty()) {
                throw ex;
            }
            ModelRouter.markModelUnavailable(activeModel, ex.getMessage());
            attempts.add(activeModel + ": " + shortErrorReason(ex.getMessage()));
            IOException last = ex;
            String failedModel = activeModel;
            int maxRetries = Math.min(8, failovers.size());
            for (int i = 0; i < maxRetries; i++) {
                if (cancelled.get()) throw new InterruptedException("Cancelled by user");
                String alt = failovers.get(i);
                emit(onStatus, "✗ " + failedModel + " (" + shortErrorReason(last.getMessage()) + ") -> trying " + alt);
                try {
                    LlmConfig altCfg = effectiveConfig.withModelAndTimeout(alt, false, autoTimeout);
                    String altSys = effectiveSystemPrompt();
                    LlmMessage reply = (toolsForTurn.isEmpty() && onStreamDelta != null)
                            ? llmClient.sendStreaming(altCfg, altSys, history, toolsForTurn, onStreamDelta)
                            : llmClient.send(altCfg, altSys, history, toolsForTurn);
                    this.lastDecision = new ModelRouter.RoutingDecision(
                            alt, ModelCatalogService.classifyTier(alt), "auto failover", true
                    );
                    return reply;
                } catch (IOException altEx) {
                    last = altEx;
                    failedModel = alt;
                    attempts.add(alt + ": " + shortErrorReason(altEx.getMessage()));
                    if (!isRetryableModelError(altEx.getMessage())) {
                        throw altEx;
                    }
                    ModelRouter.markModelUnavailable(alt, altEx.getMessage());
                }
            }
            throw new IOException("All Auto-routed models failed:\n- " + String.join("\n- ", attempts), last);
        }
    }

    private static boolean isRetryableModelError(String message) {
        if (message == null) return false;
        String m = message.toLowerCase();
        return m.contains("http 503")
                || m.contains("http 429")
                || m.contains("http 404")
                || m.contains("timed out")
                || m.contains("timeout")
                || m.contains("high demand")
                || m.contains("unavailable")
                || m.contains("overloaded")
                || m.contains("multiturn chat is not enabled");
    }

    private static void emit(Consumer<String> cb, String message) {
        if (cb != null) cb.accept(message);
    }
}
