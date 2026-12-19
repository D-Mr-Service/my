package com.exchange.dmr.cn.agent.tool.elasticsearch;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.net.URI;
import java.util.*;

import static com.exchange.dmr.cn.agent.tool.api.ResourceArguments.*;

public final class ElasticsearchTools {
    private final URI base;
    private final Map<String, String> headers;
    private final String index;
    private final boolean managed;
    private final HttpTransport http = new HttpTransport();

    public ElasticsearchTools(String endpoint, String index, String auth, boolean local) {
        this(HttpTransport.endpoint(endpoint, local), index, auth, false);
    }

    /**
     * Explicit host configuration, never sourced from model output.
     */
    public static ElasticsearchTools managed(String endpoint, String index, String auth) {
        URI uri = URI.create(endpoint);
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null || !Set.of("http", "https").contains(uri.getScheme()))
            throw new IllegalArgumentException("Invalid configured ES URI");
        return new ElasticsearchTools(uri, index, auth, true);
    }

    private ElasticsearchTools(URI uri, String index, String auth, boolean managed) {
        base = uri;
        this.managed = managed;
        if (base.getRawQuery() != null || !index.matches("[a-z0-9][a-z0-9_-]{0,100}"))
            throw new IllegalArgumentException("Exact index required");
        this.index = index;
        headers = HttpTransport.headers(auth);
    }

    private String send(String path, String method, Object body) throws Exception {
        return http.send(URI.create(base.toString().replaceFirst("/+$", "") + "/" + index + path), method, headers, body == null ? null : Json.write(body), 200000).body();
    }

    private void ensureIndex() throws Exception {
        if (!managed) return;
        try {
            send("", "HEAD", null);
        } catch (HttpTransport.StatusException e) {
            if (e.status != 404) throw e;
            try {
                send("", "PUT", Json.map("settings", Json.map("number_of_shards", 1, "number_of_replicas", 0)));
            } catch (HttpTransport.StatusException conflict) {
                if (conflict.status != 400) throw conflict;
                send("", "HEAD", null);
            }
        }
    }

    /**
     * Host-only metadata projection; external_gte makes replay of the exact version idempotent.
     * Never registered as an AI tool. Stale version conflict is safe only in the isolated projection index.
     */
    public void projectVersion(String doc, long version, String body) throws Exception {
        if (!managed || version < 1) throw new IllegalArgumentException("Projection version");
        ensureIndex();
        try {
            send("/_doc/" + id(doc) + "?version=" + version + "&version_type=external_gte", "PUT", Json.obj(Json.parse(body)));
        } catch (HttpTransport.StatusException e) {
            if (e.status != 409) throw e;/* stale version, a newer projection already exists */
        }
    }

    private static String id(String s) {
        if (!s.matches("[a-zA-Z0-9_-]{1,120}")) throw new IllegalArgumentException("Document id");
        return s;
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(Tools.of("es.search", "Search approved Elasticsearch index (simple text query)", Map.of("query", "text"), Tool.Effect.READ_ONLY, a -> send("/_search", "POST", Json.map("size", 20, "query", Json.map("simple_query_string", Json.map("query", a.get("query")))))));
        t.add(Tools.of("es.get", "Read document by id", Map.of("id", "document id"), Tool.Effect.READ_ONLY, a -> send("/_doc/" + id(a.get("id")), "GET", null)));
        if (writes) {
            t.add(Tools.of("es.index", "Index document by id", Map.of("id", "document id", "document", "JSON object"), Tool.Effect.WRITE, a -> {
                String doc = id(a.get("id"));
                var body = Json.obj(Json.parse(a.get("document")));
                ensureIndex();
                return send("/_doc/" + doc, "PUT", body);
            }));
            t.add(Tools.of("es.delete", "Delete exact document", Map.of("id", "document id"), Tool.Effect.WRITE, a -> send("/_doc/" + id(a.get("id")), "DELETE", null)));
        }
        if (managed) t.addAll(management(writes));
        return t.stream().map(this::checked).toList();
    }

    private Tool checked(Tool t) {
        var types = new LinkedHashMap<String, ToolContract.Type>();
        for (String k : List.of("body", "document", "fields", "mappings"))
            if (t.arguments().containsKey(k)) types.put(k, ToolContract.Type.OBJECT);
        return Tools.checked(Tools.typedFields(t, types), a -> {
            if (a.containsKey("index")) try {
                resource(a.get("index"));
            } catch (IllegalArgumentException e) {
                throw ToolInputException.invalid("index", "Exact logical index name; lower-case letters, numbers, underscore or hyphen; no wildcard.");
            }
            if (a.containsKey("id")) try {
                id(a.get("id"));
            } catch (IllegalArgumentException e) {
                throw ToolInputException.invalid("id", "1..120 letters, digits, underscore or hyphen.");
            }
            if (a.containsKey("confirm") && !Objects.equals(a.get("confirm"), a.get("index")))
                throw ToolInputException.invalid("confirm", "Must exactly match the logical index name.");
            for (String k : types.keySet())
                try {
                    var obj = object(a.get(k));
                    if (k.equals("body")) {
                        Object size = obj.getOrDefault("size", 20L);
                        if (!(size instanceof Long n) || n < 0 || n > 100) throw new IllegalArgumentException();
                    }
                } catch (IllegalArgumentException e) {
                    throw ToolInputException.invalid(k, k.equals("body") ? "JSON search object; integer size 0..100." : "Expected JSON object.");
                }
        });
    }

    private String request(String path, String method, Object body) throws Exception {
        return http.send(URI.create(base.toString().replaceFirst("/+$", "") + "/" + path), method, headers, body == null ? null : Json.write(body), 200000).body();
    }

    private String resource(String logical) {
        String n = index + "-" + name(logical);
        if (n.length() > 230) throw new IllegalArgumentException("Index name too long");
        return n;
    }

    private Collection<Tool> management(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(read("es.health", "Cluster health (monitor privilege required)", Map.of(), a -> request("_cluster/health", "GET", null)));
        t.add(read("es.indices", "List managed custom indexes only", Map.of(), a -> request("_cat/indices/" + index + "-*?format=json&h=index,health,status,docs.count,store.size", "GET", null)));
        t.add(read("es.mapping", "Read managed custom index mappings", Map.of("index", "logical index"), a -> request(resource(a.get("index")) + "/_mapping", "GET", null)));
        t.add(read("es.stats", "Read managed custom index stats", Map.of("index", "logical index"), a -> request(resource(a.get("index")) + "/_stats/docs,store,search,indexing", "GET", null)));
        t.add(read("es.query", "Search or aggregate managed custom index using JSON DSL (bounded results)", Map.of("index", "logical index", "body", "JSON search object; size <=100"), a -> {
            var body = new LinkedHashMap<>(object(a.get("body")));
            Object size = body.getOrDefault("size", 20L);
            if (!(size instanceof Long n) || n < 0 || n > 100) throw new IllegalArgumentException("Search size");
            body.put("size", size);
            return request(resource(a.get("index")) + "/_search", "POST", body);
        }));
        t.add(read("es.document_get", "Get document from managed custom index", Map.of("index", "logical index", "id", "document id"), a -> request(resource(a.get("index")) + "/_doc/" + id(a.get("id")), "GET", null)));
        if (writes) {
            t.add(write("es.create_index", "Create exact managed custom index", Map.of("index", "logical index", "mappings", "JSON mappings object"), a -> request(resource(a.get("index")), "PUT", Json.map("settings", Json.map("number_of_shards", 1, "number_of_replicas", 0), "mappings", object(a.get("mappings"))))));
            t.add(write("es.update_mapping", "Add compatible fields to existing index mapping", Map.of("index", "logical index", "mappings", "JSON mappings object"), a -> request(resource(a.get("index")) + "/_mapping", "PUT", object(a.get("mappings")))));
            t.add(write("es.document_put", "Create or replace document", Map.of("index", "logical index", "id", "document id", "document", "JSON object"), a -> request(resource(a.get("index")) + "/_doc/" + id(a.get("id")) + "?refresh=wait_for", "PUT", object(a.get("document")))));
            t.add(write("es.document_update", "Partially update existing document", Map.of("index", "logical index", "id", "document id", "fields", "JSON fields"), a -> request(resource(a.get("index")) + "/_update/" + id(a.get("id")) + "?refresh=wait_for", "POST", Json.map("doc", object(a.get("fields"))))));
            t.add(write("es.document_delete", "Delete exact document", Map.of("index", "logical index", "id", "document id"), a -> request(resource(a.get("index")) + "/_doc/" + id(a.get("id")) + "?refresh=wait_for", "DELETE", null)));
            t.add(write("es.drop_index", "Delete exact managed custom index", Map.of("index", "logical index", "confirm", "repeat exact logical index"), a -> {
                target(a.get("index"), a.get("confirm"));
                return request(resource(a.get("index")), "DELETE", null);
            }));
            t.add(write("es.refresh", "Refresh custom index", Map.of("index", "logical index"), a -> request(resource(a.get("index")) + "/_refresh", "POST", null)));
        }
        return t;
    }

}
