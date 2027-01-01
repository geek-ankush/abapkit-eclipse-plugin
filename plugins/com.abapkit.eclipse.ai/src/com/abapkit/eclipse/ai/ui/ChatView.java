package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient.LlmMessage;
import com.abapkit.core.ChatHistoryStore;
import com.abapkit.core.ChatHistoryStore.SessionRecord;
import com.abapkit.core.ChatHistoryStore.StoredMessage;
import com.abapkit.core.CheckpointStore;
import com.abapkit.core.LlmConfig;
import com.abapkit.core.LocalWorkspaceTools;
import com.abapkit.core.McpStdioClient;
import com.abapkit.core.MemoryStore;
import com.abapkit.core.ModelCatalogService;
import com.abapkit.core.ModelCatalogService.DetectedProvider;
import com.abapkit.core.ModelCatalogService.ModelInfo;
import com.abapkit.core.PermissionPolicy;
import com.abapkit.core.PermissionPolicy.ChatMode;
import com.abapkit.core.PermissionPolicy.UserResponse;
import com.abapkit.core.PlanChecklistParser;
import com.abapkit.core.ProjectRulesLoader;
import com.abapkit.core.SapConnectionConfig;
import com.abapkit.core.SapLogonGuard;
import com.abapkit.core.SapSystemProfile;
import com.abapkit.core.SystemSafetyPolicy;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import com.abapkit.eclipse.ai.preferences.PreferenceConstants;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.preference.IPreferenceStore;
import org.eclipse.jface.preference.PreferenceDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.ScrolledComposite;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.DND;
import org.eclipse.swt.dnd.DropTarget;
import org.eclipse.swt.dnd.DropTargetAdapter;
import org.eclipse.swt.dnd.DropTargetEvent;
import org.eclipse.swt.dnd.FileTransfer;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.layout.RowData;
import org.eclipse.swt.layout.RowLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Combo;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.FileDialog;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.dialogs.PreferencesUtil;
import org.eclipse.ui.part.ViewPart;

/**
 * VS Code Copilot / Antigravity-grade Chat Sidebar for AbapKit AI:
 * - Distinct You (blue accent, indented) vs AbapKit AI (emerald accent, full width) cards
 * - Ask / Edit (Confirm) / Agent modes with in-chat Permission Approval Cards
 * - Slash commands (/help, /explain, /fix, /review, /whereused, /verify, /agents, /clear)
 * - Rich Markdown + ABAP syntax-highlighted code cards with rounded Copy pills
 * - Strict live-only model dropdown + multi-SAP switcher + drag & drop context + History drawer
 */
public class ChatView extends ViewPart {
    public static final String ID = "com.abapkit.eclipse.ai.ui.ChatView";
    private static final String AUTO_OPTION = "Auto (smart)";
    private static final String NO_MODELS_OPTION = "Add API key to load models";
    private static final String NO_SAP_OPTION = "No SAP system configured";
    private static final int MAX_CONTEXT_FILE_BYTES = 120_000;
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm");

    private record ContextAttachment(String label, String content) {}
    private record SavedSession(String title, String time, String transcriptSummary) {}

    private ScrolledComposite scroller;
    private Composite keyPanel;
    private Composite agentsPanel;
    private Composite historyPanel;
    private Text agentsBody;
    private Composite historyListHost;
    private Text historySearchBox;
    private Text inlineKeyInput;
    private Button inlineDefaultCheck;
    private Label inlineKeyStatus;
    private Composite messageFeed;
    private Composite welcomePane;
    private Composite chipBar;
    private Text input;
    private Label keyStatusDot;
    private Label sapProbeBadge;
    private Label statusDot;
    private Label statusLabel;
    private Label tokenBadge;
    private final java.util.Deque<String> promptQueue = new java.util.ArrayDeque<>();
    private final CheckpointStore checkpointStore = new CheckpointStore();
    private final SystemSafetyPolicy safetyPolicy = new SystemSafetyPolicy();
    private long lastStreamRenderMs = 0L;
    private Combo sapPicker;
    private Combo modePicker;
    private Combo modelPicker;
    private Canvas sendBtn;
    private Canvas stopBtn;
    private boolean busyState = false;
    private String lastUserPrompt = "";
    private String currentSessionId = "sess-" + System.currentTimeMillis();
    private final List<StoredMessage> currentSessionMessages = new ArrayList<>();
    private final ChatHistoryStore historyStore = new ChatHistoryStore();
    private final MemoryStore memoryStore = new MemoryStore();
    private final StringBuilder currentTranscriptLog = new StringBuilder();
    private final List<SavedSession> savedSessions = new ArrayList<>();
    private volatile CompletableFuture<UserResponse> pendingApproval;
    private Composite streamingCard;
    private org.eclipse.swt.custom.StyledText streamingTextWidget;
    private final StringBuilder streamingBuffer = new StringBuilder();
    private Composite thoughtDrawer;
    private Label thoughtHeader;
    private Composite thoughtBody;
    private boolean thoughtExpanded = false;
    private int thoughtStepCount = 0;

    private List<ModelInfo> pickerModels = new ArrayList<>();
    private List<SapSystemProfile> sapProfiles = new ArrayList<>();
    private final List<ContextAttachment> attachments = new ArrayList<>();
    private boolean updatingPicker = false;
    private boolean updatingSapPicker = false;
    private boolean hasMessages = false;

    // Theme-aware palette
    private Color bgMain;
    private Color bgSurface;
    private Color bgElevated;
    private Color bgUserCard;
    private Color bgAssistantCard;
    private Color bgChip;
    private Color bgComposer;
    private Color bgErrorCard;
    private Color bgApprovalCard;
    private Color bgHover;
    private Color borderSubtle;
    private Color fgPrimary;
    private Color fgMuted;
    private Color accent;
    private Color accentHover;
    private Color accentFg;
    private Color okColor;
    private Color warnColor;
    private Color errorColor;
    private Color codeBg;
    private Color codeHeaderBg;
    private Color kwColor;
    private Color strColor;
    private Color commentColor;
    private Font boldFont;
    private Font italicFont;
    private Font monoFont;
    private Font smallFont;
    private Font smallBoldFont;
    private Font titleFont;

    @Override
    public void createPartControl(Composite parent) {
        initTheme(parent.getDisplay(), parent);

        Composite root = new Composite(parent, SWT.NONE);
        root.setBackground(bgMain);
        GridLayout rl = new GridLayout(1, false);
        rl.marginWidth = 0;
        rl.marginHeight = 0;
        rl.verticalSpacing = 0;
        root.setLayout(rl);

        buildHeader(root);
        buildSapBar(root);
        buildKeyPanel(root);
        buildAgentsPanel(root);
        buildHistoryPanel(root);
        buildMessageStream(root);
        buildComposer(root);

        installDropTarget(scroller);
        installDropTarget(input);

        // Wire in-chat permission approval handler (persisted on Activator across SAP client resets)
        Activator.getDefault().setDefaultApprovalHandler(this::requestUserApproval);
        Activator.getDefault().setDefaultChatMode(ChatMode.EDIT_CONFIRM);

        showWelcomeState();
        setPanelVisible(keyPanel, !Activator.getDefault().hasApiKey());
        setPanelVisible(agentsPanel, false);
        setPanelVisible(historyPanel, false);
        refreshSapPicker();
        refreshModelPickerFromCache();
        updateKeyDot();

        if (Activator.getDefault().hasApiKey() && ModelCatalogService.getCachedModels(
                Activator.getDefault().loadLlmConfig().provider(),
                Activator.getDefault().loadLlmConfig().effectiveBaseUrl()).isEmpty()) {
            fetchLiveModels(false);
        }

        root.addListener(SWT.Resize, e -> refreshScrollLayout());
        parent.addDisposeListener(e -> disposeResources());
    }

    private void initTheme(Display display, Composite parent) {
        RGB base = parent.getBackground().getRGB();
        int luma = (base.red * 299 + base.green * 587 + base.blue * 114) / 1000;
        boolean dark = luma < 140 || Display.isSystemDarkTheme();

        if (dark) {
            bgMain = new Color(display, 20, 22, 26);          // deep studio obsidian
            bgSurface = new Color(display, 25, 27, 33);       // refined header/bar surface
            bgElevated = new Color(display, 33, 36, 44);      // elevated drawers & starter cards
            bgUserCard = new Color(display, 24, 44, 74);      // crisp deep blue user bubble
            bgAssistantCard = new Color(display, 29, 31, 38); // calm neutral assistant surface
            bgChip = new Color(display, 36, 39, 48);          // collapsible thought drawer
            bgComposer = new Color(display, 28, 30, 37);      // composer well
            bgErrorCard = new Color(display, 64, 26, 30);
            bgApprovalCard = new Color(display, 58, 46, 22);  // warm amber confirmation card
            bgHover = new Color(display, 48, 52, 64);
            borderSubtle = new Color(display, 52, 57, 70);
            fgPrimary = new Color(display, 238, 241, 246);
            fgMuted = new Color(display, 148, 156, 174);
            accent = new Color(display, 59, 130, 246);
            accentHover = new Color(display, 37, 99, 235);
            accentFg = new Color(display, 255, 255, 255);
            okColor = new Color(display, 52, 211, 153);
            warnColor = new Color(display, 251, 191, 36);
            errorColor = new Color(display, 248, 113, 113);
            codeBg = new Color(display, 15, 17, 21);
            codeHeaderBg = new Color(display, 25, 28, 35);
            kwColor = new Color(display, 125, 179, 255);
            strColor = new Color(display, 152, 214, 152);
            commentColor = new Color(display, 112, 120, 136);
        } else {
            bgMain = new Color(display, 246, 248, 252);
            bgSurface = new Color(display, 255, 255, 255);
            bgElevated = new Color(display, 240, 243, 249);
            bgUserCard = new Color(display, 219, 234, 254);
            bgAssistantCard = new Color(display, 255, 255, 255);
            bgChip = new Color(display, 232, 236, 244);
            bgComposer = new Color(display, 255, 255, 255);
            bgErrorCard = new Color(display, 254, 235, 235);
            bgApprovalCard = new Color(display, 254, 243, 199);
            bgHover = new Color(display, 226, 232, 240);
            borderSubtle = new Color(display, 206, 214, 226);
            fgPrimary = new Color(display, 24, 28, 36);
            fgMuted = new Color(display, 96, 106, 122);
            accent = new Color(display, 37, 99, 235);
            accentHover = new Color(display, 29, 78, 216);
            accentFg = new Color(display, 255, 255, 255);
            okColor = new Color(display, 16, 185, 129);
            warnColor = new Color(display, 217, 119, 6);
            errorColor = new Color(display, 220, 38, 38);
            codeBg = new Color(display, 243, 245, 249);
            codeHeaderBg = new Color(display, 228, 233, 242);
            kwColor = new Color(display, 29, 78, 216);
            strColor = new Color(display, 21, 128, 61);
            commentColor = new Color(display, 107, 114, 128);
        }

        FontData fd = display.getSystemFont().getFontData()[0];
        boldFont = new Font(display, new FontData(fd.getName(), fd.getHeight(), SWT.BOLD));
        italicFont = new Font(display, new FontData(fd.getName(), fd.getHeight(), SWT.ITALIC));
        monoFont = new Font(display, new FontData("Consolas", Math.max(9, fd.getHeight()), SWT.NORMAL));
        smallFont = new Font(display, new FontData(fd.getName(), Math.max(8, fd.getHeight() - 1), SWT.NORMAL));
        smallBoldFont = new Font(display, new FontData(fd.getName(), Math.max(8, fd.getHeight() - 1), SWT.BOLD));
        titleFont = new Font(display, new FontData(fd.getName(), fd.getHeight() + 4, SWT.BOLD));
    }

    private void buildHeader(Composite root) {
        Composite header = new Composite(root, SWT.NONE);
        header.setBackground(bgSurface);
        header.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout hl = new GridLayout(7, false);
        hl.marginWidth = 12;
        hl.marginHeight = 9;
        hl.horizontalSpacing = 5;
        header.setLayout(hl);

        Label title = new Label(header, SWT.NONE);
        title.setText("◆ AbapKit AI");
        title.setFont(boldFont);
        title.setBackground(bgSurface);
        title.setForeground(fgPrimary);

        keyStatusDot = new Label(header, SWT.NONE);
        keyStatusDot.setFont(smallFont);
        keyStatusDot.setBackground(bgSurface);
        keyStatusDot.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        createPillButton(header, "Key", false, this::toggleKeyPanel);
        createPillButton(header, "+ New", false, this::resetConversation);
        createPillButton(header, "History", false, this::toggleHistoryPanel);
        createPillButton(header, "Agents", false, this::toggleAgentsPanel);
        createPillButton(header, "Prefs", false, () -> openPreferences("com.abapkit.eclipse.ai.preferences.AbapKitPreferencePage"));

        addThinRule(root);
    }

    private void buildSapBar(Composite root) {
        Composite bar = new Composite(root, SWT.NONE);
        bar.setBackground(bgSurface);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout bl = new GridLayout(4, false);
        bl.marginWidth = 10;
        bl.marginHeight = 5;
        bl.horizontalSpacing = 6;
        bar.setLayout(bl);

        Label lbl = new Label(bar, SWT.NONE);
        lbl.setText("SAP");
        lbl.setFont(smallBoldFont);
        lbl.setBackground(bgSurface);
        lbl.setForeground(fgMuted);

        sapPicker = new Combo(bar, SWT.DROP_DOWN | SWT.READ_ONLY);
        sapPicker.setFont(smallFont);
        sapPicker.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        sapPicker.addListener(SWT.Selection, e -> onSapPickerChanged());

        sapProbeBadge = new Label(bar, SWT.NONE);
        sapProbeBadge.setText("● Off");
        sapProbeBadge.setFont(smallFont);
        sapProbeBadge.setBackground(bgSurface);
        sapProbeBadge.setForeground(fgMuted);

        createPillButton(bar, "Manage", false, () -> {
            openPreferences("com.abapkit.eclipse.ai.preferences.SapConnectionsPreferencePage");
            refreshSapPicker();
        });

        addThinRule(root);
    }

    private void buildKeyPanel(Composite root) {
        keyPanel = createDrawerHost(root);
        Composite card = createAccentCard(keyPanel, bgElevated, borderSubtle, accent, 10, 0);
        GridLayout kl = new GridLayout(1, false);
        kl.marginWidth = 12;
        kl.marginHeight = 9;
        kl.verticalSpacing = 6;
        card.setLayout(kl);

        Label title = new Label(card, SWT.NONE);
        title.setText("API Key (BYOK)");
        title.setFont(smallBoldFont);
        title.setBackground(bgElevated);
        title.setForeground(fgPrimary);

        inlineKeyInput = new Text(card, SWT.BORDER | SWT.PASSWORD);
        inlineKeyInput.setMessage("Paste sk-ant-..., AIza..., sk-or-..., gsk_..., or sk-...");
        inlineKeyInput.setBackground(bgMain);
        inlineKeyInput.setForeground(fgPrimary);
        inlineKeyInput.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        inlineKeyStatus = new Label(card, SWT.WRAP);
        inlineKeyStatus.setFont(smallFont);
        inlineKeyStatus.setBackground(bgElevated);
        inlineKeyStatus.setForeground(fgMuted);
        inlineKeyStatus.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        inlineKeyStatus.setText("Enter your API key to auto-detect provider && load live models.");

        inlineKeyInput.addModifyListener(e -> {
            DetectedProvider det = ModelCatalogService.detectFromApiKey(inlineKeyInput.getText());
            if (det != null) {
                inlineKeyStatus.setText("Detected: " + det.label() + " (" + det.baseUrl() + ")");
            } else if (inlineKeyInput.getText().trim().isEmpty()) {
                inlineKeyStatus.setText(Activator.getDefault().hasSavedDefaultKey()
                        ? "A default key is saved in Eclipse Secure Storage."
                        : "Enter your API key to auto-detect provider && load live models.");
            } else {
                inlineKeyStatus.setText("Custom key — set Base URL in Prefs if needed.");
            }
        });

        inlineDefaultCheck = new Button(card, SWT.CHECK);
        inlineDefaultCheck.setText("Use as default (save in Eclipse Secure Storage)");
        inlineDefaultCheck.setFont(smallFont);
        inlineDefaultCheck.setBackground(bgElevated);
        inlineDefaultCheck.setForeground(fgPrimary);
        inlineDefaultCheck.setSelection(true);

        Composite actions = new Composite(card, SWT.NONE);
        actions.setBackground(bgElevated);
        RowLayout al = new RowLayout(SWT.HORIZONTAL);
        al.marginLeft = 0; al.marginTop = 2; al.marginRight = 0; al.marginBottom = 0; al.spacing = 6;
        actions.setLayout(al);

        createPillButton(actions, "Apply && Detect", true, this::applyInlineKey);
        createPillButton(actions, "Clear Saved Key", false, this::clearInlineKey);
        createPillButton(actions, "Hide", false, () -> setPanelVisible(keyPanel, false));
    }

    private void buildAgentsPanel(Composite root) {
        agentsPanel = createDrawerHost(root);
        Composite card = createAccentCard(agentsPanel, bgElevated, borderSubtle, okColor, 10, 0);
        GridLayout cl = new GridLayout(3, false);
        cl.marginWidth = 12; cl.marginHeight = 8; cl.horizontalSpacing = 6; cl.verticalSpacing = 5;
        card.setLayout(cl);

        Label title = new Label(card, SWT.NONE);
        title.setText("Sub-Agents");
        title.setFont(smallBoldFont);
        title.setBackground(bgElevated);
        title.setForeground(fgPrimary);
        title.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        createPillButton(card, "Refresh", false, this::refreshAgentsPanel);
        createPillButton(card, "Hide", false, () -> setPanelVisible(agentsPanel, false));

        agentsBody = new Text(card, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        agentsBody.setBackground(bgElevated);
        agentsBody.setForeground(fgMuted);
        agentsBody.setFont(smallFont);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.horizontalSpan = 3;
        agentsBody.setLayoutData(gd);
        agentsBody.setText("No sub-agents spawned yet.");
    }

    private void buildHistoryPanel(Composite root) {
        historyPanel = createDrawerHost(root);
        Composite card = createAccentCard(historyPanel, bgElevated, borderSubtle, accent, 10, 0);
        GridLayout cl = new GridLayout(3, false);
        cl.marginWidth = 12; cl.marginHeight = 8; cl.horizontalSpacing = 6; cl.verticalSpacing = 5;
        card.setLayout(cl);

        Label title = new Label(card, SWT.NONE);
        title.setText("Sessions");
        title.setFont(smallBoldFont);
        title.setBackground(bgElevated);
        title.setForeground(fgPrimary);
        title.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        createPillButton(card, "Clear All", false, () -> {
            historyStore.deleteAll();
            refreshHistoryPanel();
            updateStatus("Cleared all saved sessions");
        });
        createPillButton(card, "Hide", false, () -> setPanelVisible(historyPanel, false));

        historySearchBox = new Text(card, SWT.BORDER | SWT.SEARCH);
        historySearchBox.setMessage("Search sessions by title, text, or SAP system…");
        historySearchBox.setBackground(bgMain);
        historySearchBox.setForeground(fgPrimary);
        GridData hsg = new GridData(GridData.FILL_HORIZONTAL);
        hsg.horizontalSpan = 3;
        historySearchBox.setLayoutData(hsg);
        historySearchBox.addModifyListener(e -> refreshHistoryPanel());

        historyListHost = new Composite(card, SWT.NONE);
        historyListHost.setBackground(bgElevated);
        GridLayout hl = new GridLayout(1, false);
        hl.marginWidth = 0; hl.marginHeight = 2; hl.verticalSpacing = 4;
        historyListHost.setLayout(hl);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.horizontalSpan = 3;
        historyListHost.setLayoutData(gd);
        refreshHistoryPanel();
    }

    private Composite createDrawerHost(Composite root) {
        Composite host = new Composite(root, SWT.NONE);
        host.setBackground(bgMain);
        host.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout gl = new GridLayout(1, false);
        gl.marginWidth = 10; gl.marginHeight = 6;
        host.setLayout(gl);
        return host;
    }

    private void buildMessageStream(Composite root) {
        scroller = new ScrolledComposite(root, SWT.V_SCROLL);
        scroller.setBackground(bgMain);
        scroller.setExpandHorizontal(true);
        scroller.setExpandVertical(true);
        scroller.setLayoutData(new GridData(GridData.FILL_BOTH));

        messageFeed = new Composite(scroller, SWT.NONE);
        messageFeed.setBackground(bgMain);
        GridLayout fl = new GridLayout(1, false);
        fl.marginWidth = 12;
        fl.marginHeight = 12;
        fl.verticalSpacing = 12;
        messageFeed.setLayout(fl);

        scroller.setContent(messageFeed);
    }

    private void showWelcomeState() {
        clearFeed();
        hasMessages = false;

        welcomePane = new Composite(messageFeed, SWT.NONE);
        welcomePane.setBackground(bgMain);
        GridData wg = new GridData(GridData.FILL_BOTH);
        wg.verticalAlignment = SWT.CENTER;
        wg.horizontalAlignment = SWT.CENTER;
        welcomePane.setLayoutData(wg);

        GridLayout wl = new GridLayout(1, false);
        wl.marginTop = 18; wl.marginBottom = 18; wl.verticalSpacing = 8;
        welcomePane.setLayout(wl);

        Label heading = new Label(welcomePane, SWT.CENTER);
        heading.setText("◆ AbapKit AI");
        heading.setFont(titleFont);
        heading.setBackground(bgMain);
        heading.setForeground(fgPrimary);
        heading.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Label sub = new Label(welcomePane, SWT.CENTER | SWT.WRAP);
        sub.setText("Clean Core ABAP, CDS, RAP && ADT assistant inside Eclipse.\nType /help for commands · Drop files or click @ for context.");
        sub.setFont(smallFont);
        sub.setBackground(bgMain);
        sub.setForeground(fgMuted);
        GridData sd = new GridData(GridData.FILL_HORIZONTAL);
        sd.widthHint = 320;
        sub.setLayoutData(sd);

        addStarterCard(welcomePane, "Search Z* objects in SAP");
        addStarterCard(welcomePane, "/whereused ZCL_DEMO");
        addStarterCard(welcomePane, "/dump Inspect latest ST22 short dump");
        addStarterCard(welcomePane, "/verify Check my last change with a sub-agent");

        refreshScrollLayout();
    }

    private void addStarterCard(Composite parent, String promptText) {
        Composite card = new Composite(parent, SWT.NONE);
        card.setBackground(bgElevated);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        card.setLayoutData(gd);
        final boolean[] hover = {false};
        GridLayout cl = new GridLayout(2, false);
        cl.marginWidth = 12; cl.marginHeight = 9; cl.horizontalSpacing = 8;
        card.setLayout(cl);

        Label lbl = new Label(card, SWT.NONE);
        lbl.setText(promptText);
        lbl.setFont(smallFont);
        lbl.setBackground(bgElevated);
        lbl.setForeground(fgPrimary);
        lbl.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Label arrow = new Label(card, SWT.NONE);
        arrow.setText("→");
        arrow.setFont(smallBoldFont);
        arrow.setBackground(bgElevated);
        arrow.setForeground(fgMuted);

        card.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            Point sz = card.getSize();
            gc.setBackground(parent.getBackground());
            gc.fillRectangle(0, 0, sz.x, sz.y);
            gc.setBackground(hover[0] ? bgHover : bgElevated);
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 10, 10);
            gc.setForeground(hover[0] ? accent : borderSubtle);
            gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 10, 10);
            if (hover[0]) {
                gc.setBackground(accent);
                gc.fillRoundRectangle(0, 3, 3, sz.y - 6, 3, 3);
            }
        });

        Runnable setHover = () -> {
            Color bg = hover[0] ? bgHover : bgElevated;
            lbl.setBackground(bg);
            arrow.setBackground(bg);
            arrow.setForeground(hover[0] ? accent : fgMuted);
            card.redraw();
        };
        card.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
        lbl.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
        arrow.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
        card.addListener(SWT.MouseEnter, e -> { hover[0] = true; setHover.run(); });
        card.addListener(SWT.MouseExit, e -> { hover[0] = false; setHover.run(); });
        lbl.addListener(SWT.MouseEnter, e -> { hover[0] = true; setHover.run(); });
        lbl.addListener(SWT.MouseExit, e -> { hover[0] = false; setHover.run(); });
        card.addListener(SWT.MouseUp, e -> sendPrompt(promptText));
        lbl.addListener(SWT.MouseUp, e -> sendPrompt(promptText));
        arrow.addListener(SWT.MouseUp, e -> sendPrompt(promptText));
    }

    private void buildComposer(Composite root) {
        addThinRule(root);
        Composite footer = new Composite(root, SWT.NONE);
        footer.setBackground(bgMain);
        footer.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout fl = new GridLayout(1, false);
        fl.marginWidth = 10; fl.marginHeight = 8; fl.verticalSpacing = 5;
        footer.setLayout(fl);

        Composite statusRow = new Composite(footer, SWT.NONE);
        statusRow.setBackground(bgMain);
        statusRow.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout sl = new GridLayout(3, false);
        sl.marginWidth = 2; sl.marginHeight = 0; sl.horizontalSpacing = 5;
        statusRow.setLayout(sl);

        statusDot = new Label(statusRow, SWT.NONE);
        statusDot.setText("●");
        statusDot.setFont(smallFont);
        statusDot.setBackground(bgMain);
        statusDot.setForeground(okColor);

        statusLabel = new Label(statusRow, SWT.NONE);
        statusLabel.setText("Ready · Enter to send · /help");
        statusLabel.setFont(smallFont);
        statusLabel.setBackground(bgMain);
        statusLabel.setForeground(fgMuted);
        statusLabel.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        tokenBadge = new Label(statusRow, SWT.NONE);
        tokenBadge.setText("~0 tok");
        tokenBadge.setFont(smallFont);
        tokenBadge.setBackground(bgMain);
        tokenBadge.setForeground(fgMuted);

        // Removable context chips
        chipBar = new Composite(footer, SWT.NONE);
        chipBar.setBackground(bgMain);
        GridData chipGd = new GridData(GridData.FILL_HORIZONTAL);
        chipGd.exclude = true;
        chipBar.setLayoutData(chipGd);
        RowLayout chipLayout = new RowLayout(SWT.HORIZONTAL);
        chipLayout.wrap = true;
        chipLayout.marginLeft = 0; chipLayout.marginTop = 0; chipLayout.marginRight = 0; chipLayout.marginBottom = 0;
        chipLayout.spacing = 4;
        chipBar.setLayout(chipLayout);

        // Rounded composer card with live accent focus ring
        Composite box = new Composite(footer, SWT.NONE);
        box.setBackground(bgComposer);
        box.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        final boolean[] focused = {false};
        box.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            Point sz = box.getSize();
            gc.setBackground(footer.getBackground());
            gc.fillRectangle(0, 0, sz.x, sz.y);
            gc.setBackground(bgComposer);
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 12, 12);
            gc.setForeground(focused[0] ? accent : borderSubtle);
            gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 12, 12);
        });
        GridLayout bl = new GridLayout(1, false);
        bl.marginWidth = 12; bl.marginHeight = 9; bl.verticalSpacing = 7;
        box.setLayout(bl);

        input = new Text(box, SWT.MULTI | SWT.WRAP);
        input.setBackground(bgComposer);
        input.setForeground(fgPrimary);
        input.setMessage("Ask AbapKit AI… (Enter sends or steers live · Shift+Enter newline · /help)");
        input.addListener(SWT.FocusIn, e -> { focused[0] = true; box.redraw(); });
        input.addListener(SWT.FocusOut, e -> { focused[0] = false; box.redraw(); });
        GridData inputGd = new GridData(GridData.FILL_HORIZONTAL);
        inputGd.heightHint = 50;
        input.setLayoutData(inputGd);
        input.addListener(SWT.KeyDown, e -> {
            if ((e.keyCode == SWT.CR || e.keyCode == SWT.KEYPAD_CR) && (e.stateMask & SWT.SHIFT) == 0) {
                e.doit = false;
                submitCurrentInput();
            }
        });

        // Bottom controls row: Mode | + File | + Ed | @ | Model | Refresh | Stop | Send
        Composite btnRow = new Composite(box, SWT.NONE);
        btnRow.setBackground(bgComposer);
        btnRow.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout brl = new GridLayout(8, false);
        brl.marginWidth = 0; brl.marginHeight = 0; brl.horizontalSpacing = 4;
        btnRow.setLayout(brl);

        modePicker = new Combo(btnRow, SWT.DROP_DOWN | SWT.READ_ONLY);
        modePicker.setFont(smallFont);
        for (ChatMode m : ChatMode.values()) {
            modePicker.add(m.label());
        }
        modePicker.select(ChatMode.EDIT_CONFIRM.ordinal());
        modePicker.setToolTipText("Ask = read-only · Edit = confirm every SAP write · Agent = auto-approve (confirms Delete)");
        modePicker.setLayoutData(new GridData(66, SWT.DEFAULT));
        modePicker.addListener(SWT.Selection, e -> {
            ChatMode chosen = ChatMode.values()[Math.max(0, modePicker.getSelectionIndex())];
            Activator.getDefault().setDefaultChatMode(chosen);
            updateStatus("Mode: " + chosen.label() + " — " + chosen.description());
        });

        createPillButton(btnRow, "+ File", false, this::pickContextFile);
        createPillButton(btnRow, "+ Ed", false, this::attachActiveEditor);
        createPillButton(btnRow, "@", false, this::openAtMentionMenu);

        modelPicker = new Combo(btnRow, SWT.DROP_DOWN | SWT.READ_ONLY);
        modelPicker.setFont(smallFont);
        GridData pickerGd = new GridData(GridData.FILL_HORIZONTAL);
        pickerGd.widthHint = 100;
        modelPicker.setLayoutData(pickerGd);
        modelPicker.addListener(SWT.Selection, e -> onModelPickerChanged());

        createPillButton(btnRow, "↻", false, () -> {
            if (!Activator.getDefault().hasApiKey()) {
                setPanelVisible(keyPanel, true);
                updateStatus("Add an API key first to load live models");
                return;
            }
            fetchLiveModels(true);
        });

        stopBtn = createPillButton(btnRow, "Stop", false, () -> {
            CompletableFuture<UserResponse> pending = this.pendingApproval;
            if (pending != null && !pending.isDone()) pending.complete(UserResponse.DENY);
            Activator.getDefault().getOrCreateOrchestrator().cancel();
            setBusy(false, "Stopped");
        });
        stopBtn.setVisible(false);
        ((GridData) stopBtn.getLayoutData()).exclude = true;

        sendBtn = createPillButton(btnRow, "Send", true, this::submitCurrentInput);
    }

    // --- Custom-painted accent cards (immune to Eclipse CSS dark-theme override!) ---

    private Composite createAccentCard(Composite parent, Color fill, Color border, Color leftAccent, int radius, int leftIndent) {
        Composite card = new Composite(parent, SWT.NONE);
        card.setBackground(fill);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.horizontalIndent = leftIndent;
        card.setLayoutData(gd);
        card.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            Point sz = card.getSize();
            gc.setBackground(parent.getBackground());
            gc.fillRectangle(0, 0, sz.x, sz.y);
            gc.setBackground(fill);
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, radius, radius);
            gc.setForeground(border);
            gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, radius, radius);
            if (!leftAccent.equals(border)) {
                gc.setBackground(leftAccent);
                gc.fillRoundRectangle(0, 2, 4, sz.y - 4, 4, 4);
            }
        });
        return card;
    }

    private Canvas createPillButton(Composite parent, String rawText, boolean primary, Runnable onClick) {
        String displayLabel = rawText.replace("&&", "&");
        Canvas btn = new Canvas(parent, SWT.DOUBLE_BUFFERED);
        final boolean[] hover = {false};
        btn.setFont(smallBoldFont);
        btn.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));

        GC measureGc = new GC(btn);
        measureGc.setFont(smallBoldFont);
        Point ts = measureGc.textExtent(displayLabel);
        measureGc.dispose();

        int w = ts.x + 16;
        int h = Math.max(23, ts.y + 8);
        if (parent.getLayout() instanceof GridLayout) {
            GridData gd = new GridData(w, h);
            gd.verticalAlignment = SWT.CENTER;
            btn.setLayoutData(gd);
        } else {
            btn.setLayoutData(new RowData(w, h));
        }

        btn.addListener(SWT.Paint, e -> {
            GC gc = e.gc;
            gc.setAntialias(SWT.ON);
            gc.setFont(smallBoldFont);
            Point sz = btn.getSize();
            gc.setBackground(parent.getBackground());
            gc.fillRectangle(0, 0, sz.x, sz.y);
            Color fill = (primary && busyState && btn == sendBtn)
                    ? bgElevated
                    : (primary ? (hover[0] ? accentHover : accent) : (hover[0] ? bgHover : bgElevated));
            gc.setBackground(fill);
            gc.fillRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 7, 7);
            if (!primary || (busyState && btn == sendBtn)) {
                gc.setForeground(busyState && btn == sendBtn ? accent : borderSubtle);
                gc.drawRoundRectangle(0, 0, sz.x - 1, sz.y - 1, 7, 7);
            }
            String lbl = btn.getData("label") instanceof String s ? s : displayLabel;
            gc.setForeground((primary && !(busyState && btn == sendBtn)) ? accentFg : fgPrimary);
            Point te = gc.textExtent(lbl);
            gc.drawText(lbl, (sz.x - te.x) / 2, (sz.y - te.y) / 2, true);
        });
        btn.addListener(SWT.MouseEnter, e -> { hover[0] = true; btn.redraw(); });
        btn.addListener(SWT.MouseExit, e -> { hover[0] = false; btn.redraw(); });
        btn.addListener(SWT.MouseUp, e -> {
            if (e.button == 1 && !(primary && busyState && btn == sendBtn)) onClick.run();
        });
        return btn;
    }

    private void addThinRule(Composite root) {
        Composite line = new Composite(root, SWT.NONE);
        line.setBackground(borderSubtle);
        GridData gd = new GridData(GridData.FILL_HORIZONTAL);
        gd.heightHint = 1;
        line.setLayoutData(gd);
    }

    // --- In-chat Permission Approval Card ---

    private UserResponse requestUserApproval(String toolName, Map<String, Object> arguments, boolean destructive) {
        CompletableFuture<UserResponse> future = new CompletableFuture<>();
        this.pendingApproval = future;
        Display.getDefault().asyncExec(() -> renderApprovalCard(toolName, arguments, destructive, future));
        try {
            return future.get();
        } catch (Exception ex) {
            return UserResponse.DENY;
        } finally {
            if (this.pendingApproval == future) this.pendingApproval = null;
        }
    }

    private void renderApprovalCard(String toolName, Map<String, Object> arguments, boolean destructive, CompletableFuture<UserResponse> future) {
        if (messageFeed == null || messageFeed.isDisposed()) {
            future.complete(UserResponse.DENY);
            return;
        }
        try {
        Color barColor = destructive ? errorColor : warnColor;
        Composite card = createAccentCard(messageFeed, bgApprovalCard, barColor, barColor, 10, 0);
        GridLayout cl = new GridLayout(1, false);
        cl.marginWidth = 14; cl.marginHeight = 9; cl.verticalSpacing = 6;
        card.setLayout(cl);

        Label header = new Label(card, SWT.NONE);
        header.setText((destructive ? "⚠ DESTRUCTIVE ACTION: " : "Permission Required: ") + toolName);
        header.setFont(smallBoldFont);
        header.setBackground(bgApprovalCard);
        header.setForeground(barColor);

        String expectedPkg = Activator.getDefault().getOrCreateOrchestrator().getExpectedPackage();
        String inlineDiff = buildInlineSapDiff(toolName, arguments);
        String summary = Activator.getDefault().getOrCreateOrchestrator().getPermissionPolicy()
                .formatPermissionSummary(toolName, arguments, expectedPkg, inlineDiff);
        Text argsView = new Text(card, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        argsView.setText(summary);
        argsView.setFont(monoFont);
        argsView.setBackground(bgApprovalCard);
        argsView.setForeground(fgPrimary);
        argsView.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Composite btns = new Composite(card, SWT.NONE);
        btns.setBackground(bgApprovalCard);
        btns.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        RowLayout rl = new RowLayout(SWT.HORIZONTAL);
        rl.marginLeft = 0; rl.marginTop = 2; rl.marginRight = 0; rl.marginBottom = 0; rl.spacing = 6;
        btns.setLayout(rl);

        Label resolvedLbl = new Label(card, SWT.NONE);
        resolvedLbl.setFont(smallFont);
        resolvedLbl.setBackground(bgApprovalCard);
        resolvedLbl.setForeground(fgMuted);
        GridData resolvedGd = new GridData(GridData.FILL_HORIZONTAL);
        resolvedGd.exclude = true;
        resolvedLbl.setLayoutData(resolvedGd);
        resolvedLbl.setVisible(false);

        Runnable finish = () -> {
            btns.setVisible(false);
            ((GridData) btns.getLayoutData()).exclude = true;
            resolvedLbl.setVisible(true);
            ((GridData) resolvedLbl.getLayoutData()).exclude = false;
            card.getParent().layout(true, true);
            refreshScrollLayout();
        };

        createPillButton(btns, "Allow Once", true, () -> {
            if (!future.isDone()) { resolvedLbl.setText("✓ Allowed once"); finish.run(); future.complete(UserResponse.ALLOW_ONCE); }
        });
        if (!destructive) {
            createPillButton(btns, "Allow Session", false, () -> {
                if (!future.isDone()) { resolvedLbl.setText("✓ Allowed for session"); finish.run(); future.complete(UserResponse.ALLOW_SESSION); }
            });
            createPillButton(btns, "Always Allow", false, () -> {
                if (!future.isDone()) { resolvedLbl.setText("✓ Always allowed"); finish.run(); future.complete(UserResponse.ALLOW_ALWAYS); }
            });
        }
        createPillButton(btns, "Deny", false, () -> {
            if (!future.isDone()) { resolvedLbl.setText("✗ Denied"); finish.run(); future.complete(UserResponse.DENY); }
        });

        refreshScrollLayout();
        } catch (Exception ex) {
            PluginLog.error("Failed to render permission approval card for " + toolName, ex);
            if (!future.isDone()) future.complete(UserResponse.DENY);
        }
    }

    // --- Message cards (distinct You vs AbapKit AI!) ---

    private void addUserBubble(String text) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        dismissWelcomeIfNeeded();
        currentTranscriptLog.append("You: ").append(text).append('\n');

        Composite card = createAccentCard(messageFeed, bgUserCard, accent, accent, 10, 28);
        card.setBackgroundMode(SWT.INHERIT_FORCE);
        GridLayout cl = new GridLayout(1, false);
        cl.marginWidth = 14; cl.marginHeight = 8; cl.verticalSpacing = 3;
        card.setLayout(cl);

        Label role = new Label(card, SWT.NONE);
        role.setText("You");
        role.setFont(smallBoldFont);
        role.setBackground(bgUserCard);
        role.setForeground(accent);

        org.eclipse.swt.custom.StyledText body = new org.eclipse.swt.custom.StyledText(card, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        body.setText(text == null ? "" : text);
        body.setBackground(bgUserCard);
        body.setForeground(fgPrimary);
        body.setEditable(false);
        body.setCaret(null);
        body.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        refreshScrollLayout();
    }

    private void addAssistantCard(String speaker, String text, boolean isError) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        dismissWelcomeIfNeeded();
        Color cardBg = isError ? bgErrorCard : bgAssistantCard;
        Color barColor = isError ? errorColor : okColor;
        currentTranscriptLog.append(speaker).append(": ").append(text.length() > 120 ? text.substring(0, 120) + "…" : text).append('\n');

        List<PlanChecklistParser.PlanItem> planItems = isError ? List.of() : PlanChecklistParser.extractItems(text, 8);
        if (!planItems.isEmpty()) {
            addPlanChecklistCard(planItems);
        }
        List<String> codeBlocks = isError ? List.of() : EditorBridge.extractCodeBlocks(text);
        boolean showContinue = isError || (text != null && (text.contains("(Cancelled by user)")
                || text.contains("(Stopped after reaching max tool steps")));
        int cols = (codeBlocks.size() > 1 ? 1 : 0) + (showContinue ? 1 : 0) + 3;
        Composite card = createAccentCard(messageFeed, cardBg, borderSubtle, barColor, 10, 0);
        GridLayout cl = new GridLayout(cols, false);
        cl.marginWidth = 14; cl.marginHeight = 9; cl.horizontalSpacing = 5; cl.verticalSpacing = 5;
        card.setLayout(cl);

        Label role = new Label(card, SWT.NONE);
        role.setText((isError ? "✗ " : "◆ ") + speaker);
        role.setFont(smallBoldFont);
        role.setBackground(cardBg);
        role.setForeground(isError ? errorColor : okColor);
        role.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        if (codeBlocks.size() > 1) {
            createPillButton(card, "Apply All", true, () -> {
                String combined = String.join("\n\n", codeBlocks);
                String status = EditorBridge.applyToActiveEditor(getSite().getShell(), combined, true);
                updateStatus(status);
            });
        }

        if (showContinue) {
            createPillButton(card, "Continue", true, this::continueConversation);
        }

        createPillButton(card, "Copy", false, () -> {
            Clipboard cb = new Clipboard(Display.getDefault());
            cb.setContents(new Object[]{text}, new Transfer[]{TextTransfer.getInstance()});
            cb.dispose();
            updateStatus("Copied reply to clipboard");
        });
        createPillButton(card, isError ? "Retry" : "↻", false, this::retryLastPrompt);

        MarkdownBlockRenderer.Palette mdPalette = new MarkdownBlockRenderer.Palette(
                cardBg, codeBg, codeHeaderBg, borderSubtle, bgHover, fgPrimary, fgMuted,
                kwColor, strColor, commentColor,
                Display.getDefault().getSystemFont(), boldFont, italicFont, monoFont, smallFont
        );
        MarkdownBlockRenderer.renderInto(
                card,
                text == null ? "" : text,
                mdPalette,
                cols,
                () -> updateStatus("Copied code block to clipboard"),
                isError ? null : code -> {
                    String status = EditorBridge.applyToActiveEditor(getSite().getShell(), code, true);
                    updateStatus(status);
                }
        );

        refreshScrollLayout();
    }

    private void addInfoCard(String title, String bodyText) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        dismissWelcomeIfNeeded();
        Composite card = createAccentCard(messageFeed, bgElevated, borderSubtle, accent, 10, 0);
        GridLayout cl = new GridLayout(1, false);
        cl.marginWidth = 14; cl.marginHeight = 8; cl.verticalSpacing = 4;
        card.setLayout(cl);
        Label t = new Label(card, SWT.NONE);
        t.setText(title);
        t.setFont(smallBoldFont);
        t.setBackground(bgElevated);
        t.setForeground(accent);
        Text body = new Text(card, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
        body.setText(bodyText);
        body.setFont(smallFont);
        body.setBackground(bgElevated);
        body.setForeground(fgPrimary);
        body.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        refreshScrollLayout();
    }

    private void startThoughtDrawer() {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        dismissWelcomeIfNeeded();
        thoughtStepCount = 0;
        thoughtExpanded = true;
        thoughtDrawer = createAccentCard(messageFeed, bgChip, borderSubtle, accent, 8, 0);
        GridLayout tl = new GridLayout(1, false);
        tl.marginWidth = 10; tl.marginHeight = 5; tl.verticalSpacing = 3;
        thoughtDrawer.setLayout(tl);

        thoughtHeader = new Label(thoughtDrawer, SWT.NONE);
        thoughtHeader.setText("▾ Working…");
        thoughtHeader.setFont(smallBoldFont);
        thoughtHeader.setBackground(bgChip);
        thoughtHeader.setForeground(fgMuted);
        thoughtHeader.setCursor(Display.getDefault().getSystemCursor(SWT.CURSOR_HAND));
        thoughtHeader.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        thoughtBody = new Composite(thoughtDrawer, SWT.NONE);
        thoughtBody.setBackground(bgChip);
        GridLayout bl = new GridLayout(1, false);
        bl.marginWidth = 6; bl.marginHeight = 2; bl.verticalSpacing = 1;
        thoughtBody.setLayout(bl);
        thoughtBody.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        Composite drawerRef = thoughtDrawer;
        Label headerRef = thoughtHeader;
        Composite bodyRef = thoughtBody;
        final boolean[] exp = {true};
        headerRef.addListener(SWT.MouseUp, e -> {
            if (bodyRef.isDisposed() || headerRef.isDisposed()) return;
            exp[0] = !exp[0];
            bodyRef.setVisible(exp[0]);
            ((GridData) bodyRef.getLayoutData()).exclude = !exp[0];
            String cur = headerRef.getText();
            if (cur.length() > 1) {
                headerRef.setText((exp[0] ? "▾" : "▸") + cur.substring(1));
            }
            drawerRef.getParent().layout(true, true);
            refreshScrollLayout();
        });
        refreshScrollLayout();
    }

    private void collapseThoughtDrawer(String summaryLabel) {
        if (thoughtDrawer == null || thoughtDrawer.isDisposed()) return;
        if (thoughtStepCount == 0) {
            thoughtDrawer.dispose();
        } else {
            thoughtExpanded = false;
            if (thoughtBody != null && !thoughtBody.isDisposed()) {
                thoughtBody.setVisible(false);
                ((GridData) thoughtBody.getLayoutData()).exclude = true;
            }
            if (thoughtHeader != null && !thoughtHeader.isDisposed()) {
                thoughtHeader.setText("▸ " + summaryLabel + " (" + thoughtStepCount + (thoughtStepCount == 1 ? " step)" : " steps)"));
            }
            thoughtDrawer.getParent().layout(true, true);
            refreshScrollLayout();
        }
        thoughtDrawer = null;
        thoughtHeader = null;
        thoughtBody = null;
    }

    private void addActivityChip(String message) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        if (thoughtDrawer == null || thoughtDrawer.isDisposed()) {
            startThoughtDrawer();
        }
        thoughtStepCount++;
        if (thoughtHeader != null && !thoughtHeader.isDisposed()) {
            thoughtHeader.setText((thoughtExpanded ? "▾" : "▸") + " Working… (" + thoughtStepCount + (thoughtStepCount == 1 ? " step)" : " steps)"));
        }
        Composite target = (thoughtBody != null && !thoughtBody.isDisposed()) ? thoughtBody : messageFeed;
        Label chip = new Label(target, SWT.WRAP);
        chip.setText("• " + message);
        chip.setFont(smallFont);
        chip.setBackground(target.getBackground());
        chip.setForeground(fgMuted);
        chip.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        refreshScrollLayout();
    }

    private void dismissWelcomeIfNeeded() {
        if (!hasMessages && welcomePane != null && !welcomePane.isDisposed()) {
            welcomePane.dispose();
            welcomePane = null;
            hasMessages = true;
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
                java.nio.file.Path ws = workspaceRootPath();
                var customCmds = ProjectRulesLoader.loadCustomCommands(ws);
                String customNote = customCmds.isEmpty() ? "" : "\nCustom commands: /" + String.join(", /", customCmds.keySet());
                addInfoCard("Slash Commands, #References && @Participants",
                        "/help — show this list\n"
                                + "/plan <task> — read-only planning with clarifying questions\n"
                                + "/problems — inspect Eclipse Problems markers\n"
                                + "/changes — review git & staged Agent Changes\n"
                                + "/commit — generate Conventional Commit message\n"
                                + "/visualize — render SVG workflow diagram of last trace\n"
                                + "/diagnostics — open redacted Session Diagnostic Report\n"
                                + "/export — export current session as Markdown\n"
                                + "/continue — resume from where the agent stopped\n"
                                + "/retry — re-run the last prompt\n"
                                + "/queue <prompt> — defer a follow-up until after the current turn\n"
                                + "/compact — summarize older turns to free context\n"
                                + "/stats — token usage, latency & tool call telemetry\n"
                                + "/checkpoints — list pre-edit SAP rollback snapshots\n"
                                + "/undo [id] — restore latest (or specific) SAP checkpoint\n"
                                + "/pkg <PACKAGE> — pin target SAP package in memory\n"
                                + "/tr <TR> — pin target transport request in memory\n"
                                + "/test <ZCL_*> — generate/run ABAP Unit tests & self-heal\n"
                                + "/dump — fetch & explain latest ST22 short dump\n"
                                + "/debug [obj] — diagnose runtime errors, breakpoints & stack\n"
                                + "/reload — hot-reload the local MCP server\n"
                                + "/remember <rule> — save a rule to ~/.abapkit/memory.json\n"
                                + "/memory — view saved memory & ABAPKIT.md rules\n"
                                + "/forget — clear saved memory\n"
                                + "/atc <obj/uri> — run ATC check using default variant\n"
                                + "/explain [notes] — explain attached code/files\n"
                                + "/fix [notes] — find bugs and propose a corrected version\n"
                                + "/review [notes] — audit Clean ABAP, performance & security\n"
                                + "/doc [obj] — write ABAP doc comments and a summary for an object or attached code\n"
                                + "/whereused <ZOBJ> — trace references for a Z*/Y* object\n"
                                + "/graph <obj> — trace SRVB/SRVD/CDS/BDEF/CLAS/TABL relationships\n"
                                + "/name <obj> [type] — validate naming convention & SAP collision\n"
                                + "/inactive — inspect & recover inactive SAP objects\n"
                                + "/traces — check ST05/ABAP/memory/Cross/SQLM performance traces\n"
                                + "/lint [Cloud|Standard] — run AbapLint on active editor/selection\n"
                                + "/note <num> — preview SAP Note / KBA & prerequisites\n"
                                + "/help-sap <query> — search SAP Help & ABAP feature matrix\n"
                                + "/config-status — check Config Agent policy & audit chain\n"
                                + "/gui-status — check Windows SAP GUI Scripting bridge status\n"
                                + "/mcp-tools [category] — browse all 286 abapkit-mcp tools\n"
                                + "/verify [notes] — spawn a read-only verifier sub-agent\n"
                                + "/agents — toggle Sub-Agents panel\n"
                                + "/clear — archive this chat and start fresh\n"
                                + "#refs: #editor #selection #problems #changes #file:<path> #skill:<name> #knowledge:<name> #fetch:<url>\n"
                                + "@participants: @workspace @sap @abap @terminal @eclipse @agent"
                                + customNote);
                return true;
            }
            case "/mcp-tools" -> {
                addInfoCard("ABAPKIT MCP Tool Catalog", com.abapkit.core.McpFeatureCatalog.formatOverview(rest));
                return true;
            }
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
            case "/help-sap" -> {
                sendActualPrompt("Use SapHelpSearch and AbapFeatureMatrix to answer: " + (rest.isEmpty() ? "#selection" : rest));
                return true;
            }
            case "/config-status" -> {
                sendActualPrompt("Call ConfigGetPolicyStatus and ConfigVerifyAudit to report the Config Agent policy ceiling, allow-listed SID/client, halt status, and audit chain integrity.");
                return true;
            }
            case "/gui-status" -> {
                sendActualPrompt("Call GuiBridgeStatus and GuiListSessions to check whether the optional Windows SAP GUI Scripting bridge is online and connected.");
                return true;
            }
            case "/plan" -> {
                if (modePicker != null && !modePicker.isDisposed()) modePicker.select(ChatMode.PLAN.ordinal());
                Activator.getDefault().setDefaultChatMode(ChatMode.PLAN);
                sendActualPrompt("Plan this task thoroughly (use AskQuestions if ambiguous, then call update_plan / CreatePlan): "
                        + (rest.isEmpty() ? "Review workspace and propose improvements" : rest));
                return true;
            }
            case "/visualize" -> {
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                var spec = com.abapkit.core.WorkflowSvgRenderer.fromTrace("AbapKit AI Execution Trace", o.getTelemetry().getTrace());
                new WorkflowSvgDialog(getSite().getShell(), spec).open();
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
                    addInfoCard("Session Diagnostic Report (Redacted)", md);
                } catch (Exception ex) {
                    addAssistantCard("Error", "Diagnostics failed: " + ex.getMessage(), true);
                }
                return true;
            }
            case "/export" -> {
                var rec = new ChatHistoryStore.SessionRecord(currentSessionId, currentSessionId,
                        System.currentTimeMillis(), Activator.getDefault().getOrCreateOrchestrator().getChatMode().label(),
                        "", currentSessionMessages);
                String md = ChatHistoryStore.exportMarkdown(rec);
                try {
                    java.nio.file.Path tmp = java.nio.file.Files.createTempFile("abapkit-session-", ".md");
                    java.nio.file.Files.writeString(tmp, md, java.nio.charset.StandardCharsets.UTF_8);
                    org.eclipse.ui.ide.IDE.openEditorOnFileStore(getSite().getPage(),
                            org.eclipse.core.filesystem.EFS.getLocalFileSystem().getStore(tmp.toFile().toURI()));
                } catch (Exception ex) {
                    addInfoCard("Exported Markdown", md);
                }
                return true;
            }
            case "/changes" -> {
                sendActualPrompt("#changes Review current git changes and pending edits for bugs, security, and Clean Core compliance. " + rest);
                return true;
            }
            case "/problems" -> {
                sendActualPrompt("#problems Inspect and fix current workspace/editor errors. " + rest);
                return true;
            }
            case "/commit" -> {
                try {
                    java.nio.file.Path ws = workspaceRootPath();
                    String diff = com.abapkit.core.LocalWorkspaceTools.gitStatus(ws, java.util.Map.of("include_diff", true));
                    sendActualPrompt("Write a concise Conventional Commit message for this diff:\n```diff\n" + diff + "\n```");
                } catch (Exception ex) {
                    addAssistantCard("Error", "Could not read git diff: " + ex.getMessage(), true);
                }
                return true;
            }
            case "/queue" -> {
                if (rest.isEmpty()) {
                    addInfoCard("Prompt Queue", "Queued: " + promptQueue.size() + "\nUsage: /queue <follow-up prompt to run after current turn>");
                } else {
                    promptQueue.addLast(rest);
                    updateStatus("Queued (" + promptQueue.size() + ") — will run after current turn");
                }
                return true;
            }
            case "/continue" -> {
                continueConversation();
                return true;
            }
            case "/retry" -> {
                retryLastPrompt();
                return true;
            }
            case "/compact" -> {
                if (busyState) {
                    updateStatus("Wait for the current run to finish before compacting");
                    return true;
                }
                updateStatus("Compacting conversation with a model summary...");
                AgentOrchestrator orchestrator = Activator.getDefault().getOrCreateOrchestrator();
                LlmConfig config = Activator.getDefault().loadLlmConfig();
                Thread worker = new Thread(() -> {
                    String res = orchestrator.compactWithModel(config);
                    Display.getDefault().asyncExec(() -> {
                        if (input == null || input.isDisposed()) return;
                        updateTokenBadge();
                        addInfoCard("Context Compacted", res);
                        updateStatus(res);
                    });
                }, "abapkit-compact");
                worker.setDaemon(true);
                worker.start();
                return true;
            }
            case "/stats" -> {
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                addInfoCard("Session Telemetry", o.getTelemetry().formatSummary(o.estimateContextTokens()));
                return true;
            }
            case "/checkpoints" -> {
                addInfoCard("SAP Edit Checkpoints (~/.abapkit/checkpoints/)", checkpointStore.formatList(15));
                return true;
            }
            case "/undo" -> {
                updateStatus("Restoring checkpoint…");
                String cpId = rest;
                Thread undoWorker = new Thread(() -> {
                    try {
                        String res = checkpointStore.restore(cpId, Activator.getDefault().getOrCreateMcpClient());
                        Display.getDefault().asyncExec(() -> {
                            addInfoCard("Checkpoint Rollback", res);
                            updateStatus("Rollback finished");
                        });
                    } catch (Exception ex) {
                        Display.getDefault().asyncExec(() -> addAssistantCard("Error", "Rollback failed: " + ex.getMessage(), true));
                    }
                }, "abapkit-undo");
                undoWorker.setDaemon(true);
                undoWorker.start();
                return true;
            }
            case "/memory" -> {
                String rules = ProjectRulesLoader.loadRules(workspaceRootPath());
                String body = memoryStore.load().toReadableText()
                        + (rules.isBlank() ? "" : "\n\n" + rules);
                addInfoCard("Persistent Memory & ABAPKIT.md Rules", body);
                return true;
            }
            case "/tr" -> {
                if (rest.isEmpty()) {
                    String curTr = memoryStore.load().preferredTransport();
                    addInfoCard("Target Transport Request", "Current: " + (curTr.isBlank() ? "(none pinned)" : curTr) + "\nUsage: /tr A4HK900123");
                } else {
                    try {
                        var snap = memoryStore.setPreferredTransport(rest);
                        addInfoCard("Memory Updated", "Pinned transport request: " + snap.preferredTransport());
                        updateStatus("Pinned TR: " + snap.preferredTransport());
                    } catch (Exception ex) {
                        addAssistantCard("Error", "Could not save transport memory: " + ex.getMessage(), true);
                    }
                }
                return true;
            }
            case "/dump" -> {
                sendActualPrompt("Run AnalyzeRuntimeError and GetDumpFullDetail to inspect the latest ST22 short dump, explain the exact root cause (exception class, failing line, variables/stack), and propose a Clean Core fix.");
                return true;
            }
            case "/debug" -> {
                String target = rest.isEmpty() ? "" : rest;
                sendActualPrompt("Run AnalyzeRuntimeError" + (target.isEmpty() ? "" : " for " + target)
                        + ", check active breakpoints and recent ST22 dumps, trace the failing code path, and suggest exact breakpoint lines or source fixes.");
                return true;
            }
            case "/test" -> {
                String cls = rest.isEmpty() ? "the active/recent class" : rest;
                sendActualPrompt("Generate or update ABAP Unit tests (local testclasses include) for " + cls
                        + ", activate, run RunUnitTests, and automatically fix any failing assertions or syntax errors.");
                return true;
            }
            case "/reload" -> {
                Activator.getDefault().resetMcpClient();
                updateStatus("MCP server reset — next prompt will spawn latest version");
                addInfoCard("MCP Hot-Reload", "Local MCP server process restarted cleanly. Next SAP call will load the latest dist/src/index.js.");
                probeActiveSapConnection();
                return true;
            }
            case "/pkg" -> {
                if (rest.isEmpty()) {
                    addInfoCard("Target Package", "Current: " + (memoryStore.load().preferredPackage().isBlank() ? "(none pinned)" : memoryStore.load().preferredPackage()) + "\nUsage: /pkg $TMP  or  /pkg $ZEWM");
                } else {
                    try {
                        var snap = memoryStore.setPreferredPackage(rest);
                        addInfoCard("Memory Updated", "Pinned target package: " + snap.preferredPackage());
                        updateStatus("Pinned package: " + snap.preferredPackage());
                    } catch (Exception ex) {
                        addAssistantCard("Error", "Could not save package memory: " + ex.getMessage(), true);
                    }
                }
                return true;
            }
            case "/remember" -> {
                if (rest.isEmpty()) {
                    addInfoCard("Remember", "Usage: /remember Always use CL_SALV_TABLE for ALV reports");
                } else {
                    try {
                        memoryStore.addNote(rest);
                        addInfoCard("Memory Updated", "Saved rule: " + rest);
                        updateStatus("Saved memory rule");
                    } catch (Exception ex) {
                        addAssistantCard("Error", "Could not save memory: " + ex.getMessage(), true);
                    }
                }
                return true;
            }
            case "/forget" -> {
                memoryStore.clear();
                Activator.getDefault().getOrCreateOrchestrator().resetSessionPackage();
                addInfoCard("Memory Cleared", "Cleared saved memory rules and pinned package.");
                updateStatus("Memory cleared");
                return true;
            }
            case "/agents" -> { toggleAgentsPanel(); return true; }
            case "/clear" -> { resetConversation(); return true; }
            case "/explain" -> { sendActualPrompt("Explain this ABAP code clearly, including side effects and SAP tables/APIs touched. " + rest); return true; }
            case "/fix" -> { sendActualPrompt("Find bugs or syntax issues in this ABAP code and provide a clean corrected version. " + rest); return true; }
            case "/review" -> { sendActualPrompt("Review this ABAP code for performance, Clean ABAP style, security, and exception handling. " + rest); return true; }
            case "/doc" -> {
                String target = rest.isEmpty() ? "the attached code or the active/recent object" : rest;
                sendActualPrompt("Document " + target + " for ABAP developers. Read the object first with the matching Get* tool (GetClass, GetProgram, GetCDS, GetFunction, GetTable, ...), "
                        + "or use the attached code. Then answer with: (1) a short purpose summary; (2) ABAP doc comment blocks (lines starting with '\"! ') for the class, program or interface and for each public method, form or function module, "
                        + "with @parameter, @returning and @raising tags where they apply; (3) the SAP tables, CDS views and APIs it uses. "
                        + "Do not change executable code. Show the doc comments and ask before writing them back to SAP.");
                return true;
            }
            case "/whereused" -> {
                String obj = rest.isEmpty() ? "the custom Z* object" : rest;
                sendActualPrompt("Search the SAP system for all references to " + obj + " using WhereUsed and CodeSearch.");
                return true;
            }
            case "/atc" -> {
                String variant = Activator.getDefault().getPreferenceStore().getString(PreferenceConstants.ATC_DEFAULT_VARIANT);
                if (variant == null || variant.isBlank()) variant = "DEFAULT";
                String target = rest.isEmpty() ? "the active/recent object" : rest;
                sendActualPrompt("Run ATC check (RunAtcCheck with variant '" + variant + "') on " + target + " and summarize P1/P2/P3 findings with recommended Clean Core fixes.");
                return true;
            }
            case "/verify" -> {
                sendActualPrompt("Spawn a read-only verifier sub-agent using spawn_agent to independently verify the work done: " + (rest.isEmpty() ? "check syntax, active state, and references." : rest));
                return true;
            }
            default -> {
                String customKey = cmd.startsWith("/") ? cmd.substring(1) : cmd;
                String template = ProjectRulesLoader.loadCustomCommands(workspaceRootPath()).get(customKey);
                if (template != null && !template.isBlank()) {
                    sendActualPrompt(rest.isEmpty() ? template : template + "\n\n" + rest);
                    return true;
                }
                return false;
            }
        }
    }

    // --- Drag & Drop, Panels, Pickers ---

    private void installDropTarget(Control control) {
        DropTarget dt = new DropTarget(control, DND.DROP_COPY | DND.DROP_MOVE | DND.DROP_DEFAULT);
        dt.setTransfer(new Transfer[]{FileTransfer.getInstance(), TextTransfer.getInstance()});
        dt.addDropListener(new DropTargetAdapter() {
            @Override public void dragEnter(DropTargetEvent event) { event.detail = DND.DROP_COPY; }
            @Override public void drop(DropTargetEvent event) {
                if (FileTransfer.getInstance().isSupportedType(event.currentDataType) && event.data instanceof String[] paths) {
                    for (String path : paths) attachFile(new File(path));
                } else if (TextTransfer.getInstance().isSupportedType(event.currentDataType) && event.data instanceof String text && !text.isBlank()) {
                    String preview = text.trim().split("\\r?\\n")[0];
                    if (preview.length() > 24) preview = preview.substring(0, 24) + "…";
                    attachments.add(new ContextAttachment("Snippet: " + preview, text));
                    renderChips();
                    updateStatus("Added dragged snippet to context");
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

    private void addPlanChecklistCard(List<PlanChecklistParser.PlanItem> items) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        Composite card = createAccentCard(messageFeed, bgElevated, borderSubtle, okColor, 8, 0);
        GridLayout cl = new GridLayout(1, false);
        cl.marginWidth = 12; cl.marginHeight = 6; cl.verticalSpacing = 2;
        card.setLayout(cl);
        Label hdr = new Label(card, SWT.NONE);
        hdr.setText("Plan Checklist (" + items.size() + " steps)");
        hdr.setFont(smallBoldFont);
        hdr.setBackground(bgElevated);
        hdr.setForeground(okColor);
        for (PlanChecklistParser.PlanItem it : items) {
            Label row = new Label(card, SWT.WRAP);
            String mark = it.done() ? "☑ " : (it.inProgress() ? "◉ " : "☐ ");
            row.setText(mark + it.text());
            row.setFont(smallFont);
            row.setBackground(bgElevated);
            row.setForeground(it.done() ? okColor : fgPrimary);
            row.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        }
    }

    private void openAtMentionMenu() {
        org.eclipse.swt.widgets.Menu menu = new org.eclipse.swt.widgets.Menu(getSite().getShell(), SWT.POP_UP);
        EditorBridge.ActiveEditorInfo ed = EditorBridge.inspectActiveEditor();
        if (ed != null) {
            org.eclipse.swt.widgets.MenuItem mi = new org.eclipse.swt.widgets.MenuItem(menu, SWT.PUSH);
            mi.setText("Active Editor: " + ed.fileName() + " [" + ed.origin().label + "]");
            mi.addListener(SWT.Selection, e -> attachActiveEditor());
        }
        java.nio.file.Path ws = workspaceRootPath();
        if (ws != null) {
            String listing = LocalWorkspaceTools.handleToolCall(ws, "LocalListFiles", Map.of("max_results", 15));
            for (String rel : listing.split("\\r?\\n")) {
                String clean = rel.trim();
                if (clean.isEmpty() || clean.startsWith("(") || clean.startsWith("ERROR:")) continue;
                org.eclipse.swt.widgets.MenuItem mi = new org.eclipse.swt.widgets.MenuItem(menu, SWT.PUSH);
                mi.setText(clean);
                mi.addListener(SWT.Selection, e -> attachFile(ws.resolve(clean).toFile()));
            }
        }
        if (menu.getItemCount() == 0) {
            org.eclipse.swt.widgets.MenuItem empty = new org.eclipse.swt.widgets.MenuItem(menu, SWT.PUSH);
            empty.setText("No open editors or workspace files found");
            empty.setEnabled(false);
        }
        menu.setVisible(true);
    }

    private void attachActiveEditor() {
        EditorBridge.ActiveEditorInfo info = EditorBridge.inspectActiveEditor();
        if (info == null) {
            updateStatus("No active text editor open");
            return;
        }
        String label = info.fileName() + " [" + info.origin().label + "]";
        attachments.add(new ContextAttachment(label, info.content()));
        renderChips();
        updateStatus("Attached " + label);
    }

    private void attachFile(File file) {
        if (file == null || !file.isFile()) return;
        try {
            byte[] bytes = Files.readAllBytes(file.toPath());
            String content = bytes.length > MAX_CONTEXT_FILE_BYTES
                    ? new String(bytes, 0, MAX_CONTEXT_FILE_BYTES, StandardCharsets.UTF_8) + "\n...(truncated)"
                    : new String(bytes, StandardCharsets.UTF_8);
            attachments.add(new ContextAttachment(file.getName(), content));
            renderChips();
            updateStatus("Attached: " + file.getName());
        } catch (Exception ex) {
            updateStatus("Could not attach " + file.getName());
        }
    }

    private void renderChips() {
        if (chipBar == null || chipBar.isDisposed()) return;
        for (Control c : chipBar.getChildren()) c.dispose();
        boolean show = !attachments.isEmpty();
        chipBar.setVisible(show);
        ((GridData) chipBar.getLayoutData()).exclude = !show;
        for (int i = 0; i < attachments.size(); i++) {
            final int idx = i;
            createPillButton(chipBar, attachments.get(i).label() + "  ×", false, () -> {
                if (idx < attachments.size()) { attachments.remove(idx); renderChips(); }
            });
        }
        chipBar.getParent().layout(true, true);
    }

    private void toggleKeyPanel() { setPanelVisible(keyPanel, !keyPanel.getVisible()); }
    private void toggleAgentsPanel() {
        boolean next = !agentsPanel.getVisible();
        if (next) refreshAgentsPanel();
        setPanelVisible(agentsPanel, next);
    }
    private void toggleHistoryPanel() {
        boolean next = !historyPanel.getVisible();
        if (next) refreshHistoryPanel();
        setPanelVisible(historyPanel, next);
    }
    private void setPanelVisible(Composite panel, boolean visible) {
        if (panel == null || panel.isDisposed()) return;
        panel.setVisible(visible);
        ((GridData) panel.getLayoutData()).exclude = !visible;
        panel.getParent().layout(true, true);
        if (panel == keyPanel && visible && inlineKeyInput != null && !inlineKeyInput.isDisposed()) {
            inlineKeyInput.setFocus();
        }
    }
    private void refreshAgentsPanel() {
        if (agentsBody != null && !agentsBody.isDisposed()) {
            agentsBody.setText(Activator.getDefault().getOrCreateSubAgentManager().summaryText());
            agentsPanel.getParent().layout(true, true);
        }
    }
    private void refreshHistoryPanel() {
        if (historyListHost == null || historyListHost.isDisposed()) return;
        for (Control c : historyListHost.getChildren()) c.dispose();
        String filter = (historySearchBox == null || historySearchBox.isDisposed())
                ? "" : historySearchBox.getText().trim().toLowerCase();
        List<SessionRecord> recent = historyStore.listRecent(30).stream()
                .filter(rec -> filter.isEmpty()
                        || rec.title().toLowerCase().contains(filter)
                        || (rec.sapSystem() != null && rec.sapSystem().toLowerCase().contains(filter))
                        || rec.messages().stream().anyMatch(m -> m.text().toLowerCase().contains(filter)))
                .limit(12)
                .toList();
        if (recent.isEmpty()) {
            Label empty = new Label(historyListHost, SWT.WRAP);
            empty.setText(filter.isEmpty() ? "No saved sessions in ~/.abapkit/history/ yet." : "No sessions match \"" + filter + "\".");
            empty.setFont(smallFont);
            empty.setBackground(bgElevated);
            empty.setForeground(fgMuted);
            empty.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        } else {
            var dtFmt = java.time.format.DateTimeFormatter.ofPattern("dd MMM HH:mm")
                    .withZone(java.time.ZoneId.systemDefault());
            for (SessionRecord rec : recent) {
                boolean active = rec.id().equals(currentSessionId);
                Composite row = new Composite(historyListHost, SWT.NONE);
                row.setBackground(bgElevated);
                row.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
                GridLayout rl = new GridLayout(2, false);
                rl.marginWidth = 0; rl.marginHeight = 0; rl.horizontalSpacing = 4;
                row.setLayout(rl);

                String sysTag = (rec.sapSystem() == null || rec.sapSystem().isBlank()) ? "" : " · " + rec.sapSystem();
                String label = (active ? "● " : "")
                        + dtFmt.format(java.time.Instant.ofEpochMilli(rec.updatedAtEpochMs()))
                        + " · " + rec.title()
                        + " [" + rec.mode() + sysTag + ", " + rec.messages().size() + "m]";
                if (label.length() > 64) label = label.substring(0, 63) + "…";
                Canvas openBtn = createPillButton(row, label, active, () -> restoreSession(rec));
                ((GridData) openBtn.getLayoutData()).grabExcessHorizontalSpace = true;
                ((GridData) openBtn.getLayoutData()).horizontalAlignment = SWT.FILL;

                createPillButton(row, "×", false, () -> {
                    historyStore.delete(rec.id());
                    refreshHistoryPanel();
                    updateStatus("Deleted session: " + rec.title());
                });
            }
        }
        historyPanel.getParent().layout(true, true);
    }

    private void restoreSession(SessionRecord rec) {
        if (rec == null) return;
        currentSessionId = rec.id();
        currentSessionMessages.clear();
        currentSessionMessages.addAll(rec.messages());
        List<LlmMessage> llmHistory = new ArrayList<>();
        clearFeed();
        hasMessages = false;
        for (StoredMessage msg : rec.messages()) {
            if ("user".equals(msg.role())) {
                addUserBubble(msg.text());
                llmHistory.add(LlmMessage.user(msg.text()));
                lastUserPrompt = msg.text();
            } else {
                addAssistantCard(
                        msg.modelLabel() == null || msg.modelLabel().isBlank() ? "AbapKit AI" : msg.modelLabel(),
                        msg.text(),
                        false
                );
                llmHistory.add(LlmMessage.assistant(msg.text(), List.of()));
            }
        }
        Activator.getDefault().getOrCreateOrchestrator().restoreConversationHistory(llmHistory);
        updateTokenBadge();
        setPanelVisible(historyPanel, false);
        updateStatus("Restored session (full context): " + rec.title());
    }

    private java.nio.file.Path workspaceRootPath() {
        try {
            var root = org.eclipse.core.resources.ResourcesPlugin.getWorkspace().getRoot();
            if (root != null && root.getLocation() != null) {
                return root.getLocation().toFile().toPath();
            }
        } catch (Exception ignored) {
            // Outside workspace
        }
        return null;
    }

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

    private void updateTokenBadge() {
        if (Display.getDefault().isDisposed()) return;
        Display.getDefault().asyncExec(() -> {
            if (tokenBadge == null || tokenBadge.isDisposed()) return;
            AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
            tokenBadge.setText(o.getTelemetry().compactBadge(o.estimateContextTokens()));
            tokenBadge.getParent().layout(true);
        });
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
            String sysLabel = active == null ? "" : active.displayLabel();
            historyStore.save(new SessionRecord(
                    currentSessionId,
                    title,
                    System.currentTimeMillis(),
                    Activator.getDefault().getOrCreateOrchestrator().getChatMode().label(),
                    sysLabel,
                    new ArrayList<>(currentSessionMessages)
            ));
        } catch (Exception ex) {
            PluginLog.warn("Failed to persist chat history", ex);
        }
    }

    private void probeActiveSapConnection() {
        SapSystemProfile active = Activator.getDefault().getActiveSapSystem();
        if (active == null || active.url() == null || active.url().isBlank()) {
            updateSapBadge("● Off", fgMuted);
            return;
        }
        SapConnectionConfig cfg = Activator.getDefault().loadSapConfig();
        boolean needsPassword = (cfg.sapPassword() == null || cfg.sapPassword().isEmpty())
                && !"1".equals(cfg.sncMode());
        if (needsPassword) {
            updateSapBadge("● Need pwd", warnColor);
            updateStatus("Found ADT project " + active.displayLabel() + " — click Manage to enter SAP password");
            return;
        }
        if (SapLogonGuard.isPaused(cfg)) {
            updateSapBadge("● Paused", warnColor);
            return;
        }
        updateSapBadge("● Checking…", fgMuted);
        Thread probe = new Thread(() -> {
            try (McpStdioClient client = new McpStdioClient(cfg, 12_000L)) {
                client.start();
                String res = client.callTool("SearchObject", Map.of("query", "T000", "maxResults", 1));
                String lower = res == null ? "" : res.toLowerCase();
                if (res == null || res.startsWith("ERROR:") || lower.contains("searchobject error:")
                        || lower.contains("unable to verify") || lower.contains("self-signed")
                        || lower.contains("certificate") || lower.contains("econnrefused")
                        || lower.contains("etimedout") || lower.contains("enotfound")) {
                    if (SapLogonGuard.isPaused(cfg)) {
                        updateSapBadge("● Paused", warnColor);
                    } else if (lower.contains("certificate") || lower.contains("unable to verify") || lower.contains("self-signed")) {
                        updateSapBadge("● TLS Error", errorColor);
                        updateStatus("TLS cert rejected — click Manage to set SAP_CA_FILE or disable TLS verify for dev");
                    } else {
                        updateSapBadge("● Disconnected", errorColor);
                    }
                } else {
                    updateSapBadge("● Connected", okColor);
                }
            } catch (Exception ex) {
                PluginLog.warn("SAP connection probe failed for " + active.displayLabel(), ex);
                updateSapBadge("● Disconnected", errorColor);
            }
        }, "abapkit-sap-probe");
        probe.setDaemon(true);
        probe.start();
    }

    private void updateSapBadge(String text, Color color) {
        if (Display.getDefault().isDisposed()) return;
        Display.getDefault().asyncExec(() -> {
            if (sapProbeBadge != null && !sapProbeBadge.isDisposed()) {
                sapProbeBadge.setText(text);
                sapProbeBadge.setForeground(color);
                sapProbeBadge.getParent().layout(true);
            }
        });
    }

    private void refreshSapPicker() {
        if (sapPicker == null || sapPicker.isDisposed()) return;
        sapProfiles = new ArrayList<>(Activator.getDefault().loadSapSystems());
        String activeId = Activator.getDefault().getActiveSapSystemId();
        updatingSapPicker = true;
        try {
            sapPicker.removeAll();
            if (sapProfiles.isEmpty()) {
                sapPicker.add(NO_SAP_OPTION);
                sapPicker.select(0);
                sapPicker.setEnabled(false);
            } else {
                int sel = 0;
                for (int i = 0; i < sapProfiles.size(); i++) {
                    sapPicker.add(sapProfiles.get(i).displayLabel());
                    if (sapProfiles.get(i).id().equals(activeId)) sel = i;
                }
                sapPicker.select(sel);
                sapPicker.setEnabled(true);
            }
        } finally {
            updatingSapPicker = false;
        }
        probeActiveSapConnection();
    }

    private void onSapPickerChanged() {
        if (updatingSapPicker || sapProfiles.isEmpty()) return;
        int idx = sapPicker.getSelectionIndex();
        if (idx >= 0 && idx < sapProfiles.size()) {
            SapSystemProfile chosen = sapProfiles.get(idx);
            Activator.getDefault().setActiveSapSystemId(chosen.id());
            updateStatus("Switched SAP system: " + chosen.displayLabel());
            probeActiveSapConnection();
        }
    }

    private void refreshModelPickerFromCache() {
        if (modelPicker == null || modelPicker.isDisposed()) return;
        boolean hasKey = Activator.getDefault().hasApiKey();
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        pickerModels = hasKey
                ? new ArrayList<>(ModelCatalogService.getCachedModels(cfg.provider(), cfg.effectiveBaseUrl()))
                : new ArrayList<>();
        updatingPicker = true;
        try {
            modelPicker.removeAll();
            if (!hasKey || pickerModels.isEmpty()) {
                modelPicker.add(hasKey ? "Click ↻ to load models" : NO_MODELS_OPTION);
                modelPicker.select(0);
                modelPicker.setEnabled(false);
            } else {
                modelPicker.add(AUTO_OPTION);
                int sel = 0;
                for (int i = 0; i < pickerModels.size(); i++) {
                    ModelInfo m = pickerModels.get(i);
                    modelPicker.add(m.id() + " · " + m.tier().name());
                    if (!cfg.autoModel() && m.id().equals(cfg.model())) sel = i + 1;
                }
                modelPicker.select(sel);
                modelPicker.setEnabled(true);
            }
        } finally {
            updatingPicker = false;
        }
        updateKeyDot();
    }

    private void onModelPickerChanged() {
        if (updatingPicker || pickerModels.isEmpty()) return;
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();
        int idx = modelPicker.getSelectionIndex();
        if (idx <= 0) {
            store.setValue(PreferenceConstants.LLM_AUTO_MODEL, true);
            updateStatus("Model: Auto (smart routing)");
        } else {
            ModelInfo m = pickerModels.get(idx - 1);
            store.setValue(PreferenceConstants.LLM_AUTO_MODEL, false);
            store.setValue(PreferenceConstants.LLM_MODEL, m.id());
            updateStatus("Model pinned: " + m.id());
        }
    }

    private void fetchLiveModels(boolean showErrors) {
        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        if (!Activator.getDefault().hasApiKey()) return;
        if (showErrors) updateStatus("Fetching live models from " + cfg.provider().label() + "…");
        Thread worker = new Thread(() -> {
            try {
                List<ModelInfo> models = Activator.getDefault()
                        .getModelCatalogService()
                        .fetchLiveModels(cfg.provider(), cfg.apiKey(), cfg.effectiveBaseUrl());
                Activator.getDefault().persistCachedModels(cfg.provider(), cfg.effectiveBaseUrl(), models);
                Display.getDefault().asyncExec(() -> {
                    refreshModelPickerFromCache();
                    updateStatus("Loaded " + models.size() + " live model(s)");
                });
            } catch (Exception ex) {
                if (showErrors) updateStatus(ex.getMessage() == null ? "Could not fetch models" : ex.getMessage());
            }
        }, "abapkit-chat-model-refresh");
        worker.setDaemon(true);
        worker.start();
    }

    private void updateKeyDot() {
        if (keyStatusDot == null || keyStatusDot.isDisposed()) return;
        if (Activator.getDefault().hasApiKey()) {
            LlmConfig cfg = Activator.getDefault().loadLlmConfig();
            keyStatusDot.setText("● " + cfg.provider().name().replace("_COMPATIBLE", ""));
            keyStatusDot.setForeground(okColor);
        } else {
            keyStatusDot.setText("● No key");
            keyStatusDot.setForeground(warnColor);
        }
        keyStatusDot.getParent().layout(true);
    }

    private void applyInlineKey() {
        String key = inlineKeyInput.getText().trim();
        if (key.isEmpty()) { inlineKeyStatus.setText("Please paste an API key first."); return; }
        boolean saveDefault = inlineDefaultCheck.getSelection();
        IPreferenceStore store = Activator.getDefault().getPreferenceStore();
        DetectedProvider det = ModelCatalogService.detectFromApiKey(key);
        if (det != null) {
            store.setValue(PreferenceConstants.LLM_PROVIDER, det.provider().name());
            store.setValue(PreferenceConstants.LLM_BASE_URL, det.baseUrl());
            store.setValue(PreferenceConstants.LLM_MODEL, det.provider().defaultModel());
        }
        ModelCatalogService.clearCache();
        Activator.getDefault().saveApiKey(key, saveDefault);
        inlineKeyInput.setText("");
        inlineKeyStatus.setText(saveDefault ? "Saved as default. Fetching models…" : "Session key set. Fetching models…");
        refreshModelPickerFromCache();
        fetchLiveModels(true);
        setPanelVisible(keyPanel, false);
    }

    private void clearInlineKey() {
        Activator.getDefault().clearSavedApiKey();
        inlineKeyInput.setText("");
        inlineKeyStatus.setText("Saved API key cleared from Secure Storage && current session.");
        refreshModelPickerFromCache();
        updateStatus("API key cleared");
    }

    private void clearFeed() {
        if (messageFeed == null || messageFeed.isDisposed()) return;
        for (Control c : messageFeed.getChildren()) c.dispose();
        welcomePane = null;
    }

    private void resetConversation() {
        persistCurrentSession();
        if (hasMessages && !lastUserPrompt.isBlank()) {
            String title = lastUserPrompt.length() > 42 ? lastUserPrompt.substring(0, 42) + "…" : lastUserPrompt;
            savedSessions.add(new SavedSession(title, LocalTime.now().format(TIME_FMT), currentTranscriptLog.toString()));
        }
        currentSessionId = "sess-" + System.currentTimeMillis();
        currentSessionMessages.clear();
        currentTranscriptLog.setLength(0);
        lastUserPrompt = "";
        AgentOrchestrator orch = Activator.getDefault().getOrCreateOrchestrator();
        orch.resetHistory();
        orch.getPermissionPolicy().resetSessionApprovals();
        attachments.clear();
        renderChips();
        showWelcomeState();
        updateStatus("New session started (permissions reset)");
    }

    private void openPreferences(String pageId) {
        PreferenceDialog dlg = PreferencesUtil.createPreferenceDialogOn(getSite().getShell(), pageId, null, null);
        if (dlg != null) { dlg.open(); refreshSapPicker(); refreshModelPickerFromCache(); }
    }

    private void refreshScrollLayout() {
        if (scroller == null || scroller.isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        int width = Math.max(200, scroller.getClientArea().width);
        Point pref = messageFeed.computeSize(width, SWT.DEFAULT, true);
        messageFeed.layout(true, true);
        scroller.setMinSize(width, pref.y);
        scroller.setOrigin(0, Math.max(0, pref.y - scroller.getClientArea().height));
    }

    @Override public void setFocus() { if (input != null && !input.isDisposed()) input.setFocus(); }

    private void submitCurrentInput() {
        if (input == null || input.isDisposed()) return;
        String text = input.getText().trim();
        if (text.isEmpty() && attachments.isEmpty()) return;
        input.setText("");
        sendPrompt(text);
    }

    public void sendPrompt(String rawPrompt) {
        if (rawPrompt != null && handleSlashCommand(rawPrompt)) return;
        sendActualPrompt(rawPrompt == null ? "" : rawPrompt);
    }

    private void sendActualPrompt(String rawPrompt) {
        if (!Activator.getDefault().hasApiKey()) {
            setPanelVisible(keyPanel, true);
            updateStatus("Add your API key above to start chatting");
            return;
        }
        if (busyState) {
            Activator.getDefault().getOrCreateOrchestrator().steer(rawPrompt);
            addUserBubble("↳ [Steer] " + rawPrompt);
            updateStatus("Steering injected into active run");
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
            renderChips();
        }
        fullPrompt.append(rawPrompt);

        String displayUserText = rawPrompt.isEmpty() ? "(Attached context)" : rawPrompt;
        currentSessionMessages.add(new StoredMessage("user", displayUserText, ""));
        addUserBubble(displayUserText);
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
        orchestrator.setOnTodosUpdate(items -> Display.getDefault().asyncExec(() -> {
            StringBuilder sb = new StringBuilder();
            for (var it : items) {
                String st = String.valueOf(it.getOrDefault("status", "not-started"));
                String icon = "completed".equals(st) ? "☑ " : "in-progress".equals(st) ? "◐ " : "☐ ";
                sb.append(icon).append(it.getOrDefault("title", "")).append('\n');
            }
            addInfoCard("Tasks Checklist", sb.toString().trim());
        }));
        orchestrator.setOnPlanCreated(plan -> Display.getDefault().asyncExec(() -> {
            String title = String.valueOf(plan.getOrDefault("title", "Implementation Plan"));
            StringBuilder sb = new StringBuilder();
            if (plan.get("summary") != null) sb.append(plan.get("summary")).append("\n\n");
            if (plan.get("steps") instanceof List<?> st) {
                int i = 1;
                for (Object s : st) sb.append(i++).append(". ").append(s).append('\n');
            }
            addInfoCard("Plan: " + title + "  (Switch to Agent mode to execute)", sb.toString().trim());
        }));
        orchestrator.setOnWorkflowDiagram(spec -> Display.getDefault().asyncExec(() ->
                new WorkflowSvgDialog(getSite().getShell(), spec).open()));
        orchestrator.setOnSwitchMode(m -> Display.getDefault().asyncExec(() -> {
            for (ChatMode cm : ChatMode.values()) {
                if (cm.label().equalsIgnoreCase(m) || cm.name().equalsIgnoreCase(m)) {
                    if (modePicker != null && !modePicker.isDisposed()) modePicker.select(cm.ordinal());
                    orchestrator.setChatMode(cm);
                    Activator.getDefault().setDefaultChatMode(cm);
                    break;
                }
            }
        }));
        orchestrator.setOnAskQuestions(qs -> {
            java.util.concurrent.CompletableFuture<java.util.Map<String, String>> cf = new java.util.concurrent.CompletableFuture<>();
            Display.getDefault().asyncExec(() -> {
                java.util.Map<String, String> ans = new java.util.LinkedHashMap<>();
                for (var q : qs) {
                    String qId = String.valueOf(q.getOrDefault("id", "q"));
                    String qText = String.valueOf(q.getOrDefault("question", "Question"));
                    org.eclipse.jface.dialogs.InputDialog dlg = new org.eclipse.jface.dialogs.InputDialog(
                            getSite().getShell(), "AbapKit AI — Clarifying Question", qText, "", null);
                    if (dlg.open() == org.eclipse.jface.window.Window.OK) ans.put(qId, dlg.getValue());
                }
                cf.complete(ans);
            });
            try { return cf.get(); } catch (Exception ex) { return java.util.Map.of(); }
        });
        var parsedPrompt = com.abapkit.core.ContextReferenceResolver.parse(rawPrompt);
        orchestrator.setActiveParticipant(parsedPrompt.participant());
        var studioSnap = com.abapkit.core.CustomizationsManager.loadWorkspace(workspaceRootPath());
        EditorBridge.ActiveEditorInfo edCtx = parsedPrompt.references().isEmpty() ? null : EditorBridge.inspectActiveEditor();
        String gitDiffForRef = "";
        if (parsedPrompt.references().stream().anyMatch(r -> "changes".equals(r.kind())) && workspaceRootPath() != null) {
            try { gitDiffForRef = com.abapkit.core.LocalWorkspaceTools.gitStatus(workspaceRootPath(), java.util.Map.of("include_diff", true)); } catch (Exception ignored) {}
        }
        var refBlocks = com.abapkit.core.ContextReferenceResolver.resolveBlocks(
                parsedPrompt, workspaceRootPath(), studioSnap,
                edCtx == null ? "" : edCtx.content(), edCtx == null ? "" : edCtx.content(), "", gitDiffForRef);
        if (!refBlocks.isEmpty()) {
            fullPrompt.insert(0, String.join("\n\n", refBlocks) + "\n\n");
            addActivityChip("Resolved " + refBlocks.size() + " #reference(s)");
        }
        if (modePicker != null && !modePicker.isDisposed()) {
            ChatMode selectedMode = ChatMode.values()[Math.max(0, modePicker.getSelectionIndex())];
            SapSystemProfile activeSys = Activator.getDefault().getActiveSapSystem();
            ChatMode safeMode = safetyPolicy.clampMode(activeSys, selectedMode);
            if (safeMode != selectedMode) {
                modePicker.select(safeMode.ordinal());
                addActivityChip("Safety lock (" + SystemSafetyPolicy.inferTier(activeSys) + "): clamped mode to " + safeMode.label());
            }
            orchestrator.setChatMode(safeMode);
            Activator.getDefault().setDefaultChatMode(safeMode);
        }
        orchestrator.setSapSystemConfigured(Activator.getDefault().getActiveSapSystem() != null);
        String finalPrompt = fullPrompt.toString();
        long startedMs = System.currentTimeMillis();

        Job job = new Job("AbapKit AI") {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    String answer = orchestrator.ask(
                            llmCfg,
                            finalPrompt,
                            msg -> {
                                updateStatus(msg);
                                if (msg.startsWith("Auto ->") || msg.startsWith("✗ ") || msg.startsWith("Tools: ")
                                        || msg.startsWith("Calling tool:") || msg.startsWith("Approved:")
                                        || msg.startsWith("Denied") || msg.startsWith("Blocked")
                                        || msg.startsWith("[agent-")) {
                                    Display.getDefault().asyncExec(() -> addActivityChip(msg));
                                }
                            },
                            delta -> Display.getDefault().asyncExec(() -> appendStreamingDelta(delta))
                    );
                    long elapsedMs = System.currentTimeMillis() - startedMs;
                    String secs = String.format("%.1fs", elapsedMs / 1000.0);
                    var decision = orchestrator.getLastRoutingDecision();
                    String header = decision != null
                            ? "AbapKit AI · " + decision.modelId() + " · " + secs
                            : "AbapKit AI · " + secs;
                    Display.getDefault().asyncExec(() -> {
                        disposeStreamingCard();
                        collapseThoughtDrawer("Thought process");
                        currentSessionMessages.add(new StoredMessage("assistant", answer, header));
                        persistCurrentSession();
                        addAssistantCard(header, answer, false);
                        // In Agent mode, auto-apply code blocks to an empty local workspace file
                        if (orchestrator.getChatMode() == ChatMode.AGENT_AUTO) {
                            List<String> blocks = EditorBridge.extractCodeBlocks(answer);
                            EditorBridge.ActiveEditorInfo ed = EditorBridge.inspectActiveEditor();
                            if (!blocks.isEmpty() && ed != null && ed.origin() == EditorBridge.EditorOrigin.LOCAL_FILE && ed.content().trim().isEmpty()) {
                                String status = EditorBridge.applyToActiveEditor(getSite().getShell(), String.join("\n\n", blocks), false);
                                addActivityChip(status);
                                setBusy(false, status);
                                return;
                            }
                        }
                        setBusy(false, "Ready");
                        updateTokenBadge();
                        drainNextQueuedPrompt();
                    });
                } catch (Exception ex) {
                    String errMsg = ex.getMessage() == null ? ex.toString() : ex.getMessage();
                    PluginLog.error("AbapKit AI chat request failed", ex);
                    Display.getDefault().asyncExec(() -> {
                        disposeStreamingCard();
                        collapseThoughtDrawer("Thought process (failed)");
                        addAssistantCard("Error", errMsg, true);
                        setBusy(false, "Error");
                        drainNextQueuedPrompt();
                    });
                }
                return Status.OK_STATUS;
            }
        };
        job.setUser(false);
        job.schedule();
    }

    private void continueConversation() {
        if (busyState) {
            updateStatus("Agent is still running");
            return;
        }
        sendActualPrompt("Continue from where you stopped and complete all remaining steps, activation, checks, and verification.");
    }

    private void retryLastPrompt() {
        if (busyState) {
            updateStatus("Agent is still running");
            return;
        }
        if (lastUserPrompt == null || lastUserPrompt.isBlank()) {
            updateStatus("No previous prompt to retry");
            return;
        }
        sendPrompt(lastUserPrompt);
    }

    private void drainNextQueuedPrompt() {
        String next = promptQueue.pollFirst();
        if (next != null && !next.isBlank()) {
            Display.getDefault().asyncExec(() -> sendPrompt(next));
        }
    }

    private void appendStreamingDelta(String delta) {
        if (Display.getDefault().isDisposed() || messageFeed == null || messageFeed.isDisposed()) return;
        dismissWelcomeIfNeeded();
        if (streamingCard == null || streamingCard.isDisposed()) {
            streamingBuffer.setLength(0);
            lastStreamRenderMs = 0L;
            streamingCard = createAccentCard(messageFeed, bgAssistantCard, borderSubtle, okColor, 10, 0);
            GridLayout cl = new GridLayout(1, false);
            cl.marginWidth = 14; cl.marginHeight = 9; cl.verticalSpacing = 4;
            streamingCard.setLayout(cl);
            Label role = new Label(streamingCard, SWT.NONE);
            role.setText("◆ AbapKit AI (streaming…)");
            role.setFont(smallBoldFont);
            role.setBackground(bgAssistantCard);
            role.setForeground(okColor);
            streamingTextWidget = new org.eclipse.swt.custom.StyledText(streamingCard, SWT.MULTI | SWT.WRAP | SWT.READ_ONLY);
            streamingTextWidget.setBackground(bgAssistantCard);
            streamingTextWidget.setForeground(fgPrimary);
            streamingTextWidget.setEditable(false);
            streamingTextWidget.setCaret(null);
            streamingTextWidget.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        }
        streamingBuffer.append(delta);
        long now = System.currentTimeMillis();
        if (streamingTextWidget != null && !streamingTextWidget.isDisposed() && (now - lastStreamRenderMs > 75 || delta.contains("\n"))) {
            lastStreamRenderMs = now;
            streamingTextWidget.setText(streamingBuffer.toString().replaceAll("\\*\\*([^*]+)\\*\\*", "$1"));
            refreshScrollLayout();
        }
    }

    private void disposeStreamingCard() {
        if (streamingCard != null && !streamingCard.isDisposed()) {
            streamingCard.dispose();
        }
        streamingCard = null;
        streamingTextWidget = null;
        streamingBuffer.setLength(0);
    }

    private long busyStartedAt = 0L;
    private String lastBusyStatus = "Working…";

    private void setBusy(boolean busy, String status) {
        busyState = busy;
        lastBusyStatus = status == null || status.isBlank() ? "Working…" : status;
        if (busy) busyStartedAt = System.currentTimeMillis();
        if (Display.getDefault().isDisposed()) return;
        Display.getDefault().asyncExec(() -> {
            if (stopBtn != null && !stopBtn.isDisposed()) {
                stopBtn.setVisible(busy);
                ((GridData) stopBtn.getLayoutData()).exclude = !busy;
            }
            if (sendBtn != null && !sendBtn.isDisposed()) {
                sendBtn.setData("label", busy ? "Running…" : "Send");
                sendBtn.setToolTipText(busy ? "AI is working — click Stop to cancel" : "Send prompt (Enter)");
                if (sendBtn.getLayoutData() instanceof GridData gd) {
                    gd.widthHint = busy ? 76 : 48;
                }
                sendBtn.redraw();
                sendBtn.getParent().layout(true);
            }
            updateStatusInternal(lastBusyStatus);
            if (busy) {
                scheduleBusyTimer();
            }
        });
    }

    private void scheduleBusyTimer() {
        Display d = Display.getDefault();
        if (d.isDisposed()) return;
        d.timerExec(1000, () -> {
            if (!busyState || d.isDisposed()) return;
            long secs = Math.max(1, (System.currentTimeMillis() - busyStartedAt) / 1000L);
            if (statusLabel != null && !statusLabel.isDisposed()) {
                statusLabel.setText(lastBusyStatus + " (" + secs + "s)");
            }
            scheduleBusyTimer();
        });
    }

    private void updateStatus(String msg) {
        if (Display.getDefault().isDisposed()) return;
        Display.getDefault().asyncExec(() -> updateStatusInternal(msg));
    }

    private void updateStatusInternal(String msg) {
        if (statusLabel != null && !statusLabel.isDisposed()) statusLabel.setText(msg);
        if (statusDot != null && !statusDot.isDisposed()) {
            statusDot.setForeground("Error".equals(msg) ? errorColor : okColor);
        }
    }

    private void disposeResources() {
        for (Color c : new Color[]{
                bgMain, bgSurface, bgElevated, bgUserCard, bgAssistantCard, bgChip,
                bgComposer, bgErrorCard, bgApprovalCard, bgHover, borderSubtle, fgPrimary, fgMuted,
                accent, accentHover, accentFg, okColor, warnColor, errorColor,
                codeBg, codeHeaderBg, kwColor, strColor, commentColor
        }) {
            if (c != null && !c.isDisposed()) c.dispose();
        }
        for (Font f : new Font[]{boldFont, italicFont, monoFont, smallFont, smallBoldFont, titleFont}) {
            if (f != null && !f.isDisposed()) f.dispose();
        }
    }
}
