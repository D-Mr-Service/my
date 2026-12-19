package com.exchange.dmr.cn.agent.connector.template;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.protocol.WebSocketExchange;
import com.exchange.dmr.cn.agent.model.protocol.JsonMapping;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.net.URI;
import java.util.*;

/**
 * Owner-defined tool parameters and protocol template, independent of the model implementation.
 */
public final class TemplateTool {
    public static Tool load(Map<String, Object> m) {
        if (!Set.of("protocol", "id", "description", "url", "arguments", "jsonArguments", "request", "response", "readOnly", "allowLoopback").containsAll(m.keySet()))
            throw new IllegalArgumentException("Unknown connector template field");
        String protocol = Json.str(m, "protocol"), id = Json.str(m, "id"), desc = Json.str(m, "description");
        if (!id.matches("[a-z][a-z0-9_.-]{0,69}") || desc.isBlank() || desc.length() > 500 || !(m.get("readOnly") instanceof Boolean read))
            throw new IllegalArgumentException("Tool descriptor");
        boolean local = Boolean.TRUE.equals(m.get("allowLoopback"));
        URI uri = URI.create(Json.str(m, "url"));
        var args = new TreeMap<String, String>();
        Json.obj(m.get("arguments")).forEach((k, v) -> {
            if (!k.matches("[A-Za-z][A-Za-z0-9_-]{0,60}") || !(v instanceof String text) || text.length() > 500)
                throw new IllegalArgumentException("Tool argument");
            args.put(k, text);
        });
        if (args.size() > 40) throw new IllegalArgumentException("Tool arguments");
        var jsonArgs = new HashSet<String>();
        if (m.get("jsonArguments") instanceof List<?> l) for (Object x : l) {
            if (!(x instanceof String k) || !args.containsKey(k)) throw new IllegalArgumentException("JSON argument");
            jsonArgs.add(k);
        }
        var request = Json.obj(m.get("request"));
        var response = Json.obj(m.getOrDefault("response", Map.of()));
        if (!Set.of("content").containsAll(response.keySet()))
            throw new IllegalArgumentException("Response template field");
        String pointer = response.containsKey("content") ? Json.str(response, "content") : null;
        if (pointer != null && !pointer.isEmpty() && !pointer.startsWith("/"))
            throw new IllegalArgumentException("Response JSON pointer");
        boolean ws = protocol.equals("websocket-template");
        if (!ws && !protocol.equals("http-template")) throw new IllegalArgumentException("Connector protocol");
        HttpRequestTemplate template;
        URI wsUri;
        if (ws) {
            wsUri = WebSocketExchange.endpoint(uri.toString(), local);
            URI asHttp = URI.create((uri.getScheme().equals("wss") ? "https" : "http") + uri.toASCIIString().substring(uri.toASCIIString().indexOf(':')));
            var wsReq = new LinkedHashMap<>(request);
            wsReq.put("method", "POST");
            template = new HttpRequestTemplate(asHttp, local, wsReq);
        } else {
            wsUri = null;
            template = new HttpRequestTemplate(uri, local, request);
        }
        var sample = new LinkedHashMap<String, Object>();
        args.forEach((k, v) -> sample.put("arg." + k, jsonArgs.contains(k) ? Map.of() : "sample"));
        sample.put("requestId", "sample");
        template.prepare(sample);
        return Tools.of(id, desc, args, read ? Tool.Effect.READ_ONLY : Tool.Effect.WRITE, a -> {
            var vars = new LinkedHashMap<String, Object>();
            args.forEach((k, v) -> {
                String text = a.get(k);
                vars.put("arg." + k, jsonArgs.contains(k) ? Json.parse(text) : text);
            });
            vars.put("requestId", UUID.randomUUID().toString());
            var p = template.prepare(vars);
            String raw;
            if (ws) {
                String url = p.uri().toASCIIString();
                URI endpoint = URI.create(wsUri.getScheme() + url.substring(url.indexOf(':')));
                raw = WebSocketTemplateExchange.send(endpoint, p.headers(), Objects.requireNonNullElse(p.body(), ""));
            } else raw = template.send(p, 1_000_000).body();
            if (pointer == null) return raw;
            Object result = JsonMapping.pointer(Json.parse(raw), pointer);
            return result instanceof String s ? s : Json.write(result);
        });
    }
}
