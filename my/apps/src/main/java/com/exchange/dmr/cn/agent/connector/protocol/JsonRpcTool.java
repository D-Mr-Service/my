package com.exchange.dmr.cn.agent.connector.protocol;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.net.URI;
import java.util.*;

/**
 * Fixed destination/method JSON-RPC 2.0 over HTTPS or WSS; no guessing, retry or arbitrary execution.
 */
public final class JsonRpcTool {
    public static Tool load(Map<String, Object> m) {
        if (!m.keySet().equals(Set.of("protocol", "id", "description", "url", "method", "tokenEnv", "readOnly", "allowLoopback")))
            throw new IllegalArgumentException("JSON-RPC manifest fields");
        String p = Json.str(m, "protocol"), id = Json.str(m, "id"), description = Json.str(m, "description"), method = Json.str(m, "method"), secret = Json.str(m, "tokenEnv");
        if (!Set.of("jsonrpc-http", "jsonrpc-websocket").contains(p) || !id.matches("rpc\\.[a-z][a-z0-9_.-]{0,70}") || description.isBlank() || description.length() > 500 || !method.matches("[a-zA-Z0-9_./:-]{1,100}") || (!secret.isEmpty() && !secret.matches("AGENT_CONNECTOR_[A-Z0-9_]{1,80}")) || !(m.get("allowLoopback") instanceof Boolean loop) || !(m.get("readOnly") instanceof Boolean read))
            throw new IllegalArgumentException("JSON-RPC manifest");
        URI uri = p.equals("jsonrpc-http") ? HttpTransport.endpoint(Json.str(m, "url"), loop) : WebSocketExchange.endpoint(Json.str(m, "url"), loop);
        return Tools.of(id, description, Map.of("params", "JSON object or array of method parameters"), read ? Tool.Effect.READ_ONLY : Tool.Effect.WRITE, a -> {
            Object params = Json.parse(a.get("params"));
            if (!(params instanceof Map<?, ?> || params instanceof List<?>))
                throw new IllegalArgumentException("RPC params must be object or array");
            String requestId = UUID.randomUUID().toString();
            String request = Json.write(Json.map("jsonrpc", "2.0", "id", requestId, "method", method, "params", params));
            String token = HttpTransport.secret(secret), auth = token.isEmpty() ? "" : "Bearer " + token;
            String raw = p.equals("jsonrpc-http") ? new HttpTransport().send(uri, "POST", HttpTransport.headers(auth), request, 250000).body() : WebSocketExchange.send(uri, auth, request, requestId);
            return decode(raw, requestId);
        });
    }

    public static String decode(String raw, String id) throws java.io.IOException {
        var obj = Json.obj(Json.parse(raw));
        if (!"2.0".equals(obj.get("jsonrpc")) || !Objects.equals(id, obj.get("id")) || obj.containsKey("error") || !obj.containsKey("result"))
            throw new java.io.IOException("JSON-RPC response unknown or error");
        return Json.write(obj.get("result"));
    }
}
