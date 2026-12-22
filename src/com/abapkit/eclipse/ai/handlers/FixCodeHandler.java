package com.abapkit.eclipse.ai.handlers;

public class FixCodeHandler extends CodeActionHandler {
    @Override
    protected String instruction() {
        return "Find bugs or syntax issues in this ABAP code and provide a clean corrected version:";
    }
}
