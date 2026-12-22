<p align="center">
  <img src="icons/abapkit-logo.svg" alt="ABAPKIT Logo" width="110" />
</p>

# AbapKit AI — Eclipse ADT Plugin (BYOK)

A VS Code Copilot / Claude Code–grade **Bring-Your-Own-Key (BYOK)** AI assistant sidebar for **Eclipse / ADT**, backed by the local **`abapkit-mcp`** stdio MCP server. Supports **Anthropic Claude**, **OpenAI / OpenAI-compatible**, and **Google Gemini** with zero external proprietary cloud services.

---

## Features

### Chat Sidebar & UX
- **Docked right-hand sidebar** (`Ctrl+Alt+K` Open Chat, `Ctrl+Alt+X` Explain Code — avoids ADT `Ctrl+Shift+A` and Eclipse `Ctrl+Shift+E`).
- **Dark & light theme–aware UI** with distinct `You` (blue accent) and `AbapKit AI` (emerald accent) cards, custom rounded pill buttons, and **streaming SSE output** with instant **`Stop`** cancellation.
- **Collapsible Thought Process drawer** (`▸ Thought process (N steps)`) grouping routing, tool calls, approvals, auto-fix attempts, syntax checks, and ATC results cleanly above each reply.
- **Rich Markdown rendering**: headings, bold/italic, inline code, tables, horizontal rules, blockquotes, numbered lists, nested bullets, links, and **ABAP / CDS / SQL / BDEF syntax-highlighted code cards** with **`Copy`**, **`Apply`**, and **`Apply All`** pills.
- **Plan Checklist Card** rendered automatically for structured multi-step plans.
- **Live Token Meter** (`~1.2k tok`) in the composer status row.
- **Retry & Continue** buttons on error, cancelled, or stopped cards.
- **Live mid-run Chat Steering**: type a course correction while the agent is busy and press **Enter** to inject it immediately into the active run (`↳ [Steer] ...`), or use `/queue <prompt>` to defer a follow-up.

### BYOK Models & Auto-Routing
- Inline **`Key`** drawer with live prefix auto-detection (`sk-ant-`, `AIza`, `sk-or-`, `gsk_`, `sk-`), **`Use as default (save in Eclipse Secure Storage)`** checkbox, and **`Clear Saved Key`** button.
- Live model discovery (no dummy models when no key is configured) with non-chat model filtering (`tts`, `image`, `veo`, `lyria`, etc.).
- **Auto (smart)** routing across `FAST` / `BALANCED` / `REASONING` tiers with automatic 404 blacklisting, 429/503 cooldowns, and failover.
- Gemini API keys sent via the **`x-goog-api-key`** header (never in URL query strings) with `thoughtSignature` preservation.

### SAP Connectivity & Safety
- **Auto-discovers existing Eclipse ADT projects** (`AdtProjectScanner`) directly from workspace `.destination.properties` files — no duplicate system setup needed! Just click **`Manage`** once to enter your SAP password into Eclipse Secure Storage.
- **Live SAP status probe badge**: `● Connected`, `● Need pwd`, `● Paused` (`SapLogonGuard`), `● TLS Error`, or `● Disconnected`.
- **Per-system safety locks** (`SystemSafetyPolicy`): `QAS` and `PRD` profiles automatically clamp to **`Ask` (read-only)**; `DEV` / `SANDBOX` allow `Edit` and `Agent`.
- **Permission modes**: **`Ask`** (read-only), **`Edit`** (confirm every write — default), **`Agent`** (auto-approve normal writes; **always** asks before `DeleteObject` / `DeleteServiceBinding`).
- **`CallSapTool` unwrapping**: permission checks and approval cards always display the real inner tool name and arguments.
- **Package mismatch guard**: highlights `⚠ PACKAGE MISMATCH` inside the approval card if a `Create*` call differs from your pinned `/pkg` or confirmed session package.
- **Inline diff previews** inside SAP `Modify*` / `Patch*` / `SmartModify*` / `LocalEditFile` approval cards, plus a built-in unified-diff preview dialog (`+N / -M lines`) before replacing non-empty local files via `EditorBridge` (native `Ctrl+Z` Undo).
- **TLS verification ON by default**, with optional `SAP_CA_FILE`, mTLS client cert/key, and **SNC** fields in **SAP Connections Preferences**.

### Agent Intelligence & Clean Core
- **Plan → Execute → Activate → Self-Heal → Verify** workflow with **unlimited tool steps by default** (`0 = unlimited` in **Prefs**).
- **Self-healing syntax fix loop** (up to 2 automatic repair attempts when `CheckSyntax` reports errors).
- **Automatic post-write verification**: runs `CheckSyntax`, optional **`RunAtcCheck`** (using your configured **Default ATC Variant**), and spawns a read-only **`verifier` sub-agent** (visible in the **`Agents`** drawer).
- **Clean Core & Released CDS guidelines** (toggleable in **Prefs**): prefers released CDS/APIs (`I_SalesOrderTP`, `I_SalesOrder`, `api.sap.com`), avoids direct `SELECT` hits on classic tables (`VBAK`, `VBAP`, `MARA`, `MARD`, `BKPF`, `BSEG`), and guides wrapper CDS (`ZI_*`) + RAP/EML stacks.
- **Sub-agents** (`spawn_agent`, `wait_for_agent`, `list_agents`, `get_agent_result`) restricted to read-only inspection by default.
- **Persistent Memory** (`~/.abapkit/memory.json`) and **Project Rules** (`ABAPKIT.md` / `.abapkit/rules.md` + custom commands in `.abapkit/commands/*.md`).
- **Pre-edit SAP Rollback Checkpoints** (`~/.abapkit/checkpoints/`) with `/checkpoints` and `/undo [id]`.
- **Session-Based History** (`~/.abapkit/history/`): searchable by title, text, or SAP system; shows timestamp, mode, system, and message count; per-session delete (`×`) and `Clear All`; full LLM context restore on click.
- **Local Workspace Tools** (`LocalListFiles`, `LocalReadFile`, `LocalEditFile`, `LocalSearchText`) with strict path-traversal protection and `@` mention quick-pick menu.
- **Pre/Post-Action Hooks** (`~/.abapkit/hooks.json` or `<workspace>/.abapkit/hooks.json` for `preActivate`, `postActivate`, `prePublish`).
- **Deep ABAP Debugging** (`/dump`, `/debug [object]`) wired to ST22 full dump details, breakpoints, call stack, variables, and step controls.

---

## Slash Commands

| Command | Action |
|---|---|
| `/help` | List all built-in and custom slash commands |
| `/continue` | Resume from where the agent stopped |
| `/retry` | Re-run the last prompt |
| `/queue <prompt>` | Defer a follow-up prompt until after the current turn |
| `/compact` | Summarize older turns to free context tokens |
| `/stats` | Show token usage, latency, and tool call telemetry |
| `/pkg <PACKAGE>` | Pin target SAP package in persistent memory |
| `/tr <TR>` | Pin target transport request in persistent memory |
| `/remember <rule>` | Save a persistent coding/workflow rule |
| `/memory` | View saved memory and loaded `ABAPKIT.md` rules |
| `/forget` | Clear saved memory |
| `/checkpoints` | List pre-edit SAP rollback snapshots |
| `/undo [id]` | Restore the latest (or specified) SAP checkpoint |
| `/atc <obj/uri>` | Run ATC check using your default variant |
| `/test <ZCL_*>` | Generate/update ABAP Unit tests, run, and self-heal |
| `/dump` | Inspect and explain the latest ST22 short dump |
| `/debug [obj]` | Diagnose runtime errors, breakpoints, and stack |
| `/whereused <ZOBJ>` | Trace references for a custom `Z*`/`Y*` object |
| `/explain [notes]` | Explain attached code or active editor |
| `/fix [notes]` | Find bugs and propose a corrected version |
| `/review [notes]` | Audit Clean ABAP, performance, and security |
| `/verify [notes]` | Spawn a read-only verifier sub-agent |
| `/agents` | Toggle the Sub-Agents drawer |
| `/reload` | Hot-reload the local MCP server without restarting Eclipse |
| `/clear` | Archive current session and start fresh |

---

## Installation (Build & Drop-in)

### Install from the update site (recommended)

1. In Eclipse open **Help → Install New Software…**
2. Click **Add…** and set **Location** to `https://geek-ankush.github.io/abapkit-eclipse-plugin/`
3. Select **AbapKit AI - SAP Development Assistant (BYOK)**, follow the wizard, and restart Eclipse.

Updates come from the same site: **Help → Check for Updates**.

### Build the update site (Tycho)

```powershell
mvn -B -ntp clean verify
```

The p2 repository is written to `releng\site\target\repository`. CI (`.github/workflows/p2-site.yml`) builds the same site on every push to `main` and publishes it to GitHub Pages.

### Prerequisites
- **Eclipse 2024+** with **ABAP Development Tools (ADT)**
- **JDK 21+**
- Built **`abapkit-mcp`** (`dist/src/index.js`)

### Run Core Self-Tests (Zero External Dependencies)
```powershell
$out = "out_test"
javac --release 21 -encoding UTF-8 -d $out (Get-ChildItem plugins\com.abapkit.eclipse.ai\src\com\abapkit\core -Filter "*.java").FullName plugins\com.abapkit.eclipse.ai\test\CoreSelfTest.java
java -cp $out CoreSelfTest
```

### Build & Install OSGi Plugin JAR
Compile all sources in `plugins\com.abapkit.eclipse.ai\src\` against your Eclipse bundle pool (`<eclipse-p2>/pool/plugins/*.jar`) with `--release 21`, copy `plugin.xml`, package with `jar cfm dist\com.abapkit.eclipse.ai_1.0.0.jar plugins\com.abapkit.eclipse.ai\META-INF\MANIFEST.MF -C build_classes .`, and copy the JAR into `<eclipse-install>\dropins\`.

Then restart Eclipse with `-clean`:
```powershell
<eclipse-install>\eclipse.exe -clean
```

---

## Quick Start

1. Open **Window → Show View → Other → AbapKit AI → AbapKit AI Chat** (or press `Ctrl+Alt+K`).
2. Click **`Key`**, paste your API key (Anthropic, OpenAI-compatible, or Gemini), choose whether to save it in Eclipse Secure Storage, and click **`Apply & Detect`**.
3. Your Eclipse ADT project appears automatically in the **`SAP`** dropdown. Click **`Manage`** once to enter your SAP password (and configure `SAP_CA_FILE` or disable TLS verification only for self-signed dev servers).
4. Pin your package (e.g. `/pkg $TMP`) and start building!

---

## Preferences

- **AbapKit AI (`Prefs`):** Provider, API Key, Base URL, Auto-routing, Model, **Max Tool Steps (`0 = unlimited`)**, **Default ATC Variant**, **Auto-run ATC after writes**, **Enforce Clean Core guidelines**.
- **SAP Connections (`Manage`):** Named SAP systems, TLS verification, `SAP_CA_FILE`, mTLS client cert/key, SNC parameters, Node.js executable, MCP server path, Lean Mode, ephemeral runner cleanup, wire tracing.

---

## Troubleshooting

- **`● TLS Error`**: Set `SAP_CA_FILE` to your server's root CA `.pem`, or uncheck **Verify SAP TLS certificates** in **Manage** for dev/training servers only.
- **`● Need pwd`**: Click **`Manage`** and enter your SAP password once (stored in Eclipse Secure Storage).
- **`● Paused`**: `SapLogonGuard` paused calls after an auth rejection to prevent account lockout. Fix your password in **Manage** and test again.
- **Changes after rebuilding MCP server**: Run `/reload` in chat (or restart Eclipse with `-clean`).
