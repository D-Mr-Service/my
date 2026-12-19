package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.model.routing.ModelIdentity;

import java.net.URI;
import java.util.List;

/**
 * OpenAI-compatible embeddings endpoint, independent of conversational inference. Usage is mandatory.
 */
public final class OpenAiEmbeddingModel implements Model {
    private final URI uri;
    private final String key, name;
    private final HttpTransport http = new HttpTransport();

    public OpenAiEmbeddingModel(URI uri, String key, String name, boolean local) {
        this.uri = HttpTransport.endpoint(uri.toString(), local);
        if (key.isBlank() || name.isBlank()) throw new IllegalArgumentException("Embedding config");
        this.key = key;
        this.name = name;
    }

    public String identity() {
        return ModelIdentity.of("embedding", uri, name);
    }

    public Reply call(Request r) throws Exception {
        var body = Json.write(Json.map("model", name, "input", r.context(), "encoding_format", "float"));
        var obj = Json.obj(Json.parse(http.send(uri, "POST", HttpTransport.headers("Bearer " + key), body, 500000).body()));
        var data = (List<?>) obj.get("data");
        if (data.size() != 1) throw new IllegalArgumentException("Embedding count");
        var vector = VectorMath.parse(Json.obj(data.getFirst()).get("embedding"));
        long tokens = Json.num(Json.obj(obj.get("usage")), "prompt_tokens");
        return new Reply(Json.write(vector), tokens, 0, "stop", "");
    }
}
