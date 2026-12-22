package com.abapkit.eclipse.ai.handlers;

public class ReviewCodeHandler extends CodeActionHandler {
    @Override
    protected String instruction() {
        return "Review this ABAP code for performance, clean ABAP style, security, and exception handling:";
    }
}
