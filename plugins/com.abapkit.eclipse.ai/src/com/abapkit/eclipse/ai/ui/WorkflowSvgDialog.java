package com.abapkit.eclipse.ai.ui;

import com.abapkit.core.WorkflowSvgRenderer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.eclipse.jface.dialogs.Dialog;
import org.eclipse.jface.dialogs.IDialogConstants;
import org.eclipse.swt.SWT;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.layout.GridLayout;
import org.eclipse.swt.program.Program;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Control;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

/**
 * Displays a self-contained SVG workflow flowchart inside Eclipse (SWT Browser when available,
 * with clean fallback to opening the SVG in the system viewer).
 */
public final class WorkflowSvgDialog extends Dialog {
    private final WorkflowSvgRenderer.WorkflowSpec spec;
    private final String svg;
    private Path savedSvg;

    public WorkflowSvgDialog(Shell parentShell, WorkflowSvgRenderer.WorkflowSpec spec) {
        super(parentShell);
        this.spec = spec;
        this.svg = WorkflowSvgRenderer.renderSvg(spec);
        setShellStyle(getShellStyle() | SWT.RESIZE | SWT.MAX);
    }

    @Override
    protected void configureShell(Shell newShell) {
        super.configureShell(newShell);
        newShell.setText("Workflow Visualizer — " + spec.title());
        newShell.setMinimumSize(460, 520);
    }

    @Override
    protected Control createDialogArea(Composite parent) {
        Composite area = (Composite) super.createDialogArea(parent);
        area.setLayout(new GridLayout(1, false));
        try {
            savedSvg = Files.createTempFile("abapkit-workflow-", ".svg");
            Files.writeString(savedSvg, svg, StandardCharsets.UTF_8);
        } catch (Exception ignored) {}

        try {
            Browser browser = new Browser(area, SWT.NONE);
            browser.setText("<!DOCTYPE html><html><body style='margin:0;padding:16px;background:#0F1115;display:flex;justify-content:center;'>"
                    + svg + "</body></html>");
            GridData gd = new GridData(GridData.FILL_BOTH);
            gd.widthHint = 420;
            gd.heightHint = 460;
            browser.setLayoutData(gd);
        } catch (Throwable noBrowser) {
            Text fallback = new Text(area, SWT.MULTI | SWT.READ_ONLY | SWT.V_SCROLL | SWT.H_SCROLL | SWT.BORDER);
            fallback.setText("Embedded browser unavailable. Click 'Open SVG' to view in your browser.\n\n" + svg);
            fallback.setLayoutData(new GridData(GridData.FILL_BOTH));
        }
        return area;
    }

    @Override
    protected void createButtonsForButtonBar(Composite parent) {
        createButton(parent, IDialogConstants.DETAILS_ID, "Open SVG", false);
        createButton(parent, IDialogConstants.OK_ID, "Close", true);
    }

    @Override
    protected void buttonPressed(int buttonId) {
        if (buttonId == IDialogConstants.DETAILS_ID && savedSvg != null) {
            Program.launch(savedSvg.toUri().toString());
            return;
        }
        super.buttonPressed(buttonId);
    }
}
