package com.abapkit.eclipse.ai.handlers;

import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient;
import com.abapkit.core.ChatHistoryStore;
import com.abapkit.core.LlmConfig;
import com.abapkit.core.LocalWorkspaceTools;
import com.abapkit.core.WorkflowSvgRenderer;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.ui.WorkflowSvgDialog;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.filesystem.EFS;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.ide.IDE;

/**
 * Handlers for Workflow SVG Visualizer, Session Diagnostic Report,
 * Session Markdown Export, and Git Commit Message Generation.
 */
public final class StudioActionHandlers {
    private StudioActionHandlers() {}

    public static class VisualizeWorkflowHandler extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            Shell shell = HandlerUtil.getActiveShell(event);
            AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
            var spec = WorkflowSvgRenderer.fromTrace("AbapKit AI Execution Trace", o.getTelemetry().getTrace());
            new WorkflowSvgDialog(shell, spec).open();
            return null;
        }
    }

    public static class DiagnosticsReportHandler extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            Shell shell = HandlerUtil.getActiveShell(event);
            try {
                AgentOrchestrator o = Activator.getDefault().getOrCreateOrchestrator();
                LlmConfig cfg = Activator.getDefault().loadLlmConfig();
                String md = ChatHistoryStore.buildDiagnosticReport(
                        "active",
                        "0.0.1",
                        cfg.provider().name(),
                        cfg.effectiveModel(),
                        o.getChatMode().label(),
                        o.getAdvertisedTools().size(),
                        o.getTelemetry(),
                        o.estimateContextTokens(),
                        o.getTelemetry().getTrace(),
                        o.getRecentErrors()
                );
                Path tmp = Files.createTempFile("abapkit-diagnostics-", ".md");
                Files.writeString(tmp, md, StandardCharsets.UTF_8);
                IWorkbenchPage page = PlatformUI.getWorkbench().getActiveWorkbenchWindow().getActivePage();
                IDE.openEditorOnFileStore(page, EFS.getLocalFileSystem().getStore(tmp.toFile().toURI()));
            } catch (Exception ex) {
                MessageDialog.openError(shell, "Diagnostics Report Failed", ex.getMessage());
            }
            return null;
        }
    }

    public static class GenerateCommitMessageHandler extends AbstractHandler {
        @Override
        public Object execute(ExecutionEvent event) {
            Shell shell = HandlerUtil.getActiveShell(event);
            if (!Activator.getDefault().hasApiKey()) {
                MessageDialog.openWarning(shell, "AbapKit AI", "Configure an API key first.");
                return null;
            }
            try {
                Path ws = ResourcesPlugin.getWorkspace().getRoot().getLocation().toFile().toPath();
                String diff = LocalWorkspaceTools.gitStatus(ws, Map.of("include_diff", true));
                if (diff == null || diff.isBlank()) {
                    MessageDialog.openInformation(shell, "Commit Message", "No git changes found in workspace.");
                    return null;
                }
                LlmConfig cfg = Activator.getDefault().loadLlmConfig();
                var reply = new ByokLlmClient().send(
                        cfg,
                        "Write a concise Conventional Commit message (subject <=72 chars, optional short bullets). Return ONLY the commit message.",
                        List.of(ByokLlmClient.LlmMessage.user(diff)),
                        List.of()
                );
                String msg = reply.text() == null ? "" : reply.text().trim();
                Clipboard cb = new Clipboard(Display.getDefault());
                cb.setContents(new Object[]{msg}, new Transfer[]{TextTransfer.getInstance()});
                cb.dispose();
                MessageDialog.openInformation(shell, "Commit Message Copied", msg);
            } catch (Exception ex) {
                MessageDialog.openError(shell, "Commit Message Failed", ex.getMessage());
            }
            return null;
        }
    }
}
