package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.model.routing.ModelIdentity;

import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * Stateless text adapters; no native tool execution or implicit provider history.
 */
public final class NativeTextModel implements Model {
    private final String protocol;
    private final ModelConfiguration c;
    private final URI endpoint;
    private final HttpTransport transport = new HttpTransport();

    public NativeTextModel(String p, ModelConfiguration c) {
        protocol = p;
        this.c = c;
        endpoint = HttpTransport.endpoint(c.endpoint().toString(), c.local());
        if (p.equals("gemini") && !endpoint.getPath().endsWith("/" + c.name().replaceFirst("^models/", "") + ":generateContent"))
            throw new IllegalArgumentException("Gemini model name must match endpoint");
        if (c.key().isBlank() && !p.equals("ollama")) throw new IllegalArgumentException("Missing provider credential");
        ModelCapabilities.validate(c.mapping());
    }

    public String identity() {
        return ModelIdentity.of(protocol, endpoint, c.name());
    }

    private String system(Request r) {
        return r.system();
    }

    private List<Object> messages(Request r) {
        return List.of(Json.map("role", "system", "content", system(r)), Json.map("role", "user", "content", r.context()));
    }

    private Map<String, Object> payload(Request r) {
        Map<String, Object> body = switch (protocol) {
            case "responses" ->
                    Json.map("model", c.name(), "instructions", system(r), "input", r.context(), "max_output_tokens", r.maxOutputTokens(), "store", false);
            case "openai-completion" ->
                    Json.map("model", c.name(), "messages", messages(r), ModelCapabilities.outputField(c.mapping(), "max_completion_tokens"), r.maxOutputTokens());
            case "gemini" -> {
                yield Json.map("systemInstruction", Json.map("parts", List.of(Json.map("text", system(r)))), "contents", List.of(Json.map("role", "user", "parts", List.of(Json.map("text", r.context())))), "generationConfig", Json.map("maxOutputTokens", r.maxOutputTokens(), "candidateCount", 1));
            }
            case "ollama" ->
                    Json.map("model", c.name(), "messages", messages(r), "stream", false, "options", Json.map("num_predict", r.maxOutputTokens(), "num_ctx", c.window()));
            case "cohere" ->
                    Json.map("model", c.name(), "messages", messages(r), "max_tokens", r.maxOutputTokens(), "stream", false);
            default -> throw new IllegalArgumentException("Unsupported protocol");
        };
        ModelCapabilities.extras(c.mapping(), body);
        return body;
    }

    public long inputUpperBound(Request r) {
        return Json.write(payload(r)).getBytes(java.nio.charset.StandardCharsets.UTF_8).length + 512L;
    }

    public Reply call(Request r) throws Exception {
        Map<String, String> headers = HttpTransport.headers(c.key().isBlank() ? "" : "Bearer " + c.key());
        if (protocol.equals("gemini")) {
            headers.remove("Authorization");
            headers.put("x-goog-api-key", c.key());
        }
        var body = payload(r);
        String raw = transport.send(endpoint, "POST", headers, Json.write(body), 1_000_000).body();
        var m = Json.obj(Json.parse(raw));
        return decode(protocol, m);
    }

    private static long n(Map<String, Object> m, String k) {
        long v = Json.num(m, k);
        if (v < 0) throw new IllegalArgumentException("Negative usage");
        return v;
    }

    private static long optional(Map<String, Object> m, String k) {
        return m.containsKey(k) ? n(m, k) : 0;
    }

    private static String id(Map<String, Object> m) {
        return String.valueOf(m.getOrDefault("id", m.getOrDefault("responseId", "")));
    }

    private static String text(Object raw, String key, String type) {
        var out = new StringBuilder();
        for (Object o : (List<?>) raw) {
            var x = Json.obj(o);
            if ((type == null || type.equals(x.get("type"))) && !Boolean.TRUE.equals(x.get("thought")) && x.get(key) instanceof String s)
                out.append(s);
        }
        return out.toString();
    }

    public static Reply decode(String p, Map<String, Object> m) {
        return switch (p) {
            case "responses" -> {
                var u = Json.obj(m.get("usage"));
                StringBuilder t = new StringBuilder();
                for (Object x : (List<?>) m.get("output")) {
                    var item = Json.obj(x);
                    if ("message".equals(item.get("type"))) t.append(text(item.get("content"), "text", "output_text"));
                }
                yield new Reply(t.toString(), n(u, "input_tokens"), n(u, "output_tokens"), "completed".equals(m.get("status")) ? "stop" : "incomplete", id(m));
            }
            case "openai-completion" -> {
                var q = Json.obj(((List<?>) m.get("choices")).getFirst());
                var u = Json.obj(m.get("usage"));
                yield new Reply(Json.str(Json.obj(q.get("message")), "content"), n(u, "prompt_tokens"), n(u, "completion_tokens"), Json.str(q, "finish_reason"), id(m));
            }
            case "gemini" -> {
                var q = Json.obj(((List<?>) m.get("candidates")).getFirst());
                var u = Json.obj(m.get("usageMetadata"));
                long input = n(u, "promptTokenCount"), output = Math.addExact(optional(u, "candidatesTokenCount"), optional(u, "thoughtsTokenCount"));
                if (u.containsKey("totalTokenCount"))
                    output = Math.max(output, Math.subtractExact(n(u, "totalTokenCount"), input));
                yield new Reply(text(Json.obj(q.get("content")).get("parts"), "text", null), input, output, "STOP".equals(q.get("finishReason")) ? "stop" : String.valueOf(q.get("finishReason")), id(m));
            }
            case "ollama" ->
                    new Reply(Json.str(Json.obj(m.get("message")), "content"), n(m, "prompt_eval_count"), n(m, "eval_count"), Boolean.TRUE.equals(m.get("done")) && "stop".equals(m.get("done_reason")) ? "stop" : "incomplete", id(m));
            case "cohere" -> {
                var u = Json.obj(Json.obj(m.get("usage")).get("tokens"));
                yield new Reply(text(Json.obj(m.get("message")).get("content"), "text", "text"), n(u, "input_tokens"), n(u, "output_tokens"), "COMPLETE".equals(m.get("finish_reason")) ? "stop" : String.valueOf(m.get("finish_reason")), id(m));
            }
            default -> throw new IllegalArgumentException("Protocol");
        };
    }
}
