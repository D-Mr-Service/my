package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.model.configuration.ManifestCipher;
import com.exchange.dmr.cn.agent.model.network.ModelTimeouts;
import com.exchange.dmr.cn.agent.model.network.NetworkManager;
import com.exchange.dmr.cn.agent.model.network.NetworkPolicy;
import com.exchange.dmr.cn.agent.model.network.NetworkStore;
import com.exchange.dmr.cn.agent.model.protocol.HttpTemplateModel;
import com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Optional owner-defined embedding route in the existing capability table. No manual SQL/YAML.
 */
public final class PersistentEmbeddingSettings {
    private final ManagedSchema schema;
    private final String scope;
    private final ManifestCipher cipher;
    private final Supplier<EmbeddingConfiguration.Selection> automatic;
    private final Consumer<EmbeddingConfiguration.Selection> activate;
    private final NetworkManager network;
    private volatile EmbeddingConfiguration.Selection active;
    private volatile boolean degraded;

    public PersistentEmbeddingSettings(ManagedSchema schema, String scope, String secret, Supplier<EmbeddingConfiguration.Selection> automatic, Consumer<EmbeddingConfiguration.Selection> activate) {
        this(schema, scope, secret, automatic, activate, new NetworkManager(new NetworkStore(schema, scope, secret)));
    }

    public PersistentEmbeddingSettings(ManagedSchema schema, String scope, String secret, Supplier<EmbeddingConfiguration.Selection> automatic, Consumer<EmbeddingConfiguration.Selection> activate, NetworkManager network) {
        this.network = network;
        this.schema = schema;
        this.scope = scope;
        this.cipher = secret == null || secret.isBlank() ? null : new ManifestCipher(secret);
        this.automatic = automatic;
        this.activate = activate;
    }

    public static EmbeddingConfiguration.Selection build(Map<String, Object> m) {
        String mode = Json.str(m, "mode");
        if (mode.equals("local")) {
            if (m.size() != 1) throw new IllegalArgumentException("Local mode has no API fields");
            return new EmbeddingConfiguration.Selection(new LocalFeatureEmbedding(), 8192, "local-lexical-vector", false);
        }
        if (!Set.of("openai", "ollama", "http-template").contains(mode) || !Set.of("mode", "url", "name", "apiKey", "window", "allowLoopback", "request", "response", "timeouts").containsAll(m.keySet()))
            throw new IllegalArgumentException("Embedding descriptor");
        String url = Json.str(m, "url"), name = Json.str(m, "name"), key = m.containsKey("apiKey") ? Json.str(m, "apiKey") : "";
        int w = m.containsKey("window") ? Math.toIntExact(Json.num(m, "window")) : 8192;
        if (w < 4096 || w > 2_000_000) throw new IllegalArgumentException("Embedding window");
        boolean local = Boolean.TRUE.equals(m.get("allowLoopback"));
        var uri = URI.create(url);
        Model model = switch (mode) {
            case "openai" -> new OpenAiEmbeddingModel(uri, key, name, local);
            case "ollama" -> new OllamaEmbeddingModel(uri, key, name, local);
            default ->
                    new HttpTemplateModel(new ModelConfiguration("http-template", uri, key, name, local, w, Json.map("request", m.get("request"), "response", m.get("response"))), true);
        };
        return new EmbeddingConfiguration.Selection(ModelTimeouts.wrap(model, ModelTimeouts.from(m)), w, "remote-" + mode, true);
    }

    private EmbeddingConfiguration.Selection managed(Map<String, Object> manifest) throws Exception {
        var clean = new LinkedHashMap<>(manifest);
        for (String key : NetworkPolicy.FIELDS) clean.remove(key);
        var s = build(clean);
        var p = NetworkPolicy.from(manifest);
        if (!s.remote()) {
            if (manifest.keySet().stream().anyMatch(NetworkPolicy.FIELDS::contains))
                throw new IllegalArgumentException("Local embedding has no network policy");
            return s;
        }
        network.validate(p);
        var model = network.wrap("embedding-default", s.model(), p);
        return new EmbeddingConfiguration.Selection(model, s.window(), s.mode(), true);
    }

    private EmbeddingConfiguration.Selection automaticManaged() throws Exception {
        var s = automatic.get();
        if (!s.remote()) return s;
        var p = NetworkPolicy.from(Map.of());
        network.validate(p);
        return new EmbeddingConfiguration.Selection(network.wrap("embedding-default", s.model(), p), s.window(), s.mode(), true);
    }

    private void use(EmbeddingConfiguration.Selection s) {
        if (s.model() instanceof NetworkManager.Metrics) {
            network.activate("embedding-default", s.model(), NetworkPolicy.from(Map.of()));
        } else network.removeRoute("embedding-default");
        activate.accept(s);
        active = s;
        degraded = false;
    }

    public synchronized void restore() throws Exception {
        var rows = schema.transaction(c -> {
            try (var p = c.prepareStatement("SELECT body FROM agent_runtime.capability WHERE tenant_id=? AND kind=? ORDER BY capability_id LIMIT 2")) {
                p.setString(1, scope);
                p.setString(2, "embedding");
                try (var r = p.executeQuery()) {
                    var l = new ArrayList<Map<String, Object>>();
                    while (r.next()) l.add(Json.obj(Json.parse(r.getString(1))));
                    return l;
                }
            }
        });
        try {
            if (rows.isEmpty()) {
                use(automaticManaged());
                return;
            }
            if (rows.size() != 1) throw new IllegalStateException("Embedding settings conflict");
            var m = rows.getFirst();
            if (m.containsKey("format")) {
                if (cipher == null) throw new IllegalStateException("Embedding config encryption key unavailable");
                m = cipher.open(scope, m);
            }
            m = new LinkedHashMap<>(m);
            m.remove("id");
            use(managed(m));
        } catch (Exception badConfig) {
            use(build(Map.of("mode", "local")));
            degraded = true;
            System.err.println("Agent embedding configuration deferred: " + badConfig.getClass().getSimpleName());
        }
    }

    public synchronized String configure(Map<String, Object> manifest) throws Exception {
        var selection = managed(manifest);
        var body = new LinkedHashMap<>(manifest);
        body.put("id", "embedding_default");
        if (selection.remote() && cipher == null)
            throw new IllegalArgumentException("Embedding encryption key unavailable");
        Map<String, Object> stored = cipher == null ? body : cipher.seal(scope, "embedding_default", body);
        schema.transaction(c -> {
            try (var p = c.prepareStatement("INSERT INTO agent_runtime.capability(tenant_id,capability_id,kind,body) VALUES(?,?,?,CAST(? AS jsonb)) ON CONFLICT(tenant_id,capability_id) DO UPDATE SET body=EXCLUDED.body WHERE agent_runtime.capability.kind=EXCLUDED.kind")) {
                p.setString(1, scope);
                p.setString(2, "embedding_default");
                p.setString(3, "embedding");
                p.setString(4, Json.write(stored));
                if (p.executeUpdate() != 1) throw new IllegalArgumentException("Embedding settings conflict");
            }
            return null;
        });
        use(selection);
        return status();
    }

    public synchronized String reset() throws Exception {
        var selection = automaticManaged();
        schema.transaction(c -> {
            try (var p = c.prepareStatement("DELETE FROM agent_runtime.capability WHERE tenant_id=? AND capability_id=? AND kind='embedding'")) {
                p.setString(1, scope);
                p.setString(2, "embedding_default");
                p.executeUpdate();
            }
            return null;
        });
        use(selection);
        return status();
    }

    public String status() {
        var s = active;
        if (s == null) return Json.write(Json.map("mode", "UNAVAILABLE"));
        return Json.write(Json.map("mode", s.mode(), "degraded", degraded, "remote", s.remote(), "window", s.window(), "identity", s.model().identity(), "health", network.view("model:embedding-default")));
    }
}
