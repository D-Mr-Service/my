package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.model.AnthropicModel;
import com.exchange.dmr.cn.agent.model.OpenAiModel;

import java.util.*;

public final class ModelFactory {
    private final Map<String, ModelProvider> providers = new TreeMap<>();
    private final java.util.concurrent.CopyOnWriteArrayList<com.exchange.dmr.cn.agent.model.tokenizer.TokenizerProvider> tokenizers = new java.util.concurrent.CopyOnWriteArrayList<>();

    public ModelFactory() {
        this(ServiceLoader.load(ModelProvider.class));
    }

    public ModelFactory(Iterable<ModelProvider> extra) {
        for (var p : extra) register(p);
        ServiceLoader.load(com.exchange.dmr.cn.agent.model.tokenizer.TokenizerProvider.class).forEach(this::registerTokenizer);
        com.exchange.dmr.cn.agent.model.tokenizer.LocalTokenizerProcess.configured().ifPresent(this::registerTokenizer);
    }

    public void registerTokenizer(com.exchange.dmr.cn.agent.model.tokenizer.TokenizerProvider tokenizer) {
        tokenizers.add(Objects.requireNonNull(tokenizer));
    }

    public synchronized void register(ModelProvider p) {
        if (p == null || !p.protocol().matches("[a-z][a-z0-9-]{0,60}") || builtins().contains(p.protocol()) || providers.putIfAbsent(p.protocol(), p) != null)
            throw new IllegalArgumentException("Duplicate or invalid model protocol");
    }

    public static Set<String> builtins() {
        return Set.of("openai", "openai-completion", "anthropic", "responses", "gemini", "ollama", "cohere", "json-mapped", "http-template");
    }

    public synchronized Set<String> protocols() {
        var s = new TreeSet<>(builtins());
        s.addAll(providers.keySet());
        return Set.copyOf(s);
    }

    public Model create(ModelConfiguration c) {
        String p = c.protocol().equals("auto") ? detect(c.endpoint().getPath()) : c.protocol();
        var timeouts = com.exchange.dmr.cn.agent.model.network.ModelTimeouts.from(c.mapping());
        var mapping = new LinkedHashMap<>(ModelCapabilities.textOnly(c.mapping()));
        mapping.remove("timeouts");
        mapping.remove("embedding");
        var adapterConfig = new ModelConfiguration(p, c.endpoint(), c.key(), c.name(), c.local(), c.window(), mapping);
        Model target = switch (p) {
            case "openai" -> new OpenAiModel(c.endpoint(), c.key(), c.name(), c.local(), mapping);
            case "anthropic" -> new AnthropicModel(c.endpoint(), c.key(), c.name(), c.local(), mapping);
            case "json-mapped" -> new MappedJsonModel(adapterConfig);
            case "http-template" -> new HttpTemplateModel(adapterConfig, false);
            case "openai-completion", "responses", "gemini", "ollama", "cohere" ->
                    new NativeTextModel(p, adapterConfig);
            default -> {
                ModelProvider a;
                synchronized (this) {
                    a = providers.get(p);
                }
                if (a == null)
                    throw new IllegalArgumentException("Unknown model protocol; install a ModelProvider: " + p);
                yield a.create(adapterConfig);
            }
        };
        var actual = new ModelConfiguration(p, c.endpoint(), c.key(), c.name(), c.local(), c.window(), c.mapping());
        var matches = tokenizers.stream().filter(t -> t.supports(actual)).toList();
        if (matches.size() > 1) throw new IllegalArgumentException("Multiple tokenizers for one model route");
        var tokenizer = matches.isEmpty() ? null : matches.getFirst();
        String fingerprint = com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(com.exchange.dmr.cn.agent.api.Json.write(canonical(mapping)));
        return new Model() {
            public String identity() {
                return (target.identity().isEmpty() ? com.exchange.dmr.cn.agent.model.routing.ModelIdentity.of(p, c.endpoint(), c.name()) : target.identity()) + ":cfg-" + fingerprint;
            }

            public long inputUpperBound(Request r) {
                long base = target.inputUpperBound(r);
                if (tokenizer == null) return base;
                long n = tokenizer.inputUpperBound(actual, r);
                if (n < -1) throw new IllegalArgumentException("Invalid tokenizer estimate");
                return Math.max(n, base);
            }

            public Reply call(Request r) throws Exception {
                com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.info("MODEL_ADAPTER", "protocol=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.label(p) + " modelRef=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.hash(c.name()) + " textOnly=true" + " connectMs=" + timeouts.connectMs() + " readMs=" + timeouts.readMs() + " totalMs=" + timeouts.totalMs());
                return com.exchange.dmr.cn.agent.model.network.ModelTimeouts.with(timeouts, () -> target.call(r));
            }
        };
    }

    private static Object canonical(Object value) {
        if (value instanceof Map<?, ?> m) {
            var sorted = new TreeMap<String, Object>();
            for (var e : m.entrySet()) sorted.put((String) e.getKey(), canonical(e.getValue()));
            return sorted;
        }
        if (value instanceof List<?> l) return l.stream().map(ModelFactory::canonical).toList();
        return value;
    }

    public static String compatibleDefault(String path) {
        try {
            return detect(path);
        } catch (IllegalArgumentException e) {
            return "openai";
        }
    }

    public static String detect(String path) {
        if (path.endsWith("/responses")) return "responses";
        if (path.endsWith(":generateContent")) return "gemini";
        if (path.endsWith("/messages")) return "anthropic";
        if (path.endsWith("/api/chat")) return "ollama";
        if (path.endsWith("/chat/completions")) return "openai";
        throw new IllegalArgumentException("Cannot infer protocol from endpoint; specify protocol");
    }
}
