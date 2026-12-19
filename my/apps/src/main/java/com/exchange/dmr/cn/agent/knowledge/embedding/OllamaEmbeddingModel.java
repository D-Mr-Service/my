package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.model.routing.ModelIdentity;

import java.net.URI;
import java.util.List;

public final class OllamaEmbeddingModel implements Model {
    private final URI uri;
    private final String key, name;
    private final HttpTransport http = new HttpTransport();

    public OllamaEmbeddingModel(URI uri, String key, String name, boolean local) {
        this.uri = HttpTransport.endpoint(uri.toString(), local);
        this.key = key;
        this.name = name;
        if (name.isBlank()) throw new IllegalArgumentException("Embedding model name");
    }

    public String identity() {
        return ModelIdentity.of("ollama-embedding", uri, name);
    }

    public Reply call(Request r) throws Exception {
        var m = Json.obj(Json.parse(http.send(uri, "POST", HttpTransport.headers(key.isBlank() ? "" : "Bearer " + key), Json.write(Json.map("model", name, "input", r.context(), "truncate", false)), 500000).body()));
        var vectors = (List<?>) m.get("embeddings");
        if (vectors.size() != 1) throw new IllegalArgumentException("Embedding count");
        long tokens = Json.num(m, "prompt_eval_count");
        if (tokens < 0) throw new IllegalArgumentException("Embedding usage");
        return new Reply(Json.write(VectorMath.parse(vectors.getFirst())), tokens, 0, "stop", "");
    }
}
