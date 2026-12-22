package com.abapkit.eclipse.ai.handlers;

import com.abapkit.eclipse.ai.ui.ChatView;
import org.eclipse.core.commands.AbstractHandler;
import org.eclipse.core.commands.ExecutionEvent;
import org.eclipse.core.commands.ExecutionException;
import org.eclipse.jface.text.ITextSelection;
import org.eclipse.jface.viewers.ISelection;
import org.eclipse.ui.IWorkbenchPage;
import org.eclipse.ui.handlers.HandlerUtil;

public abstract class CodeActionHandler extends AbstractHandler {
    protected abstract String instruction();

    @Override
    public Object execute(ExecutionEvent event) throws ExecutionException {
        ISelection selection = HandlerUtil.getCurrentSelection(event);
        String code = (selection instanceof ITextSelection ts) ? ts.getText() : "";
        if (code == null || code.isBlank()) {
            return null;
        }
        try {
            IWorkbenchPage page = HandlerUtil.getActiveWorkbenchWindowChecked(event).getActivePage();
            ChatView view = (ChatView) page.showView(ChatView.ID);
            view.sendPrompt(instruction() + "\n\n```abap\n" + code + "\n```");
        } catch (Exception ex) {
            throw new ExecutionException("Failed to send code action to AbapKit AI", ex);
        }
        return null;
    }
}
