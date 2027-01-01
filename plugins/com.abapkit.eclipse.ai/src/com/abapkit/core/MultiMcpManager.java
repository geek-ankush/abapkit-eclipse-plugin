package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Discovers additional stdio MCP servers from .vscode/mcp.json or .abapkit/mcp.json
 * alongside the built-in abapkit-mcp server.
 */
public final class MultiMcpManager {
    public record ExternalServerConfig(String id, String command, List<String> args, Map<String, String> env, boolean enabled, String source) {}

    public record ServerStatus(String id, String status, int toolCount, String source, String error) {}

    private MultiMcpManager() {}

    @SuppressWarnings("unchecked")
    public static List<ExternalServerConfig> loadWorkspaceConfigs(Path workspaceRoot) {
        List<ExternalServerConfig> out = new ArrayList<>();
        if (workspaceRoot == null) return out;
        for (Path file : List.of(
                workspaceRoot.resolve(".vscode").resolve("mcp.json"),
                workspaceRoot.resolve(".abapkit").resolve("mcp.json"))) {
            if (!Files.isRegularFile(file)) continue;
            try {
                Map<String, Object> root = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
                Object mapObj = root.containsKey("servers") ? root.get("servers") : root.get("mcpServers");
                if (!(mapObj instanceof Map<?, ?> servers)) continue;
                for (Map.Entry<?, ?> e : servers.entrySet()) {
                    String id = String.valueOf(e.getKey());
                    if (!(e.getValue() instanceof Map<?, ?> cfg)) continue;
                    String cmd = cfg.get("command") == null ? "" : String.valueOf(cfg.get("command")).trim();
                    if (cmd.isEmpty()) continue;
                    List<String> args = new ArrayList<>();
                    if (cfg.get("args") instanceof List<?> al) {
                        for (Object a : al) args.add(String.valueOf(a));
                    }
                    Map<String, String> env = new java.util.LinkedHashMap<>();
                    if (cfg.get("env") instanceof Map<?, ?> em) {
                        for (Map.Entry<?, ?> ev : em.entrySet()) {
                            env.put(String.valueOf(ev.getKey()), String.valueOf(ev.getValue()));
                        }
                    }
                    boolean disabled = Boolean.TRUE.equals(cfg.get("disabled"));
                    out.add(new ExternalServerConfig(id, cmd, args, env, !disabled, file.getFileName().toString()));
                }
            } catch (Exception ignored) {
                // Ignore malformed mcp.json
            }
        }
        return out;
    }
}
