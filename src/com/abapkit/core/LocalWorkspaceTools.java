package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Workspace-scoped local file tools (read, edit, list, search) with strict
 * path-traversal protection so the agent can work with local Eclipse files
 * autonomously without manual attachment.
 */
public final class LocalWorkspaceTools {
    public static final Set<String> TOOL_NAMES = Set.of(
            "LocalListFiles", "LocalReadFile", "LocalEditFile", "LocalSearchText"
    );

    private LocalWorkspaceTools() {}

    public static boolean isLocalTool(String name) {
        return name != null && TOOL_NAMES.contains(name);
    }

    public static boolean isWriteLocalTool(String name) {
        return "LocalEditFile".equals(name);
    }

    public static List<McpTool> toolDefinitions() {
        return List.of(
                new McpTool(
                        "LocalListFiles",
                        "List files inside the local Eclipse workspace directory (skips .metadata/.git/bin/dist).",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "subpath", Map.of("type", "string", "description", "Optional relative subdirectory"),
                                        "max_results", Map.of("type", "integer", "description", "Max files to return (default: 60)")
                                )
                        )
                ),
                new McpTool(
                        "LocalReadFile",
                        "Read a text file inside the local Eclipse workspace by relative path.",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "path", Map.of("type", "string", "description", "Workspace-relative file path")
                                ),
                                "required", List.of("path")
                        )
                ),
                new McpTool(
                        "LocalEditFile",
                        "Create or overwrite a text file inside the local Eclipse workspace (gated by permission policy).",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "path", Map.of("type", "string", "description", "Workspace-relative file path"),
                                        "content", Map.of("type", "string", "description", "Full new file content")
                                ),
                                "required", List.of("path", "content")
                        )
                ),
                new McpTool(
                        "LocalSearchText",
                        "Search for a case-insensitive text query across local Eclipse workspace files.",
                        Map.of(
                                "type", "object",
                                "properties", Map.of(
                                        "query", Map.of("type", "string", "description", "Text to search for"),
                                        "max_results", Map.of("type", "integer", "description", "Max matching lines (default: 40)")
                                ),
                                "required", List.of("query")
                        )
                )
        );
    }

    public static String handleToolCall(Path workspaceRoot, String name, Map<String, Object> args) {
        if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
            return "ERROR: No local Eclipse workspace directory available.";
        }
        try {
            return switch (name) {
                case "LocalListFiles" -> listFiles(workspaceRoot, args);
                case "LocalReadFile" -> readFile(workspaceRoot, args);
                case "LocalEditFile" -> editFile(workspaceRoot, args);
                case "LocalSearchText" -> searchText(workspaceRoot, args);
                default -> "ERROR: Unknown local tool: " + name;
            };
        } catch (Exception ex) {
            return "ERROR: " + name + " failed: " + ex.getMessage();
        }
    }

    private static Path resolveSafe(Path root, String relative) throws IOException {
        Path normRoot = root.toAbsolutePath().normalize();
        String rel = relative == null ? "" : relative.trim().replace('\\', '/');
        if (rel.startsWith("/")) rel = rel.substring(1);
        Path target = normRoot.resolve(rel).normalize();
        if (!target.startsWith(normRoot)) {
            throw new IOException("Path escapes workspace root: " + relative);
        }
        return target;
    }

    private static boolean shouldSkip(Path rel) {
        String s = rel.toString().replace('\\', '/');
        return s.startsWith(".metadata") || s.startsWith(".git") || s.contains("/.git/")
                || s.contains("/node_modules/") || s.startsWith("node_modules")
                || s.contains("/dist/") || s.contains("/build_classes/");
    }

    private static String listFiles(Path root, Map<String, Object> args) throws IOException {
        String sub = args.get("subpath") == null ? "" : String.valueOf(args.get("subpath"));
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

    private static String readFile(Path root, Map<String, Object> args) throws IOException {
        String pathStr = args.get("path") == null ? "" : String.valueOf(args.get("path"));
        Path target = resolveSafe(root, pathStr);
        if (!Files.isRegularFile(target)) return "ERROR: File not found: " + pathStr;
        String text = Files.readString(target, StandardCharsets.UTF_8);
        return text.length() > 32_000 ? text.substring(0, 32_000) + "\n...(truncated)" : text;
    }

    private static String editFile(Path root, Map<String, Object> args) throws IOException {
        String pathStr = args.get("path") == null ? "" : String.valueOf(args.get("path"));
        String content = args.get("content") == null ? "" : String.valueOf(args.get("content"));
        Path target = resolveSafe(root, pathStr);
        if (target.getParent() != null) Files.createDirectories(target.getParent());
        Files.writeString(target, content, StandardCharsets.UTF_8);
        return "Saved local file " + pathStr + " (" + content.length() + " chars).";
    }

    private static String searchText(Path root, Map<String, Object> args) throws IOException {
        String query = args.get("query") == null ? "" : String.valueOf(args.get("query")).trim().toLowerCase();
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
                        if (lines.get(i).toLowerCase().contains(query)) {
                            hits.add(rel.toString().replace('\\', '/') + ":" + (i + 1) + ": " + lines.get(i).trim());
                        }
                    }
                } catch (Exception ignored) {
                    // Skip binary/unreadable file
                }
            });
        }
        return hits.isEmpty() ? "No matches for \"" + query + "\"." : String.join("\n", hits);
    }
}
