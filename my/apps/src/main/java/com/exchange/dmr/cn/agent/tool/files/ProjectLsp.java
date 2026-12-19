package com.exchange.dmr.cn.agent.tool.files;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Bounded LSP 3.x stdio session for an operator-installed local language server.
 * No model-selected executable, flags or environment; not an OS sandbox.
 */
public final class ProjectLsp {
    private static final int MAX_FRAME = 512000;
    private final List<String> command;

    public ProjectLsp(List<String> command, Path root) throws IOException {
        if (command.isEmpty() || command.size() > 32 || command.stream().anyMatch(x -> x.isBlank() || x.length() > 8192 || x.indexOf(0) >= 0))
            throw new IllegalArgumentException("LSP command bounds");
        Path exe = Path.of(command.getFirst());
        if (!exe.isAbsolute() || !Files.isRegularFile(exe) || exe.toRealPath().startsWith(root))
            throw new IllegalArgumentException("LSP executable must be installed outside project");
        var args = new ArrayList<>(command);
        args.set(0, exe.toRealPath().toString());
        this.command = List.copyOf(args);
    }

    public static void writeFrame(OutputStream out, Map<String, Object> value) throws IOException {
        byte[] bytes = Json.write(value).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > MAX_FRAME) throw new IOException("LSP frame too large");
        out.write(("Content-Length: " + bytes.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String line(InputStream in) throws IOException {
        var b = new ByteArrayOutputStream();
        for (; ; ) {
            int c = in.read();
            if (c < 0) throw new EOFException("LSP stream ended");
            if (c == 13) {
                if (in.read() != 10) throw new IOException("LSP header delimiter");
                return b.toString(StandardCharsets.US_ASCII);
            }
            if (c < 32 || c > 126 || b.size() >= 4096) throw new IOException("LSP header bounds");
            b.write(c);
        }
    }

    public static Map<String, Object> readFrame(InputStream in) throws IOException {
        int length = -1;
        boolean ended = false;
        for (int i = 0; i < 16; i++) {
            String h = line(in);
            if (h.isEmpty()) {
                ended = true;
                break;
            }
            int at = h.indexOf(':');
            if (at <= 0) throw new IOException("LSP header");
            if (h.substring(0, at).equalsIgnoreCase("Content-Length")) {
                if (length != -1) throw new IOException("Duplicate LSP length");
                try {
                    length = Integer.parseInt(h.substring(at + 1).strip());
                } catch (NumberFormatException bad) {
                    throw new IOException("LSP length");
                }
            }
        }
        if (!ended || length < 1 || length > MAX_FRAME) throw new IOException("LSP frame bounds");
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) throw new EOFException("Incomplete LSP frame");
        try {
            return Json.obj(Json.parse(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString()));
        } catch (Exception malformed) {
            throw new IOException("Invalid LSP response", malformed);
        }
    }

    private static Object request(InputStream in, OutputStream out, long id, String method, Map<String, Object> params) throws Exception {
        writeFrame(out, Json.map("jsonrpc", "2.0", "id", id, "method", method, "params", params));
        for (int i = 0; i < 128; i++) {
            var msg = readFrame(in);
            if (!"2.0".equals(msg.get("jsonrpc"))) throw new IOException("LSP version");
            if (msg.containsKey("method")) {
                if (msg.containsKey("id"))
                    writeFrame(out, Json.map("jsonrpc", "2.0", "id", msg.get("id"), "error", Json.map("code", -32601, "message", "Client method not supported")));
                continue;
            }
            if (Objects.equals(msg.get("id"), id)) {
                if (msg.containsKey("error") || !msg.containsKey("result"))
                    throw new IOException("LSP request failed: " + method);
                return msg.get("result");
            }
        }
        throw new IOException("LSP message limit");
    }

    private static void notify(OutputStream out, String method, Map<String, Object> params) throws IOException {
        writeFrame(out, Json.map("jsonrpc", "2.0", "method", method, "params", params));
    }

    public String query(Path root, Path file, String source, String language, String method, Integer line, Integer character) throws Exception {
        if (!Set.of("textDocument/documentSymbol", "textDocument/definition", "textDocument/hover").contains(method) || !language.matches("[a-zA-Z0-9_-]{1,40}") || !file.startsWith(root))
            throw new IllegalArgumentException("LSP query contract");
        if (line != null) {
            String[] lines = source.split("\r\n|\n|\r", -1);
            if (line < 0 || line >= lines.length || character == null || character < 0 || character > lines[line].length())
                throw new IllegalArgumentException("LSP UTF-16 position");
        }
        Path temp = Files.createTempDirectory("agent-lsp-");
        Process child = null;
        try {
            var pb = new ProcessBuilder(command).directory(root.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.environment().clear();
            pb.environment().putAll(ProjectProcess.environment(temp));
            child = pb.start();
            final Process process = child;
            var task = new FutureTask<String>(() -> {
                try (var in = new BufferedInputStream(process.getInputStream()); var out = process.getOutputStream()) {
                    String uri = file.toUri().toString();
                    var init = request(in, out, 1, "initialize", Json.map("processId", null, "rootUri", root.toUri().toString(), "capabilities", Json.map("general", Json.map("positionEncodings", List.of("utf-16")), "textDocument", Json.map("documentSymbol", Json.map("hierarchicalDocumentSymbolSupport", true))), "workspaceFolders", List.of(Json.map("uri", root.toUri().toString(), "name", root.getFileName().toString()))));
                    var capabilities = Json.obj(Json.obj(init).get("capabilities"));
                    if (capabilities.get("positionEncoding") instanceof String e && !e.equals("utf-16"))
                        throw new IOException("Unsupported LSP position encoding");
                    notify(out, "initialized", Map.of());
                    notify(out, "textDocument/didOpen", Json.map("textDocument", Json.map("uri", uri, "languageId", language, "version", 1, "text", source)));
                    var params = Json.map("textDocument", Json.map("uri", uri));
                    if (line != null) params.put("position", Json.map("line", line, "character", character));
                    Object result = request(in, out, 2, method, params);
                    notify(out, "textDocument/didClose", Json.map("textDocument", Json.map("uri", uri)));
                    request(in, out, 3, "shutdown", Map.of());
                    notify(out, "exit", Map.of());
                    return Json.write(Json.map("status", "LSP_RETURNED", "method", method, "result", result));
                }
            });
            Thread.startVirtualThread(task);
            try {
                return task.get(60, TimeUnit.SECONDS);
            } catch (Exception failure) {
                task.cancel(true);
                throw failure;
            }
        } finally {
            if (child != null) {
                for (var d : child.descendants().toList()) d.destroyForcibly();
                child.destroyForcibly();
                try {
                    child.waitFor(2, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            ProjectProcess.clean(temp);
        }
    }
}
