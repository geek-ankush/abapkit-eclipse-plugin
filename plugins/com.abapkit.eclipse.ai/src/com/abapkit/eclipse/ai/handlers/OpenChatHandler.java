package com.abapkit.eclipse.ai.handlers;

import com.abapkit.eclipse.ai.ui.ChatView;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.handlers.HandlerUtil;

public class OpenChatHandler extends AbstractHandler {
    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        try {
            IWorkbenchPage page = HandlerUtil.getActiveWorkbenchWindowChecked(event).getActivePage();
            page.showView(ChatView.ID);
        } catch (Exception ex) {
            throw new ExecutionException("Failed to open AbapKit AI Chat view", ex);
        }
        return null;
    }
}
