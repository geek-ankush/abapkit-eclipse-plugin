# AGENTS.md — AI Memory & Architecture Context (`abapkit-eclipse-plugin`)

Persistent technical memory for AI coding agents working on **`abapkit-eclipse-plugin`**.

## Key Facts
- Java 21 OSGi plugin (`com.abapkit.eclipse.ai_1.0.0.jar`) with zero-dependency `com.abapkit.core` and pure SWT UI.
- Spawns local `abapkit-mcp` over stdio; supports Anthropic, OpenAI-compatible, and Gemini BYOK providers.
- Last compiled cleanly with `javac --release 21` (0 errors); staged JAR builds to `dist/com.abapkit.eclipse.ai_1.0.0.jar` (gitignored).

## Agent Behaviour Rules (ABAP-only, Claude Code style)
- **Anti-hallucination:** every turn offers the full MCP tool list (no keyword pruning). Shorter tool lists made the model guess names and results.
- **Read before write:** `AgentOrchestrator.guardToolCall` refuses `Modify*` / `Patch*` / `SmartModify*` on an object that was not read (`Get*`) or created in this session. It also refuses tool names that were not offered in the turn.
- **Routing:** Auto mode uses the BALANCED tier for ABAP work. FAST (Haiku) is reserved for greetings. Timeouts use the configured value (no 15s cap).
- **Anthropic wire format:** `ByokLlmClient.buildAnthropicBody` adds prompt-cache breakpoints (system + last tool), merges tool_results into one user turn, uses `max_tokens` 16000, and marks truncated replies. Dangling tool_use blocks are repaired before each turn.
- **Default models:** Anthropic `claude-sonnet-5-6` (fallback catalog: `claude-haiku-5-5`, `claude-sonnet-5-6`, `claude-opus-5-6`).
- **Scope:** system prompt limits the assistant to ABAP development; `/doc <obj>` produces ABAP doc comments.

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
