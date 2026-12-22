# CLAUDE.md — AbapKit AI Eclipse Plugin (`abapkit-eclipse-plugin`)

Eclipse OSGi **BYOK AI Chat Sidebar** plugin (Java 21, zero-dependency core + pure SWT UI) integrating with the local `abapkit-mcp` stdio MCP server.

## Git Workflow (always)

- Remote: `origin` = `https://github.com/geek-ankush/abapkit-eclipse-plugin.git`, branch `main`.
- After every change that is verified (the `CoreSelfTest` run passes, or the UI change is checked as far as possible), commit and **push to `origin main`**. Do not leave finished work only in the working tree.
- Never commit secrets (`.env`, credentials, SAP hostnames or passwords).

## Quick Commands (Windows PowerShell)

No Maven, Gradle, or JUnit is required locally.

### 1. Run Core Self-Tests (zero external dependencies)
```powershell
$out = "out_test"
if (Test-Path $out) { Remove-Item $out -Recurse -Force }
New-Item -ItemType Directory -Path $out -Force | Out-Null
$coreFiles = (Get-ChildItem plugins\com.abapkit.eclipse.ai\src\com\abapkit\core -Filter "*.java").FullName
javac --release 21 -encoding UTF-8 -d $out $coreFiles plugins\com.abapkit.eclipse.ai\test\CoreSelfTest.java
java -cp $out CoreSelfTest
```

### 2. Compile, Verify Static Init, Package & Install to Eclipse `dropins\`
- Compile `src\` against `<eclipse-p2>/pool/plugins/*.jar` using a `javac @argfile` with **forward slashes** (`/`) in paths (avoids Windows backslash escaping in `@argfile` and command-line length limits).
- Verify `Class.forName("com.abapkit.eclipse.ai.ui.MarkdownBlockRenderer")` passes cleanly (catches duplicate keys in `Set.of(...)`).
- Copy `plugin.xml` into `build_classes`, package with `jar cfm dist\com.abapkit.eclipse.ai_1.0.0.jar plugins\com.abapkit.eclipse.ai\META-INF\MANIFEST.MF -C build_classes .`, and copy to `<eclipse>\dropins\`.
- Restart Eclipse with `-clean`.

## Architecture

### Core (`src/com/abapkit/core/` — **MUST remain zero-dependency Java 21**)
- `Json.java` — minimal JSON parser/serializer
- `ByokLlmClient.java` — Anthropic, OpenAI-compatible, Gemini (`x-goog-api-key` header, `thoughtSignature` preservation, HTTP/1.1, `sendAsync` cancel, SSE `sendStreaming`)
- `ModelCatalogService.java`, `ModelRouter.java` — live model discovery, non-chat filtering, `FAST`/`BALANCED`/`REASONING` routing, 404 blacklist, 429/503 cooldown
- `McpStdioClient.java` — JSON-RPC stdio client with daemon stderr drainer and per-request watchdog timeout
- `AgentOrchestrator.java` — Plan → Execute → Activate → Self-Heal → Verify loop, unlimited steps (`0`), live steering (`steer()`), tool pruning, auto-ATC, auto-verifier sub-agent, checkpoints, hooks, telemetry, compaction
- `PermissionPolicy.java`, `SystemSafetyPolicy.java` — `Ask`/`Edit`/`Agent` modes, `CallSapTool` unwrapping, destructive guards (`DeleteObject`, `DeleteServiceBinding`), package mismatch guard, `QAS`/`PRD` read-only lock
- `AdtProjectScanner.java` — auto-discovers Eclipse ADT `.destination.properties` systems (never reads passwords)
- `MemoryStore.java`, `ProjectRulesLoader.java` (`ABAPKIT.md` / `CLAUDE.md` / `.abapkit/commands/*.md`), `ChatHistoryStore.java`, `CheckpointStore.java`, `SessionTelemetry.java`, `ContextCompactor.java`, `LocalWorkspaceTools.java`, `PlanChecklistParser.java`, `HookRunner.java`, `SubAgentManager.java`, `CustomObjectScanner.java`, `SapLogonGuard.java`

### Eclipse UI (`src/com/abapkit/eclipse/ai/`)
- `Activator.java` — Eclipse Secure Storage secrets, persists `defaultApprovalHandler` & `defaultChatMode` across SAP client resets
- `PluginLog.java` — routes diagnostics to Eclipse Error Log (`Platform.getLog`)
- `ui/ChatView.java` — VS Code Copilot / Claude Code–style sidebar, collapsible Thought Process drawer, session-based history, live streaming, steering, `@` mentions, slash commands, inline approval diffs
- `ui/MarkdownBlockRenderer.java` — pure-SWT Markdown + tables + ABAP/CDS/BDEF highlighting + rounded `Copy`/`Apply` pills
- `ui/EditorBridge.java` — `IDocument`-backed local edits (`Ctrl+Z` Undo) + unified diff preview dialog
- `preferences/` — `AbapKitPreferencePage` (BYOK, max steps `0 = unlimited`, default ATC variant, Clean Core toggle), `SapConnectionsPreferencePage` (multi-system, TLS/CA/mTLS/SNC)

## Gotchas & Rules

- **Eclipse Dark Theme on Windows:** `SWT.COLOR_LIST_BACKGROUND` returns white even in Dark Theme. Detect dark mode via `parent.getBackground().getRGB()` luma `< 140 || Display.isSystemDarkTheme()`, and custom-paint rounded cards/buttons with `Canvas` + `GC`.
- **SWT mnemonics:** escape literal `&` as `&&` in button/label text.
- **Shortcuts:** never bind `Ctrl+Shift+A` (ADT Open Object) or `Ctrl+Shift+E` (Eclipse Switch Editor). Use `Ctrl+Alt+K` / `Ctrl+Alt+X`.
- **Zero secrets:** never write API keys or SAP passwords into code, configs, or READMEs.
- **Keep core zero-dependency:** never import `org.eclipse.*` inside `com.abapkit.core`.
- **Agent prompt & UI updates:** `AgentOrchestrator.java` uses `ACT BY DEFAULT` + strict syntax-first per-object lifecycle; `ChatView.java` switches `Send` to an outlined `Running…` pill with a live elapsed timer.
- **Locked JAR on Windows:** close Eclipse before copying `dist\com.abapkit.eclipse.ai_1.0.0.jar` over `<eclipse>\dropins\com.abapkit.eclipse.ai_1.0.0.jar`.
- See `AGENTS.md` for cross-agent memory and companion repositories.
