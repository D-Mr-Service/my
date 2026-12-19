package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.model.configuration.ManifestCipher;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL persistence; credentials sealed with tenant and proxy identity. Single owner JVM manages scheduling.
 */
public final class NetworkStore implements NetworkManager.Store {
    private final ManagedSchema schema;
    private final String scope;
    private final ManifestCipher cipher;

    public NetworkStore(ManagedSchema schema, String scope, String key) {
        this.schema = schema;
        this.scope = scope;
        cipher = key == null || key.isBlank() ? null : new ManifestCipher(key);
    }

    public void saveProxy(ProxySpec p) throws Exception {
        if (cipher == null) throw new IllegalArgumentException("Proxy encryption key unavailable");
        String body = Json.write(cipher.seal(scope + ":proxy", p.id(), p.secretManifest()));
        schema.transaction(c -> {
            try (var s = c.prepareStatement("INSERT INTO agent_runtime.model_proxy(tenant_id,proxy_id,proxy_type,host,port,enabled,credentials) VALUES(?,?,?,?,?,?,CAST(? AS jsonb)) ON CONFLICT(tenant_id,proxy_id) DO UPDATE SET proxy_type=EXCLUDED.proxy_type,host=EXCLUDED.host,port=EXCLUDED.port,enabled=EXCLUDED.enabled,credentials=EXCLUDED.credentials")) {
                s.setString(1, scope);
                s.setString(2, p.id());
                s.setString(3, p.type().name());
                s.setString(4, p.host());
                s.setLong(5, p.port());
                s.setBoolean(6, p.enabled());
                s.setString(7, body);
                s.executeUpdate();
            }
            return null;
        });
    }

    public List<ProxySpec> proxies() throws Exception {
        var rows = schema.transaction(c -> {
            try (var s = c.prepareStatement("SELECT proxy_id,credentials FROM agent_runtime.model_proxy WHERE tenant_id=? ORDER BY proxy_id")) {
                s.setString(1, scope);
                try (var r = s.executeQuery()) {
                    var l = new ArrayList<Map.Entry<String, String>>();
                    while (r.next()) l.add(Map.entry(r.getString(1), r.getString(2)));
                    return l;
                }
            }
        });
        var list = new ArrayList<ProxySpec>();
        for (var row : rows) {
            if (cipher == null) throw new IllegalArgumentException("Proxy encryption key unavailable");
            var p = ProxySpec.from(cipher.open(scope + ":proxy", Json.obj(Json.parse(row.getValue()))));
            if (!p.id().equals(row.getKey())) throw new IllegalArgumentException("Proxy row identity mismatch");
            list.add(p);
        }
        return list;
    }

    public Map<String, Map<String, Object>> health() throws Exception {
        return schema.transaction(c -> {
            try (var s = c.prepareStatement("SELECT health_id,body FROM agent_runtime.model_network_health WHERE tenant_id=? ORDER BY health_id")) {
                s.setString(1, scope);
                try (var r = s.executeQuery()) {
                    var m = new HashMap<String, Map<String, Object>>();
                    while (r.next()) m.put(r.getString(1), Json.obj(Json.parse(r.getString(2))));
                    return m;
                }
            }
        });
    }

    public void saveHealth(String id, Map<String, Object> body) throws Exception {
        saveHealthBatch(Map.of(id, body));
    }

    @Override
    public void saveHealthBatch(Map<String, Map<String, Object>> batch) throws Exception {
        schema.transaction(c -> {
            try (var s = c.prepareStatement("INSERT INTO agent_runtime.model_network_health(tenant_id,health_id,body) VALUES(?,?,CAST(? AS jsonb)) ON CONFLICT(tenant_id,health_id) DO UPDATE SET body=EXCLUDED.body")) {
                for (var e : batch.entrySet()) {
                    s.setString(1, scope);
                    s.setString(2, e.getKey());
                    s.setString(3, Json.write(e.getValue()));
                    if (s.executeUpdate() != 1) throw new IllegalStateException("Health checkpoint write failed");
                }
            }
            return null;
        });
    }
}
