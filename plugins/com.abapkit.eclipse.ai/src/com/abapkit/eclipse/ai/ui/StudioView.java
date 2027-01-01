package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.CustomizationsManager;
import com.abapkit.core.CustomizationsManager.AgentDefinition;
import com.abapkit.core.CustomizationsManager.DiagnosticItem;
import com.abapkit.core.CustomizationsManager.PromptFile;
import com.abapkit.core.CustomizationsManager.SkillDefinition;
import com.abapkit.core.CustomizationsManager.StudioSnapshot;
import com.abapkit.core.MultiMcpManager;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import java.io.File;
import java.nio.file.Path;
import java.util.List;
import org.eclipse.core.filesystem.EFS;
import org.eclipse.core.filesystem.IFileStore;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.window.Window;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Text;
import org.eclipse.swt.widgets.Tree;
import org.eclipse.swt.widgets.TreeItem;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.ide.IDE;
import org.eclipse.ui.part.ViewPart;

/**
 * Native Eclipse SWT Studio view for Custom Agents, Prompt Files, Skills (SKILL.md +
 * bare folder diagnostics), Scoped Instructions, Knowledge Files, Lifecycle Hooks,
 * and external MCP servers.
 *
 * Combines microsoft/vscode-copilot-chat customizations with
 * microsoft/vscode-copilotstudio's agent authoring, validation & export/import.
 */
public class StudioView extends ViewPart {
    public static final String ID = "com.abapkit.eclipse.ai.ui.StudioView";

    private Tree tree;
    private Label diagLabel;
    private Text filterBox;
    private Color bgMain;
    private Color bgSurface;
    private Color fgPrimary;
    private Color fgMuted;
    private Color accent;
    private Color okColor;
    private Color warnColor;
    private Color errorColor;
    private Font boldFont;
    private Font smallFont;

    @Override
    public void createPartControl(Composite parent) {
        initTheme(parent.getDisplay(), parent);
        parent.setBackground(bgMain);
        GridLayout rootGl = new GridLayout(1, false);
        rootGl.marginWidth = 0; rootGl.marginHeight = 0; rootGl.verticalSpacing = 0;
        parent.setLayout(rootGl);

        Composite header = new Composite(parent, SWT.NONE);
        header.setBackground(bgSurface);
        header.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout hl = new GridLayout(2, false);
        hl.marginWidth = 10; hl.marginHeight = 8; hl.horizontalSpacing = 8;
        header.setLayout(hl);

        Label title = new Label(header, SWT.NONE);
        title.setText("◆ AbapKit Studio");
        title.setFont(boldFont);
        title.setBackground(bgSurface);
        title.setForeground(fgPrimary);
        title.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        diagLabel = new Label(header, SWT.NONE);
        diagLabel.setFont(smallFont);
        diagLabel.setBackground(bgSurface);
        diagLabel.setForeground(okColor);
        diagLabel.setText("● 0 diagnostics");

        Composite bar = new Composite(parent, SWT.NONE);
        bar.setBackground(bgSurface);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout bl = new GridLayout(6, false);
        bl.marginWidth = 10; bl.marginHeight = 4; bl.horizontalSpacing = 5;
        bar.setLayout(bl);

        makeBtn(bar, "+ Agent", () -> scaffold("agent"));
        makeBtn(bar, "+ Prompt", () -> scaffold("prompt"));
        makeBtn(bar, "+ Skill", () -> scaffold("skill"));
        makeBtn(bar, "Export", this::exportAgent);
        makeBtn(bar, "Import", this::importAgent);
        makeBtn(bar, "Refresh", this::refresh);

        Composite filterWrap = new Composite(parent, SWT.NONE);
        filterWrap.setBackground(bgMain);
        filterWrap.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout fwl = new GridLayout(1, false);
        fwl.marginWidth = 10; fwl.marginHeight = 6;
        filterWrap.setLayout(fwl);

        filterBox = new Text(filterWrap, SWT.BORDER | SWT.SEARCH);
        filterBox.setMessage("Filter agents, prompts, skills, knowledge, hooks…");
        filterBox.setBackground(bgSurface);
        filterBox.setForeground(fgPrimary);
        filterBox.setFont(smallFont);
        filterBox.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        filterBox.addModifyListener(e -> refresh());

        tree = new Tree(parent, SWT.SINGLE | SWT.FULL_SELECTION);
        tree.setBackground(bgMain);
        tree.setForeground(fgPrimary);
        tree.setLayoutData(new GridData(GridData.FILL_BOTH));
        tree.addListener(SWT.MouseDoubleClick, e -> openSelected());

        parent.addDisposeListener(e -> disposeResources());
        refresh();
    }

    private void initTheme(Display display, Composite parent) {
        RGB base = parent.getBackground().getRGB();
        int luma = (base.red * 299 + base.green * 587 + base.blue * 114) / 1000;
        boolean dark = luma < 140 || Display.isSystemDarkTheme();
        if (dark) {
            bgMain = new Color(display, 20, 22, 26);
            bgSurface = new Color(display, 26, 29, 36);
            fgPrimary = new Color(display, 238, 241, 246);
            fgMuted = new Color(display, 148, 156, 174);
            accent = new Color(display, 96, 165, 250);
            okColor = new Color(display, 52, 211, 153);
            warnColor = new Color(display, 251, 191, 36);
            errorColor = new Color(display, 248, 113, 113);
        } else {
            bgMain = new Color(display, 246, 248, 252);
            bgSurface = new Color(display, 255, 255, 255);
            fgPrimary = new Color(display, 24, 28, 36);
            fgMuted = new Color(display, 96, 106, 122);
            accent = new Color(display, 37, 99, 235);
            okColor = new Color(display, 16, 185, 129);
            warnColor = new Color(display, 217, 119, 6);
            errorColor = new Color(display, 220, 38, 38);
        }
        FontData fd = display.getSystemFont().getFontData()[0];
        boldFont = new Font(display, new FontData(fd.getName(), fd.getHeight(), SWT.BOLD));
        smallFont = new Font(display, new FontData(fd.getName(), Math.max(8, fd.getHeight() - 1), SWT.NORMAL));
    }

    private void disposeResources() {
        for (Color c : new Color[]{bgMain, bgSurface, fgPrimary, fgMuted, accent, okColor, warnColor, errorColor}) {
            if (c != null && !c.isDisposed()) c.dispose();
        }
        for (Font f : new Font[]{boldFont, smallFont}) {
            if (f != null && !f.isDisposed()) f.dispose();
        }
    }

    private Button makeBtn(Composite parent, String label, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(label.replace("&", "&&"));
        b.setFont(smallFont);
        b.addListener(SWT.Selection, e -> action.run());
        return b;
    }

    private boolean matchesFilter(String text, String q) {
        return q.isEmpty() || (text != null && text.toLowerCase().contains(q));
    }

    private Path workspaceRoot() {
        try {
            var root = ResourcesPlugin.getWorkspace().getRoot();
            if (root != null && root.getLocation() != null) {
                return root.getLocation().toFile().toPath();
            }
        } catch (Exception ignored) {}
        return null;
    }

    public void refresh() {
        if (tree == null || tree.isDisposed()) return;
        tree.removeAll();
        String q = (filterBox == null || filterBox.isDisposed()) ? "" : filterBox.getText().trim().toLowerCase();
        Path ws = workspaceRoot();
        StudioSnapshot snap = CustomizationsManager.loadWorkspace(ws);

        TreeItem agentsNode = addGroup("Agents (" + snap.agents().size() + ")");
        for (AgentDefinition a : snap.agents()) {
            String txt = a.name() + "  [" + a.mode() + (a.builtin() ? " · built-in" : "") + "]";
            if (!matchesFilter(txt + " " + a.description(), q)) continue;
            TreeItem ti = new TreeItem(agentsNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(a.builtin() ? okColor : fgPrimary);
            ti.setData(a);
        }

        TreeItem promptsNode = addGroup("Prompts (" + snap.prompts().size() + ")");
        for (PromptFile p : snap.prompts()) {
            String txt = "/" + p.name() + " — " + p.description();
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(promptsNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(fgPrimary);
            ti.setData(p);
        }

        TreeItem skillsNode = addGroup("Skills (" + snap.skills().size() + ")");
        for (SkillDefinition s : snap.skills()) {
            String txt = (s.missingSkillMd() ? "⚠ " : "") + s.name() + " — " + s.description();
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(skillsNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(s.missingSkillMd() ? warnColor : fgPrimary);
            ti.setData(s);
        }

        TreeItem instrNode = addGroup("Instructions (" + snap.instructions().size() + ")");
        for (var i : snap.instructions()) {
            String txt = i.label() + (i.applyTo() == null ? " [always]" : " [" + i.applyTo() + "]");
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(instrNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(fgMuted);
            ti.setData(i.filePath());
        }

        TreeItem knowNode = addGroup("Knowledge Files (" + snap.knowledge().size() + ")");
        for (var k : snap.knowledge()) {
            String txt = k.relativePath() + " (" + Math.max(1, k.sizeBytes() / 1024) + " KB)";
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(knowNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(fgPrimary);
            ti.setData(k.filePath());
        }

        TreeItem hooksNode = addGroup("Hooks (" + snap.hooks().size() + ")");
        for (var h : snap.hooks()) {
            String txt = h.event() + (h.matcher() == null ? "" : " (" + h.matcher() + ")") + " -> " + h.command();
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(hooksNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(fgMuted);
        }

        var extMcp = MultiMcpManager.loadWorkspaceConfigs(ws);
        TreeItem mcpNode = addGroup("MCP Servers (" + (1 + extMcp.size()) + ")");
        if (matchesFilter("abapkit-mcp built-in SAP ADT 286 tools", q)) {
            TreeItem built = new TreeItem(mcpNode, SWT.NONE);
            built.setText("abapkit-mcp (built-in · 286 tools)");
            built.setForeground(okColor);
        }
        for (var m : extMcp) {
            String txt = m.id() + " [" + (m.enabled() ? "enabled" : "disabled") + "] — " + m.command();
            if (!matchesFilter(txt, q)) continue;
            TreeItem ti = new TreeItem(mcpNode, SWT.NONE);
            ti.setText(txt);
            ti.setForeground(m.enabled() ? fgPrimary : fgMuted);
        }

        if (!snap.diagnostics().isEmpty()) {
            TreeItem diagNode = addGroup("Diagnostics (" + snap.diagnostics().size() + ")");
            diagNode.setForeground(warnColor);
            for (DiagnosticItem d : snap.diagnostics()) {
                TreeItem ti = new TreeItem(diagNode, SWT.NONE);
                ti.setText("[" + d.severity() + "] " + d.message());
                ti.setForeground("error".equalsIgnoreCase(d.severity()) ? errorColor : warnColor);
            }
            diagNode.setExpanded(true);
        }

        agentsNode.setExpanded(true);
        skillsNode.setExpanded(true);
        if (!q.isEmpty()) {
            promptsNode.setExpanded(true);
            instrNode.setExpanded(true);
            knowNode.setExpanded(true);
            hooksNode.setExpanded(true);
            mcpNode.setExpanded(true);
        }
        int dCount = snap.diagnostics().size();
        diagLabel.setText((dCount == 0 ? "● " : "⚠ ") + dCount + " diagnostic" + (dCount == 1 ? "" : "s"));
        diagLabel.setForeground(dCount == 0 ? okColor : warnColor);
        diagLabel.getParent().layout(true);
    }

    private TreeItem addGroup(String title) {
        TreeItem ti = new TreeItem(tree, SWT.NONE);
        ti.setText(title.replace("&", "&&"));
        ti.setFont(boldFont);
        ti.setForeground(accent);
        return ti;
    }

    private void openSelected() {
        TreeItem[] sel = tree.getSelection();
        if (sel.length == 0) return;
        Object data = sel[0].getData();
        try {
            if (data instanceof Path p) {
                openFileInEclipse(p);
            } else if (data instanceof AgentDefinition a) {
                if (a.filePath() != null) {
                    openFileInEclipse(a.filePath());
                } else {
                    Activator.getDefault().getOrCreateOrchestrator().setActiveAgent(a);
                    MessageDialog.openInformation(getSite().getShell(), "Agent Activated", "Active agent set to: " + a.name() + " (" + a.mode() + ")");
                }
            } else if (data instanceof PromptFile p) {
                if (p.filePath() != null) {
                    openFileInEclipse(p.filePath());
                } else {
                    IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                    ChatView view = (ChatView) page.showView("com.abapkit.eclipse.ai.ui.ChatView");
                    view.sendPrompt(p.body());
                }
            } else if (data instanceof SkillDefinition s) {
                if (s.missingSkillMd() && s.dirPath() != null) {
                    Path fp = CustomizationsManager.scaffoldSkill(s.dirPath(), s.name(), "");
                    refresh();
                    openFileInEclipse(fp);
                } else if (s.skillFilePath() != null) {
                    openFileInEclipse(s.skillFilePath());
                }
            }
        } catch (Exception ex) {
            PluginLog.error("StudioView open failed", ex);
            MessageDialog.openError(getSite().getShell(), "Open Failed", ex.getMessage());
        }
    }

    private void openFileInEclipse(Path filePath) throws Exception {
        File f = filePath.toFile();
        if (!f.exists()) return;
        IFileStore store = EFS.getLocalFileSystem().getStore(f.toURI());
        IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
        IDE.openEditorOnFileStore(page, store);
    }

    private void scaffold(String kind) {
        Path ws = workspaceRoot();
        if (ws == null) {
            MessageDialog.openWarning(getSite().getShell(), "No Workspace", "Open an Eclipse workspace folder first.");
            return;
        }
        InputDialog dlg = new InputDialog(getSite().getShell(), "New " + kind, "Enter name for the new " + kind + ":", "", null);
        if (dlg.open() != Window.OK || dlg.getValue().trim().isEmpty()) return;
        String name = dlg.getValue().trim();
        try {
            Path created = switch (kind) {
                case "agent" -> CustomizationsManager.scaffoldAgent(ws, name, "Edit");
                case "prompt" -> CustomizationsManager.scaffoldPrompt(ws, name);
                default -> CustomizationsManager.scaffoldSkill(ws.resolve(".abapkit").resolve("skills").resolve(name.toLowerCase().replaceAll("[^a-z0-9_-]+", "-")), name, "");
            };
            refresh();
            openFileInEclipse(created);
        } catch (Exception ex) {
            PluginLog.error("Failed to scaffold " + kind, ex);
            MessageDialog.openError(getSite().getShell(), "Scaffold Failed", ex.getMessage());
        }
    }

    private void exportAgent() {
        Path ws = workspaceRoot();
        if (ws == null) return;
        StudioSnapshot snap = CustomizationsManager.loadWorkspace(ws);
        AgentDefinition active = Activator.getDefault().getOrCreateOrchestrator().getActiveAgent();
        AgentDefinition chosen = active != null ? active : snap.agents().get(0);
        DirectoryDialog dd = new DirectoryDialog(getSite().getShell());
        dd.setMessage("Choose folder to export agent package (" + chosen.name() + ")");
        String out = dd.open();
        if (out == null || out.isBlank()) return;
        try {
            Path target = Path.of(out, chosen.name().toLowerCase().replaceAll("[^a-z0-9_-]+", "-"));
            List<Path> files = CustomizationsManager.exportAgentPackage(ws, target, chosen);
            MessageDialog.openInformation(getSite().getShell(), "Exported Agent Package",
                    "Exported " + files.size() + " item(s) to:\n" + target);
        } catch (Exception ex) {
            PluginLog.error("Export agent failed", ex);
            MessageDialog.openError(getSite().getShell(), "Export Failed", ex.getMessage());
        }
    }

    private void importAgent() {
        Path ws = workspaceRoot();
        if (ws == null) return;
        DirectoryDialog dd = new DirectoryDialog(getSite().getShell());
        dd.setMessage("Select exported agent package folder (containing agent.yaml)");
        String src = dd.open();
        if (src == null || src.isBlank()) return;
        try {
            int n = CustomizationsManager.importAgentPackage(Path.of(src), ws);
            refresh();
            MessageDialog.openInformation(getSite().getShell(), "Imported Agent Package",
                    "Imported " + n + " section(s) into .abapkit/");
        } catch (Exception ex) {
            PluginLog.error("Import agent failed", ex);
            MessageDialog.openError(getSite().getShell(), "Import Failed", ex.getMessage());
        }
    }

    @Override
    public void setFocus() {
        if (tree != null && !tree.isDisposed()) tree.setFocus();
    }
}
