package com.exchange.dmr.cn.agent.model;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * OpenAI-compatible Chat Completions adapter. No retry, no redirect, no provider session.
 */
public final class OpenAiModel implements Model {
    private final URI endpoint;
    private final String key, model;
    private final boolean jsonMode;
    private final Boolean thinking;
    private final Map<String, Object> options;
    private final com.exchange.dmr.cn.agent.connector.transport.HttpTransport http = new com.exchange.dmr.cn.agent.connector.transport.HttpTransport();

    public OpenAiModel(URI endpoint, String key, String model) {
        this(endpoint, key, model, false);
    }

    public OpenAiModel(URI endpoint, String key, String model, boolean local) {
        this(endpoint, key, model, local, Map.of());
    }

    public OpenAiModel(URI endpoint, String key, String model, boolean local, Map<String, Object> options) {
        com.exchange.dmr.cn.agent.connector.transport.HttpTransport.endpoint(endpoint.toString(), local);
        if (key == null || (key.isBlank() && !(local && java.util.Set.of("127.0.0.1", "localhost", "[::1]").contains(endpoint.getHost()))) || model == null || model.isBlank())
            throw new IllegalArgumentException("Missing model credentials");
        this.endpoint = endpoint;
        this.key = key;
        this.model = model;
        options = com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.textOnly(options);
        this.options = Map.copyOf(options);
        com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.validate(options);
        jsonMode = com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.flag(options, "jsonMode", false);
        thinking = options.get("thinking") instanceof Boolean b ? b : null;
    }

    public String identity() {
        return com.exchange.dmr.cn.agent.model.routing.ModelIdentity.of("openai", endpoint, model);
    }

    private Map<String, Object> payload(Request r) {
        var payload = Json.map("model", model, "messages", List.of(Json.map("role", "system", "content", r.system()), Json.map("role", "user", "content", r.context())), com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.outputField(options, "max_tokens"), r.maxOutputTokens());
        if (thinking != null) payload.put("thinking", Json.map("type", thinking ? "enabled" : "disabled"));
        com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities.extras(options, payload);
        return payload;
    }

    public long inputUpperBound(Request r) {
        return Json.write(payload(r)).getBytes(StandardCharsets.UTF_8).length + 512L;
    }

    public Reply call(Request r) throws Exception {
        var body = payload(r);
        String raw = http.send(endpoint, "POST", com.exchange.dmr.cn.agent.connector.transport.HttpTransport.headers(key.isBlank() ? "" : "Bearer " + key), Json.write(body), 1_000_000).body();
        var obj = Json.obj(Json.parse(raw));
        var choices = (List<?>) obj.get("choices");
        var choice = Json.obj(choices.getFirst());
        var msg = Json.obj(choice.get("message"));
        var usage = Json.obj(obj.get("usage"));
        return new Reply(msg.get("content") instanceof String content ? content : "", Json.num(usage, "prompt_tokens"), Json.num(usage, "completion_tokens"), Json.str(choice, "finish_reason"), obj.get("id") instanceof String s ? s : "");
    }
}
