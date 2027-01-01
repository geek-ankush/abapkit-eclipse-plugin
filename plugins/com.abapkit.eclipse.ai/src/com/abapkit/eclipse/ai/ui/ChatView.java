package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient.LlmMessage;
import com.abapkit.core.ChatHistoryStore;
import com.abapkit.core.ChatHistoryStore.SessionRecord;
import com.abapkit.core.ChatHistoryStore.StoredMessage;
import com.abapkit.core.CheckpointStore;
import com.abapkit.core.ContextReferenceResolver;
import com.abapkit.core.CustomizationsManager;
import com.abapkit.core.Json;
import com.abapkit.core.LlmConfig;
import com.abapkit.core.LocalWorkspaceTools;
import com.abapkit.core.McpFeatureCatalog;
import com.abapkit.core.McpStdioClient;
import com.abapkit.core.MemoryStore;
import com.abapkit.core.ModelCatalogService;
import com.abapkit.core.ModelCatalogService.DetectedProvider;
import com.abapkit.core.ModelCatalogService.ModelInfo;
import com.abapkit.core.PermissionPolicy.ChatMode;
import com.abapkit.core.PermissionPolicy.UserResponse;
import com.abapkit.core.ProjectRulesLoader;
import com.abapkit.core.SapConnectionConfig;
import com.abapkit.core.SapLogonGuard;
import com.abapkit.core.SapSystemProfile;
import com.abapkit.core.SystemSafetyPolicy;
import com.abapkit.core.WorkflowSvgRenderer;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import com.abapkit.eclipse.ai.preferences.PreferenceConstants;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.eclipse.core.filesystem.EFS;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.preference.PreferenceDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.browser.BrowserFunction;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.DND;
import org.eclipse.swt.dnd.DropTarget;
import org.eclipse.swt.dnd.DropTargetAdapter;
import org.eclipse.swt.dnd.DropTargetEvent;
import org.eclipse.swt.dnd.FileTransfer;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.ui.dialogs.PreferencesUtil;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.part.ViewPart;

/**
 * VS Code Copilot-grade Chat Sidebar for AbapKit AI rendered inside an embedded
 * Edge WebView2 (SWT Browser) — eliminating Eclipse E4 dark-theme CSS artifacts
 * while keeping all backend logic in zero-dependency Java 21 (com.abapkit.core).
 */
public class ChatView extends ViewPart {
    public static final String ID = "com.abapkit.eclipse.ai.ui.ChatView";
    private static final int MAX_CONTEXT_FILE_BYTES = 120_000;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("h:mm a");
    private static final DateTimeFormatter HIST_FMT = DateTimeFormatter.ofPattern("dd MMM HH:mm").withZone(ZoneId.systemDefault());

    private record ContextAttachment(String label, String content) {}

    private Browser browser;
    private BrowserFunction bridgeFn;
    private boolean pageReady = false;
    private boolean lightTheme = false;
    private final Deque<Map<String, Object>> pendingOutbound = new ArrayDeque<>();

    private final Deque<String> promptQueue = new ArrayDeque<>();
    private final CheckpointStore checkpointStore = new CheckpointStore();
    private final SystemSafetyPolicy safetyPolicy = new SystemSafetyPolicy();
    private final ChatHistoryStore historyStore = new ChatHistoryStore();
    private final MemoryStore memoryStore = new MemoryStore();
    private final List<ContextAttachment> attachments = new ArrayList<>();
    private final List<StoredMessage> currentSessionMessages = new ArrayList<>();
    private final Map<String, CompletableFuture<UserResponse>> pendingApprovals = new ConcurrentHashMap<>();
    private final Map<String, CompletableFuture<Map<String, String>>> pendingQuestions = new ConcurrentHashMap<>();

    private List<ModelInfo> cachedModels = new ArrayList<>();
    private List<SapSystemProfile> sapProfiles = new ArrayList<>();
    private List<CustomizationsManager.AgentDefinition> studioAgents = new ArrayList<>();
    private String currentSessionId = "sess-" + System.currentTimeMillis();
    private String lastUserPrompt = "";
    private volatile boolean busyState = false;
    private long lastStreamFlushMs = 0L;
    private final StringBuilder streamBuf = new StringBuilder();
    private Runnable changeListener;
    private String lastSapBadgeText = "Off";
    private String lastSapBadgeColor = "muted";

    @Override
    public void createPartControl(Composite parent) {
        RGB base = parent.getBackground().getRGB();
        int luma = (base.red * 299 + base.green * 587 + base.blue * 114) / 1000;
        lightTheme = luma >= 140 && !Display.isSystemDarkTheme();

        parent.setLayout(new FillLayout());
        try {
            browser = new Browser(parent, SWT.EDGE);
        } catch (Throwable noEdge) {
            try {
                browser = new Browser(parent, SWT.NONE);
            } catch (Throwable noBrowser) {
                PluginLog.error("SWT Browser unavailable for ChatView", noBrowser);
                Label err = new Label(parent, SWT.WRAP);
                err.setText("Embedded WebView2 browser unavailable.\nInstall Microsoft Edge WebView2 Runtime and restart Eclipse.");
                return;
            }
        }

        bridgeFn = new BrowserFunction(browser, "abapkitSend") {
            @Override
            public Object function(Object[] args) {
                if (args != null && args.length >= 1) {
                    String action = String.valueOf(args[0]);
                    String payload = args.length >= 2 && args[1] != null ? String.valueOf(args[1]) : "{}";
                    Display.getDefault().asyncExec(() -> handleWebAction(action, payload));
                }
                return null;
            }
        };

        installDropTarget(browser);
        Activator.getDefault().setDefaultApprovalHandler(this::requestUserApproval);
        Activator.getDefault().setDefaultChatMode(ChatMode.EDIT_CONFIRM);

        changeListener = () -> sendStatePatch(mapOf("pendingChanges",
                Activator.getDefault().getOrCreateOrchestrator().getChangeManager().pendingCount()));
        Activator.getDefault().getOrCreateOrchestrator().getChangeManager().addListener(changeListener);

        browser.setText(loadHtmlTemplate());
        parent.addDisposeListener(e -> onDispose());
    }

    private String loadHtmlTemplate() {
        try (InputStream is = ChatView.class.getResourceAsStream("chat.html")) {
            if (is != null) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        } catch (Exception ex) {
            PluginLog.error("Failed to load chat.html", ex);
        }
        return "<html><body style='background:#181818;color:#fff;font-family:sans-serif;padding:20px'>Failed to load chat.html resource.</body></html>";
    }

    private void onDispose() {
        if (changeListener != null) {
            Activator.getDefault().getOrCreateOrchestrator().getChangeManager().removeListener(changeListener);
            changeListener = null;
        }
        for (var cf : pendingApprovals.values()) cf.complete(UserResponse.DENY);
        pendingApprovals.clear();
        for (var cf : pendingQuestions.values()) cf.complete(Map.of());
        pendingQuestions.clear();
        if (bridgeFn != null && !bridgeFn.isDisposed()) bridgeFn.dispose();
    }

    // --- Outbound bridge (Java -> WebView2) ---

    private void emit(Map<String, Object> msg) {
        if (Display.getDefault().isDisposed()) return;
        Display.getDefault().asyncExec(() -> {
            if (browser == null || browser.isDisposed()) return;
            if (!pageReady) {
                pendingOutbound.addLast(msg);
                return;
            }
            try {
                browser.execute("window.abapkitReceive && window.abapkitReceive(" + Json.stringify(msg) + ");");
            } catch (Exception ex) {
                PluginLog.warn("WebView emit failed", ex);
            }
        });
    }

    private void sendStatePatch(Map<String, Object> fields) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("type", "state");
        m.putAll(fields);
        emit(m);
    }

    private void sendInitState() {
        reloadLocalCatalogs();
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        boolean hasKey = Activator.getDefault().hasApiKey();
        AgentOrchestrator orch = Activator.getDefault().getOrCreateOrchestrator();
        var studio = CustomizationsManager.loadWorkspace(workspaceRootPath());

        Map<String, Object> init = new LinkedHashMap<>();
        init.put("type", "init");
        init.put("lightTheme", lightTheme);
        init.put("sessionId", currentSessionId);
        init.put("mode", orch.getChatMode().name());
        init.put("hasKey", hasKey);
        init.put("hasSavedKey", Activator.getDefault().hasSavedDefaultKey());
        init.put("providerLabel", hasKey ? cfg.provider().name().replace("_COMPATIBLE", "") : "No key");
        init.put("models", modelListPayload());
        init.put("autoModel", cfg.autoModel());
        init.put("selectedModel", cfg.model());
        init.put("sapSystems", sapListPayload());
        init.put("activeSapId", Activator.getDefault().getActiveSapSystemId());
        init.put("agents", agentListPayload());
        init.put("activeAgentId", orch.getActiveAgent() == null ? "" : orch.getActiveAgent().id());
        init.put("skillCount", studio.skills().size());
        init.put("autocomplete", autocompletePayload(studio));
        emit(init);

        sendStatePatch(mapOf(
                "pendingChanges", orch.getChangeManager().pendingCount(),
                "queueCount", promptQueue.size(),
                "sapBadge", mapOf("text", lastSapBadgeText, "color", lastSapBadgeColor)
        ));
        updateTokenBadge();
        probeActiveSapConnection();
        if (hasKey && ModelCatalogService.getCachedModels(cfg.provider(), cfg.effectiveBaseUrl()).isEmpty()) {
            fetchLiveModels(false);
        }
    }

    // --- Inbound actions (WebView2 -> Java) ---

    private void handleWebAction(String action, String jsonPayload) {
        Map<String, Object> data;
        try {
            data = jsonPayload == null || jsonPayload.isBlank() ? Map.of() : Json.parseObject(jsonPayload);
        } catch (Exception ex) {
            data = Map.of();
        }
        switch (action) {
            case "ready" -> {
                pageReady = true;
                sendInitState();
                while (!pendingOutbound.isEmpty()) emit(pendingOutbound.pollFirst());
            }
            case "send" -> sendPrompt(str(data, "text"));
            case "stop" -> stopCurrentRun();
            case "newChat" -> resetConversation();
            case "retry" -> retryLastPrompt();
            case "continue" -> continueConversation();
            case "executePlan" -> {
                String title = str(data, "title");
                Activator.getDefault().setDefaultChatMode(ChatMode.AGENT_AUTO);
                Activator.getDefault().getOrCreateOrchestrator().setChatMode(ChatMode.AGENT_AUTO);
                sendStatePatch(mapOf("mode", ChatMode.AGENT_AUTO.name()));
                sendActualPrompt("Execute the approved plan \"" + title + "\" step by step, verifying syntax and activating each object.");
            }
            case "setMode" -> {
                try {
                    ChatMode m = ChatMode.valueOf(str(data, "mode"));
                    Activator.getDefault().setDefaultChatMode(m);
                    Activator.getDefault().getOrCreateOrchestrator().setChatMode(m);
                    toast("Mode: " + m.label());
                } catch (Exception ignored) {}
            }
            case "setModel" -> {
                String m = str(data, "model");
                IPreferenceStore store = Activator.getDefault().getPreferenceStore();
                if ("__auto__".equals(m)) {
                    store.setValue(PreferenceConstants.LLM_AUTO_MODEL, true);
                    sendStatePatch(mapOf("autoModel", true));
                    toast("Model: Auto (smart routing)");
                } else {
                    store.setValue(PreferenceConstants.LLM_AUTO_MODEL, false);
                    store.setValue(PreferenceConstants.LLM_MODEL, m);
                    sendStatePatch(mapOf("autoModel", false, "selectedModel", m));
                    toast("Model pinned: " + m);
                }
            }
            case "refreshModels" -> fetchLiveModels(true);
            case "saveKey" -> applyInlineKey(str(data, "key"), Boolean.TRUE.equals(data.get("saveDefault")));
            case "clearKey" -> clearInlineKey();
            case "setSap" -> {
                String id = str(data, "id");
                Activator.getDefault().setActiveSapSystemId(id);
                sendStatePatch(mapOf("activeSapId", id));
                probeActiveSapConnection();
                toast("Switched SAP system");
            }
            case "setAgent" -> applyActiveAgent(str(data, "id"));
            case "pickFile" -> pickContextFile();
            case "attachEditor" -> attachActiveEditor();
            case "removeAttachment" -> {
                int idx = data.get("index") instanceof Number n ? n.intValue() : -1;
                if (idx >= 0 && idx < attachments.size()) {
                    attachments.remove(idx);
                    syncAttachments();
                }
            }
            case "copy" -> {
                Clipboard cb = new Clipboard(Display.getDefault());
                cb.setContents(new Object[]{str(data, "text")}, new Transfer[]{TextTransfer.getInstance()});
                cb.dispose();
            }
            case "applyCode" -> {
                String st = EditorBridge.applyToActiveEditor(getSite().getShell(), str(data, "code"), true);
                toast(st);
            }
            case "applyAll" -> {
                List<String> blocks = EditorBridge.extractCodeBlocks(str(data, "text"));
                if (!blocks.isEmpty()) {
                    String st = EditorBridge.applyToActiveEditor(getSite().getShell(), String.join("\n\n", blocks), true);
                    toast(st);
                }
            }
            case "approval" -> {
                CompletableFuture<UserResponse> cf = pendingApprovals.remove(str(data, "id"));
                if (cf != null && !cf.isDone()) {
                    try { cf.complete(UserResponse.valueOf(str(data, "choice"))); }
                    catch (Exception ex) { cf.complete(UserResponse.DENY); }
                }
            }
            case "questionAnswers" -> {
                CompletableFuture<Map<String, String>> cf = pendingQuestions.remove(str(data, "id"));
                if (cf != null && !cf.isDone()) {
                    Map<String, String> ans = new LinkedHashMap<>();
                    if (data.get("answers") instanceof Map<?, ?> m) {
                        for (var e : m.entrySet()) ans.put(String.valueOf(e.getKey()), String.valueOf(e.getValue()));
                    }
                    cf.complete(ans);
                }
            }
            case "openHistory" -> emit(mapOf("type", "openHistory", "sessions", historyPayload()));
            case "restoreSession" -> restoreSessionById(str(data, "id"));
            case "deleteSession" -> historyStore.delete(str(data, "id"));
            case "clearSessions" -> { historyStore.deleteAll(); toast("Cleared all saved sessions"); }
            case "exportSession" -> {
                String id = str(data, "id");
                for (SessionRecord r : historyStore.listRecent(50)) {
                    if (r.id().equals(id)) { exportSessionMarkdown(r); break; }
                }
            }
            case "openAgents" -> emit(mapOf("type", "openAgents", "text",
                    Activator.getDefault().getOrCreateSubAgentManager().summaryText()));
            case "openPrefs" -> openPreferences(str(data, "page"));
            case "openView" -> openEclipseView(str(data, "id"));
            case "applyAllChanges" -> {
                try {
                    int n = Activator.getDefault().getOrCreateOrchestrator().getChangeManager().applyAll();
                    toast("Kept " + n + " file change(s)");
                } catch (Exception ex) {
                    toast("Apply failed: " + ex.getMessage());
                }
            }
            case "discardAllChanges" -> {
                Activator.getDefault().getOrCreateOrchestrator().getChangeManager().discardAll();
                toast("Discarded pending changes");
            }
            default -> {}
        }
    }

    // --- Public API (called by StudioView, InlineChatHandler, ExplainCodeHandler) ---

    public void sendPrompt(String rawPrompt) {
        if (rawPrompt != null && handleSlashCommand(rawPrompt)) return;
        sendActualPrompt(rawPrompt == null ? "" : rawPrompt);
    }

    @Override
    public void setFocus() {
        if (browser != null && !browser.isDisposed()) {
            browser.setFocus();
            emit(mapOf("type", "focus"));
        }
    }

    // --- Chat execution ---

    private void sendActualPrompt(String rawPrompt) {
        if (!Activator.getDefault().hasApiKey()) {
            emit(mapOf("type", "openKey"));
            toast("Add an API key to start chatting");
            return;
        }
        if (busyState) {
            Activator.getDefault().getOrCreateOrchestrator().steer(rawPrompt);
            emit(mapOf("type", "user", "text", "↳ [Steer] " + rawPrompt, "time", LocalTime.now().format(TIME_FMT)));
            toast("Steering injected into active run");
            return;
        }
        lastUserPrompt = rawPrompt;

        StringBuilder fullPrompt = new StringBuilder();
        if (!attachments.isEmpty()) {
            fullPrompt.append("Attached context:\n");
            for (ContextAttachment a : attachments) {
                fullPrompt.append("\n--- ").append(a.label()).append(" ---\n").append(a.content()).append("\n");
                if (a.label().contains("[SAP ADT]")) {
                    fullPrompt.append("[Routing hint: this is a live SAP ADT object; prefer PatchClassSource / SmartModifyClass / BuildAndVerify when editing, subject to user permission.]\n");
                } else if (a.label().contains("[Local File]")) {
                    fullPrompt.append("[Routing hint: this is a local workspace file; output clean code blocks so the user can Apply via EditorBridge with diff preview.]\n");
                }
            }
            fullPrompt.append("\nUser request:\n");
            attachments.clear();
            syncAttachments();
        }
        fullPrompt.append(rawPrompt);

        String displayUserText = rawPrompt.isEmpty() ? "(Attached context)" : rawPrompt;
        currentSessionMessages.add(new StoredMessage("user", displayUserText, ""));
        emit(mapOf("type", "user", "text", displayUserText, "time", LocalTime.now().format(TIME_FMT)));
        setBusy(true, "Thinking…");

        LlmConfig llmCfg = Activator.getDefault().loadLlmConfig();
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();
        AgentOrchestrator orchestrator = Activator.getDefault().getOrCreateOrchestrator();
        orchestrator.setMemoryStore(memoryStore);
        orchestrator.setCheckpointStore(checkpointStore);
        orchestrator.setWorkspaceRoot(workspaceRootPath());
        orchestrator.setAtcDefaultVariant(store.getString(PreferenceConstants.ATC_DEFAULT_VARIANT));
        orchestrator.setAtcAutoCheck(store.getBoolean(PreferenceConstants.ATC_AUTO_CHECK));
        orchestrator.setCleanCoreEnabled(store.getBoolean(PreferenceConstants.CLEAN_CORE_ENABLED));
        orchestrator.setApprovalHandler(this::requestUserApproval);
        orchestrator.setOnTodosUpdate(items -> emit(mapOf("type", "todos", "items", items)));
        orchestrator.setOnPlanCreated(plan -> emit(mapOf("type", "plan", "plan", plan)));
        orchestrator.setOnWorkflowDiagram(spec -> Display.getDefault().asyncExec(() ->
                new WorkflowSvgDialog(getSite().getShell(), spec).open()));
        orchestrator.setOnSwitchMode(m -> {
            for (ChatMode cm : ChatMode.values()) {
                if (cm.label().equalsIgnoreCase(m) || cm.name().equalsIgnoreCase(m)) {
                    orchestrator.setChatMode(cm);
                    Activator.getDefault().setDefaultChatMode(cm);
                    sendStatePatch(mapOf("mode", cm.name()));
                    break;
                }
            }
        });
        orchestrator.setOnAskQuestions(this::requestQuestions);

        var parsedPrompt = ContextReferenceResolver.parse(rawPrompt);
        orchestrator.setActiveParticipant(parsedPrompt.participant());
        var studioSnap = CustomizationsManager.loadWorkspace(workspaceRootPath());
        EditorBridge.ActiveEditorInfo edCtx = parsedPrompt.references().isEmpty() ? null : EditorBridge.inspectActiveEditor();
        String gitDiffForRef = "";
        if (parsedPrompt.references().stream().anyMatch(r -> "changes".equals(r.kind())) && workspaceRootPath() != null) {
            try { gitDiffForRef = LocalWorkspaceTools.gitStatus(workspaceRootPath(), Map.of("include_diff", true)); } catch (Exception ignored) {}
        }
        var refBlocks = ContextReferenceResolver.resolveBlocks(
                parsedPrompt, workspaceRootPath(), studioSnap,
                edCtx == null ? "" : edCtx.content(), edCtx == null ? "" : edCtx.content(), "", gitDiffForRef);
        if (!refBlocks.isEmpty()) {
            fullPrompt.insert(0, String.join("\n\n", refBlocks) + "\n\n");
            emit(mapOf("type", "step", "text", "Resolved " + refBlocks.size() + " #reference(s)"));
        }

        ChatMode selectedMode = orchestrator.getChatMode();
        SapSystemProfile activeSys = Activator.getDefault().getActiveSapSystem();
        ChatMode safeMode = safetyPolicy.clampMode(activeSys, selectedMode);
        if (safeMode != selectedMode) {
            orchestrator.setChatMode(safeMode);
            Activator.getDefault().setDefaultChatMode(safeMode);
            sendStatePatch(mapOf("mode", safeMode.name()));
            emit(mapOf("type", "step", "text", "Safety lock (" + SystemSafetyPolicy.inferTier(activeSys) + "): clamped mode to " + safeMode.label()));
        }
        orchestrator.setSapSystemConfigured(activeSys != null);
        String finalPrompt = fullPrompt.toString();
        long startedMs = System.currentTimeMillis();
        String cpBefore = checkpointStore.listRecent(1).toString();
        streamBuf.setLength(0);
        lastStreamFlushMs = 0L;

        Job job = new Job("AbapKit AI") {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    String answer = orchestrator.ask(
                            llmCfg,
                            finalPrompt,
                            msg -> {
                                emit(mapOf("type", "status", "text", msg));
                                if (msg.startsWith("Auto ->") || msg.startsWith("✗ ") || msg.startsWith("Tools: ")
                                        || msg.startsWith("Calling tool:") || msg.startsWith("Approved:")
                                        || msg.startsWith("Denied") || msg.startsWith("Blocked")
                                        || msg.startsWith("[agent-")) {
                                    emit(mapOf("type", "step", "text", msg));
                                }
                            },
                            delta -> {
                                synchronized (streamBuf) {
                                    streamBuf.append(delta);
                                    long now = System.currentTimeMillis();
                                    if (now - lastStreamFlushMs > 60 || delta.contains("\n")) {
                                        lastStreamFlushMs = now;
                                        String chunk = streamBuf.toString();
                                        streamBuf.setLength(0);
                                        emit(mapOf("type", "stream", "delta", chunk));
                                    }
                                }
                            }
                    );
                    long elapsedMs = System.currentTimeMillis() - startedMs;
                    String secs = String.format("%.1fs", elapsedMs / 1000.0);
                    var decision = orchestrator.getLastRoutingDecision();
                    String header = decision != null ? decision.modelId() + " · " + secs : secs;

                    synchronized (streamBuf) { streamBuf.setLength(0); }
                    emit(mapOf("type", "clearStream"));
                    emit(mapOf("type", "finishSteps", "summary", "Completed in " + secs));
                    currentSessionMessages.add(new StoredMessage("assistant", answer, header));
                    persistCurrentSession();

                    List<String> blocks = EditorBridge.extractCodeBlocks(answer);
                    boolean showContinue = answer != null && (answer.contains("(Cancelled by user)")
                            || answer.contains("(Stopped after reaching max tool steps"));
                    Map<String, Object> asst = new LinkedHashMap<>();
                    asst.put("type", "assistant");
                    asst.put("header", header);
                    asst.put("text", answer == null ? "" : answer);
                    asst.put("isError", false);
                    asst.put("codeCount", blocks.size());
                    asst.put("showContinue", showContinue);
                    emit(asst);

                    if (!checkpointStore.listRecent(1).toString().equals(cpBefore)) {
                        emit(mapOf("type", "checkpoint", "label", "Restore Checkpoint"));
                    }

                    if (orchestrator.getChatMode() == ChatMode.AGENT_AUTO && !blocks.isEmpty()) {
                        Display.getDefault().asyncExec(() -> {
                            EditorBridge.ActiveEditorInfo ed = EditorBridge.inspectActiveEditor();
                            if (ed != null && ed.origin() == EditorBridge.EditorOrigin.LOCAL_FILE && ed.content().trim().isEmpty()) {
                                String st = EditorBridge.applyToActiveEditor(getSite().getShell(), String.join("\n\n", blocks), false);
                                toast(st);
                            }
                        });
                    }
                    setBusy(false, "Ready");
                    updateTokenBadge();
                    drainNextQueuedPrompt();
                } catch (Exception ex) {
                    String errMsg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                    PluginLog.error("AbapKit AI chat request failed", ex);
                    emit(mapOf("type", "clearStream"));
                    emit(mapOf("type", "finishSteps", "summary", "Failed"));
                    emit(mapOf("type", "assistant", "header", "Error", "text", errMsg, "isError", true, "showContinue", true));
                    setBusy(false, "Error");
                    drainNextQueuedPrompt();
                }
                return Status.OK_STATUS;
            }
        };
        job.setUser(false);
        job.schedule();
    }

    private UserResponse requestUserApproval(String toolName, Map<String, Object> arguments, boolean destructive) {
        String id = UUID.randomUUID().toString();
        CompletableFuture<UserResponse> cf = new CompletableFuture<>();
        pendingApprovals.put(id, cf);
        String expectedPkg = Activator.getDefault().getOrCreateOrchestrator().getExpectedPackage();
        String inlineDiff = buildInlineSapDiff(toolName, arguments);
        String summary = Activator.getDefault().getOrCreateOrchestrator().getPermissionPolicy()
                .formatPermissionSummary(toolName, arguments, expectedPkg, inlineDiff);
        emit(mapOf("type", "approval", "id", id, "toolName", toolName, "destructive", destructive, "summary", summary));
        try {
            return cf.get();
        } catch (Exception ex) {
            return UserResponse.DENY;
        } finally {
            pendingApprovals.remove(id);
        }
    }

    private Map<String, String> requestQuestions(List<Map<String, Object>> qs) {
        String id = UUID.randomUUID().toString();
        CompletableFuture<Map<String, String>> cf = new CompletableFuture<>();
        pendingQuestions.put(id, cf);
        emit(mapOf("type", "questions", "id", id, "questions", qs));
        try {
            return cf.get();
        } catch (Exception ex) {
            return Map.of();
        } finally {
            pendingQuestions.remove(id);
        }
    }

    private void stopCurrentRun() {
        for (var cf : pendingApprovals.values()) cf.complete(UserResponse.DENY);
        pendingApprovals.clear();
        for (var cf : pendingQuestions.values()) cf.complete(Map.of());
        pendingQuestions.clear();
        Activator.getDefault().getOrCreateOrchestrator().cancel();
        setBusy(false, "Stopped");
    }

    private void continueConversation() {
        if (busyState) { toast("Agent is still running"); return; }
        sendActualPrompt("Continue from where you stopped and complete all remaining steps, activation, checks, and verification.");
    }

    private void retryLastPrompt() {
        if (busyState) { toast("Agent is still running"); return; }
        if (lastUserPrompt == null || lastUserPrompt.isBlank()) { toast("No previous prompt to retry"); return; }
        sendPrompt(lastUserPrompt);
    }

    private void drainNextQueuedPrompt() {
        String next = promptQueue.pollFirst();
        sendStatePatch(mapOf("queueCount", promptQueue.size()));
        if (next != null && !next.isBlank()) {
            Display.getDefault().asyncExec(() -> sendPrompt(next));
        }
    }

    // --- Slash commands ---

    private boolean handleSlashCommand(String raw) {
        String trimmed = raw.trim();
        if (!trimmed.startsWith("/")) return false;
        String[] parts = trimmed.split("\\s+", 2);
        String cmd = parts[0].toLowerCase();
        String rest = parts.length > 1 ? parts[1].trim() : "";

        switch (cmd) {
            case "/help" -> {
                var customCmds = ProjectRulesLoader.loadCustomCommands(workspaceRootPath());
                String customNote = customCmds.isEmpty() ? "" : "\nCustom commands: /" + String.join(", /", customCmds.keySet());
                info("Slash Commands, #References & @Participants",
                        "- `/plan <task>` — read-only planning with clarifying questions\n"
                                + "- `/problems` — inspect Eclipse Problems markers\n"
                                + "- `/changes` — review git & staged Agent Changes\n"
                                + "- `/commit` — generate Conventional Commit message\n"
                                + "- `/visualize` — render SVG workflow diagram\n"
                                + "- `/diagnostics` — redacted Session Diagnostic Report\n"
                                + "- `/export` — export current session as Markdown\n"
                                + "- `/continue` / `/retry` / `/queue <prompt>` / `/compact` / `/stats`\n"
                                + "- `/checkpoints` / `/undo [id]` / `/pkg <PKG>` / `/tr <TR>`\n"
                                + "- `/remember <rule>` / `/memory` / `/forget` / `/reload` / `/clear`\n"
                                + "- `/explain` / `/fix` / `/review` / `/doc [obj]` / `/test <ZCL_*>`\n"
                                + "- `/atc <obj>` / `/dump` / `/debug [obj]` / `/whereused <ZOBJ>` / `/verify`\n"
                                + "- `/graph <obj>` / `/name <obj>` / `/inactive` / `/traces` / `/lint [Cloud|Standard]`\n"
                                + "- `/note <num>` / `/help-sap <query>` / `/config-status` / `/gui-status` / `/mcp-tools [cat]`\n"
                                + "\n`#refs`: `#editor` `#selection` `#problems` `#changes` `#file:<path>` `#skill:<name>` `#knowledge:<name>` `#fetch:<url>`\n"
                                + "`@participants`: `@workspace` `@sap` `@abap` `@terminal` `@eclipse` `@agent`"
                                + customNote);
                return true;
            }
            case "/mcp-tools" -> { info("ABAPKIT MCP Tool Catalog", McpFeatureCatalog.formatOverview(rest)); return true; }
            case "/graph" -> {
                sendActualPrompt("Call TraceObjectRelationships on " + (rest.isEmpty() ? "the active/recent RAP or CDS object" : rest)
                        + " (include_where_used=false) and summarize the full SRVB -> SRVD -> DDLS -> BDEF -> CLAS -> TABL stack.");
                return true;
            }
            case "/name" -> {
                sendActualPrompt("Check naming conventions using CheckNamingConvention and (if applicable) ValidateObjectName for: "
                        + (rest.isEmpty() ? "the planned object names in #selection" : rest));
                return true;
            }
            case "/inactive" -> {
                sendActualPrompt("Run GetInactiveObjects (user_only=true). If any objects are inactive, run CleanupInactiveObjects(action='syntax_check', user_only=true) and report errors clearly.");
                return true;
            }
            case "/traces" -> {
                sendActualPrompt("Run ListPerformanceTraces, GetSt05TraceState, ListMemorySnapshots, GetCrossTraces, and GetSqlmData"
                        + (rest.isEmpty() ? "" : " (focus: " + rest + ")") + " and summarize key performance findings.");
                return true;
            }
            case "/lint" -> {
                String ver = rest.equalsIgnoreCase("Standard") ? "Standard" : "Cloud";
                sendActualPrompt("#selection Run AbapLint (version='" + ver + "') on this ABAP code and summarize findings with fixes.");
                return true;
            }
            case "/note" -> {
                sendActualPrompt("Call " + (rest.contains(",") || rest.contains(" ") ? "SapNoteBatchLookup" : "SapNotePreview")
                        + " for SAP Note(s): " + (rest.isEmpty() ? "(ask user for Note number)" : rest) + " and list status, URL, and prerequisite notes.");
                return true;
            }
            case "/help-sap" -> { sendActualPrompt("Use SapHelpSearch and AbapFeatureMatrix to answer: " + (rest.isEmpty() ? "#selection" : rest)); return true; }
            case "/config-status" -> { sendActualPrompt("Call ConfigGetPolicyStatus and ConfigVerifyAudit to report the Config Agent policy ceiling, allow-listed SID/client, halt status, and audit chain integrity."); return true; }
            case "/gui-status" -> { sendActualPrompt("Call GuiBridgeStatus and GuiListSessions to check whether the optional Windows SAP GUI Scripting bridge is online and connected."); return true; }
            case "/plan" -> {
                Activator.getDefault().setDefaultChatMode(ChatMode.PLAN);
                Activator.getDefault().getOrCreateOrchestrator().setChatMode(ChatMode.PLAN);
                sendStatePatch(mapOf("mode", ChatMode.PLAN.name()));
                sendActualPrompt("Plan this task thoroughly (use AskQuestions if ambiguous, then call update_plan / CreatePlan): "
                        + (rest.isEmpty() ? "Review workspace and propose improvements" : rest));
                return true;
            }
            case "/visualize" -> {
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                var spec = WorkflowSvgRenderer.fromTrace("AbapKit AI Execution Trace", o.getTelemetry().getTrace());
                Display.getDefault().asyncExec(() -> new WorkflowSvgDialog(getSite().getShell(), spec).open());
                return true;
            }
            case "/diagnostics" -> {
                try {
                    AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                    LlmConfig cfg = Activator.getDefault().loadLlmConfig();
                    String md = ChatHistoryStore.buildDiagnosticReport(
                            currentSessionId, "0.0.1", cfg.provider().name(), cfg.effectiveModel(),
                            o.getChatMode().label(), o.getAdvertisedTools().size(), o.getTelemetry(),
                            o.estimateContextTokens(), o.getTelemetry().getTrace(), o.getRecentErrors());
                    info("Session Diagnostic Report (Redacted)", md);
                } catch (Exception ex) {
                    emit(mapOf("type", "assistant", "header", "Error", "text", "Diagnostics failed: " + ex.getMessage(), "isError", true));
                }
                return true;
            }
            case "/export" -> {
                var rec = new SessionRecord(currentSessionId, currentSessionId, System.currentTimeMillis(),
                        Activator.getDefault().getOrCreateOrchestrator().getChatMode().label(), "", currentSessionMessages);
                exportSessionMarkdown(rec);
                return true;
            }
            case "/changes" -> { sendActualPrompt("#changes Review current git changes and pending edits for bugs, security, and Clean Core compliance. " + rest); return true; }
            case "/problems" -> { sendActualPrompt("#problems Inspect and fix current workspace/editor errors. " + rest); return true; }
            case "/commit" -> {
                try {
                    String diff = LocalWorkspaceTools.gitStatus(workspaceRootPath(), Map.of("include_diff", true));
                    sendActualPrompt("Write a concise Conventional Commit message for this diff:\n```diff\n" + diff + "\n```");
                } catch (Exception ex) {
                    emit(mapOf("type", "assistant", "header", "Error", "text", "Could not read git diff: " + ex.getMessage(), "isError", true));
                }
                return true;
            }
            case "/queue" -> {
                if (rest.isEmpty()) {
                    info("Prompt Queue", "Queued: " + promptQueue.size() + "\nUsage: `/queue <follow-up prompt>`");
                } else {
                    promptQueue.addLast(rest);
                    sendStatePatch(mapOf("queueCount", promptQueue.size()));
                    toast("Queued (" + promptQueue.size() + ")");
                }
                return true;
            }
            case "/continue" -> { continueConversation(); return true; }
            case "/retry" -> { retryLastPrompt(); return true; }
            case "/compact" -> {
                if (busyState) { toast("Wait for the current run to finish before compacting"); return true; }
                toast("Compacting conversation…");
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                LlmConfig cfg = Activator.getDefault().loadLlmConfig();
                new Thread(() -> {
                    String res = o.compactWithModel(cfg);
                    updateTokenBadge();
                    info("Context Compacted", res);
                }, "abapkit-compact").start();
                return true;
            }
            case "/stats" -> {
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                info("Session Telemetry", o.getTelemetry().formatSummary(o.estimateContextTokens()));
                return true;
            }
            case "/checkpoints" -> { info("SAP Edit Checkpoints", checkpointStore.formatList(15)); return true; }
            case "/undo" -> {
                toast("Restoring checkpoint…");
                new Thread(() -> {
                    try {
                        String res = checkpointStore.restore(rest, Activator.getDefault().getOrCreateMcpClient());
                        info("Checkpoint Rollback", res);
                    } catch (Exception ex) {
                        emit(mapOf("type", "assistant", "header", "Error", "text", "Rollback failed: " + ex.getMessage(), "isError", true));
                    }
                }, "abapkit-undo").start();
                return true;
            }
            case "/memory" -> {
                String rules = ProjectRulesLoader.loadRules(workspaceRootPath());
                info("Persistent Memory & ABAPKIT.md Rules", memoryStore.load().toReadableText() + (rules.isBlank() ? "" : "\n\n" + rules));
                return true;
            }
            case "/tr" -> {
                if (rest.isEmpty()) {
                    String cur = memoryStore.load().preferredTransport();
                    info("Target Transport Request", "Current: " + (cur.isBlank() ? "(none pinned)" : cur) + "\nUsage: `/tr A4HK900123`");
                } else {
                    try { var snap = memoryStore.setPreferredTransport(rest); info("Memory Updated", "Pinned transport: `" + snap.preferredTransport() + "`"); }
                    catch (Exception ex) { toast("Could not save TR: " + ex.getMessage()); }
                }
                return true;
            }
            case "/pkg" -> {
                if (rest.isEmpty()) {
                    String cur = memoryStore.load().preferredPackage();
                    info("Target Package", "Current: " + (cur.isBlank() ? "(none pinned)" : cur) + "\nUsage: `/pkg $TMP`");
                } else {
                    try { var snap = memoryStore.setPreferredPackage(rest); info("Memory Updated", "Pinned package: `" + snap.preferredPackage() + "`"); }
                    catch (Exception ex) { toast("Could not save package: " + ex.getMessage()); }
                }
                return true;
            }
            case "/remember" -> {
                if (rest.isEmpty()) { info("Remember", "Usage: `/remember Always use CL_SALV_TABLE for ALV reports`"); }
                else {
                    try { memoryStore.addNote(rest); info("Memory Updated", "Saved rule: " + rest); }
                    catch (Exception ex) { toast("Could not save memory: " + ex.getMessage()); }
                }
                return true;
            }
            case "/forget" -> {
                memoryStore.clear();
                Activator.getDefault().getOrCreateOrchestrator().resetSessionPackage();
                info("Memory Cleared", "Cleared saved memory rules and pinned package.");
                return true;
            }
            case "/dump" -> { sendActualPrompt("Run AnalyzeRuntimeError and GetDumpFullDetail to inspect the latest ST22 short dump, explain the exact root cause, and propose a Clean Core fix."); return true; }
            case "/debug" -> { sendActualPrompt("Run AnalyzeRuntimeError" + (rest.isEmpty() ? "" : " for " + rest) + ", check active breakpoints and recent ST22 dumps, and suggest exact fixes."); return true; }
            case "/test" -> { sendActualPrompt("Generate or update ABAP Unit tests (local testclasses include) for " + (rest.isEmpty() ? "the active/recent class" : rest) + ", activate, run RunUnitTests, and fix any failures."); return true; }
            case "/reload" -> {
                Activator.getDefault().resetMcpClient();
                info("MCP Hot-Reload", "Local MCP server process restarted cleanly.");
                probeActiveSapConnection();
                return true;
            }
            case "/agents" -> { emit(mapOf("type", "openAgents", "text", Activator.getDefault().getOrCreateSubAgentManager().summaryText())); return true; }
            case "/clear" -> { resetConversation(); return true; }
            case "/explain" -> { sendActualPrompt("Explain this ABAP code clearly, including side effects and SAP tables/APIs touched. " + rest); return true; }
            case "/fix" -> { sendActualPrompt("Find bugs or syntax issues in this ABAP code and provide a clean corrected version. " + rest); return true; }
            case "/review" -> { sendActualPrompt("Review this ABAP code for performance, Clean ABAP style, security, and exception handling. " + rest); return true; }
            case "/doc" -> {
                String target = rest.isEmpty() ? "the attached code or the active/recent object" : rest;
                sendActualPrompt("Document " + target + " with SAP standard '\"! ' ABAP doc comments (@parameter, @returning, @raising) without changing executable code. Ask before writing back.");
                return true;
            }
            case "/whereused" -> { sendActualPrompt("Search the SAP system for all references to " + (rest.isEmpty() ? "the custom Z* object" : rest) + " using WhereUsed and CodeSearch."); return true; }
            case "/atc" -> {
                String variant = Activator.getDefault().getPreferenceStore().getString(PreferenceConstants.ATC_DEFAULT_VARIANT);
                if (variant == null || variant.isBlank()) variant = "DEFAULT";
                sendActualPrompt("Run ATC check (RunAtcCheck with variant '" + variant + "') on " + (rest.isEmpty() ? "the active/recent object" : rest) + " and summarize findings.");
                return true;
            }
            case "/verify" -> { sendActualPrompt("Spawn a read-only verifier sub-agent using spawn_agent to verify: " + (rest.isEmpty() ? "syntax, active state, and references." : rest)); return true; }
            default -> {
                String key = cmd.startsWith("/") ? cmd.substring(1) : cmd;
                String tpl = ProjectRulesLoader.loadCustomCommands(workspaceRootPath()).get(key);
                if (tpl != null && !tpl.isBlank()) {
                    sendActualPrompt(rest.isEmpty() ? tpl : tpl + "\n\n" + rest);
                    return true;
                }
                return false;
            }
        }
    }

    // --- Helpers ---

    private void reloadLocalCatalogs() {
        sapProfiles = new ArrayList<>(Activator.getDefault().loadSapSystems());
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        cachedModels = Activator.getDefault().hasApiKey()
                ? new ArrayList<>(ModelCatalogService.getCachedModels(cfg.provider(), cfg.effectiveBaseUrl()))
                : new ArrayList<>();
        studioAgents = new ArrayList<>(CustomizationsManager.loadWorkspace(workspaceRootPath()).agents());
    }

    private void applyActiveAgent(String id) {
        AgentOrchestrator orch = Activator.getDefault().getOrCreateOrchestrator();
        if (id == null || id.isBlank()) {
            orch.setActiveAgent(null);
            sendStatePatch(mapOf("activeAgentId", ""));
            toast("Active agent: Default (AbapKit)");
            return;
        }
        for (var a : studioAgents) {
            if (a.id().equals(id)) {
                orch.setActiveAgent(a);
                for (ChatMode m : ChatMode.values()) {
                    if (m.label().equalsIgnoreCase(a.mode()) || m.name().equalsIgnoreCase(a.mode())) {
                        orch.setChatMode(m);
                        Activator.getDefault().setDefaultChatMode(m);
                        sendStatePatch(mapOf("mode", m.name()));
                        break;
                    }
                }
                sendStatePatch(mapOf("activeAgentId", a.id()));
                toast("Active agent: " + a.name());
                return;
            }
        }
    }

    private void applyInlineKey(String key, boolean saveDefault) {
        if (key == null || key.trim().isEmpty()) { toast("Please paste an API key first"); return; }
        key = key.trim();
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();
        DetectedProvider det = ModelCatalogService.detectFromApiKey(key);
        if (det != null) {
            store.setValue(PreferenceConstants.LLM_PROVIDER, det.provider().name());
            store.setValue(PreferenceConstants.LLM_BASE_URL, det.baseUrl());
            store.setValue(PreferenceConstants.LLM_MODEL, det.provider().defaultModel());
        }
        ModelCatalogService.clearCache();
        Activator.getDefault().saveApiKey(key, saveDefault);
        reloadLocalCatalogs();
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        sendStatePatch(mapOf("hasKey", true, "hasSavedKey", Activator.getDefault().hasSavedDefaultKey(),
                "providerLabel", cfg.provider().name().replace("_COMPATIBLE", ""), "models", modelListPayload()));
        fetchLiveModels(true);
    }

    private void clearInlineKey() {
        Activator.getDefault().clearSavedApiKey();
        cachedModels.clear();
        sendStatePatch(mapOf("hasKey", false, "hasSavedKey", false, "providerLabel", "No key", "models", List.of()));
        toast("API key cleared");
    }

    private void fetchLiveModels(boolean showErrors) {
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        if (!Activator.getDefault().hasApiKey()) return;
        if (showErrors) toast("Fetching live models…");
        Thread worker = new Thread(() -> {
            try {
                List<ModelInfo> models = Activator.getDefault().getModelCatalogService()
                        .fetchLiveModels(cfg.provider(), cfg.apiKey(), cfg.effectiveBaseUrl());
                Activator.getDefault().persistCachedModels(cfg.provider(), cfg.effectiveBaseUrl(), models);
                cachedModels = new ArrayList<>(models);
                sendStatePatch(mapOf("models", modelListPayload(), "autoModel", cfg.autoModel(), "selectedModel", cfg.model()));
                if (showErrors) toast("Loaded " + models.size() + " live model(s)");
            } catch (Exception ex) {
                if (showErrors) toast(ex.getMessage() == null ? "Could not fetch models" : ex.getMessage());
            }
        }, "abapkit-model-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private void probeActiveSapConnection() {
        SapSystemProfile active = Activator.getDefault().getActiveSapSystem();
        if (active == null || active.url() == null || active.url().isBlank()) {
            setSapBadge("No SAP", "muted");
            return;
        }
        SapConnectionConfig cfg = Activator.getDefault().loadSapConfig();
        boolean needsPwd = (cfg.sapPassword() == null || cfg.sapPassword().isEmpty()) && !"1".equals(cfg.sncMode());
        if (needsPwd) { setSapBadge(active.displayLabel() + " · Need pwd", "warn"); return; }
        if (SapLogonGuard.isPaused(cfg)) { setSapBadge(active.displayLabel() + " · Paused", "warn"); return; }
        setSapBadge(active.displayLabel() + " · Checking", "muted");
        Thread probe = new Thread(() -> {
            try (McpStdioClient client = new McpStdioClient(cfg, 12_000L)) {
                client.start();
                String res = client.callTool("SearchObject", Map.of("query", "T000", "maxResults", 1));
                String lower = res == null ? "" : res.toLowerCase();
                if (res == null || res.startsWith("ERROR:") || lower.contains("searchobject error:")
                        || lower.contains("certificate") || lower.contains("econnrefused") || lower.contains("etimedout")) {
                    if (SapLogonGuard.isPaused(cfg)) setSapBadge(active.displayLabel() + " · Paused", "warn");
                    else if (lower.contains("certificate") || lower.contains("self-signed")) setSapBadge(active.displayLabel() + " · TLS err", "err");
                    else setSapBadge(active.displayLabel() + " · Offline", "err");
                } else {
                    setSapBadge(active.displayLabel(), "ok");
                }
            } catch (Exception ex) {
                setSapBadge(active.displayLabel() + " · Offline", "err");
            }
        }, "abapkit-sap-probe");
        probe.setDaemon(true);
        probe.start();
    }

    private void setSapBadge(String text, String color) {
        lastSapBadgeText = text;
        lastSapBadgeColor = color;
        sendStatePatch(mapOf("sapBadge", mapOf("text", text, "color", color)));
    }

    private void installDropTarget(org.eclipse.swt.widgets.Control control) {
        DropTarget dt = new DropTarget(control, DND.DROP_COPY | DND.DROP_MOVE | DND.DROP_DEFAULT);
        dt.setTransfer(new Transfer[]{FileTransfer.getInstance(), TextTransfer.getInstance()});
        dt.addDropListener(new DropTargetAdapter() {
            @Override public void dragEnter(DropTargetEvent e) { e.detail = DND.DROP_COPY; }
            @Override public void drop(DropTargetEvent e) {
                if (FileTransfer.getInstance().isSupportedType(e.currentDataType) && e.data instanceof String[] paths) {
                    for (String p : paths) attachFile(new File(p));
                } else if (TextTransfer.getInstance().isSupportedType(e.currentDataType) && e.data instanceof String text && !text.isBlank()) {
                    String preview = text.trim().split("\\r?\\n")[0];
                    if (preview.length() > 24) preview = preview.substring(0, 24) + "…";
                    attachments.add(new ContextAttachment("Snippet: " + preview, text));
                    syncAttachments();
                }
            }
        });
    }

    private void pickContextFile() {
        FileDialog fd = new FileDialog(getSite().getShell(), SWT.OPEN | SWT.MULTI);
        fd.setText("Attach file(s) as context");
        if (fd.open() == null) return;
        for (String name : fd.getFileNames()) attachFile(new File(fd.getFilterPath(), name));
    }

    private void attachActiveEditor() {
        EditorBridge.ActiveEditorInfo info = EditorBridge.inspectActiveEditor();
        if (info == null) { toast("No active text editor open"); return; }
        String label = info.fileName() + " [" + info.origin().label + "]";
        attachments.add(new ContextAttachment(label, info.content()));
        syncAttachments();
        toast("Attached " + label);
    }

    private void attachFile(File file) {
        if (file == null || !file.isFile()) return;
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String content = bytes.length > MAX_CONTEXT_FILE_BYTES
                    ? new String(bytes, 0, MAX_CONTEXT_FILE_BYTES, StandardCharsets.UTF_8) + "\n...(truncated)"
                    : new String(bytes, StandardCharsets.UTF_8);
            attachments.add(new ContextAttachment(file.getName(), content));
            syncAttachments();
        } catch (Exception ex) {
            toast("Could not attach " + file.getName());
        }
    }

    private void syncAttachments() {
        List<String> labels = new ArrayList<>();
        for (ContextAttachment a : attachments) labels.add(a.label());
        sendStatePatch(mapOf("attachments", labels));
    }

    private void resetConversation() {
        persistCurrentSession();
        currentSessionId = "sess-" + System.currentTimeMillis();
        currentSessionMessages.clear();
        lastUserPrompt = "";
        AgentOrchestrator orch = Activator.getDefault().getOrCreateOrchestrator();
        orch.resetHistory();
        orch.getPermissionPolicy().resetSessionApprovals();
        attachments.clear();
        reloadLocalCatalogs();
        emit(mapOf("type", "reset", "sessionId", currentSessionId));
        sendStatePatch(mapOf("agents", agentListPayload(), "pendingChanges", orch.getChangeManager().pendingCount()));
        updateTokenBadge();
        toast("New chat session");
    }

    private void restoreSessionById(String id) {
        for (SessionRecord rec : historyStore.listRecent(50)) {
            if (rec.id().equals(id)) {
                currentSessionId = rec.id();
                currentSessionMessages.clear();
                currentSessionMessages.addAll(rec.messages());
                List<LlmMessage> llmHistory = new ArrayList<>();
                emit(mapOf("type", "reset", "sessionId", currentSessionId));
                for (StoredMessage msg : rec.messages()) {
                    if ("user".equals(msg.role())) {
                        emit(mapOf("type", "user", "text", msg.text(), "time", ""));
                        llmHistory.add(LlmMessage.user(msg.text()));
                        lastUserPrompt = msg.text();
                    } else {
                        emit(mapOf("type", "assistant", "header", msg.modelLabel() == null ? "" : msg.modelLabel(),
                                "text", msg.text(), "isError", false));
                        llmHistory.add(LlmMessage.assistant(msg.text(), List.of()));
                    }
                }
                Activator.getDefault().getOrCreateOrchestrator().restoreConversationHistory(llmHistory);
                updateTokenBadge();
                toast("Restored: " + rec.title());
                return;
            }
        }
    }

    private void exportSessionMarkdown(SessionRecord rec) {
        if (rec == null) return;
        String md = ChatHistoryStore.exportMarkdown(rec);
        try {
            Path tmp = Files.createTempFile("abapkit-session-", ".md");
            Files.writeString(tmp, md, StandardCharsets.UTF_8);
            IDE.openEditorOnFileStore(getSite().getPage(), EFS.getLocalFileSystem().getStore(tmp.toFile().toURI()));
            toast("Exported session to Markdown");
        } catch (Exception ex) {
            info("Exported Markdown", md);
        }
    }

    private void persistCurrentSession() {
        if (currentSessionMessages.isEmpty()) return;
        String firstUser = lastUserPrompt;
        for (StoredMessage m : currentSessionMessages) {
            if ("user".equals(m.role()) && !m.text().isBlank()) { firstUser = m.text(); break; }
        }
        String title = firstUser.length() > 38 ? firstUser.substring(0, 38) + "…" : firstUser;
        if (title.isBlank()) title = "Chat session";
        try {
            SapSystemProfile active = Activator.getDefault().getActiveSapSystem();
            historyStore.save(new SessionRecord(currentSessionId, title, System.currentTimeMillis(),
                    Activator.getDefault().getOrCreateOrchestrator().getChatMode().label(),
                    active == null ? "" : active.displayLabel(), new ArrayList<>(currentSessionMessages)));
        } catch (Exception ex) {
            PluginLog.warn("Failed to persist chat history", ex);
        }
    }

    private void updateTokenBadge() {
        AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
        int used = o.estimateContextTokens();
        int window = ModelCatalogService.estimateContextWindow(Activator.getDefault().loadLlmConfig().effectiveModel());
        if (window <= 0) window = 128_000;
        sendStatePatch(mapOf("tokens", o.getTelemetry().compactBadge(used), "tokenPct", Math.min(1.0, (double) used / window)));
    }

    private void openPreferences(String pageId) {
        if (pageId == null || pageId.isBlank()) return;
        PreferenceDialog dlg = PreferencesUtil.createPreferenceDialogOn(getSite().getShell(), pageId, null, null);
        if (dlg != null) {
            dlg.open();
            reloadLocalCatalogs();
            sendStatePatch(mapOf("sapSystems", sapListPayload(), "activeSapId", Activator.getDefault().getActiveSapSystemId(),
                    "models", modelListPayload()));
            probeActiveSapConnection();
        }
    }

    private void openEclipseView(String viewId) {
        try {
            if (getSite().getPage() != null) getSite().getPage().showView(viewId);
        } catch (Exception ex) {
            toast("Could not open view: " + ex.getMessage());
        }
    }

    private void setBusy(boolean busy, String status) {
        busyState = busy;
        emit(mapOf("type", "busy", "busy", busy, "status", status == null ? "" : status));
    }

    private void info(String title, String body) { emit(mapOf("type", "info", "title", title, "text", body)); }
    private void toast(String text) { emit(mapOf("type", "toast", "text", text)); }

    private String buildInlineSapDiff(String toolName, Map<String, Object> args) {
        if (toolName == null || args == null) return null;
        if ("PatchClassSource".equals(toolName) && args.get("patches") instanceof List<?> patches) {
            StringBuilder sb = new StringBuilder();
            for (Object raw : patches) {
                if (raw instanceof Map<?, ?> pm) {
                    String oldStr = String.valueOf(pm.get("old_string") != null ? pm.get("old_string") : (pm.get("search") != null ? pm.get("search") : ""));
                    String newStr = String.valueOf(pm.get("new_string") != null ? pm.get("new_string") : (pm.get("replace") != null ? pm.get("replace") : ""));
                    sb.append(EditorBridge.computeUnifiedDiff(oldStr, newStr).preview()).append('\n');
                }
            }
            String out = sb.toString().trim();
            return out.length() > 900 ? out.substring(0, 900) + "\n…(truncated)" : out;
        }
        if (toolName.startsWith("Modify") || toolName.startsWith("SmartModify") || "LocalEditFile".equals(toolName)) {
            Object rawNew = args.get("source_code") != null ? args.get("source_code")
                    : (args.get("source") != null ? args.get("source") : args.get("content"));
            if (rawNew instanceof String s && !s.isBlank()) {
                String[] lines = s.split("\\r?\\n");
                StringBuilder sb = new StringBuilder();
                int lim = Math.min(18, lines.length);
                for (int i = 0; i < lim; i++) sb.append("+ ").append(lines[i]).append('\n');
                if (lines.length > lim) sb.append("… (+").append(lines.length - lim).append(" more lines)");
                return sb.toString().trim();
            }
        }
        return null;
    }

    private List<Map<String, Object>> modelListPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ModelInfo m : cachedModels) {
            list.add(mapOf("id", m.id(), "label", m.id() + " · " + m.tier().name()));
        }
        return list;
    }

    private List<Map<String, Object>> sapListPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (SapSystemProfile s : sapProfiles) list.add(mapOf("id", s.id(), "label", s.displayLabel()));
        return list;
    }

    private List<Map<String, Object>> agentListPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (var a : studioAgents) list.add(mapOf("id", a.id(), "name", a.name(), "mode", a.mode()));
        return list;
    }

    private List<Map<String, Object>> autocompletePayload(CustomizationsManager.StudioSnapshot studio) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (var e : ContextReferenceResolver.autocompleteCatalog(studio)) {
            list.add(mapOf("trigger", e.trigger(), "insertText", e.insertText(), "label", e.label(), "detail", e.detail()));
        }
        return list;
    }

    private List<Map<String, Object>> historyPayload() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (SessionRecord rec : historyStore.listRecent(30)) {
            list.add(mapOf(
                    "id", rec.id(),
                    "title", rec.title(),
                    "time", HIST_FMT.format(Instant.ofEpochMilli(rec.updatedAtEpochMs())),
                    "mode", rec.mode(),
                    "sap", rec.sapSystem() == null ? "" : rec.sapSystem(),
                    "count", rec.messages().size()
            ));
        }
        return list;
    }

    private Path workspaceRootPath() {
        try {
            var root = ResourcesPlugin.getWorkspace().getRoot();
            if (root != null && root.getLocation() != null) return root.getLocation().toFile().toPath();
        } catch (Exception ignored) {}
        return null;
    }

    private static String str(Map<String, Object> m, String k) {
        Object v = m.get(k);
        return v == null ? "" : String.valueOf(v);
    }

    private static Map<String, Object> mapOf(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) m.put(String.valueOf(kv[i]), kv[i + 1]);
        return m;
    }
}
