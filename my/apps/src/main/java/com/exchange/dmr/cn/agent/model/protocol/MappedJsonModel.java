package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.model.routing.ModelIdentity;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Host-supplied arbitrary JSON text-inference mapping, credentials never inserted into task context.
 */
public final class MappedJsonModel implements Model {
    private final ModelConfiguration c;
    private final URI endpoint;
    private final Map<String, Object> map;
    private final HttpTransport http = new HttpTransport();

    public MappedJsonModel(ModelConfiguration c) {
        this.c = c;
        endpoint = HttpTransport.endpoint(c.endpoint().toString(), c.local());
        map = c.mapping();
        if (!map.keySet().equals(Set.of("request", "authHeader", "authPrefix", "content", "inputTokens", "outputTokens", "finish", "successValues", "id")))
            throw new IllegalArgumentException("JSON mapping fields");
        if (!(map.get("request") instanceof Map<?, ?>) || !(map.get("successValues") instanceof List<?> l) || l.isEmpty())
            throw new IllegalArgumentException("JSON mapping template");
        String header = Json.str(map, "authHeader");
        if (!header.isEmpty() && !header.matches("[A-Za-z][A-Za-z0-9-]{0,60}"))
            throw new IllegalArgumentException("Header");
        if (Set.of("host", "content-length", "connection", "cookie", "transfer-encoding").contains(header.toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("Forbidden authentication header");
        for (String k : List.of("content", "inputTokens", "outputTokens", "finish", "id")) {
            String path = Json.str(map, k);
            if (!path.startsWith("/") && !(k.equals("id") && path.isEmpty()))
                throw new IllegalArgumentException("JSON pointer required");
        }
        JsonMapping.render(map.get("request"), Json.map("system", "s", "context", "c", "model", c.name(), "maxOutputTokens", 128));
    }

    public String identity() {
        return ModelIdentity.of("json-mapped", endpoint, c.name() + ":" + TranslationService.digest(Json.write(map)));
    }

    public long inputUpperBound(Request r) {
        return (long) Json.write(JsonMapping.render(map.get("request"), Json.map("system", r.system(), "context", r.context(), "model", c.name(), "maxOutputTokens", r.maxOutputTokens()))).getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    private Object field(Map<String, Object> result, String name) {
        return JsonMapping.pointer(result, Json.str(map, name));
    }

    public Reply call(Request r) throws Exception {
        var body = JsonMapping.render(map.get("request"), Json.map("system", r.system(), "context", r.context(), "model", c.name(), "maxOutputTokens", r.maxOutputTokens()));
        var headers = HttpTransport.headers("");
        String key = Json.str(map, "authHeader");
        if (!key.isEmpty()) {
            if (c.key().isBlank()) throw new Model.NotSent("Missing credential");
            headers.put(key, Json.str(map, "authPrefix") + c.key());
        }
        var result = Json.obj(Json.parse(http.send(endpoint, "POST", headers, Json.write(body), 1_000_000).body()));
        Object input = field(result, "inputTokens"), output = field(result, "outputTokens");
        if (!(input instanceof Long i) || !(output instanceof Long o) || i < 0 || o < 0 || !(field(result, "content") instanceof String t))
            throw new IllegalArgumentException("Invalid mapped model receipt");
        Object finish = field(result, "finish");
        return new Reply(t, i, o, ((List<?>) map.get("successValues")).contains(finish) ? "stop" : String.valueOf(finish), Json.str(map, "id").isEmpty() ? "" : String.valueOf(field(result, "id")));
    }
}
