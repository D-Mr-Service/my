package com.exchange.dmr.cn.agent.connector.openapi;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Bounded OpenAPI 3 JSON import. Only explicitly approved operation IDs, fixed trusted base URL. Unsupported contracts fail closed.
 */
public final class OpenApiImporter {
    private OpenApiImporter() {
    }

    public static Set<String> operations(String doc) {
        if (doc.length() > 1000000) throw new IllegalArgumentException("OpenAPI size");
        var root = Json.obj(Json.parse(doc));
        if (!Json.str(root, "openapi").startsWith("3.")) throw new IllegalArgumentException("OpenAPI 3 required");
        var ids = new LinkedHashSet<String>();
        for (Object value : Json.obj(root.get("paths")).values()) {
            var p = Json.obj(value);
            for (String method : List.of("get", "post", "put", "patch", "delete", "head", "options")) {
                if (!(p.get(method) instanceof Map<?, ?> op)) continue;
                Object id = op.get("operationId");
                if (id instanceof String s && s.matches("[a-zA-Z][a-zA-Z0-9_.-]{0,39}")) {
                    if (!ids.add(s)) throw new IllegalArgumentException("Duplicate operation ID");
                }
            }
        }
        if (ids.isEmpty() || ids.size() > 50) throw new IllegalArgumentException("Operation count");
        return Set.copyOf(ids);
    }

    public static List<Map<String, Object>> parse(String doc, String base, String prefix, Set<String> approved, String secretRef) {
        if (doc.length() > 1000000 || approved.isEmpty() || approved.size() > 50 || !prefix.matches("[a-z][a-z0-9_-]{0,30}"))
            throw new IllegalArgumentException("OpenAPI import bounds");
        var root = Json.obj(Json.parse(doc));
        if (!Json.str(root, "openapi").startsWith("3.")) throw new IllegalArgumentException("OpenAPI 3 required");
        var paths = Json.obj(root.get("paths"));
        var found = new HashSet<String>();
        var result = new ArrayList<Map<String, Object>>();
        for (var entry : paths.entrySet()) {
            var item = Json.obj(entry.getValue());
            for (String method : List.of("get", "post", "put", "patch", "delete", "head", "options")) {
                if (!item.containsKey(method)) continue;
                var op = Json.obj(item.get(method));
                String operation = String.valueOf(op.getOrDefault("operationId", ""));
                if (!approved.contains(operation)) continue;
                if (!operation.matches("[a-zA-Z][a-zA-Z0-9_.-]{0,39}") || !found.add(operation))
                    throw new IllegalArgumentException("Duplicate or invalid operation ID");
                var q = new TreeMap<String, Object>();
                var p = new TreeMap<String, Object>();
                params(item.get("parameters"), q, p);
                params(op.get("parameters"), q, p);
                boolean body = op.containsKey("requestBody");
                if (body) {
                    var b = Json.obj(op.get("requestBody"));
                    if (b.containsKey("$ref") || !Json.obj(b.get("content")).containsKey("application/json"))
                        throw new IllegalArgumentException("Unsupported request body");
                }
                String desc = String.valueOf(op.getOrDefault("summary", operation));
                result.add(Json.map("id", "http." + prefix + "." + operation.toLowerCase(Locale.ROOT), "description", desc.substring(0, Math.min(300, desc.length())), "url", base, "path", entry.getKey(), "method", method.toUpperCase(Locale.ROOT), "query", q, "pathParams", p, "jsonBody", body, "tokenEnv", secretRef));
            }
        }
        if (!found.equals(approved) || result.stream().map(m -> Json.str(m, "id")).distinct().count() != result.size())
            throw new IllegalArgumentException("Approved operation missing or colliding ID");
        return List.copyOf(result);
    }

    private static void params(Object raw, Map<String, Object> q, Map<String, Object> p) {
        if (raw == null) return;
        if (!(raw instanceof List<?> list)) throw new IllegalArgumentException("Parameters");
        for (Object x : list) {
            var m = Json.obj(x);
            if (m.containsKey("$ref")) throw new IllegalArgumentException("Referenced parameter needs adapter");
            String in = Json.str(m, "in"), name = Json.str(m, "name");
            if (!Set.of("query", "path").contains(in) || !Boolean.TRUE.equals(m.get("required")))
                throw new IllegalArgumentException("Only required path/query scalars supported");
            var schema = Json.obj(m.get("schema"));
            if (!Set.of("string", "integer", "number", "boolean").contains(schema.get("type")))
                throw new IllegalArgumentException("Unsupported parameter schema");
            String desc = String.valueOf(m.getOrDefault("description", name));
            (in.equals("path") ? p : q).put(name, desc.substring(0, Math.min(180, desc.length())));
        }
    }
}
