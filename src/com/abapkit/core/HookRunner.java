package com.abapkit.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs optional user-defined pre/post-action hooks declared in
 * {@code ~/.abapkit/hooks.json} or {@code <workspace>/.abapkit/hooks.json}.
 * Example keys: {@code preActivate}, {@code postActivate}, {@code prePublish}.
 */
public final class HookRunner {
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
            return v == null ? "" : String.valueOf(v).trim();
        } catch (Exception ignored) {
            return "";
        }
    }

    public static String runHook(Path workspaceRoot, String hookName, String contextArg) {
        String cmd = loadHookCommand(workspaceRoot, hookName);
        if (cmd.isEmpty()) return "";
        boolean isWin = System.getProperty("os.name", "").toLowerCase().contains("win");
        List<String> shell = isWin
                ? List.of("cmd.exe", "/c", cmd)
                : List.of("/bin/sh", "-c", cmd);
        try {
            ProcessBuilder pb = new ProcessBuilder(shell);
            if (workspaceRoot != null && Files.isDirectory(workspaceRoot)) {
                pb.directory(workspaceRoot.toFile());
            }
            pb.environment().put("ABAPKIT_HOOK", hookName);
            if (contextArg != null) pb.environment().put("ABAPKIT_CONTEXT", contextArg);
            pb.redirectErrorStream(true);
            Process p = pb.start();
            boolean finished = p.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (!finished) {
                p.destroyForcibly();
                return "Hook '" + hookName + "' timed out after " + TIMEOUT_SECONDS + "s";
            }
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            return "Hook '" + hookName + "' exit=" + p.exitValue() + (out.isEmpty() ? "" : ": " + out);
        } catch (IOException | InterruptedException ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            return "Hook '" + hookName + "' error: " + ex.getMessage();
        }
    }
}
