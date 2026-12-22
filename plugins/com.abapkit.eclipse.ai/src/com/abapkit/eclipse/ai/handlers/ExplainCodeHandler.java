package com.abapkit.eclipse.ai.handlers;

public class ExplainCodeHandler extends CodeActionHandler {
    @Override
    protected String instruction() {
        return "Explain this ABAP code clearly, including side effects and SAP tables/APIs touched:";
    }
}
