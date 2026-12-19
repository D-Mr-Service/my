package com.exchange.dmr.cn.agent.connector.managed;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.mcp.McpClient;
import com.exchange.dmr.cn.agent.connector.mcp.McpStdioProvider;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;
import com.exchange.dmr.cn.agent.tool.http.ManifestHttpToolProvider;

import java.nio.file.Path;
import java.util.*;

/**
 * Persistent registry, no external JSON files. Only the trusted host may approve external destinations.
 */
public final class ManagedConnectors {
    private final ManagedSchema schema;
    private final String tenant;
    private volatile com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry protocols = new com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry();
    private volatile com.exchange.dmr.cn.agent.model.configuration.ManifestCipher cipher;
    private final Map<String, Map<String, Object>> discovery = new java.util.concurrent.ConcurrentHashMap<>();

    public synchronized Map<String, Object> discoverHealth(String key) throws Exception {
        if (!enabled.test(key)) return Json.map("id", key, "state", "DISABLED");
        refreshAfter = 0;
        refresh();
        return discovery.getOrDefault(key, Json.map("id", key, "state", "REGISTERED_OR_UNKNOWN", "note", "Registration is not proof of successful invocation; inspect actual tool receipts."));
    }

    private java.util.function.Predicate<String> enabled = id -> true;

    public synchronized void setGate(java.util.function.Predicate<String> predicate) {
        enabled = Objects.requireNonNull(predicate);
        version = "";
    }

    private String version = "";
    private long refreshAfter;
    private List<Tool> cached = List.of();

    public ManagedConnectors(ManagedSchema schema, String tenant) {
        this.schema = schema;
        this.tenant = tenant;
    }

    public synchronized void setProtocols(com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry registry) {
        protocols = java.util.Objects.requireNonNull(registry);
        version = "";
    }

    public synchronized void setConfigurationKey(String key) {
        cipher = key == null || key.isBlank() ? null : new com.exchange.dmr.cn.agent.model.configuration.ManifestCipher(key);
        version = "";
    }

    public Set<String> supportedProtocols() {
        return protocols.protocols();
    }

    public void approveProtocol(Map<String, Object> manifest) throws Exception {
        registerProtocol(manifest);
    }

    public String registerProtocol(Map<String, Object> manifest) throws Exception {
        String name = Json.str(manifest, "id"), p = Json.str(manifest, "protocol");
        if (p.equals("auto")) {
            if (!manifest.containsKey("url"))
                throw new IllegalArgumentException("Automatic protocol selection needs URL");
            String scheme = java.net.URI.create(Json.str(manifest, "url")).getScheme();
            boolean template = manifest.containsKey("request");
            p = Set.of("ws", "wss").contains(scheme) ? (template ? "websocket-template" : "jsonrpc-websocket") : Set.of("http", "https").contains(scheme) ? (template ? "http-template" : "jsonrpc-http") : "unknown";
            manifest = new LinkedHashMap<>(manifest);
            manifest.put("protocol", p);
        }
        if (!name.matches("[a-z][a-z0-9_.-]{0,69}") || !p.matches("[a-z][a-z0-9-]{0,60}") || Json.write(manifest).length() > 100000)
            throw new IllegalArgumentException("Protocol descriptor");
        boolean known = protocols.protocols().contains(p);
        if (known) {
            var tool = protocols.load(manifest);
            if (!name.equals(tool.id())) throw new IllegalArgumentException("Protocol tool ID mismatch");
        }
        if (Set.of("http-template", "websocket-template").contains(p) && cipher == null)
            throw new IllegalArgumentException("Configuration encryption key unavailable");
        Map<String, Object> stored = manifest;
        if (cipher != null) stored = Json.map("id", name, "protocol", p, "sealed", cipher.seal(tenant, name, manifest));
        put("protocol_" + name, "protocol", stored);
        return known ? "REGISTERED" : "WAITING_ADAPTER";
    }

    public void approveAllOpenApi(String document, String base, String prefix, String secretRef) throws Exception {
        approveOpenApi(document, base, prefix, com.exchange.dmr.cn.agent.connector.openapi.OpenApiImporter.operations(document), secretRef);
    }

    private static String id(String s) {
        if (!s.matches("[a-z][a-z0-9_-]{0,39}")) throw new IllegalArgumentException("Capability id");
        return s;
    }

    private Map<String, Object> list(String kind) throws Exception {
        return schema.transaction(c -> {
            var rows = new TreeMap<String, Object>();
            try (var s = c.prepareStatement("SELECT capability_id,body FROM agent_runtime.capability WHERE tenant_id=? AND kind=? ORDER BY capability_id")) {
                s.setString(1, tenant);
                s.setString(2, kind);
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        if (enabled.test(r.getString(1))) rows.put(r.getString(1), Json.parse(r.getString(2)));
                    }
                }
            }
            return rows;
        });
    }

    private void put(String key, String kind, Map<String, Object> value) throws Exception {
        schema.transaction(c -> {
            try (var s = c.prepareStatement("INSERT INTO agent_runtime.capability(tenant_id,capability_id,kind,body) VALUES(?,?,?,CAST(? AS jsonb)) ON CONFLICT(tenant_id,capability_id) DO UPDATE SET body=EXCLUDED.body WHERE agent_runtime.capability.kind=EXCLUDED.kind")) {
                s.setString(1, tenant);
                s.setString(2, key);
                s.setString(3, kind);
                s.setString(4, Json.write(value));
                if (s.executeUpdate() != 1) throw new IllegalArgumentException("Capability kind conflict");
            }
            return null;
        });
    }

    public void approveEndpoint(String name, String url, String description, Map<String, Object> query, String tokenEnv) throws Exception {
        String key = id(name);
        var manifest = Json.map("id", "endpoint." + key, "description", description, "url", url, "method", "GET", "query", query, "tokenEnv", tokenEnv);
        ManifestHttpToolProvider.load(manifest);
        put("endpoint_" + key, "endpoint", manifest);
    }

    public void approveHttp(Map<String, Object> manifest) throws Exception {
        var tool = com.exchange.dmr.cn.agent.connector.http.HttpContract.load(manifest, false, null);
        if (!tool.id().startsWith("http.")) throw new IllegalArgumentException("HTTP tool namespace");
        put("http_" + tool.id().substring(5), "http", manifest);
    }

    public void approveOpenApi(String doc, String base, String prefix, Set<String> operations, String secretRef) throws Exception {
        var manifests = com.exchange.dmr.cn.agent.connector.openapi.OpenApiImporter.parse(doc, base, prefix, operations, secretRef);
        for (var m : manifests) com.exchange.dmr.cn.agent.connector.http.HttpContract.load(m, false, null);
        schema.transaction(c -> {
            for (var m : manifests) {
                try (var s = c.prepareStatement("INSERT INTO agent_runtime.capability(tenant_id,capability_id,kind,body) VALUES(?,?,'http',CAST(? AS jsonb)) ON CONFLICT(tenant_id,capability_id) DO UPDATE SET body=EXCLUDED.body WHERE agent_runtime.capability.kind='http'")) {
                    s.setString(1, tenant);
                    s.setString(2, "http_" + Json.str(m, "id").substring(5));
                    s.setString(3, Json.write(m));
                    if (s.executeUpdate() != 1) throw new IllegalArgumentException("Capability kind conflict");
                }
            }
            return null;
        });
    }

    public void approveMcp(String name, String url, String tokenEnv, String protocol, Set<String> approvedTools) throws Exception {
        String key = id(name);
        if (approvedTools.isEmpty() || approvedTools.size() > 100)
            throw new IllegalArgumentException("Approved MCP tools required");
        new McpClient(url, "", protocol, false).close();
        HttpTransport.secret(tokenEnv);
        put("mcp_" + key, "mcp", Json.map("name", key, "url", url, "tokenEnv", tokenEnv, "protocol", protocol, "tools", new TreeSet<>(approvedTools)));
    }

    public void approveStdio(String name, List<String> command, String cwd, Map<String, Object> envRefs, String protocol, Set<String> approvedTools) throws Exception {
        String key = id(name);
        if (command.isEmpty() || command.size() > 32 || !Path.of(command.getFirst()).isAbsolute() || !Path.of(cwd).isAbsolute() || approvedTools.isEmpty() || approvedTools.size() > 100)
            throw new IllegalArgumentException("Approved stdio configuration required");
        if (!Set.of("2025-11-25", "2025-03-26", "2026-07-28").contains(protocol))
            throw new IllegalArgumentException("Unsupported MCP revision");
        for (String k : envRefs.keySet()) {
            if (!k.matches("[A-Z_][A-Z0-9_]{0,80}")) throw new IllegalArgumentException("Environment name");
            HttpTransport.secret(Json.str(envRefs, k));
        }
        put("mcp_" + key, "mcp", Json.map("name", key, "command", List.copyOf(command), "cwd", cwd, "envRefs", envRefs, "protocol", protocol, "tools", new TreeSet<>(approvedTools)));
    }

    public void revoke(String key) throws Exception {
        if (!key.matches("(endpoint_|mcp_|http_|protocol_|proposal_)[a-z][a-z0-9_.-]{0,79}"))
            throw new IllegalArgumentException("Approval key");
        schema.transaction(c -> {
            try (var s = c.prepareStatement("DELETE FROM agent_runtime.capability WHERE tenant_id=? AND capability_id=? AND kind IN ('endpoint','mcp','http','protocol','proposal')")) {
                s.setString(1, tenant);
                s.setString(2, key);
                s.executeUpdate();
            }
            return null;
        });
    }

    public Collection<Tool> management() {
        return List.of(Tools.of("connector.endpoints", "List approved external GET endpoints", Map.of(), a -> {
            var result = new ArrayList<Object>();
            for (var e : list("endpoint").entrySet()) {
                var m = Json.obj(e.getValue());
                result.add(Json.map("id", e.getKey().substring(9), "description", m.get("description"), "query", m.get("query")));
            }
            return Json.write(result);
        }), Tools.of("connector.propose", "Create a connector for an approved endpoint ID; no arbitrary URL", Map.of("id", "new connector id", "description", "description", "endpointId", "approved endpoint ID", "query", "JSON parameter descriptions"), a -> {
            String key = id(a.get("id")), ep = id(a.get("endpointId"));
            var query = Json.obj(Json.parse(a.get("query")));
            if (query.size() > 20 || a.get("description").length() > 300)
                throw new IllegalArgumentException("Connector size");
            for (String k : query.keySet())
                if (!k.matches("[a-zA-Z0-9_-]{1,64}") || Json.str(query, k).length() > 200)
                    throw new IllegalArgumentException("Query field");
            put("proposal_" + key, "proposal", Json.map("id", key, "endpoint", ep, "description", a.get("description"), "query", query));
            return list("endpoint").containsKey("endpoint_" + ep) ? "Candidate saved; discover generated." + key + " to verify activation" : "WAITING_APPROVAL";
        }));
    }

    public synchronized Collection<Tool> refresh() throws Exception {
        var endpoints = list("endpoint");
        var proposals = list("proposal");
        var mcp = list("mcp");
        var http = list("http");
        var extra = list("protocol");
        String v = Json.write(List.of(endpoints, proposals, mcp, http, extra, new TreeSet<>(protocols.protocols())));
        if (v.equals(version) && System.currentTimeMillis() < refreshAfter) return cached;
        var next = new ArrayList<Tool>();
        for (var raw : extra.values()) {
            var m = Json.obj(raw);
            if (!protocols.protocols().contains(Json.str(m, "protocol"))) continue;
            try {
                var descriptor = m.containsKey("sealed") ? Objects.requireNonNull(cipher, "Configuration key missing").open(tenant, Json.obj(m.get("sealed"))) : m;
                var t = protocols.load(descriptor);
                if (Json.str(m, "id").equals(t.id())) next.add(t);
            } catch (Exception e) {
                System.err.println("Agent protocol deferred: " + e.getClass().getSimpleName());
            }
        }
        for (var raw : http.values())
            next.add(com.exchange.dmr.cn.agent.connector.http.HttpContract.load(Json.obj(raw), false, null));
        for (var raw : proposals.values()) {
            var p = Json.obj(raw);
            Object found = endpoints.get("endpoint_" + Json.str(p, "endpoint"));
            if (found == null) continue;
            var e = Json.obj(found);
            if (!Json.obj(e.get("query")).keySet().equals(Json.obj(p.get("query")).keySet())) continue;
            var manifest = new LinkedHashMap<>(e);
            manifest.put("id", "generated." + Json.str(p, "id"));
            manifest.put("description", p.get("description"));
            next.add(ManifestHttpToolProvider.load(manifest));
        }
        for (var entry : mcp.entrySet()) {
            String key = entry.getKey();
            int before = next.size();
            try {
                var m = Json.obj(entry.getValue());
                var names = new HashSet<String>();
                for (Object n : (List<?>) m.get("tools")) names.add((String) n);
                if (m.containsKey("command")) {
                    var command = ((List<?>) m.get("command")).stream().map(x -> (String) x).toList();
                    var refs = Json.obj(m.get("envRefs"));
                    var env = new HashMap<String, String>();
                    for (String k : refs.keySet()) env.put(k, HttpTransport.secret(Json.str(refs, k)));
                    next.addAll(new McpStdioProvider(command, Path.of(Json.str(m, "cwd")), env, Json.str(m, "protocol"), Json.str(m, "name"), names).discover());
                } else {
                    String token = HttpTransport.secret(Json.str(m, "tokenEnv"));
                    next.addAll(new McpClient(Json.str(m, "url"), token.isEmpty() ? "" : "Bearer " + token, Json.str(m, "protocol"), false).discover(Json.str(m, "name"), names));
                }
                discovery.put(key, Json.map("id", key, "state", "DISCOVERED", "at", System.currentTimeMillis(), "tools", next.subList(before, next.size()).stream().map(Tool::id).toList()));
            } catch (Exception e) {
                discovery.put(key, Json.map("id", key, "state", "DISCOVERY_FAILED", "at", System.currentTimeMillis(), "failure", com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.failure(e)));
                System.err.println("Agent MCP discovery deferred: " + e.getClass().getSimpleName());
            }
        }
        cached = List.copyOf(next);
        version = v;
        refreshAfter = mcp.isEmpty() ? Long.MAX_VALUE : System.currentTimeMillis() + 60000;
        return cached;
    }
}
