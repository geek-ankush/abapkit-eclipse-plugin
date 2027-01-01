package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.ChangeManager;
import com.abapkit.core.ChangeManager.StagedChange;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import java.io.IOException;
import java.util.List;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.ui.part.ViewPart;

/**
 * Native Eclipse SWT view showing staged and applied local edits with Preview Diff,
 * Apply, Discard, Apply All, and Discard All — parity with microsoft/vscode-copilotstudio's
 * Agent Changes view.
 */
public class AgentChangesView extends ViewPart {
    public static final String ID = "com.abapkit.eclipse.ai.ui.AgentChangesView";

    private Table table;
    private Label summaryLabel;
    private ChangeManager changeManager;
    private final Runnable refreshListener = () -> {
        Display d = Display.getDefault();
        if (!d.isDisposed()) d.asyncExec(this::refresh);
    };

    @Override
    public void createPartControl(Composite parent) {
        parent.setLayout(new GridLayout(1, false));

        Composite bar = new Composite(parent, SWT.NONE);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        bar.setLayout(new GridLayout(6, false));

        summaryLabel = new Label(bar, SWT.NONE);
        summaryLabel.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        summaryLabel.setText("0 pending change(s)");

        makeBtn(bar, "Preview Diff", this::previewSelected);
        makeBtn(bar, "Apply", this::applySelected);
        makeBtn(bar, "Discard", this::discardSelected);
        makeBtn(bar, "Apply All", this::applyAll);
        makeBtn(bar, "Discard All", this::discardAll);

        table = new Table(parent, SWT.BORDER | SWT.FULL_SELECTION | SWT.SINGLE);
        table.setLayoutData(new GridData(GridData.FILL_BOTH));
        table.setHeaderVisible(true);
        table.setLinesVisible(true);

        String[] cols = {"File", "Kind", "Status", "Summary"};
        int[] widths = {240, 70, 80, 260};
        for (int i = 0; i < cols.length; i++) {
            TableColumn c = new TableColumn(table, SWT.LEFT);
            c.setText(cols[i]);
            c.setWidth(widths[i]);
        }
        table.addListener(SWT.MouseDoubleClick, e -> previewSelected());

        changeManager = Activator.getDefault().getOrCreateOrchestrator().getChangeManager();
        changeManager.addListener(refreshListener);
        refresh();
    }

    private Button makeBtn(Composite parent, String text, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(text.replace("&", "&&"));
        b.addListener(SWT.Selection, e -> action.run());
        return b;
    }

    public void refresh() {
        if (table == null || table.isDisposed()) return;
        table.removeAll();
        List<StagedChange> list = changeManager.list();
        int pending = 0;
        for (StagedChange c : list) {
            if (c.status == ChangeManager.Status.DISCARDED) continue;
            if (c.status == ChangeManager.Status.PENDING) pending++;
            TableItem item = new TableItem(table, SWT.NONE);
            item.setText(new String[]{c.relativePath, c.kind.name(), c.status.name(), c.summary == null ? "" : c.summary});
            item.setData(c);
        }
        summaryLabel.setText(pending + " pending · " + table.getItemCount() + " total");
    }

    private StagedChange selectedChange() {
        if (table == null || table.isDisposed()) return null;
        int idx = table.getSelectionIndex();
        if (idx < 0) return null;
        return (StagedChange) table.getItem(idx).getData();
    }

    private void previewSelected() {
        StagedChange c = selectedChange();
        if (c == null) return;
        String diff = ChangeManager.buildUnifiedDiff(
                c.relativePath,
                c.originalContent == null ? "" : c.originalContent,
                c.proposedContent == null ? "" : c.proposedContent
        );
        MessageDialog.openInformation(
                getSite().getShell(),
                "Diff Preview — " + c.relativePath + " (" + c.kind + " · " + c.status + ")",
                diff.length() > 4000 ? diff.substring(0, 4000) + "\n...(truncated)" : diff
        );
    }

    private void applySelected() {
        StagedChange c = selectedChange();
        if (c == null) return;
        try {
            changeManager.apply(c.id);
        } catch (IOException ex) {
            PluginLog.error("Failed to apply change " + c.relativePath, ex);
            MessageDialog.openError(getSite().getShell(), "Apply Failed", ex.getMessage());
        }
        refresh();
    }

    private void discardSelected() {
        StagedChange c = selectedChange();
        if (c == null) return;
        try {
            changeManager.discard(c.id);
        } catch (IOException ex) {
            PluginLog.error("Failed to discard change " + c.relativePath, ex);
            MessageDialog.openError(getSite().getShell(), "Discard Failed", ex.getMessage());
        }
        refresh();
    }

    private void applyAll() {
        try {
            changeManager.applyAll();
        } catch (IOException ex) {
            PluginLog.error("Failed to apply all changes", ex);
            MessageDialog.openError(getSite().getShell(), "Apply All Failed", ex.getMessage());
        }
        refresh();
    }

    private void discardAll() {
        changeManager.discardAll();
        refresh();
    }

    @Override
    public void setFocus() {
        if (table != null && !table.isDisposed()) table.setFocus();
    }

    @Override
    public void dispose() {
        if (changeManager != null) changeManager.removeListener(refreshListener);
        super.dispose();
    }
}
