package com.exchange.dmr.cn.agent.connector.mcp;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Operator-installed executable only, no shell, no inherited secrets. One bounded MCP session.
 */
public final class McpStdioTransport implements AutoCloseable {
    private final Process process;
    private final InputStream input;
    private final OutputStream output;

    public McpStdioTransport(List<String> command, Path cwd, Map<String, String> env) throws IOException {
        if (command.isEmpty() || command.size() > 32 || !Path.of(command.getFirst()).isAbsolute() || !cwd.isAbsolute() || !Files.isDirectory(cwd))
            throw new IllegalArgumentException("Absolute executable and working directory required");
        var b = new ProcessBuilder(command);
        b.directory(cwd.toFile());
        b.environment().clear();
        b.environment().putAll(env);
        b.redirectError(ProcessBuilder.Redirect.DISCARD);
        process = b.start();
        input = new BufferedInputStream(process.getInputStream());
        output = process.getOutputStream();
    }

    public Map<String, Object> exchange(Map<String, Object> msg, boolean notification) throws Exception {
        FutureTask<Map<String, Object>> task = new FutureTask<>(() -> {
            output.write((Json.write(msg) + "\n").getBytes(StandardCharsets.UTF_8));
            output.flush();
            if (notification) return Map.of();
            for (int i = 0; i < 100; i++) {
                ByteArrayOutputStream line = new ByteArrayOutputStream();
                while (true) {
                    int n = input.read();
                    if (n < 0) throw new EOFException("MCP process exited");
                    if (n == 10) break;
                    if (line.size() >= 250000) throw new IOException("MCP frame too large");
                    line.write(n);
                }
                var result = Json.obj(Json.parse(line.toString(StandardCharsets.UTF_8)));
                if (Objects.equals(msg.get("id"), result.get("id"))) return result;
                if (result.containsKey("method") && result.containsKey("id"))
                    throw new IOException("Server-initiated RPC unsupported");
            }
            throw new IOException("MCP notification limit");
        });
        Thread.startVirtualThread(task);
        try {
            return task.get(30, TimeUnit.SECONDS);
        } catch (Exception e) {
            task.cancel(true);
            process.destroyForcibly();
            throw e;
        }
    }

    public void close() {
        try {
            output.close();
        } catch (IOException ignored) {
        }
        process.destroy();
        try {
            if (!process.waitFor(1, TimeUnit.SECONDS)) process.destroyForcibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            process.destroyForcibly();
        }
        try {
            input.close();
        } catch (IOException ignored) {
        }
    }
}
