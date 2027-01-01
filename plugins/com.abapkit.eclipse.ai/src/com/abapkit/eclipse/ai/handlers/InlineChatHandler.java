package com.abapkit.eclipse.ai.handlers;

import com.abapkit.core.AgentOrchestrator;
import com.abapkit.core.ByokLlmClient;
import com.abapkit.core.LlmConfig;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import java.util.List;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.Status;
import org.eclipse.core.runtime.jobs.Job;
import org.eclipse.jface.dialogs.InputDialog;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.jface.window.Window;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.handlers.HandlerUtil;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Inline Chat handler (Ctrl+Alt+I) — edits the active Eclipse editor selection or file
 * in-place via IDocument (preserving Ctrl+Z Undo) with a native confirmation dialog.
 */
public class InlineChatHandler extends AbstractHandler {
    @Override
    public Object execute(ExecutionEvent event) {
        Shell shell = HandlerUtil.getActiveShell(event);
        if (!Activator.getDefault().hasApiKey()) {
            MessageDialog.openWarning(shell, "AbapKit AI", "Configure an API key in AbapKit AI Chat first.");
            return null;
        }
        IEditorPart part = HandlerUtil.getActiveEditor(event);
        ITextEditor editor = part instanceof ITextEditor te ? te : (part == null ? null : part.getAdapter(ITextEditor.class));
        if (editor == null) {
            MessageDialog.openWarning(shell, "AbapKit Inline Chat", "Open a text editor file first.");
            return null;
        }
        IEditorInput input = editor.getEditorInput();
        IDocument doc = editor.getDocumentProvider().getDocument(input);
        if (doc == null) return null;

        ISelection sel = editor.getSelectionProvider() == null ? null : editor.getSelectionProvider().getSelection();
        boolean hasSel = sel instanceof ITextSelection ts && ts.getLength() > 0;
        int offset = hasSel ? ((ITextSelection) sel).getOffset() : 0;
        int length = hasSel ? ((ITextSelection) sel).getLength() : doc.getLength();
        String original = doc.get().substring(offset, Math.min(doc.getLength(), offset + length));
        String fileName = input == null ? "file" : input.getName();

        InputDialog dlg = new InputDialog(shell, "AbapKit Inline Chat — " + fileName,
                "Describe the edit to apply to " + (hasSel ? "selection:" : "entire file:"), "", null);
        if (dlg.open() != Window.OK || dlg.getValue().trim().isEmpty()) return null;
        String instruction = dlg.getValue().trim();

        LlmConfig cfg = Activator.getDefault().loadLlmConfig();
        Job job = new Job("AbapKit Inline Chat") {
            @Override
            protected IStatus run(IProgressMonitor monitor) {
                try {
                    ByokLlmClient client = new ByokLlmClient();
                    var reply = client.send(
                            cfg,
                            "Return ONLY the updated source code for the provided snippet with no markdown fences and no commentary.",
                            List.of(ByokLlmClient.LlmMessage.user("Instruction: " + instruction + "\n\nCode:\n" + original)),
                            List.of()
                    );
                    String updated = (reply.text() == null ? "" : reply.text())
                            .replaceAll("^```[a-zA-Z0-9_+-]*\\r?\\n", "")
                            .replaceAll("\\r?\\n```$", "");
                    Display.getDefault().asyncExec(() -> {
                        if (MessageDialog.openConfirm(shell, "Apply Inline Edit — " + fileName,
                                "Apply AI edit (" + original.length() + " -> " + updated.length() + " chars)?\nCtrl+Z always undoes.")) {
                            try {
                                doc.replace(offset, length, updated);
                            } catch (Exception ex) {
                                PluginLog.error("Inline chat apply failed", ex);
                            }
                        }
                    });
                } catch (Exception ex) {
                    PluginLog.error("Inline chat failed", ex);
                    Display.getDefault().asyncExec(() -> MessageDialog.openError(shell, "Inline Chat Failed", ex.getMessage()));
                }
                return Status.OK_STATUS;
            }
        };
        job.schedule();
        return null;
    }
}
