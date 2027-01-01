package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * Runs user-defined lifecycle hooks from {@code ~/.abapkit/hooks.json},
 * {@code <workspace>/.abapkit/hooks.json}, or {@code .github/hooks/*.json}.
 * Supports both legacy keys ({@code preActivate}, {@code postActivate}, {@code prePublish})
 * and Copilot/Claude-style {@code hooks} arrays ({@code SessionStart}, {@code PreToolUse},
 * {@code PostToolUse}, {@code Stop}) where exit code 2 blocks the tool call.
 */
public final class HookRunner {
    public record HookRule(String event, String command, String matcher, int timeoutSeconds) {}
    public record HookOutcome(boolean blocked, List<String> messages) {}

    private static final long TIMEOUT_SECONDS = 15L;

    private HookRunner() {}

    public static String loadHookCommand(Path workspaceRoot, String hookName) {
        if (hookName == null || hookName.isBlank()) return "";
        if (workspaceRoot != null) {
            String wsCmd = readHook(workspaceRoot.resolve(".abapkit").resolve("hooks.json"), hookName);
            if (!wsCmd.isBlank()) return wsCmd;
        }
        return readHook(Path.of(System.getProperty("user.home", "."), ".abapkit", "hooks.json"), hookName);
    }

    private static String readHook(Path file, String hookName) {
        if (file == null || !Files.isRegularFile(file)) return "";
        try {
            Map<String, Object> m = Json.parseObject(Files.readString(file, StandardCharsets.UTF_8));
            Object v = m.get(hookName);
            if (v instanceof String s) return s.trim();
            return "";
        } catch (Exception ignored) {
            return "";
        }
    }

    @SuppressWarnings("unchecked")
    public static List<HookRule> loadHookRules(Path configRoot, List<CustomizationsManager.DiagnosticItem> diagnostics) {
        List<HookRule> out = new ArrayList<>();
        if (configRoot == null || !Files.isDirectory(configRoot)) return out;
        List<Path> files = new ArrayList<>();
        Path single = configRoot.resolve("hooks.json");
        if (Files.isRegularFile(single)) files.add(single);
        Path dir = configRoot.resolve("hooks");
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().toLowerCase().endsWith(".json"))
                        .forEach(files::add);
            } catch (IOException ignored) {}
        }
        for (Path f : files) {
            try {
                Map<String, Object> m = Json.parseObject(Files.readString(f, StandardCharsets.UTF_8));
                if (m.get("hooks") instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> hm) {
                            String ev = hm.get("event") == null ? "" : String.valueOf(hm.get("event")).trim();
                            String cmd = hm.get("command") == null ? "" : String.valueOf(hm.get("command")).trim();
                            String matcher = hm.get("matcher") == null ? null : String.valueOf(hm.get("matcher")).trim();
                            int timeout = hm.get("timeoutSeconds") instanceof Number n ? n.intValue() : 10;
                            if (ev.isEmpty() || cmd.isEmpty()) {
                                if (diagnostics != null) {
                                    diagnostics.add(new CustomizationsManager.DiagnosticItem(f.toString(), 1, "ERROR", "Hook entry requires 'event' and 'command'."));
                                }
                            } else {
                                out.add(new HookRule(ev, cmd, matcher, Math.max(1, Math.min(60, timeout))));
                            }
                        }
                    }
                }
                for (String legacyKey : List.of("preActivate", "postActivate", "prePublish")) {
                    if (m.get(legacyKey) instanceof String cmd && !cmd.isBlank()) {
                        out.add(new HookRule(legacyKey, cmd.trim(), null, (int) TIMEOUT_SECONDS));
                    }
                }
            } catch (Exception ex) {
                if (diagnostics != null) {
                    diagnostics.add(new CustomizationsManager.DiagnosticItem(f.toString(), 1, "ERROR", "Invalid hooks JSON: " + ex.getMessage()));
                }
            }
        }
        return out;
    }

    public static HookOutcome runEvent(Path workspaceRoot, String event, String toolName, String contextPayload) {
        List<HookRule> rules = new ArrayList<>();
        if (workspaceRoot != null) {
            rules.addAll(loadHookRules(workspaceRoot.resolve(".abapkit"), null));
            rules.addAll(loadHookRules(workspaceRoot.resolve(".github"), null));
        }
        rules.addAll(loadHookRules(Path.of(System.getProperty("user.home", "."), ".abapkit"), null));

        boolean blocked = false;
        List<String> messages = new ArrayList<>();
        for (HookRule r : rules) {
            if (!event.equals(r.event())) continue;
            if (r.matcher() != null && !r.matcher().isBlank() && toolName != null) {
                try {
                    if (!toolName.matches("(?i).*" + r.matcher() + ".*")) continue;
                } catch (Exception ignored) {
                    if (!toolName.toLowerCase().contains(r.matcher().toLowerCase())) continue;
                }
            }
            HookExecResult res = execCommand(workspaceRoot, r.command(), event, contextPayload, r.timeoutSeconds());
            if (!res.output().isBlank()) messages.add(res.output());
            if (res.exitCode() == 2) {
                blocked = true;
                break;
            }
        }
        return new HookOutcome(blocked, messages);
    }

    public static String runHook(Path workspaceRoot, String hookName, String contextArg) {
        String cmd = loadHookCommand(workspaceRoot, hookName);
        if (cmd.isEmpty()) return "";
        HookExecResult res = execCommand(workspaceRoot, cmd, hookName, contextArg, TIMEOUT_SECONDS);
        if (res.timedOut()) return "Hook '" + hookName + "' timed out after " + TIMEOUT_SECONDS + "s";
        if (res.error() != null) return "Hook '" + hookName + "' error: " + res.error();
        return "Hook '" + hookName + "' exit=" + res.exitCode() + (res.output().isEmpty() ? "" : ": " + res.output());
    }

    private record HookExecResult(int exitCode, String output, boolean timedOut, String error) {}

    private static HookExecResult execCommand(Path workspaceRoot, String cmd, String event, String contextArg, long timeoutSec) {
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> shell = isWin ? List.of("cmd.exe", "/c", cmd) : List.of("/bin/sh", "-c", cmd);
        try {
            ProcessBuilder pb = new ProcessBuilder(shell);
            if (workspaceRoot != null && Files.isDirectory(workspaceRoot)) {
                pb.directory(workspaceRoot.toFile());
            }
            pb.environment().put("ABAPKIT_HOOK", event);
            if (contextArg != null) pb.environment().put("ABAPKIT_CONTEXT", contextArg.length() > 4000 ? contextArg.substring(0, 4000) : contextArg);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean finished = p.waitFor(timeoutSec, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return new HookExecResult(-1, "", true, null);
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return new HookExecResult(p.exitValue(), out, false, null);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            return new HookExecResult(-1, "", false, ex.getMessage());
        }
    }
}
