package com.abapkit.core;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Minimal stdio JSON-RPC 2.0 client for talking to ABAPKIT MCP.
 */
public final class McpStdioClient implements Closeable {
    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 60_000L;

    private final SapConnectionConfig config;
    private final long requestTimeoutMs;
    private final AtomicInteger nextId = new AtomicInteger(1);
    private Process process;
    private BufferedWriter writer;
    private BufferedReader reader;
    private Thread stderrDrainer;
    private final java.util.Deque<String> recentStderr = new java.util.ArrayDeque<>();
    private boolean initialized;

    public McpStdioClient(SapConnectionConfig config) {
        this(config, DEFAULT_REQUEST_TIMEOUT_MS);
    }

    public McpStdioClient(SapConnectionConfig config, long requestTimeoutMs) {
        this.config = config;
        this.requestTimeoutMs = requestTimeoutMs > 0 ? requestTimeoutMs : DEFAULT_REQUEST_TIMEOUT_MS;
    }

    public synchronized void start() throws IOException {
        if (process != null && process.isAlive() && initialized) return;
        if (config.nodeExecutable() == null || config.nodeExecutable().isBlank()) {
            throw new IOException("Node.js executable path is required.");
        }
        if (config.mcpServerPath() == null || config.mcpServerPath().isBlank()) {
            throw new IOException("MCP server path (dist/src/index.js) is required.");
        }

        List<String> command = new ArrayList<>();
        command.add(config.nodeExecutable());
        command.add(config.mcpServerPath());
        if (config.leanTools()) {
            command.add("--lean");
        }

        ProcessBuilder pb = new ProcessBuilder(command);
        pb.environment().putAll(config.toEnvironment());
        pb.redirectErrorStream(false);
        this.process = pb.start();
        this.writer = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        this.reader = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        // Continuously drain stderr on a daemon thread so MCP_DEBUG=1 never fills the pipe and deadlocks
        Process startedProc = this.process;
        this.stderrDrainer = new Thread(() -> {
            try (BufferedReader errReader = new BufferedReader(
                    new InputStreamReader(startedProc.getErrorStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = errReader.readLine()) != null) {
                    synchronized (recentStderr) {
                        if (recentStderr.size() >= 100) recentStderr.removeFirst();
                        recentStderr.addLast(line);
                    }
                }
            } catch (IOException ignored) {
                // Process closed
            }
        }, "abapkit-mcp-stderr-drainer");
        this.stderrDrainer.setDaemon(true);
        this.stderrDrainer.start();

        Map<String, Object> initParams = new LinkedHashMap<>();
        initParams.put("protocolVersion", "2024-11-05");
        initParams.put("capabilities", Map.of());
        initParams.put("clientInfo", Map.of("name", "abapkit-eclipse-plugin", "version", "1.0.0"));

        sendRequest("initialize", initParams);
        sendNotification("notifications/initialized", Map.of());
        this.initialized = true;
    }

    @SuppressWarnings("unchecked")
    public synchronized List<McpTool> listTools() throws IOException {
        ensureStarted();
        Map<String, Object> resp = sendRequest("tools/list", Map.of());
        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        if (result == null) return List.of();
        List<Object> rawTools = (List<Object>) result.getOrDefault("tools", List.of());
        List<McpTool> tools = new ArrayList<>(rawTools.size());
        for (Object item : rawTools) {
            if (item instanceof Map<?, ?> m) {
                Map<String, Object> tm = (Map<String, Object>) m;
                String name = String.valueOf(tm.getOrDefault("name", ""));
                String desc = String.valueOf(tm.getOrDefault("description", ""));
                Map<String, Object> schema = tm.get("inputSchema") instanceof Map<?, ?> sm
                        ? (Map<String, Object>) sm
                        : Map.of("type", "object", "properties", Map.of());
                tools.add(new McpTool(name, desc, schema));
            }
        }
        return tools;
    }

    @SuppressWarnings("unchecked")
    public synchronized String callTool(String name, Map<String, Object> arguments) throws IOException {
        if (SapLogonGuard.isPaused(config)) {
            return "ERROR: SAP connection paused to prevent account lockout. "
                    + SapLogonGuard.getPauseReason(config);
        }
        ensureStarted();
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("name", name);
        params.put("arguments", arguments == null ? Map.of() : arguments);
        Map<String, Object> resp = sendRequest("tools/call", params);

        if (resp.containsKey("error")) {
            String err = Json.stringify(resp.get("error"));
            if (SapLogonGuard.looksLikeAuthRejection(err)) {
                SapLogonGuard.recordRejection(config, "SAP rejected credentials for " + config.sapUrl());
            }
            return "ERROR: " + err;
        }

        Map<String, Object> result = (Map<String, Object>) resp.get("result");
        if (result == null) return "";
        StringBuilder out = new StringBuilder();
        Object contentObj = result.get("content");
        if (contentObj instanceof List<?> list) {
            for (Object c : list) {
                if (c instanceof Map<?, ?> cm && cm.get("text") != null) {
                    if (!out.isEmpty()) out.append('\n');
                    out.append(cm.get("text"));
                }
            }
        }
        String text = out.toString();
        if (Boolean.TRUE.equals(result.get("isError")) && SapLogonGuard.looksLikeAuthRejection(text)) {
            SapLogonGuard.recordRejection(config, "SAP rejected credentials for " + config.sapUrl());
        }
        return text;
    }

    private void ensureStarted() throws IOException {
        if (process == null || !process.isAlive() || !initialized) {
            start();
        }
    }

    private Map<String, Object> sendRequest(String method, Map<String, Object> params) throws IOException {
        int id = nextId.getAndIncrement();
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("id", id);
        msg.put("method", method);
        msg.put("params", params);
        writeLine(Json.stringify(msg));

        long deadlineMs = System.currentTimeMillis() + requestTimeoutMs;
        BufferedReader activeReader = this.reader;
        java.util.concurrent.ExecutorService readExec =
                java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                    Thread t = new Thread(r, "abapkit-mcp-read-" + id);
                    t.setDaemon(true);
                    return t;
                });
        try {
            while (true) {
                long remainingMs = deadlineMs - System.currentTimeMillis();
                if (remainingMs <= 0) {
                    throw new IOException("MCP request '" + method + "' timed out after "
                            + (requestTimeoutMs / 1000.0) + "s" + formatRecentStderr());
                }
                java.util.concurrent.Future<String> lineFuture = readExec.submit(activeReader::readLine);
                String line;
                try {
                    line = lineFuture.get(remainingMs, java.util.concurrent.TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException te) {
                    lineFuture.cancel(true);
                    throw new IOException("MCP request '" + method + "' timed out after "
                            + (requestTimeoutMs / 1000.0) + "s" + formatRecentStderr(), te);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted waiting for MCP response to " + method, ie);
                } catch (java.util.concurrent.ExecutionException ee) {
                    Throwable cause = ee.getCause();
                    if (cause instanceof IOException ioe) throw ioe;
                    throw new IOException("Failed reading MCP response to " + method + ": " + cause, cause);
                }
                if (line == null) {
                    throw new IOException("MCP server closed stdout unexpectedly while waiting for response to "
                            + method + formatRecentStderr());
                }
                String trimmed = line.trim();
                if (trimmed.isEmpty() || !trimmed.startsWith("{")) continue;
                Map<String, Object> parsed;
                try {
                    parsed = Json.parseObject(trimmed);
                } catch (IllegalArgumentException ignored) {
                    // Skip stray non-JSON diagnostic lines emitted on stdout
                    continue;
                }
                Object respId = parsed.get("id");
                if (respId instanceof Number n && n.intValue() == id) {
                    return parsed;
                }
            }
        } finally {
            readExec.shutdownNow();
        }
    }

    private String formatRecentStderr() {
        synchronized (recentStderr) {
            if (recentStderr.isEmpty()) return "";
            return "\nRecent stderr:\n" + String.join("\n", recentStderr);
        }
    }

    private void sendNotification(String method, Map<String, Object> params) throws IOException {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("jsonrpc", "2.0");
        msg.put("method", method);
        msg.put("params", params);
        writeLine(Json.stringify(msg));
    }

    private void writeLine(String json) throws IOException {
        writer.write(json);
        writer.write('\n');
        writer.flush();
    }

    @Override
    public synchronized void close() {
        initialized = false;
        try {
            if (writer != null) writer.close();
        } catch (IOException ignored) {}
        try {
            if (reader != null) reader.close();
        } catch (IOException ignored) {}
        if (process != null) {
            process.destroy();
            process = null;
        }
    }
}
