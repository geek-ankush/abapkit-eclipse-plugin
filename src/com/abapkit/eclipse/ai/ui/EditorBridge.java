package com.abapkit.eclipse.ai.ui;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.jface.text.IDocument;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.swt.SWT;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;
import org.eclipse.ui.IEditorInput;
import org.eclipse.ui.IEditorPart;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PlatformUI;
import org.eclipse.ui.texteditor.ITextEditor;

/**
 * Safe bridge between AbapKit Chat and the active Eclipse text editor (e.g. zcl_unblock_fo.abap).
 * Writes go through IDocument so Ctrl+Z Undo and dirty-state tracking work natively.
 */
final class EditorBridge {
    private static final Pattern FENCE = Pattern.compile("```([a-zA-Z0-9_+-]*)\\r?\\n([\\s\\S]*?)```");

    enum EditorOrigin {
        LOCAL_FILE("Local File"),
        SAP_ADT("SAP ADT"),
        UNKNOWN("Editor");

        final String label;
        EditorOrigin(String label) { this.label = label; }
    }

    record ActiveEditorInfo(String fileName, String content, int selectionLength, EditorOrigin origin) {}

    private EditorBridge() {}

    static ITextEditor getActiveTextEditor() {
        IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
        if (window == null) return null;
        IWorkbenchPage page = window.getActivePage();
        if (page == null) return null;
        IEditorPart part = page.getActiveEditor();
        if (part instanceof ITextEditor te) return te;
        if (part != null) return part.getAdapter(ITextEditor.class);
        return null;
    }

    static EditorOrigin detectOrigin(IEditorInput input) {
        if (input == null) return EditorOrigin.UNKNOWN;
        String cls = input.getClass().getName().toLowerCase();
        String tooltip = input.getToolTipText() == null ? "" : input.getToolTipText().toLowerCase();
        if (cls.contains("sap.adt") || tooltip.startsWith("adt://") || tooltip.contains("/sap/bc/adt/")) {
            return EditorOrigin.SAP_ADT;
        }
        if (cls.contains("fileeditorinput") || cls.contains("filestoreeditorinput")) {
            return EditorOrigin.LOCAL_FILE;
        }
        return EditorOrigin.UNKNOWN;
    }

    static ActiveEditorInfo inspectActiveEditor() {
        ITextEditor editor = getActiveTextEditor();
        if (editor == null) return null;
        IEditorInput input = editor.getEditorInput();
        String name = input == null ? "Active Editor" : input.getName();
        IDocument doc = editor.getDocumentProvider().getDocument(input);
        String content = doc == null ? "" : doc.get();
        int selLen = 0;
        ISelection sel = editor.getSelectionProvider() == null ? null : editor.getSelectionProvider().getSelection();
        if (sel instanceof ITextSelection ts) selLen = ts.getLength();
        return new ActiveEditorInfo(name, content, selLen, detectOrigin(input));
    }

    static List<String> extractCodeBlocks(String markdown) {
        List<String> blocks = new ArrayList<>();
        if (markdown == null) return blocks;
        Matcher m = FENCE.matcher(markdown);
        while (m.find()) {
            String code = m.group(2).replaceAll("\\r?\\n$", "");
            if (!code.isBlank()) blocks.add(code);
        }
        return blocks;
    }

    /**
     * Applies code into the active Eclipse editor via IDocument.
     * - Replaces selected text if a selection exists.
     * - Writes directly if the editor is empty.
     * - If non-empty and nothing selected: asks Replace / Append / Cancel unless autoIfEmptyOnly is true.
     * Returns a short status message.
     */
    static String applyToActiveEditor(Shell shell, String code, boolean confirmIfNonEmpty) {
        if (code == null || code.isBlank()) return "Nothing to apply.";
        ITextEditor editor = getActiveTextEditor();
        if (editor == null) {
            return "No active text editor open. Open a file (e.g. zcl_unblock_fo.abap) first.";
        }
        IEditorInput input = editor.getEditorInput();
        String fileName = input == null ? "editor" : input.getName();
        IDocument doc = editor.getDocumentProvider().getDocument(input);
        if (doc == null) {
            return "Could not access document for " + fileName;
        }

        try {
            ISelection sel = editor.getSelectionProvider() == null ? null : editor.getSelectionProvider().getSelection();
            if (sel instanceof ITextSelection ts && ts.getLength() > 0) {
                doc.replace(ts.getOffset(), ts.getLength(), code);
                return "Replaced selection in " + fileName + " (Ctrl+Z to undo)";
            }

            String existing = doc.get();
            if (existing.trim().isEmpty()) {
                doc.set(code);
                return "Applied to " + fileName + " (Ctrl+Z to undo)";
            }

            if (!confirmIfNonEmpty) {
                return "Skipped auto-apply: " + fileName + " is not empty. Click Apply to replace or append.";
            }

            DiffResult diff = computeUnifiedDiff(existing, code);
            DiffPreviewDialog dlg = new DiffPreviewDialog(shell, fileName, diff);
            int choice = dlg.open();
            if (choice == IDialogConstants.OK_ID) {
                doc.set(code);
                return "Replaced " + fileName + " (+" + diff.added() + " / -" + diff.removed() + " lines, Ctrl+Z to undo)";
            } else if (choice == DiffPreviewDialog.APPEND_ID) {
                String sep = existing.endsWith("\n") ? "\n" : "\n\n";
                doc.replace(existing.length(), 0, sep + code);
                return "Appended to " + fileName + " (Ctrl+Z to undo)";
            }
            return "Apply cancelled";
        } catch (Exception ex) {
            return "Failed to edit " + fileName + ": " + ex.getMessage();
        }
    }

    record DiffResult(int added, int removed, String preview) {}

    static DiffResult computeUnifiedDiff(String oldText, String newText) {
        String[] oldLines = (oldText == null ? "" : oldText).split("\\r?\\n", -1);
        String[] newLines = (newText == null ? "" : newText).split("\\r?\\n", -1);

        // Trim common prefix and suffix to keep the preview focused
        int prefix = 0;
        while (prefix < oldLines.length && prefix < newLines.length && oldLines[prefix].equals(newLines[prefix])) {
            prefix++;
        }
        int suffix = 0;
        while (suffix < (oldLines.length - prefix) && suffix < (newLines.length - prefix)
                && oldLines[oldLines.length - 1 - suffix].equals(newLines[newLines.length - 1 - suffix])) {
            suffix++;
        }

        int oldEnd = oldLines.length - suffix;
        int newEnd = newLines.length - suffix;
        int added = Math.max(0, newEnd - prefix);
        int removed = Math.max(0, oldEnd - prefix);

        StringBuilder sb = new StringBuilder();
        int ctxStart = Math.max(0, prefix - 2);
        sb.append("@@ -").append(ctxStart + 1).append(",").append(Math.min(oldLines.length, oldEnd + 2) - ctxStart)
                .append(" +").append(ctxStart + 1).append(",").append(Math.min(newLines.length, newEnd + 2) - ctxStart)
                .append(" @@\n");
        for (int i = ctxStart; i < prefix; i++) sb.append(" ").append(oldLines[i]).append('\n');
        int maxLines = 180;
        int shown = 0;
        for (int i = prefix; i < oldEnd && shown < maxLines; i++, shown++) sb.append("-").append(oldLines[i]).append('\n');
        for (int i = prefix; i < newEnd && shown < maxLines; i++, shown++) sb.append("+").append(newLines[i]).append('\n');
        if ((oldEnd - prefix) + (newEnd - prefix) > maxLines) {
            sb.append("... (diff truncated for preview)\n");
        }
        for (int i = oldEnd; i < Math.min(oldLines.length, oldEnd + 2); i++) sb.append(" ").append(oldLines[i]).append('\n');
        return new DiffResult(added, removed, sb.toString());
    }

    private static final class DiffPreviewDialog extends Dialog {
        static final int APPEND_ID = IDialogConstants.CLIENT_ID + 1;
        private final String fileName;
        private final DiffResult diff;
        private Font mono;

        DiffPreviewDialog(Shell parentShell, String fileName, DiffResult diff) {
            super(parentShell);
            this.fileName = fileName;
            this.diff = diff;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell newShell) {
            super.configureShell(newShell);
            newShell.setText("Review Diff — " + fileName + " (+" + diff.added() + " / -" + diff.removed() + " lines)");
            newShell.setMinimumSize(620, 420);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setLayout(new GridLayout(1, false));
            Label header = new Label(area, SWT.WRAP);
            header.setText(fileName + " already has content: +" + diff.added() + " / -"
                    + diff.removed() + " lines. Review changes (Ctrl+Z always undoes):");
            header.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

            Text preview = new Text(area, SWT.BORDER | SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL);
            preview.setText(diff.preview());
            FontData fd = area.getDisplay().getSystemFont().getFontData()[0];
            mono = new Font(area.getDisplay(), new FontData("Consolas", Math.max(9, fd.getHeight()), SWT.NORMAL));
            preview.setFont(mono);
            preview.addDisposeListener(e -> { if (mono != null && !mono.isDisposed()) mono.dispose(); });
            GridData gd = new GridData(GridData.FILL_BOTH);
            gd.widthHint = 640;
            gd.heightHint = 340;
            preview.setLayoutData(gd);
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.OK_ID, "Replace File", true);
            createButton(parent, APPEND_ID, "Append", false);
            createButton(parent, IDialogConstants.CANCEL_ID, "Cancel", false);
        }

        @Override
        protected void buttonPressed(int buttonId) {
            if (buttonId == APPEND_ID) {
                setReturnCode(APPEND_ID);
                close();
                return;
            }
            super.buttonPressed(buttonId);
        }
    }

    static void runOnUi(Runnable r) {
        if (!Display.getDefault().isDisposed()) {
            Display.getDefault().asyncExec(r);
        }
    }
}
