package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Model;

import java.net.URI;
import java.util.function.Function;

/**
 * Select explicitly configured embedding or local lexical feature vectors; protocol-based local Ollama inference requires configured embedding name.
 */
public final class EmbeddingConfiguration {
    public record Selection(Model model, int window, String mode, boolean remote) {
    }

    private static String get(Function<String, String> p, String k, String def) {
        String s = p.apply(k);
        return s == null || s.isBlank() ? def : s;
    }

    public static Selection select(Function<String, String> p) {
        String url = get(p, "agent.embedding.url", ""), mode = get(p, "agent.embedding.mode", "auto");
        if (!java.util.Set.of("auto", "local", "remote").contains(mode))
            throw new IllegalArgumentException("Embedding mode");
        if (mode.equals("local")) return local();
        String key = get(p, "agent.embedding.key", ""), name = get(p, "agent.embedding.name", "");
        boolean loop = Boolean.parseBoolean(get(p, "agent.embedding.allow-loopback", "false"));
        int window = Integer.parseInt(get(p, "agent.embedding.context-window", "8192"));
        String protocol = get(p, "agent.embedding.protocol", "openai");
        if (url.isBlank() && protocol.equals("ollama") && !name.isBlank()) {
            String chat = get(p, "agent.model.url", "");
            if (!chat.isBlank()) {
                URI u = URI.create(chat);
                if (u.getPath().endsWith("/api/chat")) {
                    url = u.resolve("/api/embed").toString();
                    loop = Boolean.parseBoolean(get(p, "agent.embedding.allow-loopback", get(p, "agent.model.allow-loopback", "false")));
                    key = get(p, "agent.embedding.key", get(p, "agent.model.key", ""));
                }
            }
        }
        if (url.isBlank()) {
            if (mode.equals("remote")) throw new IllegalArgumentException("Remote embedding endpoint is required");
            return local();
        }
        if (name.isBlank()) throw new IllegalArgumentException("Embedding model name required");
        if (protocol.equals("ollama"))
            return new Selection(timed(new OllamaEmbeddingModel(URI.create(url), key, name, loop), p), window, "remote-ollama", true);
        if (!protocol.equals("openai") || key.isBlank())
            throw new IllegalArgumentException("Embedding protocol or credential");
        return new Selection(timed(new OpenAiEmbeddingModel(URI.create(url), key, name, loop), p), window, "remote-openai-compatible", true);
    }

    private static Model timed(Model target, Function<String, String> p) {
        var timeouts = com.exchange.dmr.cn.agent.model.network.ModelTimeouts.from(com.exchange.dmr.cn.agent.api.Json.map("timeouts", com.exchange.dmr.cn.agent.api.Json.obj(com.exchange.dmr.cn.agent.api.Json.parse(get(p, "agent.embedding.timeouts", "{}")))));
        return com.exchange.dmr.cn.agent.model.network.ModelTimeouts.wrap(target, timeouts);
    }

    private static Selection local() {
        return new Selection(new LocalFeatureEmbedding(), 8192, "local-lexical-vector", false);
    }
}
