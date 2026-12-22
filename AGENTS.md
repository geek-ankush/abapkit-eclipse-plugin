# AGENTS.md — AI Memory & Architecture Context (`abapkit-eclipse-plugin`)

Persistent technical memory for AI coding agents working on **`abapkit-eclipse-plugin`**.

## Key Facts
- Java 21 OSGi plugin (`com.abapkit.eclipse.ai_1.0.0.jar`) with zero-dependency `com.abapkit.core` and pure SWT UI.
- Spawns local `abapkit-mcp` over stdio; supports Anthropic, OpenAI-compatible, and Gemini BYOK providers.
- Last compiled cleanly with `javac --release 21` (0 errors); staged JAR builds to `dist/com.abapkit.eclipse.ai_1.0.0.jar` (gitignored).

## Key Lessons Learned
1. **System prompt:** enforces **`ACT BY DEFAULT`**, strict syntax-first per-object lifecycle, batch activation, and concise output.
2. **Dark Theme on Windows:** detect dark mode via parent luma `< 140 || Display.isSystemDarkTheme()`; never rely on `SWT.COLOR_LIST_BACKGROUND`.
3. **SWT mnemonics:** escape `&` as `&&` on labels/buttons.
4. **Shortcuts:** avoid `Ctrl+Shift+A` / `Ctrl+Shift+E`; use `Ctrl+Alt+K` / `Ctrl+Alt+X`.
5. **Running feedback:** `Send` button switches to `Running…` outlined pill with live elapsed timer.
6. **Windows file locking:** Eclipse locks `dropins\com.abapkit.eclipse.ai_1.0.0.jar` while running; close Eclipse before replacing it and restart with `-clean`.

## Companion Repositories
- `geek-ankush/abapkit-mcp`
- `geek-ankush/abapkit-adt-vscode`
- `geek-ankush/abapkit-vscode`
