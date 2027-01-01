package com.abapkit.core;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Full suite of workspace-scoped local tools + agent studio tools:
 * - Legacy: LocalListFiles, LocalReadFile, LocalEditFile, LocalSearchText
 * - Copilot Chat parity: LocalReadStructure, LocalFindFiles, LocalReplaceString,
 *   LocalMultiReplace, LocalInsertEdit, LocalApplyPatch, LocalDeleteFile,
 *   LocalGitStatus, LocalRunCommand, LocalFetchWeb, MemoryTool, ManageTodoList,
 *   AskQuestions, CreatePlan, ToolSearch, SwitchMode
 * - Copilot Studio parity: VisualizeWorkflow
 */
public final class LocalWorkspaceTools {
    public static final Set<String> TOOL_NAMES = Set.of(
            "LocalListFiles", "LocalReadFile", "LocalEditFile", "LocalSearchText",
            "LocalReadStructure", "LocalFindFiles", "LocalReplaceString", "LocalMultiReplace",
            "LocalInsertEdit", "LocalApplyPatch", "LocalDeleteFile", "LocalGitStatus",
            "LocalRunCommand", "LocalFetchWeb", "MemoryTool", "ManageTodoList",
            "AskQuestions", "CreatePlan", "VisualizeWorkflow", "ToolSearch", "SwitchMode"
    );

    private LocalWorkspaceTools() {}

    public static boolean isLocalTool(String name) {
        return name != null && TOOL_NAMES.contains(name);
    }

    public static boolean isWriteLocalTool(String name) {
        return name != null && Set.of(
                "LocalEditFile", "LocalReplaceString", "LocalMultiReplace",
                "LocalInsertEdit", "LocalApplyPatch", "LocalDeleteFile", "LocalRunCommand"
        ).contains(name);
    }

    public static List<McpTool> toolDefinitions() {
        return List.of(
                new McpTool("LocalListFiles", "List files inside the local Eclipse workspace directory.",
                        Map.of("type", "object", "properties", Map.of(
                                "subpath", Map.of("type", "string"),
                                "max_results", Map.of("type", "integer")))),
                new McpTool("LocalReadStructure", "Return a compact directory tree of the Eclipse workspace.",
                        Map.of("type", "object", "properties", Map.of(
                                "max_depth", Map.of("type", "integer", "description", "Default 3")))),
                new McpTool("LocalFindFiles", "Find workspace files matching a wildcard/substring pattern (* and ?).",
                        Map.of("type", "object", "properties", Map.of(
                                "pattern", Map.of("type", "string")), "required", List.of("pattern"))),
                new McpTool("LocalReadFile", "Read a text file inside the local Eclipse workspace (optional 1-based line range).",
                        Map.of("type", "object", "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "start_line", Map.of("type", "integer"),
                                "end_line", Map.of("type", "integer")), "required", List.of("path"))),
                new McpTool("LocalEditFile", "Create or overwrite a text file inside the workspace (tracked by ChangeManager).",
                        Map.of("type", "object", "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "content", Map.of("type", "string")), "required", List.of("path", "content"))),
                new McpTool("LocalReplaceString", "Replace an exact unique string inside a workspace file.",
                        Map.of("type", "object", "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "old_string", Map.of("type", "string"),
                                "new_string", Map.of("type", "string")), "required", List.of("path", "old_string", "new_string"))),
                new McpTool("LocalMultiReplace", "Apply multiple exact replacements across one or more workspace files.",
                        Map.of("type", "object", "properties", Map.of(
                                "replacements", Map.of("type", "array", "items", Map.of("type", "object"))),
                                "required", List.of("replacements"))),
                new McpTool("LocalInsertEdit", "Insert text at a 1-based line number inside a workspace file.",
                        Map.of("type", "object", "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "line", Map.of("type", "integer"),
                                "content", Map.of("type", "string")), "required", List.of("path", "line", "content"))),
                new McpTool("LocalApplyPatch", "Apply a unified diff patch (@@ hunks) to a workspace file.",
                        Map.of("type", "object", "properties", Map.of(
                                "path", Map.of("type", "string"),
                                "patch", Map.of("type", "string")), "required", List.of("path", "patch"))),
                new McpTool("LocalDeleteFile", "Delete a workspace file (always asks approval).",
                        Map.of("type", "object", "properties", Map.of("path", Map.of("type", "string")), "required", List.of("path"))),
                new McpTool("LocalSearchText", "Search text across local Eclipse workspace files.",
                        Map.of("type", "object", "properties", Map.of(
                                "query", Map.of("type", "string"),
                                "max_results", Map.of("type", "integer")), "required", List.of("query"))),
                new McpTool("LocalGitStatus", "Show git status and optional unified diff for the workspace.",
                        Map.of("type", "object", "properties", Map.of("include_diff", Map.of("type", "boolean")))),
                new McpTool("LocalRunCommand", "Execute a shell command in the workspace (always asks approval).",
                        Map.of("type", "object", "properties", Map.of(
                                "command", Map.of("type", "string"),
                                "timeout_seconds", Map.of("type", "integer")), "required", List.of("command"))),
                new McpTool("LocalFetchWeb", "Fetch a public HTTP/HTTPS page and return extracted plain text.",
                        Map.of("type", "object", "properties", Map.of(
                                "url", Map.of("type", "string"),
                                "max_chars", Map.of("type", "integer")), "required", List.of("url"))),
                new McpTool("MemoryTool", "View, create, append, replace, or delete persistent memory entries.",
                        Map.of("type", "object", "properties", Map.of(
                                "action", Map.of("type", "string", "description", "view|create|append|replace|delete"),
                                "key", Map.of("type", "string"),
                                "content", Map.of("type", "string"),
                                "old_string", Map.of("type", "string"),
                                "new_string", Map.of("type", "string")), "required", List.of("action"))),
                new McpTool("ManageTodoList", "Update the live task checklist shown in the chat sidebar.",
                        Map.of("type", "object", "properties", Map.of(
                                "items", Map.of("type", "array", "items", Map.of("type", "object"))), "required", List.of("items"))),
                new McpTool("AskQuestions", "Ask the user clarifying multiple-choice or free-text questions.",
                        Map.of("type", "object", "properties", Map.of(
                                "questions", Map.of("type", "array", "items", Map.of("type", "object"))), "required", List.of("questions"))),
                new McpTool("CreatePlan", "Present a structured implementation plan with an Execute Plan handoff.",
                        Map.of("type", "object", "properties", Map.of(
                                "title", Map.of("type", "string"),
                                "summary", Map.of("type", "string"),
                                "steps", Map.of("type", "array", "items", Map.of("type", "string"))),
                                "required", List.of("title", "steps"))),
                new McpTool("VisualizeWorkflow", "Render a self-contained SVG flowchart diagram of a workflow or architecture.",
                        Map.of("type", "object", "properties", Map.of(
                                "title", Map.of("type", "string"),
                                "nodes", Map.of("type", "array", "items", Map.of("type", "object")),
                                "edges", Map.of("type", "array", "items", Map.of("type", "object"))),
                                "required", List.of("title", "nodes"))),
                new McpTool("ToolSearch", "Search all available MCP and local tools by keyword.",
                        Map.of("type", "object", "properties", Map.of("query", Map.of("type", "string")), "required", List.of("query"))),
                new McpTool("SwitchMode", "Switch chat mode (Ask, Edit, Plan, Agent).",
                        Map.of("type", "object", "properties", Map.of(
                                "mode", Map.of("type", "string"),
                                "reason", Map.of("type", "string")), "required", List.of("mode")))
        );
    }

    public static String handleToolCall(Path workspaceRoot, String name, Map<String, Object> args) {
        return handleToolCall(workspaceRoot, name, args, null, "turn", true, null);
    }

    @SuppressWarnings("unchecked")
    public static String handleToolCall(
            Path workspaceRoot,
            String name,
            Map<String, Object> args,
            ChangeManager changeManager,
            String turnId,
            boolean applyImmediately,
            MemoryStore memoryStore
    ) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        try {
            if ("LocalFetchWeb".equals(name)) {
                String url = str(safeArgs, "url");
                int max = safeArgs.get("max_chars") instanceof Number n ? n.intValue() : 8000;
                return fetchWebText(url, max);
            }
            if ("MemoryTool".equals(name)) {
                return handleMemoryTool(memoryStore == null ? new MemoryStore() : memoryStore, safeArgs);
            }
            if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
                return "ERROR: No local Eclipse workspace directory available.";
            }
            return switch (name) {
                case "LocalListFiles" -> listFiles(workspaceRoot, safeArgs);
                case "LocalReadStructure" -> readStructure(workspaceRoot, safeArgs);
                case "LocalFindFiles" -> findFiles(workspaceRoot, safeArgs);
                case "LocalReadFile" -> readFile(workspaceRoot, safeArgs);
                case "LocalEditFile" -> editFile(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalReplaceString" -> replaceString(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalMultiReplace" -> multiReplace(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalInsertEdit" -> insertEdit(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalApplyPatch" -> applyPatch(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalDeleteFile" -> deleteFile(workspaceRoot, safeArgs, changeManager, turnId, applyImmediately);
                case "LocalSearchText" -> searchText(workspaceRoot, safeArgs);
                case "LocalGitStatus" -> gitStatus(workspaceRoot, safeArgs);
                case "LocalRunCommand" -> runCommand(workspaceRoot, safeArgs);
                default -> "ERROR: Unknown local tool: " + name;
            };
        } catch (Exception ex) {
            return "ERROR: " + name + " failed: " + ex.getMessage();
        }
    }

    private static String handleMemoryTool(MemoryStore store, Map<String, Object> args) throws IOException {
        String action = str(args, "action").toLowerCase(Locale.ROOT);
        String key = str(args, "key");
        if ("view".equals(action) || action.isEmpty()) {
            if (!key.isEmpty()) {
                String v = store.load().entries().get(key);
                return v == null ? "Memory entry '" + key + "' not found." : "[" + key + "]\n" + v;
            }
            return store.load().toReadableText();
        }
        if (key.isEmpty()) return "ERROR: 'key' is required for " + action + ".";
        return switch (action) {
            case "create" -> { store.setEntry(key, str(args, "content")); yield "Saved memory entry '" + key + "'."; }
            case "append" -> { store.appendEntry(key, str(args, "content")); yield "Appended to memory entry '" + key + "'."; }
            case "replace" -> store.replaceInEntry(key, str(args, "old_string"), str(args, "new_string"));
            case "delete" -> store.deleteEntry(key) ? "Deleted memory entry '" + key + "'." : "Memory entry '" + key + "' not found.";
            default -> "ERROR: Unknown memory action '" + action + "'.";
        };
    }

    public static String fetchWebText(String url, int maxChars) throws IOException, InterruptedException {
        if (url == null || !url.matches("(?i)^https?://.*")) {
            return "ERROR: Only http:// and https:// URLs are allowed.";
        }
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NORMAL).build();
        HttpRequest req = HttpRequest.newBuilder().uri(URI.create(url.trim()))
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", "abapkit-eclipse-plugin/2.0")
                .GET().build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() < 200 || resp.statusCode() >= 300) {
            return "ERROR: HTTP " + resp.statusCode() + " fetching " + url;
        }
        String text = resp.body();
        String ct = resp.headers().firstValue("content-type").orElse("");
        if (ct.toLowerCase(Locale.ROOT).contains("html")) {
            text = stripHtml(text);
        }
        int cap = Math.max(500, Math.min(20_000, maxChars));
        return text.length() > cap ? text.substring(0, cap) : text;
    }

    public static String stripHtml(String html) {
        if (html == null) return "";
        return html.replaceAll("(?is)<script[\\s\\S]*?</script>", " ")
                .replaceAll("(?is)<style[\\s\\S]*?</style>", " ")
                .replaceAll("(?s)<[^>]+>", " ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
                .replaceAll("\\s+", " ").trim();
    }

    private static Path resolveSafe(Path root, String relative) throws IOException {
        Path normRoot = root.toAbsolutePath().normalize();
        String rel = relative == null ? "" : relative.trim().replace('\\', '/');
        if (rel.startsWith("/")) rel = rel.substring(1);
        Path target = normRoot.resolve(rel).normalize();
        if (!target.startsWith(normRoot)) throw new IOException("Path escapes workspace root: " + relative);
        return target;
    }

    private static boolean shouldSkip(Path rel) {
        String s = rel.toString().replace('\\', '/');
        return s.startsWith(".metadata") || s.startsWith(".git") || s.contains("/.git/")
                || s.contains("/node_modules/") || s.startsWith("node_modules")
                || s.contains("/dist/") || s.contains("/build_classes/") || s.contains("/target/");
    }

    private static String listFiles(Path root, Map<String, Object> args) throws IOException {
        String sub = str(args, "subpath");
        int max = args.get("max_results") instanceof Number n ? Math.max(1, Math.min(200, n.intValue())) : 60;
        Path start = resolveSafe(root, sub);
        if (!Files.isDirectory(start)) return "Directory not found: " + sub;
        List<String> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(start, 6)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                if (out.size() >= max) return;
                Path rel = root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize());
                if (!shouldSkip(rel)) out.add(rel.toString().replace('\\', '/'));
            });
        }
        return out.isEmpty() ? "(no files found)" : String.join("\n", out);
    }

    private static String readStructure(Path root, Map<String, Object> args) throws IOException {
        int maxDepth = args.get("max_depth") instanceof Number n ? Math.max(1, Math.min(6, n.intValue())) : 3;
        List<String> lines = new ArrayList<>();
        buildTree(root, 0, maxDepth, "", lines);
        return lines.isEmpty() ? "(empty workspace)" : String.join("\n", lines);
    }

    private static void buildTree(Path dir, int depth, int maxDepth, String prefix, List<String> out) throws IOException {
        if (depth >= maxDepth || out.size() > 250) return;
        List<Path> entries;
        try (Stream<Path> s = Files.list(dir)) {
            entries = s.sorted().toList();
        }
        for (Path p : entries) {
            String name = p.getFileName().toString();
            if (Set.of(".metadata", ".git", "node_modules", "dist", "build_classes", "target").contains(name)) continue;
            boolean isDir = Files.isDirectory(p);
            out.add(prefix + (isDir ? "[D] " : "    ") + name);
            if (isDir) buildTree(p, depth + 1, maxDepth, prefix + "  ", out);
            if (out.size() > 250) { out.add(prefix + "... (truncated)"); return; }
        }
    }

    private static String findFiles(Path root, Map<String, Object> args) throws IOException {
        String pat = str(args, "pattern");
        String regex = "(?i).*" + pat.replace(".", "\\.").replace("*", ".*").replace("?", ".") + ".*";
        List<String> out = new ArrayList<>();
        try (Stream<Path> walk = Files.walk(root.toAbsolutePath().normalize(), 8)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                if (out.size() >= 60) return;
                Path rel = root.toAbsolutePath().normalize().relativize(p.toAbsolutePath().normalize());
                if (shouldSkip(rel)) return;
                String relStr = rel.toString().replace('\\', '/');
                if (relStr.matches(regex)) out.add(relStr);
            });
        }
        return out.isEmpty() ? "No files matching '" + pat + "'." : String.join("\n", out);
    }

    private static String readFile(Path root, Map<String, Object> args) throws IOException {
        String pathStr = str(args, "path");
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String text = Files.readString(target, StandardCharsets.UTF_8);
        if (args.containsKey("start_line") || args.containsKey("end_line")) {
            String[] lines = text.split("\\r?\\n", -1);
            int s = args.get("start_line") instanceof Number n ? Math.max(1, n.intValue()) : 1;
            int e = args.get("end_line") instanceof Number n ? Math.min(lines.length, n.intValue()) : lines.length;
            StringBuilder sb = new StringBuilder();
            for (int i = s; i <= e; i++) sb.append(i).append(": ").append(lines[i - 1]).append('\n');
            return sb.toString();
        }
        return text.length() > 32_000 ? text.substring(0, 32_000) + "\n...(truncated)" : text;
    }

    private static String editFile(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        String pathStr = str(args, "path");
        String content = str(args, "content");
        Path target = resolveSafe(root, pathStr);
        boolean existed = Files.isRegularFile(target);
        String original = existed ? Files.readString(target, StandardCharsets.UTF_8) : null;
        if (cm != null) {
            var chg = cm.record(target, root, existed ? ChangeManager.Kind.MODIFY : ChangeManager.Kind.CREATE,
                    original, content, turnId, applyNow, (existed ? "Update " : "Create ") + pathStr);
            return (applyNow ? "Saved local file " : "Staged change (" + chg.id + ") for ") + pathStr + " (" + content.length() + " chars).\n"
                    + ChangeManager.buildUnifiedDiff(chg.relativePath, original == null ? "" : original, content);
        }
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return "Saved local file " + pathStr + " (" + content.length() + " chars).";
    }

    private static String replaceString(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        String pathStr = str(args, "path");
        String oldStr = str(args, "old_string");
        String newStr = str(args, "new_string");
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String orig = Files.readString(target, StandardCharsets.UTF_8);
        int idx = orig.indexOf(oldStr);
        if (idx < 0) return "ERROR: old_string not found in " + pathStr;
        if (orig.indexOf(oldStr, idx + 1) >= 0) return "ERROR: old_string matched multiple times in " + pathStr;
        String updated = orig.substring(0, idx) + newStr + orig.substring(idx + oldStr.length());
        return recordOrWrite(root, target, orig, updated, cm, turnId, applyNow, "Edit " + pathStr);
    }

    @SuppressWarnings("unchecked")
    private static String multiReplace(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        Object raw = args.get("replacements");
        if (!(raw instanceof List<?> list) || list.isEmpty()) return "ERROR: replacements array is empty.";
        Map<String, List<Map<String, Object>>> byFile = new LinkedHashMap<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> rm = (Map<String, Object>) m;
                byFile.computeIfAbsent(str(rm, "path"), k -> new ArrayList<>()).add(rm);
            }
        }
        StringBuilder out = new StringBuilder();
        for (var e : byFile.entrySet()) {
            Path target = resolveSafe(root, e.getKey());
            if (!Files.isRegularFile(target)) { out.append("ERROR: File not found: ").append(e.getKey()).append('\n'); continue; }
            String orig = Files.readString(target, StandardCharsets.UTF_8);
            String updated = orig;
            for (var rm : e.getValue()) {
                String oldS = str(rm, "old_string");
                String newS = str(rm, "new_string");
                int idx = updated.indexOf(oldS);
                if (idx < 0 || updated.indexOf(oldS, idx + 1) >= 0) {
                    out.append("ERROR: Ambiguous/missing match in ").append(e.getKey()).append('\n');
                    updated = null;
                    break;
                }
                updated = updated.substring(0, idx) + newS + updated.substring(idx + oldS.length());
            }
            if (updated != null) out.append(recordOrWrite(root, target, orig, updated, cm, turnId, applyNow, "Multi-edit " + e.getKey())).append('\n');
        }
        return out.toString().trim();
    }

    private static String insertEdit(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        String pathStr = str(args, "path");
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String orig = Files.readString(target, StandardCharsets.UTF_8);
        List<String> lines = new ArrayList<>(List.of(orig.split("\\r?\\n", -1)));
        int lineIdx = args.get("line") instanceof Number n ? Math.max(0, Math.min(lines.size(), n.intValue() - 1)) : lines.size();
        lines.add(lineIdx, str(args, "content"));
        String updated = String.join("\n", lines);
        return recordOrWrite(root, target, orig, updated, cm, turnId, applyNow, "Insert at line " + (lineIdx + 1) + " in " + pathStr);
    }

    private static String applyPatch(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        String pathStr = str(args, "path");
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String orig = Files.readString(target, StandardCharsets.UTF_8);
        String updated = ChangeManager.applySimpleUnifiedPatch(orig, str(args, "patch"));
        return recordOrWrite(root, target, orig, updated, cm, turnId, applyNow, "Patch " + pathStr);
    }

    private static String deleteFile(Path root, Map<String, Object> args, ChangeManager cm, String turnId, boolean applyNow) throws IOException {
        String pathStr = str(args, "path");
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String orig = Files.readString(target, StandardCharsets.UTF_8);
        if (cm != null) {
            var chg = cm.record(target, root, ChangeManager.Kind.DELETE, orig, null, turnId, applyNow, "Delete " + pathStr);
            return (applyNow ? "Deleted " : "Staged delete (" + chg.id + ") for ") + pathStr;
        }
        Files.deleteIfExists(target);
        return "Deleted " + pathStr;
    }

    private static String recordOrWrite(Path root, Path target, String orig, String updated, ChangeManager cm, String turnId, boolean applyNow, String summary) throws IOException {
        if (cm != null) {
            var chg = cm.record(target, root, ChangeManager.Kind.MODIFY, orig, updated, turnId, applyNow, summary);
            return (applyNow ? "Applied " : "Staged (" + chg.id + ") ") + summary + "\n"
                    + ChangeManager.buildUnifiedDiff(chg.relativePath, orig, updated);
        }
        Files.writeString(target, updated, StandardCharsets.UTF_8);
        return "Applied " + summary;
    }

    private static String searchText(Path root, Map<String, Object> args) throws IOException {
        String query = str(args, "query").trim().toLowerCase(Locale.ROOT);
        if (query.isEmpty()) return "ERROR: query is required.";
        int max = args.get("max_results") instanceof Number n ? Math.max(1, Math.min(100, n.intValue())) : 40;
        List<String> hits = new ArrayList<>();
        Path normRoot = root.toAbsolutePath().normalize();
        try (Stream<Path> walk = Files.walk(normRoot, 6)) {
            walk.filter(Files::isRegularFile).forEach(p -> {
                if (hits.size() >= max) return;
                Path rel = normRoot.relativize(p.toAbsolutePath().normalize());
                if (shouldSkip(rel)) return;
                try {
                    if (Files.size(p) > 250_000) return;
                    List<String> lines = Files.readAllLines(p, StandardCharsets.UTF_8);
                    for (int i = 0; i < lines.size() && hits.size() < max; i++) {
                        if (lines.get(i).toLowerCase(Locale.ROOT).contains(query)) {
                            hits.add(rel.toString().replace('\\', '/') + ":" + (i + 1) + ": " + lines.get(i).trim());
                        }
                    }
                } catch (Exception ignored) {}
            });
        }
        return hits.isEmpty() ? "No matches for \"" + query + "\"." : String.join("\n", hits);
    }

    public static String gitStatus(Path root, Map<String, Object> args) throws IOException, InterruptedException {
        String status = execSimple(root, List.of("git", "status", "--short"), 10);
        if (Boolean.TRUE.equals(args.get("include_diff"))) {
            String diff = execSimple(root, List.of("git", "diff", "--stat", "-p"), 10);
            if (diff.length() > 6000) diff = diff.substring(0, 6000) + "\n...(truncated)";
            return status + "\n\n" + diff;
        }
        return status.isBlank() ? "(working tree clean)" : status;
    }

    private static String runCommand(Path root, Map<String, Object> args) throws IOException, InterruptedException {
        String cmd = str(args, "command");
        if (cmd.isEmpty()) return "ERROR: command is required.";
        int timeout = args.get("timeout_seconds") instanceof Number n ? Math.max(2, Math.min(120, n.intValue())) : 30;
        boolean isWin = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        List<String> shell = isWin ? List.of("powershell.exe", "-NoProfile", "-Command", cmd) : List.of("/bin/sh", "-c", cmd);
        return execSimple(root, shell, timeout);
    }

    public static String execSimple(Path cwd, List<String> cmd, int timeoutSec) throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(cmd);
        if (cwd != null && Files.isDirectory(cwd)) pb.directory(cwd.toFile());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        boolean done = p.waitFor(timeoutSec, TimeUnit.SECONDS);
        if (!done) {
            p.destroyForcibly();
            return "ERROR: Command timed out after " + timeoutSec + "s.";
        }
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return (p.exitValue() == 0 ? "" : "ERROR (exit=" + p.exitValue() + "):\n") + out;
    }

    private static String str(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v == null ? "" : String.valueOf(v);
    }
}
