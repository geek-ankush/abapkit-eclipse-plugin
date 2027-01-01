package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Loads, validates, scaffolds, exports, and imports workspace customizations:
 * - Custom Agents (.abapkit/agents/*.agent.md, .github/agents/*.agent.md)
 * - Reusable Prompt Files (.abapkit/prompts/*.prompt.md, .abapkit/commands/*.md)
 * - Skills (.abapkit/skills/<name>/SKILL.md) including bare folder diagnostics
 * - Scoped Instructions (.abapkit/instructions/*.instructions.md with applyTo globs)
 * - Knowledge Files (.abapkit/knowledge/**)
 * - Lifecycle Hooks (.abapkit/hooks.json, .github/hooks/*.json)
 *
 * Parity with both microsoft/vscode-copilot-chat and microsoft/vscode-copilotstudio.
 */
public final class CustomizationsManager {
    public record FrontmatterDoc(Map<String, Object> data, String body) {}

    public record InstructionFile(String id, String label, Path filePath, String applyTo, String content) {}

    public record PromptFile(String id, String name, String description, Path filePath, String mode, String body, boolean builtin) {}

    public record SkillDefinition(String id, String name, String description, Path dirPath, Path skillFilePath, String content, boolean valid, boolean missingSkillMd, boolean builtin) {}

    public record AgentDefinition(String id, String name, String description, String instructions, String mode, String model, List<String> toolGroups, List<String> skills, Path filePath, boolean builtin) {}

    public record KnowledgeFile(String id, String name, String relativePath, Path filePath, long sizeBytes) {}

    public record DiagnosticItem(String filePath, int line, String severity, String message) {}

    public record StudioSnapshot(
            List<InstructionFile> instructions,
            List<PromptFile> prompts,
            List<SkillDefinition> skills,
            List<AgentDefinition> agents,
            List<KnowledgeFile> knowledge,
            List<HookRunner.HookRule> hooks,
            List<DiagnosticItem> diagnostics
    ) {}

    private static final Pattern FM_PATTERN = Pattern.compile("^---\\r?\\n([\\s\\S]*?)\\r?\\n---\\r?\\n?([\\s\\S]*)$");
    private static final Pattern KV_PATTERN = Pattern.compile("^([A-Za-z0-9_-]+):\\s*(.*)$");

    private CustomizationsManager() {}

    public static List<PromptFile> builtinPrompts() {
        return List.of(
                new PromptFile("builtin:plan", "plan", "Create a structured step-by-step implementation plan with clarifying questions", null, "Plan",
                        "Analyze the request first using read/search tools. If anything is ambiguous, ask clarifying questions. Then output a clear dependency-ordered plan using CreatePlan and wait for confirmation before modifying anything.", true),
                new PromptFile("builtin:init", "init", "Analyze workspace and scaffold ABAPKIT.md project instructions", null, "Edit",
                        "Inspect the workspace structure, build files, conventions, and tests. Then draft and save a concise ABAPKIT.md.", true),
                new PromptFile("builtin:create-prompt", "create-prompt", "Scaffold a reusable .abapkit/prompts/*.prompt.md template", null, "Edit",
                        "Create a reusable prompt file under .abapkit/prompts/<name>.prompt.md with YAML frontmatter (name, description, mode).", true),
                new PromptFile("builtin:create-instructions", "create-instructions", "Scaffold .abapkit/instructions/*.instructions.md rules", null, "Edit",
                        "Create a scoped instruction file under .abapkit/instructions/<name>.instructions.md with applyTo glob frontmatter.", true),
                new PromptFile("builtin:create-skill", "create-skill", "Scaffold a new .abapkit/skills/<name>/SKILL.md skill", null, "Edit",
                        "Create a new skill folder under .abapkit/skills/<name>/SKILL.md with frontmatter (name, description), steps, and checklist.", true),
                new PromptFile("builtin:create-agent", "create-agent", "Scaffold a custom agent (.abapkit/agents/<name>.agent.md)", null, "Edit",
                        "Create a custom agent definition under .abapkit/agents/<name>.agent.md with frontmatter (name, description, mode, tools).", true),
                new PromptFile("builtin:create-hook", "create-hook", "Scaffold .abapkit/hooks.json lifecycle hooks", null, "Edit",
                        "Create or update .abapkit/hooks.json with SessionStart, PreToolUse, PostToolUse, or Stop hooks.", true),
                new PromptFile("builtin:abap-rap", "abap-rap", "Build a Clean Core ABAP RAP stack end-to-end", null, "Agent",
                        "Plan and build a Clean Core RAP stack in strict dependency order: Table -> Root CDS View Entity (no key mandt) -> Projection View -> BDEF -> ZBP_* class -> DDLX -> SRVD -> SRVB -> CheckSyntax per object -> batch ActivateObjects -> RunAtcCheck.", true)
        );
    }

    public static List<AgentDefinition> builtinAgents() {
        return List.of(
                new AgentDefinition("builtin:abap-architect", "ABAP Architect", "Principal Clean Core SAP RAP/CDS architect",
                        "You are a Principal SAP Clean Core Architect. Prefer SAP-released CDS views & BOs (I_SalesOrderTP, I_Product, I_Customer), avoid direct classic table reads, design strict dependency-ordered RAP stacks, and use CreatePlan & VisualizeWorkflow to communicate architecture.",
                        "Plan", "", List.of("read", "search", "sap", "agent", "memory"), List.of("abap-clean-core"), null, true),
                new AgentDefinition("builtin:code-reviewer", "Code Reviewer", "Read-only code, security, Clean Core & performance auditor",
                        "You are a strict Code Reviewer. Inspect code and diffs for bugs, security risks, edge cases, Clean Core violations, SELECT in LOOP performance traps, and missing tests. Report prioritized findings with exact line numbers.",
                        "Ask", "", List.of("read", "search", "sap", "agent"), List.of("abap-clean-core"), null, true),
                new AgentDefinition("builtin:test-engineer", "Test Engineer", "Writes and executes ABAP Unit & workspace tests",
                        "You are a Test Automation Engineer. Write thorough, isolated unit tests covering happy paths, edge cases, and failure handling. Run tests after edits and fix failures.",
                        "Edit", "", List.of("read", "search", "edit", "execute", "sap", "agent"), List.of("troubleshoot"), null, true)
        );
    }

    public static List<SkillDefinition> builtinSkills() {
        return List.of(
                new SkillDefinition("builtin:abap-clean-core", "abap-clean-core", "Clean Core ABAP, CDS View Entity & RAP checklist", null, null,
                        "- Never expose `key mandt` in CDS View Entities (client is implicit).\n- Prefer SAP-released APIs/CDS views (C1 contract).\n- Run CheckSyntax immediately after each object edit.\n- Batch-activate dependent objects together at the end.\n- Run RunAtcCheck after activation.", true, false, true),
                new SkillDefinition("builtin:troubleshoot", "troubleshoot", "Root-cause debugging for ST22 dumps and compiler errors", null, null,
                        "1. Gather exact dump/error details.\n2. Inspect failing line and callers.\n3. Apply minimal targeted fix.\n4. Re-check syntax and tests.", true, false, true),
                new SkillDefinition("builtin:agent-customization", "agent-customization", "Guide to authoring agents, prompts, skills, instructions, and hooks", null, null,
                        "Author customizations under `.abapkit/` (or `.github/`): `agents/*.agent.md`, `prompts/*.prompt.md`, `skills/<name>/SKILL.md`, `instructions/*.instructions.md`, `knowledge/*`, `hooks.json`.", true, false, true)
        );
    }

    @SuppressWarnings("unchecked")
    public static FrontmatterDoc parseFrontmatter(String raw) {
        if (raw == null) return new FrontmatterDoc(Map.of(), "");
        Matcher m = FM_PATTERN.matcher(raw);
        if (!m.matches()) return new FrontmatterDoc(Map.of(), raw.trim());
        Map<String, Object> data = new LinkedHashMap<>();
        String listKey = "";
        for (String line : m.group(1).split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
            if (trimmed.startsWith("- ") && !listKey.isEmpty()) {
                List<String> list = (List<String>) data.computeIfAbsent(listKey, k -> new ArrayList<String>());
                list.add(stripQuotes(trimmed.substring(2).trim()));
                continue;
            }
            Matcher kv = KV_PATTERN.matcher(line);
            if (!kv.matches()) continue;
            String key = kv.group(1);
            String val = kv.group(2).trim();
            if (val.isEmpty()) {
                listKey = key;
                data.put(key, new ArrayList<String>());
            } else if (val.startsWith("[") && val.endsWith("]")) {
                listKey = "";
                List<String> items = new ArrayList<>();
                for (String p : val.substring(1, val.length() - 1).split(",")) {
                    String c = stripQuotes(p.trim());
                    if (!c.isEmpty()) items.add(c);
                }
                data.put(key, items);
            } else {
                listKey = "";
                data.put(key, stripQuotes(val));
            }
        }
        return new FrontmatterDoc(data, m.group(2).trim());
    }

    private static String stripQuotes(String s) {
        if (s.length() >= 2 && ((s.startsWith("\"") && s.endsWith("\"")) || (s.startsWith("'") && s.endsWith("'")))) {
            return s.substring(1, s.length() - 1);
        }
        return s;
    }

    public static boolean matchesGlob(String filePath, String globPattern) {
        if (globPattern == null || globPattern.isBlank() || "*".equals(globPattern) || "**".equals(globPattern)) return true;
        String norm = (filePath == null ? "" : filePath).replace('\\', '/').toLowerCase(Locale.ROOT);
        for (String rawPat : globPattern.split(",")) {
            String p = rawPat.trim().replace('\\', '/').toLowerCase(Locale.ROOT);
            if (p.isEmpty()) continue;
            String regex = "^" + p
                    .replace(".", "\\.")
                    .replace("**", "__GLOBSTAR__")
                    .replace("*", "[^/]*")
                    .replace("__GLOBSTAR__", ".*")
                    .replace("?", ".") + "$";
            if (norm.matches(regex)) return true;
            if (!p.contains("/") && norm.endsWith(p.replaceAll("^\\*", ""))) return true;
        }
        return false;
    }

    public static StudioSnapshot loadWorkspace(Path workspaceRoot) {
        List<InstructionFile> instructions = new ArrayList<>();
        List<PromptFile> prompts = new ArrayList<>(builtinPrompts());
        List<SkillDefinition> skills = new ArrayList<>(builtinSkills());
        List<AgentDefinition> agents = new ArrayList<>(builtinAgents());
        List<KnowledgeFile> knowledge = new ArrayList<>();
        List<HookRunner.HookRule> hooks = new ArrayList<>();
        List<DiagnosticItem> diagnostics = new ArrayList<>();

        List<Path> roots = new ArrayList<>();
        Path globalHome = Path.of(System.getProperty("user.home", "."), ".abapkit");
        if (Files.isDirectory(globalHome)) roots.add(globalHome);
        if (workspaceRoot != null) {
            roots.add(workspaceRoot.resolve(".abapkit"));
            roots.add(workspaceRoot.resolve(".github"));
        }

        for (Path root : roots) {
            scanInstructions(root.resolve("instructions"), instructions);
            scanPrompts(root.resolve("prompts"), prompts, diagnostics);
            scanPrompts(root.resolve("commands"), prompts, diagnostics);
            scanSkills(root.resolve("skills"), skills, diagnostics);
            scanAgents(root.resolve("agents"), agents, diagnostics);
            scanKnowledge(root.resolve("knowledge"), knowledge);
            hooks.addAll(HookRunner.loadHookRules(root, diagnostics));
        }

        return new StudioSnapshot(instructions, prompts, skills, agents, knowledge, hooks, diagnostics);
    }

    private static void scanInstructions(Path dir, List<InstructionFile> out) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .forEach(p -> {
                        try {
                            FrontmatterDoc fm = parseFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
                            String applyTo = fm.data().get("applyTo") instanceof String str ? str : null;
                            out.add(new InstructionFile(p.toString(), p.getFileName().toString(), p, applyTo, fm.body()));
                        } catch (IOException ignored) {}
                    });
        } catch (IOException ignored) {}
    }

    private static void scanPrompts(Path dir, List<PromptFile> out, List<DiagnosticItem> diags) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".md"))
                    .forEach(p -> {
                        try {
                            FrontmatterDoc fm = parseFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
                            String fname = p.getFileName().toString();
                            String base = fname.replaceAll("(?i)\\.prompt\\.md$|\\.md$", "");
                            String name = fm.data().get("name") instanceof String str && !str.isBlank() ? str : base;
                            String desc = fm.data().get("description") instanceof String str ? str : "Custom prompt template";
                            String mode = fm.data().get("mode") instanceof String str ? str : "";
                            if (fm.body().isBlank()) {
                                diags.add(new DiagnosticItem(p.toString(), 1, "WARNING", "Prompt file '" + fname + "' has an empty body."));
                            }
                            out.add(new PromptFile(p.toString(), name, desc, p, mode, fm.body(), false));
                        } catch (IOException ignored) {}
                    });
        } catch (IOException ignored) {}
    }

    private static void scanSkills(Path dir, List<SkillDefinition> out, List<DiagnosticItem> diags) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(Files::isDirectory).forEach(sub -> {
                String folderName = sub.getFileName().toString();
                Path skillFile = sub.resolve("SKILL.md");
                if (!Files.isRegularFile(skillFile)) {
                    out.add(new SkillDefinition(sub.toString(), folderName, "Missing SKILL.md — scaffold to activate", sub, null, "", false, true, false));
                    diags.add(new DiagnosticItem(sub.toString(), 1, "WARNING", "Skill folder '" + folderName + "' is missing SKILL.md."));
                    return;
                }
                try {
                    FrontmatterDoc fm = parseFrontmatter(Files.readString(skillFile, StandardCharsets.UTF_8));
                    String name = fm.data().get("name") instanceof String str && !str.isBlank() ? str : folderName;
                    String desc = fm.data().get("description") instanceof String str ? str : "";
                    if (desc.isBlank()) {
                        diags.add(new DiagnosticItem(skillFile.toString(), 1, "WARNING", "Skill '" + name + "' is missing 'description' in YAML frontmatter."));
                    }
                    out.add(new SkillDefinition(skillFile.toString(), name, desc.isBlank() ? "Workspace skill" : desc, sub, skillFile, fm.body(), !fm.body().isBlank(), false, false));
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    @SuppressWarnings("unchecked")
    private static void scanAgents(Path dir, List<AgentDefinition> out, List<DiagnosticItem> diags) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.list(dir)) {
            s.filter(p -> {
                String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
                return Files.isRegularFile(p) && (n.endsWith(".md") || n.endsWith(".yml") || n.endsWith(".yaml"));
            }).forEach(p -> {
                try {
                    FrontmatterDoc fm = parseFrontmatter(Files.readString(p, StandardCharsets.UTF_8));
                    String fname = p.getFileName().toString();
                    String base = fname.replaceAll("(?i)\\.agent\\.md$|\\.agent\\.ya?ml$|\\.md$|\\.ya?ml$", "");
                    String name = fm.data().get("name") instanceof String str && !str.isBlank() ? str : base;
                    String desc = fm.data().get("description") instanceof String str ? str : "Custom agent";
                    String mode = fm.data().get("mode") instanceof String str && !str.isBlank() ? str : "Edit";
                    String model = fm.data().get("model") instanceof String str ? str : "";
                    List<String> tools = fm.data().get("tools") instanceof List<?> l ? (List<String>) l : List.of();
                    List<String> skills = fm.data().get("skills") instanceof List<?> l ? (List<String>) l : List.of();
                    String instr = !fm.body().isBlank() ? fm.body() : (fm.data().get("instructions") instanceof String str ? str : "");
                    if (!fm.data().containsKey("name")) {
                        diags.add(new DiagnosticItem(p.toString(), 1, "INFO", "Agent '" + fname + "' has no explicit 'name' in frontmatter."));
                    }
                    out.add(new AgentDefinition(p.toString(), name, desc, instr, mode, model, tools, skills, p, false));
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static void scanKnowledge(Path dir, List<KnowledgeFile> out) {
        if (!Files.isDirectory(dir)) return;
        try (Stream<Path> s = Files.walk(dir, 5)) {
            s.filter(Files::isRegularFile).limit(200).forEach(p -> {
                try {
                    String rel = dir.relativize(p).toString().replace('\\', '/');
                    out.add(new KnowledgeFile(p.toString(), p.getFileName().toString(), rel, p, Files.size(p)));
                } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    public static Path scaffoldSkill(Path skillDir, String name, String description) throws IOException {
        Files.createDirectories(skillDir);
        Path fp = skillDir.resolve("SKILL.md");
        String content = "---\nname: " + name + "\ndescription: " + (description == null || description.isBlank() ? "Describe when to use this skill." : description)
                + "\n---\n\n# " + name + "\n\n## Steps\n1. Inspect relevant files/objects first.\n2. Make minimal, clean changes.\n3. Verify syntax and tests.\n";
        Files.writeString(fp, content, StandardCharsets.UTF_8);
        return fp;
    }

    public static Path scaffoldAgent(Path workspaceRoot, String name, String mode) throws IOException {
        Path dir = workspaceRoot.resolve(".abapkit").resolve("agents");
        Files.createDirectories(dir);
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) slug = "custom-agent";
        Path fp = dir.resolve(slug + ".agent.md");
        String safeMode = (mode == null || mode.isBlank()) ? "Edit" : mode;
        String content = "---\nname: " + name + "\ndescription: Custom " + safeMode + " agent\nmode: " + safeMode
                + "\ntools:\n  - read\n  - search\n  - edit\n  - sap\n---\n\nYou are " + name + ". Follow project conventions, verify every change, and keep responses concise.\n";
        Files.writeString(fp, content, StandardCharsets.UTF_8);
        return fp;
    }

    public static Path scaffoldPrompt(Path workspaceRoot, String name) throws IOException {
        Path dir = workspaceRoot.resolve(".abapkit").resolve("prompts");
        Files.createDirectories(dir);
        String slug = name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-").replaceAll("^-|-$", "");
        if (slug.isEmpty()) slug = "custom-prompt";
        Path fp = dir.resolve(slug + ".prompt.md");
        String content = "---\nname: " + slug + "\ndescription: Reusable prompt for " + name + "\nmode: Edit\n---\n\nPerform the following task:\n1. Inspect relevant files/objects.\n2. Implement the change cleanly.\n3. Run verification checks.\n";
        Files.writeString(fp, content, StandardCharsets.UTF_8);
        return fp;
    }

    /** Exports an agent profile package (agent.yaml + instructions.md + skills/ + knowledge/ + prompts/). */
    public static List<Path> exportAgentPackage(Path workspaceRoot, Path targetDir, AgentDefinition agent) throws IOException {
        Files.createDirectories(targetDir);
        List<Path> exported = new ArrayList<>();
        StringBuilder manifest = new StringBuilder();
        manifest.append("name: \"").append(agent.name().replace("\"", "\\\"")).append("\"\n");
        manifest.append("description: \"").append(agent.description().replace("\"", "\\\"")).append("\"\n");
        manifest.append("mode: ").append(agent.mode()).append('\n');
        if (agent.model() != null && !agent.model().isBlank()) {
            manifest.append("model: \"").append(agent.model()).append("\"\n");
        }
        if (agent.toolGroups() != null && !agent.toolGroups().isEmpty()) {
            manifest.append("tools:\n");
            for (String t : agent.toolGroups()) manifest.append("  - ").append(t).append('\n');
        }
        Path mf = targetDir.resolve("agent.yaml");
        Files.writeString(mf, manifest.toString(), StandardCharsets.UTF_8);
        exported.add(mf);

        Path instr = targetDir.resolve("instructions.md");
        Files.writeString(instr, (agent.instructions() == null ? "" : agent.instructions()) + "\n", StandardCharsets.UTF_8);
        exported.add(instr);

        if (workspaceRoot != null) {
            for (String sub : List.of("skills", "knowledge", "prompts")) {
                Path src = workspaceRoot.resolve(".abapkit").resolve(sub);
                if (Files.isDirectory(src)) {
                    Path dst = targetDir.resolve(sub);
                    copyDirectory(src, dst);
                    exported.add(dst);
                }
            }
        }
        return exported;
    }

    /** Imports an exported agent package into <workspace>/.abapkit/. */
    public static int importAgentPackage(Path sourceDir, Path workspaceRoot) throws IOException {
        int count = 0;
        Path mf = sourceDir.resolve("agent.yaml");
        Path instr = sourceDir.resolve("instructions.md");
        if (Files.isRegularFile(mf)) {
            String rawMf = Files.readString(mf, StandardCharsets.UTF_8).trim();
            String rawInstr = Files.isRegularFile(instr) ? Files.readString(instr, StandardCharsets.UTF_8).trim() : "";
            String slug = sourceDir.getFileName().toString().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_-]+", "-");
            if (slug.isEmpty()) slug = "imported-agent";
            Path agentsDir = workspaceRoot.resolve(".abapkit").resolve("agents");
            Files.createDirectories(agentsDir);
            Files.writeString(agentsDir.resolve(slug + ".agent.md"), "---\n" + rawMf + "\n---\n\n" + rawInstr + "\n", StandardCharsets.UTF_8);
            count++;
        }
        for (String sub : List.of("skills", "knowledge", "prompts")) {
            Path src = sourceDir.resolve(sub);
            if (Files.isDirectory(src)) {
                copyDirectory(src, workspaceRoot.resolve(".abapkit").resolve(sub));
                count++;
            }
        }
        return count;
    }

    private static void copyDirectory(Path src, Path dst) throws IOException {
        try (Stream<Path> walk = Files.walk(src)) {
            for (Path p : walk.toList()) {
                Path target = dst.resolve(src.relativize(p));
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    if (target.getParent() != null) Files.createDirectories(target.getParent());
                    Files.copy(p, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
    }
}
