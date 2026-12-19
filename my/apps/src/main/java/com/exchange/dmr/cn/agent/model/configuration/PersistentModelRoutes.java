package com.exchange.dmr.cn.agent.model.configuration;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.model.network.*;
import com.exchange.dmr.cn.agent.model.protocol.ModelCapabilities;
import com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration;
import com.exchange.dmr.cn.agent.model.protocol.ModelFactory;
import com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.net.URI;
import java.util.*;
import java.util.function.Function;

/**
 * Only model endpoint metadata and secret references are persisted. No plaintext API keys in task records.
 */
public final class PersistentModelRoutes {
    private final ManagedSchema schema;
    private final String scope;
    private final ModelFactory factory;
    private final ModelRouteRegistry routes;
    private final Function<String, String> secrets;
    private final ManifestCipher cipher;
    private final NetworkManager network;

    public NetworkManager network() {
        return network;
    }

    public PersistentModelRoutes(ManagedSchema schema, String scope, ModelFactory factory, ModelRouteRegistry routes, Function<String, String> secrets) {
        this.schema = schema;
        this.scope = scope;
        this.factory = factory;
        this.routes = routes;
        this.secrets = secrets;
        String k = secrets.apply("agent.model.config-key");
        this.cipher = k == null || k.isBlank() ? null : new ManifestCipher(k);
        this.network = new NetworkManager(new NetworkStore(schema, scope, k));
    }

    private static String id(String s) {
        if (!s.matches("[a-z][a-z0-9_-]{0,59}") || Set.of("default", "embedding-default").contains(s))
            throw new IllegalArgumentException("Route ID (default and embedding-default are reserved)");
        return s;
    }

    private static Map<String, Object> normalize(Map<String, Object> m) {
        var a = new LinkedHashMap<>(m);
        if (a.containsKey("request") || a.containsKey("response")) {
            if (a.containsKey("mapping")) throw new IllegalArgumentException("Duplicate mapping");
            a.put("mapping", Json.map("request", a.remove("request"), "response", a.remove("response")));
            a.putIfAbsent("protocol", "http-template");
        }
        a.putIfAbsent("protocol", "auto");
        a.putIfAbsent("keyRef", "");
        a.putIfAbsent("apiKey", "");
        a.putIfAbsent("mapping", Map.of());
        a.put("mapping", ModelCapabilities.textOnly(Json.obj(a.get("mapping"))));
        a.putIfAbsent("priority", 100L);
        a.putIfAbsent("allowLoopback", false);
        return a;
    }

    private ModelRouteRegistry.Route route(Map<String, Object> source) throws Exception {
        var m = normalize(source);
        var required = Set.of("id", "protocol", "url", "keyRef", "apiKey", "name", "window", "output", "priority", "allowLoopback", "mapping");
        var allowed = new HashSet<>(required);
        allowed.addAll(NetworkPolicy.FIELDS);
        allowed.add("httpApproval");
        if (!m.keySet().containsAll(required) || !allowed.containsAll(m.keySet()))
            throw new IllegalArgumentException("Route manifest fields");
        String ref = Json.str(m, "keyRef"), key = Json.str(m, "apiKey");
        if (!ref.isBlank()) {
            if (!key.isBlank() || !(ref.equals("agent.model.key") || ref.matches("AGENT_MODEL_[A-Z0-9_]{1,80}")))
                throw new IllegalArgumentException("Invalid model key reference");
            key = Objects.requireNonNullElse(secrets.apply(ref), "");
            if (key.isBlank()) throw new IllegalArgumentException("Configured model key missing");
        }
        int w = Math.toIntExact(Json.num(m, "window")), o = Math.toIntExact(Json.num(m, "output")), p = Math.toIntExact(Json.num(m, "priority"));
        if (!(m.get("allowLoopback") instanceof Boolean loop)) throw new IllegalArgumentException("Loopback flag");
        var cfg = new ModelConfiguration(Json.str(m, "protocol"), URI.create(Json.str(m, "url")), key, Json.str(m, "name"), loop, w, Json.obj(m.get("mapping")));
        String rid = id(Json.str(m, "id"));
        var policy = NetworkPolicy.from(m);
        network.validate(policy);
        String proto = cfg.protocol().equals("auto") ? ModelFactory.detect(cfg.endpoint().getPath()) : cfg.protocol();
        if (!policy.proxyIds().isEmpty() && !ModelFactory.builtins().contains(proto))
            throw new IllegalArgumentException("External model provider proxy support not verified");
        return new ModelRouteRegistry.Route(rid, network.wrap(rid, com.exchange.dmr.cn.agent.connector.transport.HttpTransport.forModel(cfg.endpoint().toString(), (String) m.getOrDefault("httpApproval", ""), () -> factory.create(cfg)), policy), w, o, p, Set.of("text"));
    }

    private Map<String, Object> encoded(Map<String, Object> manifest) throws Exception {
        var m = normalize(manifest);
        if (cipher != null) return cipher.seal(scope, Json.str(m, "id"), m);
        if (!Json.str(m, "apiKey").isBlank() || !Json.obj(m.get("mapping")).isEmpty() || java.net.URI.create(Json.str(m, "url")).getRawQuery() != null)
            throw new IllegalArgumentException("Configuration encryption key unavailable");
        return m;
    }

    private Map<String, Object> decoded(Map<String, Object> manifest) throws Exception {
        if (!manifest.containsKey("format")) return manifest;
        if (cipher == null) throw new IllegalArgumentException("Configuration encryption key unavailable");
        return cipher.open(scope, manifest);
    }

    public synchronized void register(Map<String, Object> manifest) throws Exception {
        var r = route(manifest);
        var stored = encoded(manifest);
        schema.transaction(c -> {
            try (var s = c.prepareStatement("INSERT INTO agent_runtime.capability(tenant_id,capability_id,kind,body) VALUES(?,?,'model',CAST(? AS jsonb)) ON CONFLICT(tenant_id,capability_id) DO UPDATE SET body=EXCLUDED.body WHERE agent_runtime.capability.kind='model'")) {
                s.setString(1, scope);
                s.setString(2, "model_" + r.id());
                s.setString(3, Json.write(stored));
                if (s.executeUpdate() != 1) throw new IllegalArgumentException("Model route conflict");
            }
            return null;
        });
        network.activate(r.id(), r.model(), NetworkPolicy.from(manifest));
        routes.replace(r);
    }

    public synchronized void setEnabled(String id, boolean enabled) throws Exception {
        if (id.equals("default")) {
            network.enabled("model", id, enabled);
            return;
        }
        var m = new LinkedHashMap<>(find(id));
        m.put("enabled", enabled);
        register(m);
    }

    public synchronized void remove(String id) throws Exception {
        id(id);
        int removed = schema.transaction(c -> {
            try (var s = c.prepareStatement("DELETE FROM agent_runtime.capability WHERE tenant_id=? AND capability_id=? AND kind='model'")) {
                s.setString(1, scope);
                s.setString(2, "model_" + id);
                return s.executeUpdate();
            }
        });
        if (removed == 1) {
            network.removeRoute(id);
            routes.remove(id);
        }
    }

    public synchronized void restore() throws Exception {
        network.restore();
        // Include legacy YML/default route in health accounting; its configuration remains read-only.
        for (var legacy : routes.all())
            if (!(legacy.model() instanceof NetworkManager.Metrics)) {
                var p = NetworkPolicy.from(Map.of());
                var model = network.wrap(legacy.id(), legacy.model(), p);
                network.activate(legacy.id(), model, p);
                routes.replace(new ModelRouteRegistry.Route(legacy.id(), model, legacy.contextWindow(), legacy.maxOutput(), legacy.priority(), legacy.capabilities()));
            }
        String after = "";
        while (true) {
            String cursor = after;
            var page = schema.transaction(c -> {
                try (var s = c.prepareStatement("SELECT capability_id,body FROM agent_runtime.capability WHERE tenant_id=? AND kind='model' AND capability_id>? ORDER BY capability_id LIMIT 200")) {
                    s.setString(1, scope);
                    s.setString(2, cursor);
                    try (var r = s.executeQuery()) {
                        var a = new ArrayList<Map.Entry<String, Map<String, Object>>>();
                        while (r.next()) a.add(Map.entry(r.getString(1), Json.obj(Json.parse(r.getString(2)))));
                        return a;
                    }
                }
            });
            for (var item : page) {
                after = item.getKey();
                try {
                    var body = decoded(item.getValue());
                    var r = route(body);
                    if (!item.getKey().equals("model_" + r.id()))
                        throw new IllegalArgumentException("Route identity mismatch");
                    network.activate(r.id(), r.model(), NetworkPolicy.from(body));
                    routes.replace(r);
                } catch (Exception e) {
                    System.err.println("Agent model configuration deferred: " + e.getClass().getSimpleName());
                }
            }
            if (page.size() < 200) break;
        }
    }

    private Map<String, Object> find(String id) throws Exception {
        id(id);
        return schema.transaction(c -> {
            try (var p = c.prepareStatement("SELECT body FROM agent_runtime.capability WHERE tenant_id=? AND capability_id=? AND kind='model'")) {
                p.setString(1, scope);
                p.setString(2, "model_" + id);
                try (var rs = p.executeQuery()) {
                    if (!rs.next()) throw new IllegalArgumentException("Model not found");
                    var m = normalize(decoded(Json.obj(Json.parse(rs.getString(1)))));
                    if (!id.equals(m.get("id"))) throw new IllegalArgumentException("Model identity mismatch");
                    return m;
                }
            }
        });
    }

    /**
     * Only explicit owner-declared embedding endpoints are eligible for automatic selection.
     */
    public Map<String, Object> automaticEmbedding(String id) throws Exception {
        var m = find(id);
        var mapping = Json.obj(m.get("mapping"));
        if (!mapping.containsKey("embedding")) return Map.of("mode", "local");
        var e = Json.obj(mapping.get("embedding"));
        if (!Set.of("protocol", "url", "name", "window", "allowLoopback", "reuseRouteKey", "timeouts").containsAll(e.keySet()))
            throw new IllegalArgumentException("Embedding mapping fields");
        String protocol = Json.str(e, "protocol");
        if (!Set.of("openai", "ollama").contains(protocol)) throw new IllegalArgumentException("Embedding protocol");
        String url = Json.str(e, "url"), name = Json.str(e, "name");
        boolean loop = Boolean.TRUE.equals(e.get("allowLoopback"));
        var target = com.exchange.dmr.cn.agent.connector.transport.HttpTransport.endpoint(url, loop);
        var chat = URI.create(Json.str(m, "url"));
        boolean reuse = Boolean.TRUE.equals(e.get("reuseRouteKey"));
        String key = "";
        if (reuse) {
            if (!Objects.equals(chat.getScheme(), target.getScheme()) || !chat.getHost().equalsIgnoreCase(target.getHost()) || effectivePort(chat) != effectivePort(target))
                throw new IllegalArgumentException("Embedding credential reuse requires same origin");
            key = Json.str(m, "apiKey");
            String ref = Json.str(m, "keyRef");
            if (key.isBlank() && !ref.isBlank()) key = Objects.requireNonNullElse(secrets.apply(ref), "");
        }
        if (name.isBlank() || protocol.equals("openai") && key.isBlank())
            throw new IllegalArgumentException("Explicit embedding model and credential required");
        var result = Json.map("mode", protocol, "url", url, "name", name, "apiKey", key, "window", e.containsKey("window") ? Json.num(e, "window") : 8192L, "allowLoopback", loop);
        if (e.containsKey("timeouts")) {
            ModelTimeouts.from(e);
            result.put("timeouts", e.get("timeouts"));
        }
        for (String field : NetworkPolicy.FIELDS) if (m.containsKey(field)) result.put(field, m.get(field));
        return result;
    }

    private static int effectivePort(URI uri) {
        return uri.getPort() != -1 ? uri.getPort() : "https".equals(uri.getScheme()) ? 443 : 80;
    }

    public synchronized Map<String, Object> exportBundle(String password) throws Exception {
        if (password.length() < 12 || password.length() > 256) throw new IllegalArgumentException("Backup passphrase");
        var items = new ArrayList<Object>();
        for (var r : routes.all()) if (!r.id().equals("default")) items.add(find(r.id()));
        return new ManifestCipher(password).seal("private-agent-backup", "routes-v35", Json.map("id", "routes-v35", "models", items, "proxies", network.backupProxies()));
    }

    public synchronized Map<String, Object> importBundle(String password, Map<String, Object> envelope, boolean apply) throws Exception {
        if (password.length() < 12 || password.length() > 256 || !"routes-v35".equals(envelope.get("id")))
            throw new IllegalArgumentException("Backup");
        var doc = new ManifestCipher(password).open("private-agent-backup", envelope);
        var proxyIds = new TreeSet<String>();
        for (var p : network.backupProxies()) proxyIds.add(Json.str(p, "id"));
        var routeIds = new TreeSet<String>();
        for (var r : routes.all()) routeIds.add(r.id());
        var imported = new ArrayList<String>();
        var skipped = new ArrayList<String>();
        var failed = new ArrayList<String>();
        var conflict = new HashSet<String>();
        for (Object item : (List<?>) doc.get("proxies")) {
            var m = Json.obj(item);
            String id = ProxySpec.from(m).id();
            if (!proxyIds.add(id)) {
                skipped.add("proxy:" + id);
                conflict.add(id);
                continue;
            }
            try {
                if (apply) network.putProxy(m);
                imported.add("proxy:" + id);
            } catch (Exception error) {
                failed.add("proxy:" + id);
                conflict.add(id);
            }
        }
        for (Object item : (List<?>) doc.get("models")) {
            var m = Json.obj(item);
            String id = id(Json.str(m, "id"));
            if (!routeIds.add(id) || !Json.str(m, "url").startsWith("https://") || !Collections.disjoint(NetworkPolicy.from(m).proxyIds(), conflict)) {
                skipped.add("model:" + id);
                continue;
            }
            m.remove("httpApproval");
            m.put("allowLoopback", false);
            m.put("enabled", false);
            try {
                if (apply) register(m);
                imported.add("model:" + id);
            } catch (Exception error) {
                failed.add("model:" + id);
            }
        }
        return Json.map("applied", apply, "items", imported, "skipped", skipped, "failed", failed);
    }

    public Map<String, Object> checkProxy(String proxy, String route) throws Exception {
        var m = find(route);
        var target = URI.create(Json.str(m, "url"));
        if (!Set.of("https", "http").contains(target.getScheme()) || target.getHost() == null)
            throw new IllegalArgumentException();
        return network.probe(proxy, target);
    }

    public String configuration(String id) {
        try {
            return Json.write(find(id));
        } catch (Exception e) {
            throw new IllegalArgumentException("Saved model configuration unavailable");
        }
    }

    public String detail(String id) throws Exception {
        var m = find(id);
        var uri = URI.create(Json.str(m, "url"));
        return Json.write(Json.map("id", id, "protocol", m.get("protocol"), "name", m.get("name"), "endpointHost", uri.getHost(), "window", m.get("window"), "output", m.get("output"), "priority", m.get("priority"), "configuredCredential", !Json.str(m, "apiKey").isBlank() || !Json.str(m, "keyRef").isBlank(), "customMapping", !Json.obj(m.get("mapping")).isEmpty(), "modelCapabilities", capabilityDetail(Json.obj(m.get("mapping"))), "network", NetworkPolicy.from(m).publicManifest(), "health", network.view("model:" + id)));
    }

    private static Map<String, Object> capabilityDetail(Map<String, Object> mapping) {
        var t = ModelTimeouts.from(mapping);
        var d = Json.map("source", "OWNER_DECLARED_NOT_PROBED", "timeouts", Json.map("connectMs", t.connectMs(), "readMs", t.readMs(), "totalMs", t.totalMs()));
        for (String k : List.of("thinking"))
            d.put(k, mapping.getOrDefault(k, k.equals("thinking") ? "UNSPECIFIED" : false));
        return d;
    }

    public String catalog() {
        return Json.write(routes.all().stream().map(r -> Json.map("id", r.id(), "identity", r.pinned().identity(), "window", r.contextWindow(), "output", r.maxOutput(), "priority", r.priority(), "capabilities", new TreeSet<>(r.capabilities()), "health", network.view("model:" + r.id()))).toList());
    }
}
