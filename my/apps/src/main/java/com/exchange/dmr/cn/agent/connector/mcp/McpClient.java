package com.exchange.dmr.cn.agent.connector.mcp;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.io.IOException;
import java.net.URI;
import java.util.*;

/**
 * Legacy handshake and modern stateless MCP Streamable HTTP, bounded JSON or finite SSE response.
 */
public final class McpClient implements AutoCloseable {
    private final McpStdioTransport stdio;
    private final URI uri;
    private final String auth;
    private final HttpTransport http = new HttpTransport();
    private final String version;
    private String session = "";
    private long seq = 0;
    private boolean ready = false;

    public McpClient(String endpoint, String auth, String version, boolean local) {
        stdio = null;
        uri = HttpTransport.endpoint(endpoint, local);
        this.auth = auth;
        if (!Set.of("2025-11-25", "2025-03-26", "2026-07-28").contains(version))
            throw new IllegalArgumentException("Unsupported MCP revision");
        this.version = version;
    }

    public McpClient(McpStdioTransport stdio, String version) {
        this.stdio = Objects.requireNonNull(stdio);
        uri = null;
        auth = "";
        if (!Set.of("2025-11-25", "2025-03-26", "2026-07-28").contains(version))
            throw new IllegalArgumentException("Unsupported MCP revision");
        this.version = version;
    }

    public void close() {
        if (stdio != null) stdio.close();
    }

    private boolean modern() {
        return version.equals("2026-07-28");
    }

    private Map<String, Object> rpc(String method, Map<String, Object> params, boolean notification) throws Exception {
        long id = ++seq;
        var bodyParams = new LinkedHashMap<String, Object>(params);
        if (modern())
            bodyParams.put("_meta", Json.map("io.modelcontextprotocol/protocolVersion", version, "io.modelcontextprotocol/clientInfo", Json.map("name", "dmr-agent", "version", "2.0")));
        var msg = Json.map("jsonrpc", "2.0", "method", method, "params", bodyParams);
        if (!notification) msg.put("id", id);
        if (stdio != null) {
            var m = stdio.exchange(msg, notification);
            if (notification) return Map.of();
            if (!"2.0".equals(m.get("jsonrpc")) || !Objects.equals(m.get("id"), id) || m.containsKey("error"))
                throw new IOException("MCP RPC failed");
            return Json.obj(m.get("result"));
        }
        var headers = HttpTransport.headers(auth);
        headers.put("Accept", "application/json, text/event-stream");
        headers.put("MCP-Protocol-Version", version);
        if (!session.isEmpty()) headers.put("Mcp-Session-Id", session);
        if (modern()) {
            headers.put("Mcp-Method", method);
            if (params.get("name") instanceof String n) headers.put("Mcp-Name", n);
        }
        var r = http.send(uri, "POST", headers, Json.write(msg), 250000);
        if (!modern() && !r.header("Mcp-Session-Id").isEmpty()) session = r.header("Mcp-Session-Id");
        if (notification) return Map.of();
        String body = r.body();
        Map<String, Object> m;
        if (r.header("Content-Type").startsWith("text/event-stream")) {
            m = null;
            for (String event : body.replace("\r\n", "\n").split("\n\n")) {
                String data = event.lines().filter(x -> x.startsWith("data:")).map(x -> x.substring(5).stripLeading()).reduce((a, b) -> a + "\n" + b).orElse("");
                if (data.isBlank()) continue;
                var obj = Json.obj(Json.parse(data));
                if (Objects.equals(obj.get("id"), id)) {
                    m = obj;
                    break;
                }
                if (obj.containsKey("method") && obj.containsKey("id"))
                    throw new IOException("Server request unsupported");
            }
            if (m == null) throw new IOException("Missing MCP response");
        } else m = Json.obj(Json.parse(body));
        if (!"2.0".equals(m.get("jsonrpc")) || !Objects.equals(m.get("id"), id) || m.containsKey("error"))
            throw new IOException("MCP RPC failed");
        return Json.obj(m.get("result"));
    }

    private synchronized void init() throws Exception {
        if (ready) return;
        if (modern()) {
            rpc("server/discover", Map.of(), false);
        } else {
            var result = rpc("initialize", Json.map("protocolVersion", version, "capabilities", Map.of(), "clientInfo", Json.map("name", "dmr-agent", "version", "2.0")), false);
            if (!version.equals(result.get("protocolVersion"))) throw new IOException("MCP version mismatch");
            rpc("notifications/initialized", Map.of(), true);
        }
        ready = true;
    }

    public synchronized Collection<Tool> discover(String namespace, Set<String> approved) throws Exception {
        init();
        if (!namespace.matches("[a-z][a-z0-9_-]{0,30}")) throw new IllegalArgumentException("MCP namespace");
        var result = new ArrayList<Tool>();
        Map<String, Object> params = Map.of();
        for (int page = 0; page < 10; page++) {
            var r = rpc("tools/list", params, false);
            for (Object x : (List<?>) r.get("tools")) {
                var t = Json.obj(x);
                String name = Json.str(t, "name");
                if (!approved.contains("*") && !approved.contains(name)) continue;
                var schema = Json.obj(t.get("inputSchema"));
                if (!"object".equals(schema.get("type"))) continue;
                var props = Json.obj(schema.getOrDefault("properties", Map.of()));
                var required = new HashSet<>((List<?>) schema.getOrDefault("required", List.of()));
                boolean generic = !required.equals(props.keySet()) || props.size() > 20 || schema.keySet().stream().anyMatch(k -> !Set.of("type", "properties", "required", "additionalProperties", "description", "title").contains(k));
                Map<String, String> args = new TreeMap<>(), types = new TreeMap<>();
                boolean supported = !generic;
                for (var e : props.entrySet()) {
                    var def = Json.obj(e.getValue());
                    if (!Set.of("string", "integer", "number", "boolean").contains(def.get("type")) || def.keySet().stream().anyMatch(k -> !Set.of("type", "description", "title").contains(k))) {
                        supported = false;
                        break;
                    }
                    String type = String.valueOf(def.get("type"));
                    types.put(e.getKey(), type);
                    args.put(e.getKey(), String.valueOf(def.getOrDefault("description", type)) + " [" + type + "]");
                }
                String desc = String.valueOf(t.getOrDefault("description", name));
                if (!supported) {
                    String definition = Json.write(schema);
                    if (definition.length() > 12000) continue;
                    result.add(Tools.of("mcp." + namespace + "." + name, desc.substring(0, Math.min(500, desc.length())), Map.of("argumentsJson", "JSON object matching: " + definition), a -> {
                        var values = Json.obj(Json.parse(a.get("argumentsJson")));
                        if (!values.keySet().containsAll(required) || Boolean.FALSE.equals(schema.get("additionalProperties")) && !props.keySet().containsAll(values.keySet()))
                            throw new IllegalArgumentException("MCP required or extra properties");
                        return call(name, values);
                    }));
                } else
                    result.add(Tools.of("mcp." + namespace + "." + name, desc.substring(0, Math.min(500, desc.length())), args, a -> call(name, convert(a, types))));
            }
            if (!(r.get("nextCursor") instanceof String cursor) || cursor.isEmpty()) return result;
            params = Map.of("cursor", cursor);
        }
        throw new IOException("MCP pagination limit");
    }

    private static Map<String, Object> convert(Map<String, String> args, Map<String, String> types) {
        var result = new TreeMap<String, Object>();
        for (var e : args.entrySet()) {
            String v = e.getValue();
            Object x = switch (types.get(e.getKey())) {
                case "string" -> v;
                case "integer" -> Long.valueOf(v);
                case "number" -> new java.math.BigDecimal(v);
                case "boolean" -> {
                    if (!Set.of("true", "false").contains(v)) throw new IllegalArgumentException("Boolean required");
                    yield Boolean.valueOf(v);
                }
                default -> throw new IllegalArgumentException("Unsupported type");
            };
            result.put(e.getKey(), x);
        }
        return result;
    }

    private synchronized String call(String name, Map<String, Object> args) throws Exception {
        var r = rpc("tools/call", Json.map("name", name, "arguments", args), false);
        if (Boolean.TRUE.equals(r.get("isError"))) throw new IOException("MCP tool error");
        return Json.write(r);
    }
}
