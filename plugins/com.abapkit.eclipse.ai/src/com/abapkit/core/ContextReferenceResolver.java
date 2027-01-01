package com.abapkit.core;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parses @participants and #references from chat prompts and builds token budgets
 * and autocomplete entries — parity with microsoft/vscode-copilot-chat.
 */
public final class ContextReferenceResolver {
    public record Reference(String raw, String kind, String arg) {}
    public record ParsedPrompt(String cleanPrompt, String participant, List<Reference> references) {}
    public record AutocompleteEntry(String trigger, String insertText, String label, String detail) {}
    public record TokenBudget(int system, int rules, int memory, int tools, int history, int attachments, int total, int contextWindow) {}

    private static final Pattern PARTICIPANT_RE = Pattern.compile("^@(workspace|sap|abap|terminal|eclipse|agent)\\b\\s*", Pattern.CASE_INSENSITIVE);
    private static final Pattern REF_RE = Pattern.compile("#(file|selection|editor|problems|changes|codebase|skill|knowledge|fetch)(?::([^\\s]+))?", Pattern.CASE_INSENSITIVE);

    private ContextReferenceResolver() {}

    public static ParsedPrompt parse(String rawPrompt) {
        String text = rawPrompt == null ? "" : rawPrompt;
        String participant = null;
        Matcher pm = PARTICIPANT_RE.matcher(text);
        if (pm.find()) {
            participant = pm.group(1).toLowerCase(Locale.ROOT);
            text = text.substring(pm.end());
        }
        List<Reference> refs = new ArrayList<>();
        Matcher rm = REF_RE.matcher(text);
        while (rm.find()) {
            refs.add(new Reference(rm.group(0), rm.group(1).toLowerCase(Locale.ROOT), rm.group(2)));
        }
        return new ParsedPrompt(text.trim(), participant, refs);
    }

    public static List<String> resolveBlocks(
            ParsedPrompt parsed,
            Path workspaceRoot,
            CustomizationsManager.StudioSnapshot studio,
            String editorContent,
            String selectionContent,
            String diagnosticsText,
            String gitDiffText
    ) {
        List<String> blocks = new ArrayList<>();
        if (parsed == null) return blocks;
        for (Reference r : parsed.references()) {
            try {
                switch (r.kind()) {
                    case "selection" -> {
                        if (selectionContent != null && !selectionContent.isBlank()) {
                            blocks.add("### #selection\n```\n" + cap(selectionContent, 20_000) + "\n```");
                        }
                    }
                    case "editor" -> {
                        if (editorContent != null && !editorContent.isBlank()) {
                            blocks.add("### #editor\n```\n" + cap(editorContent, 20_000) + "\n```");
                        }
                    }
                    case "problems" -> {
                        if (diagnosticsText != null && !diagnosticsText.isBlank()) {
                            blocks.add("### #problems\n" + cap(diagnosticsText, 8_000));
                        }
                    }
                    case "changes" -> {
                        if (gitDiffText != null && !gitDiffText.isBlank()) {
                            blocks.add("### #changes\n```diff\n" + cap(gitDiffText, 12_000) + "\n```");
                        }
                    }
                    case "file" -> {
                        if (workspaceRoot != null && r.arg() != null && !r.arg().isBlank()) {
                            Path target = workspaceRoot.toAbsolutePath().normalize().resolve(r.arg().replace('\\', '/')).normalize();
                            if (target.startsWith(workspaceRoot.toAbsolutePath().normalize()) && Files.isRegularFile(target)) {
                                String body = Files.readString(target, StandardCharsets.UTF_8);
                                blocks.add("### #file:" + r.arg() + "\n```\n" + cap(body, 25_000) + "\n```");
                            }
                        }
                    }
                    case "codebase" -> {
                        if (workspaceRoot != null) {
                            String out = LocalWorkspaceTools.handleToolCall(workspaceRoot, "LocalListFiles", java.util.Map.of("max_results", 60));
                            blocks.add("### " + r.raw() + "\n" + out);
                        }
                    }
                    case "skill" -> {
                        if (studio != null && r.arg() != null) {
                            for (CustomizationsManager.SkillDefinition sk : studio.skills()) {
                                if (sk.name().equalsIgnoreCase(r.arg()) && !sk.content().isBlank()) {
                                    blocks.add("### Skill: " + sk.name() + "\n" + sk.content());
                                    break;
                                }
                            }
                        }
                    }
                    case "knowledge" -> {
                        if (studio != null && r.arg() != null) {
                            String q = r.arg().toLowerCase(Locale.ROOT);
                            for (CustomizationsManager.KnowledgeFile kf : studio.knowledge()) {
                                if (kf.relativePath().toLowerCase(Locale.ROOT).contains(q) && Files.isRegularFile(kf.filePath())) {
                                    String body = Files.readString(kf.filePath(), StandardCharsets.UTF_8);
                                    blocks.add("### Knowledge: " + kf.relativePath() + "\n" + cap(body, 15_000));
                                    break;
                                }
                            }
                        }
                    }
                    case "fetch" -> {
                        if (r.arg() != null && r.arg().matches("(?i)^https?://.*")) {
                            String fetched = LocalWorkspaceTools.fetchWebText(r.arg(), 10_000);
                            blocks.add("### " + r.raw() + "\n" + fetched);
                        }
                    }
                    default -> {}
                }
            } catch (Exception ignored) {
                // Non-fatal reference resolution error
            }
        }
        return blocks;
    }

    public static List<AutocompleteEntry> autocompleteCatalog(CustomizationsManager.StudioSnapshot studio) {
        List<AutocompleteEntry> list = new ArrayList<>();
        String[][] slashes = {
                {"/help", "Show all commands, #refs, and @participants"},
                {"/plan", "Structured plan with clarifying questions"},
                {"/explain", "Explain selected code"},
                {"/fix", "Fix bugs or syntax errors"},
                {"/review", "Review code for Clean Core, security & bugs"},
                {"/tests", "Generate & run unit tests"},
                {"/doc", "Generate documentation"},
                {"/commit", "Generate git commit message"},
                {"/problems", "Inspect Eclipse Problems markers"},
                {"/changes", "Review git / pending changes"},
                {"/compact", "Compact conversation context"},
                {"/init", "Analyze workspace and scaffold ABAPKIT.md"},
                {"/pkg", "Pin target SAP package (/pkg $TMP)"},
                {"/tr", "Pin target transport (/tr A4HK...)"},
                {"/remember", "Save persistent memory rule"},
                {"/memory", "View persistent memory"},
                {"/forget", "Clear persistent memory"},
                {"/atc", "Run ATC Clean Core check"},
                {"/dump", "Inspect latest ST22 short dump"},
                {"/debug", "Analyze runtime error / breakpoints"},
                {"/whereused", "Trace Z*/Y* references"},
                {"/graph", "Trace SRVB/SRVD/CDS/BDEF/CLAS/TABL stack"},
                {"/name", "Validate naming convention & collision"},
                {"/inactive", "Inspect & recover inactive SAP objects"},
                {"/traces", "ST05/ABAP/memory/Cross/SQLM traces"},
                {"/lint", "Run AbapLint (Cloud|Standard)"},
                {"/note", "Preview SAP Note / KBA & prereqs"},
                {"/help-sap", "Search SAP Help & feature matrix"},
                {"/config-status", "Config Agent policy & audit chain"},
                {"/gui-status", "SAP GUI Scripting bridge status"},
                {"/mcp-tools", "Browse all 286 abapkit-mcp tools"},
                {"/test", "Generate & run ABAP Unit tests"},
                {"/checkpoints", "List pre-edit SAP rollback snapshots"},
                {"/undo", "Restore latest SAP checkpoint"},
                {"/continue", "Resume from where agent stopped"},
                {"/retry", "Re-run the last prompt"},
                {"/queue", "Queue a follow-up prompt"},
                {"/verify", "Spawn read-only verifier sub-agent"},
                {"/agents", "Toggle Sub-Agents panel"},
                {"/visualize", "Render SVG workflow diagram"},
                {"/diagnostics", "Show redacted Session Diagnostic Report"},
                {"/export", "Export chat transcript as Markdown"},
                {"/stats", "Show session telemetry & token usage"},
                {"/reload", "Hot-reload MCP servers"},
                {"/clear", "Start new chat session"}
        };
        for (String[] s : slashes) list.add(new AutocompleteEntry("/", s[0] + " ", s[0], s[1]));
        if (studio != null) {
            for (CustomizationsManager.PromptFile pf : studio.prompts()) {
                list.add(new AutocompleteEntry("/", "/" + pf.name() + " ", "/" + pf.name(), "[prompt] " + pf.description()));
            }
        }
        String[][] refs = {
                {"#editor", "Attach active editor content"},
                {"#selection", "Attach selected code"},
                {"#problems", "Attach Eclipse Problems markers"},
                {"#changes", "Attach git diff / staged changes"},
                {"#file:", "Attach workspace file (#file:path)"},
                {"#codebase:", "List workspace files"},
                {"#skill:", "Include a SKILL.md guide"},
                {"#knowledge:", "Include a knowledge file"},
                {"#fetch:", "Fetch HTTP/HTTPS page text"}
        };
        for (String[] r : refs) list.add(new AutocompleteEntry("#", r[0], r[0], r[1]));
        if (studio != null) {
            for (CustomizationsManager.SkillDefinition sk : studio.skills()) {
                if (!sk.missingSkillMd()) {
                    list.add(new AutocompleteEntry("#", "#skill:" + sk.name() + " ", "#skill:" + sk.name(), "[skill] " + sk.description()));
                }
            }
            for (CustomizationsManager.KnowledgeFile kf : studio.knowledge()) {
                list.add(new AutocompleteEntry("#", "#knowledge:" + kf.name() + " ", "#knowledge:" + kf.name(), "[knowledge] " + kf.relativePath()));
            }
        }
        String[][] parts = {
                {"@workspace", "Local Eclipse workspace focus"},
                {"@sap", "SAP ADT / MCP focus"},
                {"@abap", "Clean Core ABAP / CDS / RAP"},
                {"@terminal", "Explain or debug commands"},
                {"@eclipse", "Eclipse IDE & markers"},
                {"@agent", "Autonomous end-to-end execution"}
        };
        for (String[] p : parts) list.add(new AutocompleteEntry("@", p[0] + " ", p[0], p[1]));
        return list;
    }

    public static TokenBudget computeBudget(String sys, String rules, String mem, String tools, String hist, String attach, int contextWindow) {
        int s = est(sys), r = est(rules), m = est(mem), t = est(tools), h = est(hist), a = est(attach);
        return new TokenBudget(s, r, m, t, h, a, s + r + m + t + h + a, contextWindow > 0 ? contextWindow : 128_000);
    }

    private static int est(String s) {
        return s == null ? 0 : (s.length() + 3) / 4;
    }

    private static String cap(String s, int max) {
        return s.length() > max ? s.substring(0, max) : s;
    }
}
