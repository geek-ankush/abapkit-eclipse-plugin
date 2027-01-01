package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * Tracks staged and applied local file edits with unified diffs and turn-level revert.
 * Inspired by microsoft/vscode-copilotstudio's Agent Changes view (Preview / Apply / Discard)
 * and microsoft/vscode-copilot-chat's editing session checkpoints.
 */
public final class ChangeManager {
    public enum Kind { CREATE, MODIFY, DELETE }
    public enum Status { PENDING, APPLIED, DISCARDED }

    public static final class StagedChange {
        public final String id;
        public final Path filePath;
        public final String relativePath;
        public final Kind kind;
        public final String originalContent;
        public final String proposedContent;
        public final String turnId;
        public final long timestampMs;
        public final String summary;
        public volatile Status status;

        public StagedChange(
                String id,
                Path filePath,
                String relativePath,
                Kind kind,
                String originalContent,
                String proposedContent,
                Status status,
                String turnId,
                long timestampMs,
                String summary
        ) {
            this.id = id;
            this.filePath = filePath;
            this.relativePath = relativePath;
            this.kind = kind;
            this.originalContent = originalContent;
            this.proposedContent = proposedContent;
            this.status = status;
            this.turnId = turnId;
            this.timestampMs = timestampMs;
            this.summary = summary;
        }
    }

    private final List<StagedChange> changes = new CopyOnWriteArrayList<>();
    private final List<Runnable> listeners = new CopyOnWriteArrayList<>();

    public void addListener(Runnable r) {
        if (r != null) listeners.add(r);
    }

    public void removeListener(Runnable r) {
        if (r != null) listeners.remove(r);
    }

    private void emit() {
        for (Runnable r : listeners) {
            try { r.run(); } catch (Exception ignored) {}
        }
    }

    public StagedChange record(
            Path filePath,
            Path workspaceRoot,
            Kind kind,
            String originalContent,
            String proposedContent,
            String turnId,
            boolean applyImmediately,
            String summary
    ) throws IOException {
        String id = "chg-" + UUID.randomUUID().toString().substring(0, 8);
        String rel = workspaceRoot != null && filePath.toAbsolutePath().normalize().startsWith(workspaceRoot.toAbsolutePath().normalize())
                ? workspaceRoot.toAbsolutePath().normalize().relativize(filePath.toAbsolutePath().normalize()).toString().replace('\\', '/')
                : filePath.getFileName().toString();
        StagedChange c = new StagedChange(
                id,
                filePath,
                rel,
                kind,
                originalContent,
                proposedContent,
                applyImmediately ? Status.APPLIED : Status.PENDING,
                turnId == null ? "turn" : turnId,
                System.currentTimeMillis(),
                summary == null ? (kind.name() + " " + rel) : summary
        );
        if (applyImmediately) {
            writeToDisk(c);
        }
        changes.add(c);
        emit();
        return c;
    }

    public List<StagedChange> list() {
        return changes.stream()
                .sorted(Comparator.comparingLong((StagedChange c) -> c.timestampMs).reversed())
                .collect(Collectors.toList());
    }

    public List<StagedChange> list(Status status) {
        return changes.stream()
                .filter(c -> c.status == status)
                .sorted(Comparator.comparingLong((StagedChange c) -> c.timestampMs).reversed())
                .collect(Collectors.toList());
    }

    public int pendingCount() {
        int n = 0;
        for (StagedChange c : changes) {
            if (c.status == Status.PENDING) n++;
        }
        return n;
    }

    public StagedChange findById(String id) {
        for (StagedChange c : changes) {
            if (c.id.equals(id)) return c;
        }
        return null;
    }

    public boolean apply(String id) throws IOException {
        StagedChange c = findById(id);
        if (c == null || c.status == Status.APPLIED) return false;
        writeToDisk(c);
        c.status = Status.APPLIED;
        emit();
        return true;
    }

    public boolean discard(String id) throws IOException {
        StagedChange c = findById(id);
        if (c == null) return false;
        if (c.status == Status.APPLIED) {
            revertFromDisk(c);
        }
        c.status = Status.DISCARDED;
        emit();
        return true;
    }

    public int applyAll() throws IOException {
        int count = 0;
        for (StagedChange c : changes) {
            if (c.status == Status.PENDING) {
                writeToDisk(c);
                c.status = Status.APPLIED;
                count++;
            }
        }
        if (count > 0) emit();
        return count;
    }

    public int discardAll() {
        int count = 0;
        for (StagedChange c : changes) {
            if (c.status == Status.PENDING) {
                c.status = Status.DISCARDED;
                count++;
            }
        }
        if (count > 0) emit();
        return count;
    }

    public int revertTurn(String turnId) throws IOException {
        int count = 0;
        List<StagedChange> matching = new ArrayList<>();
        for (StagedChange c : changes) {
            if (c.turnId.equals(turnId)) matching.add(c);
        }
        for (int i = matching.size() - 1; i >= 0; i--) {
            StagedChange c = matching.get(i);
            if (c.status == Status.APPLIED) {
                revertFromDisk(c);
                c.status = Status.DISCARDED;
                count++;
            } else if (c.status == Status.PENDING) {
                c.status = Status.DISCARDED;
                count++;
            }
        }
        if (count > 0) emit();
        return count;
    }

    public void clear() {
        changes.clear();
        emit();
    }

    private static void writeToDisk(StagedChange c) throws IOException {
        if (c.kind == Kind.DELETE) {
            Files.deleteIfExists(c.filePath);
        } else if (c.proposedContent != null) {
            if (c.filePath.getParent() != null) Files.createDirectories(c.filePath.getParent());
            Files.writeString(c.filePath, c.proposedContent, StandardCharsets.UTF_8);
        }
    }

    private static void revertFromDisk(StagedChange c) throws IOException {
        if (c.kind == Kind.CREATE) {
            Files.deleteIfExists(c.filePath);
        } else if (c.originalContent != null) {
            if (c.filePath.getParent() != null) Files.createDirectories(c.filePath.getParent());
            Files.writeString(c.filePath, c.originalContent, StandardCharsets.UTF_8);
        }
    }

    public static String buildUnifiedDiff(String filePath, String before, String after) {
        String[] a = (before == null ? "" : before).split("\\r?\\n", -1);
        String[] b = (after == null ? "" : after).split("\\r?\\n", -1);
        StringBuilder sb = new StringBuilder();
        sb.append("--- a/").append(filePath).append('\n');
        sb.append("+++ b/").append(filePath).append('\n');
        int max = Math.max(a.length, b.length);
        boolean inDiff = false;
        int shown = 0;
        for (int i = 0; i < max && shown < 160; i++) {
            String la = i < a.length ? a[i] : null;
            String lb = i < b.length ? b[i] : null;
            boolean same = la != null && la.equals(lb);
            if (same) {
                if (inDiff) {
                    sb.append(' ').append(la).append('\n');
                    shown++;
                }
            } else {
                if (!inDiff) {
                    sb.append("@@ -").append(i + 1).append(" +").append(i + 1).append(" @@\n");
                    inDiff = true;
                }
                if (la != null) { sb.append('-').append(la).append('\n'); shown++; }
                if (lb != null) { sb.append('+').append(lb).append('\n'); shown++; }
            }
        }
        return sb.toString().trim();
    }

    public static String applySimpleUnifiedPatch(String original, String patchText) throws IOException {
        String[] lines = (patchText == null ? "" : patchText).split("\\r?\\n", -1);
        List<List<String>> remHunks = new ArrayList<>();
        List<List<String>> addHunks = new ArrayList<>();
        List<List<String>> ctxHunks = new ArrayList<>();
        List<String> curRem = null, curAdd = null, curCtx = null;

        for (String line : lines) {
            if (line.startsWith("---") || line.startsWith("+++") || line.startsWith("***")) continue;
            if (line.startsWith("@@")) {
                curRem = new ArrayList<>();
                curAdd = new ArrayList<>();
                curCtx = new ArrayList<>();
                remHunks.add(curRem);
                addHunks.add(curAdd);
                ctxHunks.add(curCtx);
                continue;
            }
            if (curRem == null) continue;
            if (line.startsWith("-")) curRem.add(line.substring(1));
            else if (line.startsWith("+")) curAdd.add(line.substring(1));
            else if (line.startsWith(" ")) curCtx.add(line.substring(1));
        }
        if (remHunks.isEmpty()) {
            throw new IOException("Patch contained no valid @@ hunks.");
        }
        String text = original == null ? "" : original;
        int cursor = 0;
        for (int i = 0; i < remHunks.size(); i++) {
            String oldBlock = String.join("\n", remHunks.get(i));
            String newBlock = String.join("\n", addHunks.get(i));
            if (!oldBlock.isEmpty()) {
                int idx = text.indexOf(oldBlock, cursor);
                if (idx < 0) throw new IOException("Patch hunk did not match target content: " + oldBlock.substring(0, Math.min(80, oldBlock.length())));
                text = text.substring(0, idx) + newBlock + text.substring(idx + oldBlock.length());
                cursor = idx + newBlock.length();
            } else if (!newBlock.isEmpty() && !ctxHunks.get(i).isEmpty()) {
                String anchor = ctxHunks.get(i).get(0);
                int idx = text.indexOf(anchor, cursor);
                if (idx < 0) throw new IOException("Patch context anchor not found: " + anchor.substring(0, Math.min(80, anchor.length())));
                int end = idx + anchor.length();
                text = text.substring(0, end) + "\n" + newBlock + text.substring(end);
                cursor = end + newBlock.length();
            }
        }
        return text;
    }
}
