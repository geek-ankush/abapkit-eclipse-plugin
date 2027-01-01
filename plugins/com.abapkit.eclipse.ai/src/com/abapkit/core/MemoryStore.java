package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lightweight persistent memory stored at ~/.abapkit/memory.json.
 * Keeps target package/transport conventions, user rules, AND structured keyed
 * CRUD memory entries (used by MemoryTool across sessions).
 */
public final class MemoryStore {
    public record MemorySnapshot(String preferredPackage, String preferredTransport, List<String> notes, Map<String, String> entries) {
        public MemorySnapshot(String preferredPackage, String preferredTransport, List<String> notes) {
            this(preferredPackage, preferredTransport, notes, Map.of());
        }

        public static MemorySnapshot empty() {
            return new MemorySnapshot("", "", List.of(), Map.of());
        }

        public boolean isEmpty() {
            return (preferredPackage == null || preferredPackage.isBlank())
                    && (preferredTransport == null || preferredTransport.isBlank())
                    && (notes == null || notes.isEmpty())
                    && (entries == null || entries.isEmpty());
        }

        public String toSystemPromptBlock() {
            if (isEmpty()) return "";
            StringBuilder sb = new StringBuilder("\n\nPersistent User Memory (MUST follow):\n");
            if (preferredPackage != null && !preferredPackage.isBlank()) {
                sb.append("- Target package: ").append(preferredPackage.trim().toUpperCase())
                        .append(" (ALWAYS create all objects in this exact package unless the user explicitly overrides it.)\n");
            }
            if (preferredTransport != null && !preferredTransport.isBlank()) {
                sb.append("- Target transport: ").append(preferredTransport.trim().toUpperCase()).append('\n');
            }
            if (notes != null) {
                for (String n : notes) {
                    if (n != null && !n.isBlank()) sb.append("- ").append(n.trim()).append('\n');
                }
            }
            if (entries != null && !entries.isEmpty()) {
                sb.append("- Saved Memory Entries:\n");
                int c = 0;
                for (Map.Entry<String, String> e : entries.entrySet()) {
                    if (++c > 30) break;
                    String v = e.getValue() == null ? "" : e.getValue();
                    if (v.length() > 350) v = v.substring(0, 350) + "…";
                    sb.append("  - [").append(e.getKey()).append("]: ").append(v).append('\n');
                }
            }
            return sb.toString();
        }

        public String toReadableText() {
            if (isEmpty()) return "No persistent memory saved yet.\nUse /pkg <PKG> or /remember <rule> to save preferences.";
            StringBuilder sb = new StringBuilder();
            if (preferredPackage != null && !preferredPackage.isBlank()) {
                sb.append("Target package: ").append(preferredPackage.trim().toUpperCase()).append('\n');
            }
            if (preferredTransport != null && !preferredTransport.isBlank()) {
                sb.append("Target transport: ").append(preferredTransport.trim().toUpperCase()).append('\n');
            }
            if (notes != null && !notes.isEmpty()) {
                sb.append("Saved rules:\n");
                for (String n : notes) sb.append("• ").append(n).append('\n');
            }
            if (entries != null && !entries.isEmpty()) {
                sb.append("Memory entries:\n");
                for (Map.Entry<String, String> e : entries.entrySet()) {
                    sb.append("• [").append(e.getKey()).append("] ").append(e.getValue()).append('\n');
                }
            }
            return sb.toString().trim();
        }
    }

    private final Path file;

    public MemoryStore() {
        this(Path.of(System.getProperty("user.home", "."), ".abapkit", "memory.json"));
    }

    public MemoryStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    public MemorySnapshot load() {
        if (!Files.exists(file)) return MemorySnapshot.empty();
        try {
            Map<String, Object> m = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            String pkg = m.get("preferredPackage") == null ? "" : String.valueOf(m.get("preferredPackage"));
            String tr = m.get("preferredTransport") == null ? "" : String.valueOf(m.get("preferredTransport"));
            List<String> notes = new ArrayList<>();
            if (m.get("notes") instanceof List<?> list) {
                for (Object item : list) {
                    if (item != null && !String.valueOf(item).isBlank()) notes.add(String.valueOf(item));
                }
            }
            Map<String, String> entries = new LinkedHashMap<>();
            if (m.get("entries") instanceof Map<?, ?> em) {
                for (Map.Entry<?, ?> e : em.entrySet()) {
                    String k = String.valueOf(e.getKey());
                    Object val = e.getValue();
                    if (val instanceof Map<?, ?> nested && nested.get("content") != null) {
                        entries.put(k, String.valueOf(nested.get("content")));
                    } else if (val != null) {
                        entries.put(k, String.valueOf(val));
                    }
                }
            }
            return new MemorySnapshot(pkg, tr, notes, entries);
        } catch (Exception ignored) {
            return MemorySnapshot.empty();
        }
    }

    public void save(MemorySnapshot snapshot) throws IOException {
        if (file.getParent() != null) Files.createDirectories(file.getParent());
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("preferredPackage", snapshot.preferredPackage() == null ? "" : snapshot.preferredPackage().trim().toUpperCase());
        m.put("preferredTransport", snapshot.preferredTransport() == null ? "" : snapshot.preferredTransport().trim().toUpperCase());
        m.put("notes", snapshot.notes() == null ? List.of() : snapshot.notes());
        m.put("entries", snapshot.entries() == null ? Map.of() : snapshot.entries());
        Files.writeString(file, Json.stringify(m), StandardCharsets.UTF_8);
    }

    public MemorySnapshot setPreferredPackage(String pkg) throws IOException {
        MemorySnapshot cur = load();
        MemorySnapshot next = new MemorySnapshot(pkg == null ? "" : pkg.trim().toUpperCase(), cur.preferredTransport(), cur.notes(), cur.entries());
        save(next);
        return next;
    }

    public MemorySnapshot setPreferredTransport(String transport) throws IOException {
        MemorySnapshot cur = load();
        MemorySnapshot next = new MemorySnapshot(cur.preferredPackage(), transport == null ? "" : transport.trim().toUpperCase(), cur.notes(), cur.entries());
        save(next);
        return next;
    }

    public MemorySnapshot addNote(String note) throws IOException {
        MemorySnapshot cur = load();
        List<String> notes = new ArrayList<>(cur.notes() == null ? List.of() : cur.notes());
        String clean = note == null ? "" : note.trim();
        if (!clean.isEmpty() && !notes.contains(clean)) notes.add(clean);
        MemorySnapshot next = new MemorySnapshot(cur.preferredPackage(), cur.preferredTransport(), notes, cur.entries());
        save(next);
        return next;
    }

    public MemorySnapshot setEntry(String key, String content) throws IOException {
        MemorySnapshot cur = load();
        Map<String, String> entries = new LinkedHashMap<>(cur.entries() == null ? Map.of() : cur.entries());
        entries.put(key.trim(), content == null ? "" : content);
        MemorySnapshot next = new MemorySnapshot(cur.preferredPackage(), cur.preferredTransport(), cur.notes(), entries);
        save(next);
        return next;
    }

    public MemorySnapshot appendEntry(String key, String content) throws IOException {
        MemorySnapshot cur = load();
        Map<String, String> entries = new LinkedHashMap<>(cur.entries() == null ? Map.of() : cur.entries());
        String existing = entries.getOrDefault(key.trim(), "");
        entries.put(key.trim(), existing.isEmpty() ? content : existing + "\n" + content);
        MemorySnapshot next = new MemorySnapshot(cur.preferredPackage(), cur.preferredTransport(), cur.notes(), entries);
        save(next);
        return next;
    }

    public String replaceInEntry(String key, String oldStr, String newStr) throws IOException {
        MemorySnapshot cur = load();
        Map<String, String> entries = new LinkedHashMap<>(cur.entries() == null ? Map.of() : cur.entries());
        String k = key.trim();
        if (!entries.containsKey(k)) return "ERROR: Memory entry '" + k + "' not found.";
        String val = entries.get(k);
        if (!val.contains(oldStr)) return "ERROR: Text not found in memory entry '" + k + "'.";
        entries.put(k, val.replace(oldStr, newStr));
        save(new MemorySnapshot(cur.preferredPackage(), cur.preferredTransport(), cur.notes(), entries));
        return "Updated memory entry '" + k + "'.";
    }

    public boolean deleteEntry(String key) throws IOException {
        MemorySnapshot cur = load();
        Map<String, String> entries = new LinkedHashMap<>(cur.entries() == null ? Map.of() : cur.entries());
        if (entries.remove(key.trim()) == null) return false;
        save(new MemorySnapshot(cur.preferredPackage(), cur.preferredTransport(), cur.notes(), entries));
        return true;
    }

    public void clear() {
        try {
            Files.deleteIfExists(file);
        } catch (IOException ignored) {}
    }
}
