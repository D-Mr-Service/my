package com.exchange.dmr.cn.agent.model;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;

import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * Anthropic Messages API, visible text only, no implicit history.
 */
public final class AnthropicModel implements Model {
    private final URI endpoint;
    private final Map<String, Object> options;
    private final String key, name;
    private final HttpTransport http = new HttpTransport();

    public AnthropicModel(URI endpoint, String key, String name, boolean local) {
        this(endpoint, key, name, local, Map.of());
    }

    public AnthropicModel(URI endpoint, String key, String name, boolean local, Map<String, Object> options) {
        this.endpoint = HttpTransport.endpoint(endpoint.toString(), local);
        if (key.isBlank() || name.isBlank()) throw new IllegalArgumentException("Missing model config");
        this.key = key;
        this.name = name;
        options = com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.textOnly(options);
        this.options = Map.copyOf(options);
        com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.validate(options);
    }

    public String identity() {
        return com.exchange.dmr.cn.agent.model.routing.ModelIdentity.of("anthropic", endpoint, name);
    }

    private Map<String, Object> payload(Request r) {
        var p = Json.map("model", name, "system", r.system(), "messages", List.of(Json.map("role", "user", "content", r.context())), "max_tokens", r.maxOutputTokens());
        com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.extras(options, p);
        return p;
    }

    public long inputUpperBound(Request r) {
        return Json.write(payload(r)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 512L;
    }

    public Reply call(Request r) throws Exception {
        var body = payload(r);
        String raw = http.send(endpoint, "POST", Map.of("x-api-key", key, "anthropic-version", "2023-06-01", "Content-Type", "application/json"), Json.write(body), 1000000).body();
        var res = Json.obj(Json.parse(raw));
        var u = Json.obj(res.get("usage"));
        long input = Json.num(u, "input_tokens");
        for (String k : List.of("cache_creation_input_tokens", "cache_read_input_tokens"))
            if (u.containsKey(k)) input = Math.addExact(input, Json.num(u, k));
        StringBuilder text = new StringBuilder();
        for (Object item : (List<?>) res.get("content")) {
            var b = Json.obj(item);
            if ("text".equals(b.get("type"))) text.append(Json.str(b, "text"));
        }
        return new Reply(text.toString(), input, Json.num(u, "output_tokens"), "end_turn".equals(res.get("stop_reason")) ? "stop" : String.valueOf(res.get("stop_reason")), Json.str(res, "id"));
    }
}
