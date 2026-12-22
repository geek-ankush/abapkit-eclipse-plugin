package com.abapkit.eclipse.ai.handlers;

import com.abapkit.eclipse.ai.PluginLog;
import com.abapkit.eclipse.ai.ui.ChatView;
import org.eclipse.swt.widgets.Display;
import org.eclipse.ui.IStartup;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.IWorkbenchWindow;
import org.eclipse.ui.PartInitException;
import org.eclipse.ui.PlatformUI;

/**
 * Opens the AbapKit AI chat view when the workbench starts, if it is not already open.
 *
 * <p>The perspectiveExtension in plugin.xml only docks the view when a perspective is created for
 * the first time, so an existing workspace (the usual case after installing from an update site)
 * never shows the chat. This class makes the view appear regardless of perspective state.
 */
public class ShowChatOnStartup implements IStartup {

    private static final int RETRY_DELAY_MS = 500;
    private static final int MAX_ATTEMPTS = 120;

    @Override
    public void earlyStartup() {
        Display display = Display.getDefault();
        display.asyncExec(() -> attempt(0));
    }

    private void attempt(int n) {
        try {
            IWorkbenchWindow window = PlatformUI.getWorkbench().getActiveWorkbenchWindow();
            IWorkbenchPage page = window == null ? null : window.getActivePage();
            if (page == null) {
                retry(n);
                return;
            }
            if (page.findView(ChatView.ID) == null) {
                page.showView(ChatView.ID);
            }
        } catch (PartInitException ex) {
            PluginLog.error("AbapKit AI: could not open the chat view on startup", ex);
        } catch (IllegalStateException ex) {
            // Workbench not ready yet; try again shortly.
            retry(n);
        }
    }

    private void retry(int n) {
        if (n >= MAX_ATTEMPTS) {
            PluginLog.warn("AbapKit AI: gave up waiting for a workbench window to open the chat view", null);
            return;
        }
        Display.getDefault().timerExec(RETRY_DELAY_MS, () -> attempt(n + 1));
    }
}
