package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Persists and reloads chat transcripts under ~/.abapkit/history/.
 * Supports search, fork/duplicate, Markdown export, and redacted diagnostic reports
 * (inspired by microsoft/vscode-copilotstudio's Session Info / Report Issue).
 */
public final class ChatHistoryStore {
    public record StoredMessage(String role, String text, String modelLabel) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("role", role == null ? "" : role);
            m.put("text", text == null ? "" : text);
            m.put("modelLabel", modelLabel == null ? "" : modelLabel);
            return m;
        }

        static StoredMessage fromMap(Map<String, Object> m) {
            return new StoredMessage(
                    String.valueOf(m.getOrDefault("role", "assistant")),
                    String.valueOf(m.getOrDefault("text", "")),
                    String.valueOf(m.getOrDefault("modelLabel", ""))
            );
        }
    }

    public record SessionRecord(
            String id,
            String title,
            long updatedAtEpochMs,
            String mode,
            String sapSystem,
            List<StoredMessage> messages
    ) {
        public SessionRecord(String id, String title, long updatedAtEpochMs, String mode, List<StoredMessage> messages) {
            this(id, title, updatedAtEpochMs, mode, "", messages);
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("title", title == null ? "Chat session" : title);
            m.put("updatedAtEpochMs", updatedAtEpochMs);
            m.put("mode", mode == null ? "Ask" : mode);
            m.put("sapSystem", sapSystem == null ? "" : sapSystem);
            List<Map<String, Object>> msgList = new ArrayList<>();
            if (messages != null) {
                for (StoredMessage msg : messages) msgList.add(msg.toMap());
            }
            m.put("messages", msgList);
            return m;
        }

        @SuppressWarnings("unchecked")
        public static SessionRecord fromMap(Map<String, Object> m) {
            List<StoredMessage> msgs = new ArrayList<>();
            Object rawMsgs = m.get("messages");
            if (rawMsgs instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> mm) {
                        msgs.add(StoredMessage.fromMap((Map<String, Object>) mm));
                    }
                }
            }
            long ts = m.get("updatedAtEpochMs") instanceof Number n
                    ? n.longValue()
                    : Instant.now().toEpochMilli();
            return new SessionRecord(
                    String.valueOf(m.getOrDefault("id", "session")),
                    String.valueOf(m.getOrDefault("title", "Chat session")),
                    ts,
                    String.valueOf(m.getOrDefault("mode", "Ask")),
                    String.valueOf(m.getOrDefault("sapSystem", "")),
                    msgs
            );
        }
    }

    private final Path dir;

    public ChatHistoryStore() {
        this(Path.of(System.getProperty("user.home", "."), ".abapkit", "history"));
    }

    public ChatHistoryStore(Path directory) {
        this.dir = directory;
    }

    public Path directory() {
        return dir;
    }

    public void save(SessionRecord session) throws IOException {
        if (session == null || session.id() == null || session.id().isBlank()) return;
        Files.createDirectories(dir);
        Path file = dir.resolve(sanitizeId(session.id()) + ".json");
        Files.writeString(file, Json.stringify(session.toMap()), StandardCharsets.UTF_8);
    }

    public SessionRecord load(String id) throws IOException {
        Path file = dir.resolve(sanitizeId(id) + ".json");
        if (!Files.exists(file)) return null;
        return SessionRecord.fromMap(Json.parseObject(Files.readString(file, StandardCharsets.UTF_8)));
    }

    public SessionRecord fork(String id) throws IOException {
        SessionRecord orig = load(id);
        if (orig == null) return null;
        String newId = "sess-" + UUID.randomUUID().toString().substring(0, 8);
        SessionRecord forked = new SessionRecord(
                newId,
                orig.title() + " (Fork)",
                Instant.now().toEpochMilli(),
                orig.mode(),
                orig.sapSystem(),
                new ArrayList<>(orig.messages())
        );
        save(forked);
        return forked;
    }

    public List<SessionRecord> listRecent(int maxCount) {
        return search("", maxCount);
    }

    public List<SessionRecord> search(String query, int maxCount) {
        if (!Files.exists(dir)) return List.of();
        String q = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        List<SessionRecord> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    SessionRecord rec = SessionRecord.fromMap(Json.parseObject(Files.readString(p, StandardCharsets.UTF_8)));
                    if (q.isEmpty() || rec.title().toLowerCase(Locale.ROOT).contains(q)
                            || rec.messages().stream().anyMatch(m -> m.text().toLowerCase(Locale.ROOT).contains(q))) {
                        out.add(rec);
                    }
                } catch (Exception ignored) {}
            });
        } catch (IOException ignored) {
            return List.of();
        }
        out.sort(Comparator.comparingLong(SessionRecord::updatedAtEpochMs).reversed());
        return out.size() > maxCount ? out.subList(0, maxCount) : out;
    }

    public static String exportMarkdown(SessionRecord rec) {
        if (rec == null) return "";
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(rec.title()).append("\n\n");
        sb.append("- **Session ID:** `").append(rec.id()).append("`\n");
        sb.append("- **Mode:** ").append(rec.mode()).append('\n');
        if (rec.sapSystem() != null && !rec.sapSystem().isBlank()) {
            sb.append("- **SAP System:** ").append(rec.sapSystem()).append('\n');
        }
        sb.append("- **Updated:** ").append(Instant.ofEpochMilli(rec.updatedAtEpochMs())).append("\n\n---\n\n");
        for (StoredMessage msg : rec.messages()) {
            String header = "user".equals(msg.role()) ? "You" : ("AbapKit AI" + (msg.modelLabel().isBlank() ? "" : " · " + msg.modelLabel()));
            sb.append("## ").append(header).append("\n\n").append(msg.text()).append("\n\n");
        }
        return sb.toString();
    }

    /** Redacted diagnostic session report (zero credentials, inspired by vscode-copilotstudio). */
    public static String buildDiagnosticReport(
            String sessionId,
            String version,
            String provider,
            String model,
            String mode,
            int toolCount,
            SessionTelemetry telemetry,
            int contextTokens,
            List<WorkflowSvgRenderer.TraceEvent> trace,
            List<String> recentErrors
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# AbapKit AI (Eclipse) — Diagnostic Session Report\n\n");
        sb.append("*(No API keys, passwords, or SAP credentials are included.)*\n\n");
        sb.append("- **Session ID:** `").append(sessionId == null ? "active" : sessionId).append("`\n");
        sb.append("- **Plugin Version:** `").append(version == null ? "2.0.0" : version).append("`\n");
        sb.append("- **Provider / Model:** `").append(provider).append("` / `").append(model).append("`\n");
        sb.append("- **Mode:** `").append(mode).append("`\n");
        sb.append("- **Tools Loaded:** ").append(toolCount).append('\n');
        if (telemetry != null) {
            sb.append("\n## Telemetry\n```\n").append(telemetry.formatSummary(contextTokens)).append("\n```\n");
        }
        if (recentErrors != null && !recentErrors.isEmpty()) {
            sb.append("\n## Recent Errors\n");
            for (int i = Math.max(0, recentErrors.size() - 10); i < recentErrors.size(); i++) {
                sb.append("- ").append(recentErrors.get(i)).append('\n');
            }
        }
        if (trace != null && !trace.isEmpty()) {
            sb.append("\n## Recent Trace Events\n");
            for (int i = Math.max(0, trace.size() - 20); i < trace.size(); i++) {
                var ev = trace.get(i);
                sb.append("- `").append(Instant.ofEpochMilli(ev.timestampMs())).append("` [").append(ev.kind()).append("] **")
                        .append(ev.name()).append("**");
                if (ev.durationMs() > 0) sb.append(" (").append(ev.durationMs()).append("ms)");
                sb.append(": ").append(ev.detail()).append('\n');
            }
        }
        return sb.toString();
    }

    public void delete(String id) {
        try { Files.deleteIfExists(dir.resolve(sanitizeId(id) + ".json")); } catch (IOException ignored) {}
    }

    public void deleteAll() {
        if (!Files.exists(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try { Files.deleteIfExists(p); } catch (IOException ignored) {}
            });
        } catch (IOException ignored) {}
    }

    private static String sanitizeId(String id) {
        return id.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
