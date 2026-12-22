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
import java.util.Map;
import java.util.stream.Stream;

/**
 * Persists and reloads chat transcripts as JSON files under ~/.abapkit/history/.
 * Zero external dependencies so it works in headless CoreSelfTest and inside Eclipse.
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
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        return SessionRecord.fromMap(Json.parseObject(raw));
    }

    public List<SessionRecord> listRecent(int maxCount) {
        if (!Files.exists(dir)) return List.of();
        List<SessionRecord> out = new ArrayList<>();
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    String raw = Files.readString(p, StandardCharsets.UTF_8);
                    out.add(SessionRecord.fromMap(Json.parseObject(raw)));
                } catch (Exception ignored) {
                    // Skip corrupt history entry
                }
            });
        } catch (IOException ignored) {
            return List.of();
        }
        out.sort(Comparator.comparingLong(SessionRecord::updatedAtEpochMs).reversed());
        return out.size() > maxCount ? out.subList(0, maxCount) : out;
    }

    public void delete(String id) {
        try {
            Files.deleteIfExists(dir.resolve(sanitizeId(id) + ".json"));
        } catch (IOException ignored) {
            // Best-effort cleanup
        }
    }

    public void deleteAll() {
        if (!Files.exists(dir)) return;
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> p.getFileName().toString().endsWith(".json")).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                    // Best-effort cleanup
                }
            });
        } catch (IOException ignored) {
            // Best-effort cleanup
        }
    }

    private static String sanitizeId(String id) {
        return id.replaceAll("[^A-Za-z0-9._-]", "_");
    }
}
