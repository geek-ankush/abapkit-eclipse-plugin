package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Stores pre-edit SAP object source snapshots under ~/.abapkit/checkpoints/
 * so users can inspect or roll back AI edits with /checkpoints and /undo.
 */
public final class CheckpointStore {
    public record Checkpoint(
            String id,
            String objectType,
            String objectName,
            String toolName,
            long timestampMs,
            String previousSource
    ) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("objectType", objectType);
            m.put("objectName", objectName);
            m.put("toolName", toolName);
            m.put("timestampMs", timestampMs);
            m.put("previousSource", previousSource == null ? "" : previousSource);
            return m;
        }

        static Checkpoint fromMap(Map<String, Object> m) {
            long ts = m.get("timestampMs") instanceof Number n ? n.longValue() : System.currentTimeMillis();
            return new Checkpoint(
                    String.valueOf(m.getOrDefault("id", "cp")),
                    String.valueOf(m.getOrDefault("objectType", "CLAS")),
                    String.valueOf(m.getOrDefault("objectName", "")),
                    String.valueOf(m.getOrDefault("toolName", "")),
                    ts,
                    String.valueOf(m.getOrDefault("previousSource", ""))
            );
        }
    }

    private final Path dir;

    public CheckpointStore() {
        this(Path.of(System.getProperty("user.home", "."), ".abapkit", "checkpoints"));
    }

    public CheckpointStore(Path directory) {
        this.dir = directory;
    }

    public Checkpoint saveSnapshot(String objectType, String objectName, String toolName, String previousSource)
            throws IOException {
        Files.createDirectories(dir);
        long now = System.currentTimeMillis();
        String safeName = (objectName == null ? "obj" : objectName).replaceAll("[^A-Za-z0-9_]", "_");
        String id = "cp-" + now + "-" + safeName;
        Checkpoint cp = new Checkpoint(id, objectType, objectName.toUpperCase(), toolName, now, previousSource);
        Files.writeString(dir.resolve(id + ".json"), Json.stringify(cp.toMap()), StandardCharsets.UTF_8);
        return cp;
    }

    public Checkpoint load(String id) {
        if (id == null || id.isBlank()) return null;
        Path file = dir.resolve(id.replaceAll("[^A-Za-z0-9._-]", "_") + ".json");
        if (!Files.exists(file)) return null;
        try {
            return Checkpoint.fromMap(Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)));
        } catch (Exception ignored) {
            return null;
        }
    }

    public List<Checkpoint> listRecent(int maxCount) {
        if (!Files.exists(dir)) return List.of();
        List<Checkpoint> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    out.add(Checkpoint.fromMap(Json.parseObject(Files.readString(p, StandardCharsets.UTF_8))));
                } catch (Exception ignored) {
                    // Skip corrupt checkpoint
                }
            });
        } catch (IOException ignored) {
            return List.of();
        }
        out.sort(Comparator.comparingLong(Checkpoint::timestampMs).reversed());
        return out.size() > maxCount ? out.subList(0, maxCount) : out;
    }

    public String formatList(int maxCount) {
        List<Checkpoint> list = listRecent(maxCount);
        if (list.isEmpty()) return "No SAP edit checkpoints saved yet.";
        StringBuilder sb = new StringBuilder();
        for (Checkpoint cp : list) {
            sb.append("- `").append(cp.id()).append("` — ")
                    .append(cp.objectType()).append(" **").append(cp.objectName()).append("** (")
                    .append(cp.previousSource().length()).append(" chars, before ").append(cp.toolName()).append(")\n");
        }
        sb.append("\nRun `/undo` to restore the latest checkpoint or `/undo <id>` for a specific one.");
        return sb.toString().trim();
    }

    public String restore(String idOrBlank, McpStdioClient mcpClient) throws IOException {
        Checkpoint cp = (idOrBlank == null || idOrBlank.isBlank())
                ? listRecent(1).stream().findFirst().orElse(null)
                : load(idOrBlank.trim());
        if (cp == null) return "Checkpoint not found.";
        String t = cp.objectType().toUpperCase();
        String result = switch (t) {
            case "CLAS" -> mcpClient.callTool("ModifyClassSource",
                    Map.of("class_name", cp.objectName(), "source_code", cp.previousSource()));
            case "PROG" -> mcpClient.callTool("ModifyProgramSource",
                    Map.of("program_name", cp.objectName(), "source_code", cp.previousSource()));
            case "INCL" -> mcpClient.callTool("ModifyInclude",
                    Map.of("include_name", cp.objectName(), "source_code", cp.previousSource()));
            case "DDLS" -> mcpClient.callTool("ModifyCdsSource",
                    Map.of("name", cp.objectName(), "source_code", cp.previousSource()));
            case "BDEF" -> mcpClient.callTool("ModifyBehaviorDefinition",
                    Map.of("name", cp.objectName(), "source", cp.previousSource()));
            case "SRVD" -> mcpClient.callTool("ModifyServiceDefinition",
                    Map.of("name", cp.objectName(), "source", cp.previousSource()));
            default -> "ERROR: Unsupported checkpoint type: " + t;
        };
        return "Restored " + t + " " + cp.objectName() + " from `" + cp.id() + "`:\n" + result;
    }
}
