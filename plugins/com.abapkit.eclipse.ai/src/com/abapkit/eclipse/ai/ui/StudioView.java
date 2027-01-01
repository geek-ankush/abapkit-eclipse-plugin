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
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.DirectoryDialog;
import org.eclipse.swt.widgets.Label;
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

    @Override
    public void createPartControl(Composite parent) {
        parent.setLayout(new GridLayout(1, false));

        Composite bar = new Composite(parent, SWT.NONE);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        bar.setLayout(new GridLayout(6, false));

        makeBtn(bar, "+ Agent", () -> scaffold("agent"));
        makeBtn(bar, "+ Prompt", () -> scaffold("prompt"));
        makeBtn(bar, "+ Skill", () -> scaffold("skill"));
        makeBtn(bar, "Export", this::exportAgent);
        makeBtn(bar, "Import", this::importAgent);
        makeBtn(bar, "Refresh", this::refresh);

        diagLabel = new Label(parent, SWT.NONE);
        diagLabel.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        diagLabel.setText("0 diagnostics");

        tree = new Tree(parent, SWT.BORDER | SWT.SINGLE);
        tree.setLayoutData(new GridData(GridData.FILL_BOTH));
        tree.addListener(SWT.MouseDoubleClick, e -> openSelected());

        refresh();
    }

    private Button makeBtn(Composite parent, String label, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(label.replace("&", "&&"));
        b.addListener(SWT.Selection, e -> action.run());
        return b;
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
        Path ws = workspaceRoot();
        StudioSnapshot snap = CustomizationsManager.loadWorkspace(ws);

        TreeItem agentsNode = addGroup("Agents (" + snap.agents().size() + ")");
        for (AgentDefinition a : snap.agents()) {
            TreeItem ti = new TreeItem(agentsNode, SWT.NONE);
            ti.setText(a.name() + "  [" + a.mode() + (a.builtin() ? " · built-in" : "") + "]");
            ti.setData(a);
        }

        TreeItem promptsNode = addGroup("Prompts (" + snap.prompts().size() + ")");
        for (PromptFile p : snap.prompts()) {
            TreeItem ti = new TreeItem(promptsNode, SWT.NONE);
            ti.setText("/" + p.name() + " — " + p.description());
            ti.setData(p);
        }

        TreeItem skillsNode = addGroup("Skills (" + snap.skills().size() + ")");
        for (SkillDefinition s : snap.skills()) {
            TreeItem ti = new TreeItem(skillsNode, SWT.NONE);
            ti.setText((s.missingSkillMd() ? "⚠ " : "") + s.name() + " — " + s.description());
            ti.setData(s);
        }

        TreeItem instrNode = addGroup("Instructions (" + snap.instructions().size() + ")");
        for (var i : snap.instructions()) {
            TreeItem ti = new TreeItem(instrNode, SWT.NONE);
            ti.setText(i.label() + (i.applyTo() == null ? " [always]" : " [" + i.applyTo() + "]"));
            ti.setData(i.filePath());
        }

        TreeItem knowNode = addGroup("Knowledge Files (" + snap.knowledge().size() + ")");
        for (var k : snap.knowledge()) {
            TreeItem ti = new TreeItem(knowNode, SWT.NONE);
            ti.setText(k.relativePath() + " (" + Math.max(1, k.sizeBytes() / 1024) + " KB)");
            ti.setData(k.filePath());
        }

        TreeItem hooksNode = addGroup("Hooks (" + snap.hooks().size() + ")");
        for (var h : snap.hooks()) {
            TreeItem ti = new TreeItem(hooksNode, SWT.NONE);
            ti.setText(h.event() + (h.matcher() == null ? "" : " (" + h.matcher() + ")") + " -> " + h.command());
        }

        var extMcp = MultiMcpManager.loadWorkspaceConfigs(ws);
        TreeItem mcpNode = addGroup("MCP Servers (" + (1 + extMcp.size()) + ")");
        new TreeItem(mcpNode, SWT.NONE).setText("abapkit-mcp (built-in SAP ADT)");
        for (var m : extMcp) {
            new TreeItem(mcpNode, SWT.NONE).setText(m.id() + " [" + (m.enabled() ? "enabled" : "disabled") + "] — " + m.command());
        }

        if (!snap.diagnostics().isEmpty()) {
            TreeItem diagNode = addGroup("Diagnostics (" + snap.diagnostics().size() + ")");
            for (DiagnosticItem d : snap.diagnostics()) {
                new TreeItem(diagNode, SWT.NONE).setText("[" + d.severity() + "] " + d.message());
            }
            diagNode.setExpanded(true);
        }

        agentsNode.setExpanded(true);
        skillsNode.setExpanded(true);
        diagLabel.setText(snap.diagnostics().size() + " diagnostic(s) · double-click item to open or scaffold");
    }

    private TreeItem addGroup(String title) {
        TreeItem ti = new TreeItem(tree, SWT.NONE);
        ti.setText(title.replace("&", "&&"));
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
