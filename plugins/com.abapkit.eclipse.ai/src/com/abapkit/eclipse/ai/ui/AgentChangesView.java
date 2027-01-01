package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.ChangeManager;
import com.abapkit.core.ChangeManager.StagedChange;
import com.abapkit.eclipse.ai.Activator;
import com.abapkit.eclipse.ai.PluginLog;
import java.io.IOException;
import java.util.List;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.jface.dialogs.MessageDialog;
import org.eclipse.swt.SWT;
import org.eclipse.swt.custom.StyleRange;
import org.eclipse.swt.custom.StyledText;
import org.eclipse.swt.graphics.Color;
import org.eclipse.swt.graphics.Font;
import org.eclipse.swt.graphics.FontData;
import org.eclipse.swt.graphics.RGB;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.widgets.Button;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Label;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Table;
import org.eclipse.swt.widgets.TableColumn;
import org.eclipse.swt.widgets.TableItem;
import org.eclipse.ui.part.ViewPart;

/**
 * Native Eclipse SWT view showing staged and applied local edits with syntax-colored
 * Diff Preview, Apply, Discard, Apply All, and Discard All — parity with
 * microsoft/vscode-copilotstudio's Agent Changes view.
 */
public class AgentChangesView extends ViewPart {
    public static final String ID = "com.abapkit.eclipse.ai.ui.AgentChangesView";

    private Table table;
    private Label summaryLabel;
    private ChangeManager changeManager;
    private Color bgMain;
    private Color bgSurface;
    private Color fgPrimary;
    private Color fgMuted;
    private Color accent;
    private Color okColor;
    private Color warnColor;
    private Color errorColor;
    private Color diffAddBg;
    private Color diffDelBg;
    private Font boldFont;
    private Font smallFont;
    private Font monoFont;
    private final Runnable refreshListener = () -> {
        Display d = Display.getDefault();
        if (!d.isDisposed()) d.asyncExec(this::refresh);
    };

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
        title.setText("◆ Agent Changes");
        title.setFont(boldFont);
        title.setBackground(bgSurface);
        title.setForeground(fgPrimary);
        title.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));

        summaryLabel = new Label(header, SWT.NONE);
        summaryLabel.setFont(smallFont);
        summaryLabel.setBackground(bgSurface);
        summaryLabel.setForeground(okColor);
        summaryLabel.setText("● 0 pending");

        Composite bar = new Composite(parent, SWT.NONE);
        bar.setBackground(bgSurface);
        bar.setLayoutData(new GridData(GridData.FILL_HORIZONTAL));
        GridLayout bl = new GridLayout(5, false);
        bl.marginWidth = 10; bl.marginHeight = 4; bl.horizontalSpacing = 5;
        bar.setLayout(bl);

        makeBtn(bar, "Preview Diff", this::previewSelected);
        makeBtn(bar, "Apply", this::applySelected);
        makeBtn(bar, "Discard", this::discardSelected);
        makeBtn(bar, "Apply All", this::applyAll);
        makeBtn(bar, "Discard All", this::discardAll);

        table = new Table(parent, SWT.FULL_SELECTION | SWT.SINGLE);
        table.setBackground(bgMain);
        table.setForeground(fgPrimary);
        table.setLayoutData(new GridData(GridData.FILL_BOTH));
        table.setHeaderVisible(true);
        table.setLinesVisible(true);

        String[] cols = {"File", "Kind", "Status", "Summary"};
        int[] widths = {240, 74, 86, 260};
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
            diffAddBg = new Color(display, 18, 48, 36);
            diffDelBg = new Color(display, 58, 22, 26);
        } else {
            bgMain = new Color(display, 246, 248, 252);
            bgSurface = new Color(display, 255, 255, 255);
            fgPrimary = new Color(display, 24, 28, 36);
            fgMuted = new Color(display, 96, 106, 122);
            accent = new Color(display, 37, 99, 235);
            okColor = new Color(display, 16, 185, 129);
            warnColor = new Color(display, 217, 119, 6);
            errorColor = new Color(display, 220, 38, 38);
            diffAddBg = new Color(display, 220, 252, 231);
            diffDelBg = new Color(display, 254, 226, 226);
        }
        FontData fd = display.getSystemFont().getFontData()[0];
        boldFont = new Font(display, new FontData(fd.getName(), fd.getHeight(), SWT.BOLD));
        smallFont = new Font(display, new FontData(fd.getName(), Math.max(8, fd.getHeight() - 1), SWT.NORMAL));
        monoFont = new Font(display, new FontData("Consolas", Math.max(9, fd.getHeight()), SWT.NORMAL));
    }

    private Button makeBtn(Composite parent, String text, Runnable action) {
        Button b = new Button(parent, SWT.PUSH);
        b.setText(text.replace("&", "&&"));
        b.setFont(smallFont);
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
            item.setForeground(2, c.status == ChangeManager.Status.PENDING ? warnColor : okColor);
            item.setForeground(3, fgMuted);
            item.setData(c);
        }
        summaryLabel.setText((pending > 0 ? "● " : "✓ ") + pending + " pending · " + table.getItemCount() + " total");
        summaryLabel.setForeground(pending > 0 ? warnColor : okColor);
        summaryLabel.getParent().layout(true);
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
        new ColoredDiffDialog(getSite().getShell(), c, diff).open();
    }

    private final class ColoredDiffDialog extends Dialog {
        private final StagedChange change;
        private final String diff;

        ColoredDiffDialog(Shell shell, StagedChange change, String diff) {
            super(shell);
            this.change = change;
            this.diff = diff;
            setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
        }

        @Override
        protected void configureShell(Shell newShell) {
            super.configureShell(newShell);
            newShell.setText("Diff Preview — " + change.relativePath + " (" + change.kind + " · " + change.status + ")");
            newShell.setMinimumSize(640, 440);
        }

        @Override
        protected Control createDialogArea(Composite parent) {
            Composite area = (Composite) super.createDialogArea(parent);
            area.setBackground(bgMain);
            area.setLayout(new GridLayout(1, false));
            StyledText st = new StyledText(area, SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL | SWT.BORDER);
            st.setBackground(bgMain);
            st.setForeground(fgPrimary);
            st.setFont(monoFont);
            st.setText(diff);
            st.setLayoutData(new GridData(GridData.FILL_BOTH));
            int offset = 0;
            String[] lines = diff.split("\n", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i];
                int len = line.length();
                if (len > 0) {
                    if (line.startsWith("+") && !line.startsWith("+++")) {
                        StyleRange sr = new StyleRange(offset, len, okColor, diffAddBg);
                        st.setStyleRange(sr);
                        st.setLineBackground(i, 1, diffAddBg);
                    } else if (line.startsWith("-") && !line.startsWith("---")) {
                        StyleRange sr = new StyleRange(offset, len, errorColor, diffDelBg);
                        st.setStyleRange(sr);
                        st.setLineBackground(i, 1, diffDelBg);
                    } else if (line.startsWith("@@") || line.startsWith("+++") || line.startsWith("---")) {
                        st.setStyleRange(new StyleRange(offset, len, accent, null, SWT.BOLD));
                    }
                }
                offset += len + 1;
            }
            return area;
        }

        @Override
        protected void createButtonsForButtonBar(Composite parent) {
            createButton(parent, IDialogConstants.OK_ID, "Close", true);
        }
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
        for (Color c : new Color[]{bgMain, bgSurface, fgPrimary, fgMuted, accent, okColor, warnColor, errorColor, diffAddBg, diffDelBg}) {
            if (c != null && !c.isDisposed()) c.dispose();
        }
        for (Font f : new Font[]{boldFont, smallFont, monoFont}) {
            if (f != null && !f.isDisposed()) f.dispose();
        }
        super.dispose();
    }
}
