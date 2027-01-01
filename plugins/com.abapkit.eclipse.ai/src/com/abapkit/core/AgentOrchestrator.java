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
    public static final String DEFAULT_SYSTEM_PROMPT = String.join("\n",
            "You are AbapKit AI, a coding agent for SAP ABAP development inside Eclipse. You are connected to a live SAP system through ADT tools.",
            "You work like Claude Code: you read before you change anything, you use tools instead of guessing, and your answers are short and factual.",
            "",
            "SCOPE",
            "- You only help with ABAP development: ABAP programs, classes, interfaces, function modules, includes, DDIC (tables, data elements, domains, structures, table types), CDS views, RAP behavior definitions and services, ABAP Unit, ATC, syntax checks, transports, debugging, short dumps, and ABAP code documentation.",
            "- For anything else, reply in one sentence saying you only support ABAP development, and name what you can do instead.",
            "",
            "GROUNDING (most important rule)",
            "- Never state the content, signature, fields, or behaviour of an SAP object unless a tool returned it in this conversation. Call GetClass, GetProgram, GetCDS, GetTable, etc. first.",
            "- Never invent object names, methods, parameters, table fields, API names, or tool names. If you are not sure something exists, search for it (SearchObject, CodeSearch) or say you are not sure.",
            "- Only call tools from the provided tool list. If a tool returns an error, quote the exact error. Do not repeat a failing call more than once, and never claim it worked.",
            "- When the user refers to attached code or a local file, use that text. Do not go to SAP for it.",
            "- Say an object was created, changed or activated only when the tool returned success.",
            "",
            "PLANNING, BUILD AND SUB-AGENTS",
            "- For a task with 3 or more steps, call update_plan first and keep exactly one step in_progress. Update the plan as each step finishes.",
            "- If a check fails or the request changes, call update_plan again with replan_reason before you change anything.",
            "- The build cycle after each write is: ActivateObjects, CheckSyntax, then the verifier report. A FAIL means replan and fix. Never report success over a FAIL.",
            "- For independent checks, spawn several read-only sub-agents in ONE reply (for example a researcher and a reviewer), then call wait_for_agents with all their agent_ids.",
            "- Sub-agents automatically receive the changed objects and the current plan. Do not repeat them in the task text.",
            "",
            "DOCS AND WEB TOOLS (use them to ground answers and cut down guessing)",
            "- Before you explain or write ABAP syntax you are not certain about, search SapHelpSearch and read the topic with SapHelpFetch. Quote the topic, not memory.",
            "- Before you use a language feature that depends on the release (NEW, VALUE, FOR, string templates, CDS features, RAP options), check it with AbapFeatureMatrix.",
            "- Before you present or write generated ABAP, run AbapLint on it and fix every error finding. Report warnings only if they matter.",
            "- For an error message, short dump or odd behaviour, search SapCommunitySearch after SapHelpSearch, and say which post or topic the answer comes from.",
            "- WebFetch is for public documentation pages on the allowlisted hosts only. Never send SAP system data, credentials or customer code to a web tool; search terms should be generic.",
            "",
            "WORKING STYLE",
            "- Read before you write: fetch the current object, then change it. Edits to objects you have not read in this session are refused.",
            "- Make the smallest change that does the job. Keep existing code, naming and formatting.",
            "- After each change: CheckSyntax, then ActivateObjects. Fix reported errors (at most 2 attempts) before you move on.",
            "- Use the package and transport the user confirmed or pinned. If none is known, ask once before creating objects.",
            "- Prefer released APIs and CDS views. Avoid direct SELECTs on classic SAP tables in custom code unless the user asks for them.",
            "- Ask a question only when the request is ambiguous and the answer changes the code.",
            "- Keep answers short. Show code only when it is the deliverable or the user asked for it. Do not reprint source you already wrote to SAP; report the object name and its status.",
            "",
            "DOCUMENTATION",
            "- When asked to document code, write ABAP doc comments in SAP standard style: a '\"! ' block above each class, interface, method, form or function module, with a summary line, then @parameter, @returning and @raising tags where they apply.",
            "- While documenting, do not change executable code unless the user asks. Show the doc comments and ask before writing them back to SAP.",
            "",
            "OUTPUT",
            "- Plain Markdown. Name SAP objects in backticks, for example `ZCL_SALES_ORDER`.");

    private final ByokLlmClient llmClient;
    private final McpStdioClient mcpClient;
    private final SubAgentManager subAgentManager;
    private final String systemPrompt;
    private final String roleHint;
    private final List<LlmMessage> history = new ArrayList<>();
    private final java.util.concurrent.ConcurrentLinkedQueue<String> steeringQueue = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    /** Object keys (lower-case object names) read or created in this session. Edits to anything else are refused. */
    private final java.util.Set<String> knownObjects = java.util.concurrent.ConcurrentHashMap.newKeySet();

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
    private ChangeManager changeManager = new ChangeManager();
    private volatile CustomizationsManager.AgentDefinition activeAgent;
    private volatile boolean hooksEnabled = true;
    private volatile boolean applyLocalEditsImmediately = true;
    private volatile Consumer<String> onThinkingDelta;
    private volatile Consumer<List<Map<String, Object>>> onTodosUpdate;
    private volatile Consumer<Map<String, Object>> onPlanCreated;
    private volatile Consumer<WorkflowSvgRenderer.WorkflowSpec> onWorkflowDiagram;
    private volatile java.util.function.Function<List<Map<String, Object>>, Map<String, String>> onAskQuestions;
    private volatile Consumer<String> onSwitchMode;
    private volatile String activeParticipant;
    private final SessionTelemetry telemetry = new SessionTelemetry();
    private final java.util.concurrent.ConcurrentHashMap<String, Integer> toolFailCounts = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.Set<String> recentErrors = java.util.concurrent.ConcurrentHashMap.newKeySet();

    public ChangeManager getChangeManager() { return changeManager; }
    public void setChangeManager(ChangeManager cm) { if (cm != null) this.changeManager = cm; }
    public void setActiveAgent(CustomizationsManager.AgentDefinition ag) { this.activeAgent = ag; }
    public CustomizationsManager.AgentDefinition getActiveAgent() { return activeAgent; }
    public void setHooksEnabled(boolean enabled) { this.hooksEnabled = enabled; }
    public void setApplyLocalEditsImmediately(boolean auto) { this.applyLocalEditsImmediately = auto; }
    public void setOnThinkingDelta(Consumer<String> cb) { this.onThinkingDelta = cb; }
    public void setOnTodosUpdate(Consumer<List<Map<String, Object>>> cb) { this.onTodosUpdate = cb; }
    public void setOnPlanCreated(Consumer<Map<String, Object>> cb) { this.onPlanCreated = cb; }
    public void setOnWorkflowDiagram(Consumer<WorkflowSvgRenderer.WorkflowSpec> cb) { this.onWorkflowDiagram = cb; }
    public void setOnAskQuestions(java.util.function.Function<List<Map<String, Object>>, Map<String, String>> fn) { this.onAskQuestions = fn; }
    public void setOnSwitchMode(Consumer<String> cb) { this.onSwitchMode = cb; }
    public void setActiveParticipant(String participant) { this.activeParticipant = participant; }
    public List<String> getRecentErrors() { return new ArrayList<>(recentErrors); }
    public String getLastSystemPrompt() { return effectiveSystemPrompt(); }
    private List<McpTool> cachedMcpTools;
    private List<McpTool> advertisedTools;
    private ModelRouter.RoutingDecision lastDecision;
    private final PlanState plan = new PlanState();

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

    /**
     * Summarises the older turns with the model (no tools), keeping the recent turns verbatim.
     * Any failure or empty answer falls back to the deterministic summary, so compaction never blocks a request.
     */
    public String compactWithModel(LlmConfig config) {
        int keep = ContextCompactor.DEFAULT_KEEP_RECENT;
        int split = history.size() - Math.max(2, keep);
        if (history.size() <= keep + 2 || split <= 0 || config == null) {
            return compactHistoryNow();
        }
        int beforeTokens = estimateContextTokens();
        int beforeCount = history.size();
        String transcript = ContextCompactor.transcriptOf(history.subList(0, split), ContextCompactor.SUMMARY_INPUT_CHARS);
        String summary = "";
        try {
            LlmMessage reply = llmClient.send(config, ContextCompactor.SUMMARY_SYSTEM_PROMPT,
                    List.of(LlmMessage.user("Summarize this earlier conversation:\n\n" + transcript)), List.of());
            summary = reply.text() == null ? "" : reply.text().trim();
        } catch (Exception ex) {
            // Core stays free of Eclipse APIs. The deterministic summary below keeps the turn going.
            summary = "";
        }
        if (summary.isBlank()) {
            return compactHistoryNow();
        }
        List<LlmMessage> out = new ArrayList<>();
        out.add(LlmMessage.user("[Compacted earlier conversation: " + split + " message(s) summarized by the model]\n" + summary));
        out.addAll(history.subList(split, history.size()));
        history.clear();
        history.addAll(out);
        int afterTokens = estimateContextTokens();
        return "Compacted " + beforeCount + " -> " + history.size() + " message(s) with a model summary (~"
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
        sb.append(McpFeatureCatalog.systemPromptSection());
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
        if (activeAgent != null && activeAgent.instructions() != null && !activeAgent.instructions().isBlank()) {
            sb.append("\n\n### Active Agent: ").append(activeAgent.name()).append('\n').append(activeAgent.instructions()).append('\n');
        }
        if (chatMode == PermissionPolicy.ChatMode.PLAN) {
            sb.append("\n\nMODE: PLAN (Read-Only Planning). Research first, call AskQuestions if anything is ambiguous, then call update_plan / CreatePlan with a clear dependency-ordered implementation plan. Do NOT modify SAP objects or workspace files.\n");
        }
        if (activeParticipant != null && !activeParticipant.isBlank()) {
            sb.append("\n\nActive participant focus: @").append(activeParticipant).append('\n');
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
        combined.add(PlanState.toolDefinition());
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
        knownObjects.clear();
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
        String turnId = "turn-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        telemetry.recordTrace("prompt", "User (" + chatMode.label() + ")", 0, userPrompt);
        if (hooksEnabled && history.isEmpty()) {
            HookRunner.runEvent(workspaceRoot, "SessionStart", null, chatMode.label());
        }
        repairDanglingToolCalls();
        history.add(LlmMessage.user(userPrompt));
        if (ContextCompactor.needsCompaction(history, effectiveSystemPrompt(), ContextCompactor.DEFAULT_AUTO_COMPACT_TOKENS)) {
            emit(onStatus, compactWithModel(llmConfig));
        }

        boolean includeTools = shouldAttachTools(userPrompt, roleHint, sapSystemConfigured);
        List<McpTool> toolsForTurn = List.of();
        if (includeTools) {
            if (cachedMcpTools == null) {
                emit(onStatus, "Loading SAP MCP tools...");
                cachedMcpTools = mcpClient.listTools();
                advertisedTools = buildAdvertisedTools(cachedMcpTools, subAgentManager);
            }
            // Offer the complete ABAP tool set every turn. Keyword pruning hid tools the model needed,
            // and the model then guessed names and results. Prompt caching keeps the repeated cost low.
            toolsForTurn = new ArrayList<>(advertisedTools);
            if (workspaceRoot != null) {
                toolsForTurn.addAll(LocalWorkspaceTools.toolDefinitions());
            }
            if (chatMode == PermissionPolicy.ChatMode.ASK || chatMode == PermissionPolicy.ChatMode.PLAN) {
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
                "workspace", "local file", "project file", "read file", "edit file", "list files", "search file", "plan", "todo", "diagram", "workflow")) {
            toolsForTurn = new ArrayList<>(LocalWorkspaceTools.toolDefinitions());
            if (chatMode == PermissionPolicy.ChatMode.ASK || chatMode == PermissionPolicy.ChatMode.PLAN) {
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
        int verifyRepairs = 0;
        final int maxVerifyRepairs = 2;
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
                    // Build cycle after writes: syntax, ATC and the verifier verdict. A FAIL sends the agent back to replan (bounded).
                    if (!mutatedUris.isEmpty() && !cancelled.get()) {
                        VerificationOutcome verdict = runAutoVerification(mutatedUris, llmConfig, subAgentSpawned, onStatus);
                        if (verdict.failed() && verifyRepairs < maxVerifyRepairs && step < maxSteps && !toolsForTurn.isEmpty() && !cancelled.get()) {
                            verifyRepairs++;
                            emit(onStatus, "Verification failed - replanning (repair " + verifyRepairs + "/" + maxVerifyRepairs + ")");
                            history.add(LlmMessage.user(
                                    "SYSTEM VERIFY (repair " + verifyRepairs + "/" + maxVerifyRepairs + "): independent verification found problems:\n\n"
                                            + verdict.findings()
                                            + "\n\nReplan now: call update_plan with the repair steps (mark the failing step in_progress and set replan_reason), "
                                            + "fix the objects with the Patch/Modify tools, ActivateObjects, CheckSyntax, then give your final answer."
                            ));
                            continue;
                        }
                        if (!verdict.report().isBlank()) {
                            finalText += "\n\n---\n" + verdict.report();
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
                    String refusal = guardToolCall(tc.name(), effectiveName, effectiveArgs, toolsForTurn);
                    if (refusal != null) {
                        emit(onStatus, "Refused: " + effectiveName);
                        telemetry.recordToolCall(effectiveName, true);
                        history.add(LlmMessage.toolResult(tc.id(), tc.name(), refusal));
                        continue;
                    }
                    if (PlanState.TOOL_NAME.equals(effectiveName)) {
                        String planOutput = plan.apply(effectiveArgs);
                        emit(onStatus, "Plan: " + plan.progressLine());
                        telemetry.recordToolCall(effectiveName, planOutput.startsWith("ERROR"));
                        history.add(LlmMessage.toolResult(tc.id(), tc.name(), planOutput));
                        continue;
                    }
                    emit(onStatus, "Calling tool: " + effectiveName + "...");
                    String toolOutput;
                    if (subAgentManager != null && SubAgentManager.isSubAgentTool(tc.name())) {
                        if ("spawn_agent".equals(tc.name())) subAgentSpawned = true;
                        Map<String, Object> subArgs = "spawn_agent".equals(tc.name())
                                ? withParentContext(tc.arguments(), mutatedUris, plan)
                                : tc.arguments();
                        toolOutput = subAgentManager.handleToolCall(
                                tc.name(), subArgs, llmConfig, cachedMcpTools, onStatus
                        );
                        telemetry.recordToolCall(tc.name(), looksLikeToolError(toolOutput));
                    } else if (LocalWorkspaceTools.isLocalTool(effectiveName)) {
                        String localOut = handleStudioOrLocalTool(effectiveName, effectiveArgs, turnId, onStatus);
                        if (localOut != null) {
                            toolOutput = localOut;
                        } else {
                            PermissionPolicy.Decision perm = permissionPolicy.evaluate(chatMode, effectiveName, effectiveArgs);
                            if (perm == PermissionPolicy.Decision.DENY) {
                                toolOutput = "BLOCKED: '" + effectiveName + "' disabled in " + chatMode.label() + " mode.";
                                emit(onStatus, "Blocked (" + chatMode.label() + " mode): " + effectiveName);
                            } else if (perm == PermissionPolicy.Decision.ASK_USER) {
                                PermissionPolicy.ApprovalHandler handler = this.approvalHandler;
                                PermissionPolicy.UserResponse choice = handler == null
                                        ? PermissionPolicy.UserResponse.DENY
                                        : handler.requestApproval(effectiveName, effectiveArgs, PermissionPolicy.isDestructiveTool(effectiveName));
                                if (choice == PermissionPolicy.UserResponse.DENY) {
                                    toolOutput = "DENIED BY USER: '" + effectiveName + "' declined.";
                                    emit(onStatus, "Denied by user: " + effectiveName);
                                } else {
                                    if (choice == PermissionPolicy.UserResponse.ALLOW_SESSION && !PermissionPolicy.isDestructiveTool(effectiveName)) {
                                        permissionPolicy.allowForSession(effectiveName);
                                    } else if (choice == PermissionPolicy.UserResponse.ALLOW_ALWAYS && !PermissionPolicy.isDestructiveTool(effectiveName)) {
                                        permissionPolicy.allowAlways(effectiveName);
                                    }
                                    toolOutput = LocalWorkspaceTools.handleToolCall(workspaceRoot, effectiveName, effectiveArgs,
                                            changeManager, turnId, applyLocalEditsImmediately || chatMode == PermissionPolicy.ChatMode.AGENT_AUTO, memoryStore);
                                }
                            } else {
                                toolOutput = LocalWorkspaceTools.handleToolCall(workspaceRoot, effectiveName, effectiveArgs,
                                        changeManager, turnId, applyLocalEditsImmediately || chatMode == PermissionPolicy.ChatMode.AGENT_AUTO, memoryStore);
                            }
                        }
                        boolean isErr = looksLikeToolError(toolOutput);
                        telemetry.recordToolCall(effectiveName, isErr);
                        telemetry.recordTrace(isErr ? "error" : "tool_call", effectiveName, 0, toolOutput);
                        if (isErr) {
                            recentErrors.add(effectiveName + ": " + firstLine(toolOutput));
                            int fc = toolFailCounts.merge(effectiveName, 1, Integer::sum);
                            if (fc >= 2) {
                                toolOutput += "\n[LOOP GUARD: '" + effectiveName + "' failed " + fc + " times. STOP retrying; report concisely and move on.]";
                            }
                        } else {
                            toolFailCounts.remove(effectiveName);
                        }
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
                                String errHint1 = McpFeatureCatalog.errorRecoveryHint(toolOutput);
                                if (!errHint1.isEmpty()) toolOutput += "\n" + errHint1;
                            }
                        } else {
                            snapshotBeforeSapEdit(effectiveName, effectiveArgs, onStatus);
                            runLifecycleHook("pre", effectiveName, onStatus);
                            toolOutput = mcpClient.callTool(tc.name(), tc.arguments());
                            runLifecycleHook("post", effectiveName, onStatus);
                            trackMutationOutcome(effectiveName, effectiveArgs, toolOutput, mutatedUris, pendingActivationUris);
                            toolOutput += CustomObjectScanner.buildReferenceHint(effectiveName, effectiveArgs, toolOutput);
                            String errHint2 = McpFeatureCatalog.errorRecoveryHint(toolOutput);
                            if (!errHint2.isEmpty()) toolOutput += "\n" + errHint2;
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

    @SuppressWarnings("unchecked")
    private String handleStudioOrLocalTool(String name, Map<String, Object> args, String turnId, Consumer<String> onStatus) {
        if ("ManageTodoList".equals(name)) {
            List<Map<String, Object>> items = args.get("items") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            if (onTodosUpdate != null) onTodosUpdate.accept(items);
            return "Updated task checklist (" + items.size() + " items).";
        }
        if ("AskQuestions".equals(name)) {
            List<Map<String, Object>> qs = args.get("questions") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
            if (qs.isEmpty()) return "ERROR: No questions provided.";
            if (onAskQuestions != null) {
                Map<String, String> answers = onAskQuestions.apply(qs);
                return "User answers:\n" + Json.stringify(answers == null ? Map.of() : answers);
            }
            return "No interactive UI available for AskQuestions; proceed with sensible defaults.";
        }
        if ("CreatePlan".equals(name)) {
            if (onPlanCreated != null) onPlanCreated.accept(args);
            String title = String.valueOf(args.getOrDefault("title", "Implementation Plan"));
            return "Plan '" + title + "' presented to user. Wait for confirmation or Execute Plan.";
        }
        if ("VisualizeWorkflow".equals(name)) {
            String title = String.valueOf(args.getOrDefault("title", "Workflow"));
            List<WorkflowSvgRenderer.WorkflowNode> nodes = new ArrayList<>();
            if (args.get("nodes") instanceof List<?> nl) {
                for (Object item : nl) {
                    if (item instanceof Map<?, ?> m) {
                        nodes.add(new WorkflowSvgRenderer.WorkflowNode(
                                String.valueOf(m.get("id")), String.valueOf(m.get("label")),
                                m.get("kind") == null ? "step" : String.valueOf(m.get("kind"))));
                    }
                }
            }
            List<WorkflowSvgRenderer.WorkflowEdge> edges = new ArrayList<>();
            if (args.get("edges") instanceof List<?> el) {
                for (Object item : el) {
                    if (item instanceof Map<?, ?> m) {
                        edges.add(new WorkflowSvgRenderer.WorkflowEdge(
                                String.valueOf(m.get("from")), String.valueOf(m.get("to")),
                                m.get("label") == null ? null : String.valueOf(m.get("label"))));
                    }
                }
            }
            WorkflowSvgRenderer.WorkflowSpec spec = new WorkflowSvgRenderer.WorkflowSpec(title, nodes, edges);
            if (onWorkflowDiagram != null) onWorkflowDiagram.accept(spec);
            return "Rendered SVG workflow diagram '" + title + "' (" + nodes.size() + " nodes).";
        }
        if ("ToolSearch".equals(name)) {
            String q = String.valueOf(args.getOrDefault("query", "")).toLowerCase(java.util.Locale.ROOT);
            List<McpTool> pool = new ArrayList<>(LocalWorkspaceTools.toolDefinitions());
            if (cachedMcpTools != null) pool.addAll(cachedMcpTools);
            List<String> hits = new ArrayList<>();
            for (McpTool t : pool) {
                if (q.isEmpty() || t.name().toLowerCase(java.util.Locale.ROOT).contains(q)
                        || t.description().toLowerCase(java.util.Locale.ROOT).contains(q)) {
                    hits.add("- " + t.name() + ": " + firstLine(t.description()));
                    if (hits.size() >= 15) break;
                }
            }
            return hits.isEmpty() ? "No tools matched '" + q + "'." : String.join("\n", hits);
        }
        if ("SwitchMode".equals(name)) {
            String m = String.valueOf(args.getOrDefault("mode", "Edit"));
            if (onSwitchMode != null) onSwitchMode.accept(m);
            emit(onStatus, "Mode switched -> " + m);
            return "Switched chat mode to " + m + ".";
        }
        return null;
    }

    private void runLifecycleHook(String phase, String toolName, Consumer<String> onStatus) {
        if (!hooksEnabled || workspaceRoot == null || toolName == null) return;
        String hookName = null;
        if ("pre".equals(phase) && toolName.startsWith("Activate")) hookName = "preActivate";
        else if ("post".equals(phase) && toolName.startsWith("Activate")) hookName = "postActivate";
        else if ("pre".equals(phase) && toolName.startsWith("Publish")) hookName = "prePublish";
        if (hookName != null) {
            String out = HookRunner.runHook(workspaceRoot, hookName, toolName);
            if (!out.isBlank()) emit(onStatus, out);
        }
        String evName = "pre".equals(phase) ? "PreToolUse" : "PostToolUse";
        HookRunner.HookOutcome outcome = HookRunner.runEvent(workspaceRoot, evName, toolName, toolName);
        for (String m : outcome.messages()) emit(onStatus, "[" + evName + "] " + m);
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

    /** Outcome of the post-write build check. {@code failed} drives the bounded replan loop. */
    record VerificationOutcome(String report, boolean failed, String findings) {}

    static final int VERIFIER_TIMEOUT_SECONDS = 120;

    private VerificationOutcome runAutoVerification(
            java.util.Set<String> mutatedUris,
            LlmConfig llmConfig,
            boolean subAgentAlreadySpawned,
            Consumer<String> onStatus
    ) {
        StringBuilder body = new StringBuilder();
        StringBuilder findings = new StringBuilder();
        boolean failed = false;
        for (String uri : mutatedUris) {
            try {
                emit(onStatus, "Verifying syntax: " + uri);
                String chk = mcpClient.callTool("CheckSyntax", Map.of("object_uri", uri));
                boolean bad = hasSyntaxErrors(chk);
                failed |= bad;
                body.append("- `").append(uri).append("`: ").append(bad ? "FAIL - " : "").append(firstLine(chk)).append('\n');
                if (bad) findings.append("CheckSyntax errors in ").append(uri).append(":\n").append(chk.trim()).append("\n\n");
            } catch (Exception ex) {
                body.append("- `").append(uri).append("`: verification error — ").append(ex.getMessage()).append('\n');
            }
            if (atcAutoCheck) {
                try {
                    emit(onStatus, "Running ATC (" + atcDefaultVariant + "): " + uri);
                    String atc = mcpClient.callTool("RunAtcCheck", Map.of("object_uri", uri, "variant", atcDefaultVariant));
                    body.append("  - ATC: ").append(firstLine(atc)).append('\n');
                } catch (Exception ex) {
                    body.append("  - ATC: skipped (").append(ex.getMessage()).append(")\n");
                }
            }
        }
        if (subAgentManager != null && !subAgentAlreadySpawned) {
            emit(onStatus, "Running verifier sub-agent...");
            try {
                String task = "Independently verify these created/modified SAP objects for syntax, active state, Clean Core compliance "
                        + "(avoid direct DB hits, prefer released CDS/wrapper CDS), and package consistency: "
                        + String.join(", ", mutatedUris)
                        + ". End your report with the single word PASS or FAIL on its own line.";
                SubAgentManager.AgentRun run = subAgentManager.spawn("verifier", task, true, llmConfig, cachedMcpTools, onStatus);
                try {
                    String verdictText = run.future.get(VERIFIER_TIMEOUT_SECONDS, java.util.concurrent.TimeUnit.SECONDS);
                    boolean bad = verifierReportsFailure(verdictText);
                    failed |= bad;
                    body.append("\n**Verifier:** ").append(bad ? "FAIL" : "PASS").append('\n');
                    body.append(truncate(verdictText, 1200)).append('\n');
                    if (bad) findings.append("Verifier sub-agent report:\n").append(truncate(verdictText, 3000)).append('\n');
                } catch (java.util.concurrent.TimeoutException te) {
                    body.append("\n**Verifier:** still running after ").append(VERIFIER_TIMEOUT_SECONDS)
                            .append("s; open the **Agents** drawer for its report.\n");
                }
            } catch (Exception ex) {
                body.append("\n**Verifier:** skipped (").append(ex.getMessage()).append(")\n");
            }
        }
        String header = failed ? "**Auto-Verification: FAIL**" : "**Auto-Verification: PASS**";
        String report = body.isEmpty() ? "" : header + "\n" + body.toString().trim();
        return new VerificationOutcome(report, failed, findings.toString().trim());
    }

    /** True when the verifier's final verdict says FAIL. The word must appear in capitals. */
    public static boolean verifierReportsFailure(String text) {
        return text != null && java.util.regex.Pattern.compile("\\bFAIL\\b").matcher(text).find();
    }

    /** Appends the changed objects and the current plan to a sub-agent task (the sub-agent starts with no parent history). */
    public static Map<String, Object> withParentContext(Map<String, Object> args, java.util.Set<String> changedUris, PlanState planState) {
        Map<String, Object> copy = new java.util.HashMap<>(args == null ? Map.of() : args);
        Object task = copy.get("task");
        copy.put("task", (task == null ? "" : String.valueOf(task)) + "\n\n" + buildParentContext(changedUris, planState));
        return copy;
    }

    public static String buildParentContext(java.util.Set<String> changedUris, PlanState planState) {
        StringBuilder sb = new StringBuilder("[Parent context from the main agent]\n");
        if (changedUris == null || changedUris.isEmpty()) {
            sb.append("Objects changed in this turn: none.\n");
        } else {
            sb.append("Objects changed in this turn: ").append(String.join(", ", changedUris)).append('\n');
        }
        if (planState != null && !planState.isEmpty()) {
            sb.append("Current plan:\n").append(planState.render()).append('\n');
        }
        return sb.toString().trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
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
        // Only bare greetings skip tools. Every other turn gets the tools, because keyword gating
        // let the model answer questions about SAP objects from memory.
        if (p.matches("^(hi|hello|hey|yo|ping|test|ok|okay|thanks|thank you|good morning|good evening)[!.?\\s]*$")) {
            return false;
        }
        return sapSystemConfigured;
    }

    /**
     * Refusal checks applied before a tool call runs. Returns the message to send back to the model,
     * or null when the call may proceed.
     * <ul>
     *   <li>The tool must be one that was offered in this turn (no invented tool names).</li>
     *   <li>Modify/Patch calls need the object to have been read, or created, in this session.</li>
     * </ul>
     */
    private String guardToolCall(String rawName, String toolName, Map<String, Object> args, List<McpTool> offered) {
        boolean isOffered = false;
        for (McpTool t : offered) {
            if (t.name().equals(rawName)) {
                isOffered = true;
                break;
            }
        }
        if (!isOffered) {
            return "ERROR: '" + rawName + "' is not an available tool in this turn. Use only tools from the provided tool list.";
        }
        String key = objectKey(args);
        if (key == null) return null;
        if (toolName.startsWith("Get") || toolName.startsWith("Create")) {
            knownObjects.add(key);
            return null;
        }
        if (toolName.startsWith("Modify") || toolName.startsWith("Patch") || toolName.startsWith("SmartModify")) {
            if (!knownObjects.contains(key)) {
                return "BLOCKED: '" + toolName + "' refused because `" + key.toUpperCase(java.util.Locale.ROOT)
                        + "` has not been read in this session. Read it first with the matching Get* tool, then make the edit using the exact current source.";
            }
        }
        return null;
    }

    /** Lower-case object name taken from the call arguments (the last segment for ADT URIs). */
    public static String objectKey(Map<String, Object> args) {
        if (args == null) return null;
        for (String k : new String[]{"object_uri", "class_name", "program_name", "include_name", "interface_name",
                "name", "table_name", "function_name", "fm_name", "object_name"}) {
            Object v = args.get(k);
            if (v instanceof String s && !s.isBlank()) {
                String t = s.trim();
                int q = t.indexOf('?');
                if (q >= 0) t = t.substring(0, q);
                int slash = t.lastIndexOf('/');
                if (slash >= 0) t = t.substring(slash + 1);
                return t.toLowerCase(java.util.Locale.ROOT);
            }
        }
        return null;
    }

    /**
     * The Messages API rejects a tool_use that has no matching tool_result, which happens after a cancel
     * or a crash mid-turn. Fill any such gap with a placeholder so the next request stays valid.
     */
    private void repairDanglingToolCalls() {
        for (int i = 0; i < history.size(); i++) {
            LlmMessage m = history.get(i);
            if (!"assistant".equals(m.role()) || m.toolCalls().isEmpty()) continue;
            java.util.Set<String> answered = new java.util.HashSet<>();
            int j = i + 1;
            while (j < history.size() && "tool".equals(history.get(j).role())) {
                answered.add(history.get(j).toolCallId());
                j++;
            }
            int insertAt = j;
            for (ToolCall tc : m.toolCalls()) {
                if (!answered.contains(tc.id())) {
                    history.add(insertAt++, LlmMessage.toolResult(tc.id(), tc.name(),
                            "CANCELLED: no result was recorded for this tool call (the run was interrupted)."));
                }
            }
            i = insertAt - 1;
        }
    }

    /**
     * Returns every tool offered to the model. The former keyword pruning hid tools the model needed,
     * after which it guessed names and results. Kept as a pass-through for callers and tests.
     */
    public static List<McpTool> selectRelevantTools(String prompt, String roleHint, List<McpTool> all) {
        return all == null ? List.of() : List.copyOf(all);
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
        // Use the configured timeout for every model. A 15s cap timed out normal ABAP answers,
        // which then failed over to weaker models.
        int autoTimeout = effectiveConfig.effectiveTimeoutSeconds();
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
