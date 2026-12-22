package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Loads project-level instructions (ABAPKIT.md / .abapkit/rules.md) and custom
 * slash commands (.abapkit/commands/*.md) — equivalent to Claude Code's CLAUDE.md.
 */
public final class ProjectRulesLoader {
    private static final int MAX_RULES_CHARS = 8_000;

    private ProjectRulesLoader() {}

    public static String loadRules(Path workspaceRoot) {
        StringBuilder sb = new StringBuilder();
        Path globalHome = Path.of(System.getProperty("user.home", "."), ".abapkit", "ABAPKIT.md");
        appendIfExists(sb, "Global Rules (~/.abapkit/ABAPKIT.md)", globalHome);
        if (workspaceRoot != null) {
            appendIfExists(sb, "Project Rules (ABAPKIT.md)", workspaceRoot.resolve("ABAPKIT.md"));
            appendIfExists(sb, "Project Rules (.abapkit/rules.md)", workspaceRoot.resolve(".abapkit").resolve("rules.md"));
            appendIfExists(sb, "Claude Code Rules (CLAUDE.md)", workspaceRoot.resolve("CLAUDE.md"));
        }
        if (sb.length() > MAX_RULES_CHARS) {
            return sb.substring(0, MAX_RULES_CHARS) + "\n...(project rules truncated)";
        }
        return sb.toString().trim();
    }

    private static void appendIfExists(StringBuilder out, String label, Path file) {
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            String content = Files.readString(file, StandardCharsets.UTF_8).trim();
            if (content.isEmpty()) return;
            if (!out.isEmpty()) out.append("\n\n");
            out.append("### ").append(label).append('\n').append(content);
        } catch (IOException ignored) {
            // Skip unreadable rules file
        }
    }

    /**
     * Loads custom slash command templates from {@code ~/.abapkit/commands/*.md}
     * and {@code <workspace>/.abapkit/commands/*.md}. Map key is lowercase command name (no slash).
     */
    public static Map<String, String> loadCustomCommands(Path workspaceRoot) {
        Map<String, String> commands = new LinkedHashMap<>();
        scanCommandsDir(Path.of(System.getProperty("user.home", "."), ".abapkit", "commands"), commands);
        if (workspaceRoot != null) {
            scanCommandsDir(workspaceRoot.resolve(".abapkit").resolve("commands"), commands);
        }
        return commands;
    }

    private static void scanCommandsDir(Path dir, Map<String, String> out) {
        if (dir == null || !Files.isDirectory(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".md"))
                    .forEach(p -> {
                        try {
                            String fname = p.getFileName().toString();
                            String cmd = fname.substring(0, fname.length() - 3).trim().toLowerCase();
                            String template = Files.readString(p, StandardCharsets.UTF_8).trim();
                            if (!cmd.isEmpty() && !template.isEmpty()) {
                                out.put(cmd, template);
                            }
                        } catch (IOException ignored) {
                            // Skip unreadable command template
                        }
                    });
        } catch (IOException ignored) {
            // Skip inaccessible commands directory
        }
    }
}
