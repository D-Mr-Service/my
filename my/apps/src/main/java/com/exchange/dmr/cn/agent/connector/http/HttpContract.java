package com.exchange.dmr.cn.agent.connector.http;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.net.URI;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Host-approved REST contract. Model supplies values, never URL, method, credentials or headers.
 */
public final class HttpContract {
    public interface Authenticator {
        Map<String, String> headers(String method, URI uri, String body) throws Exception;
    }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z][A-Za-z0-9_-]{0,63})}");

    public static Tool load(Map<String, Object> m, boolean local, Authenticator auth) {
        if (!m.keySet().equals(Set.of("id", "description", "url", "path", "method", "query", "pathParams", "jsonBody", "tokenEnv")))
            throw new IllegalArgumentException("HTTP contract fields");
        String id = Json.str(m, "id"), desc = Json.str(m, "description"), method = Json.str(m, "method");
        if (!id.matches("[a-z][a-z0-9_.-]{0,79}") || desc.length() > 500)
            throw new IllegalArgumentException("Tool identity");
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(method))
            throw new IllegalArgumentException("Method");
        URI base = HttpTransport.endpoint(Json.str(m, "url"), local);
        if (base.getRawQuery() != null) throw new IllegalArgumentException("Base query not allowed");
        String path = Json.str(m, "path");
        if (!path.startsWith("/") || path.startsWith("//") || path.contains("..") || path.contains("%") || path.contains("?") || path.contains("#") || path.contains("\\") || !path.matches("/[A-Za-z0-9_./~{}-]*"))
            throw new IllegalArgumentException("Unsafe path template");
        var q = names(Json.obj(m.get("query")));
        var p = names(Json.obj(m.get("pathParams")));
        var matcher = PLACEHOLDER.matcher(path);
        var placeholders = new HashSet<String>();
        while (matcher.find()) placeholders.add(matcher.group(1));
        if (!placeholders.equals(p.keySet()) || path.replaceAll("\\{[A-Za-z][A-Za-z0-9_-]{0,63}}", "").contains("{") || path.replaceAll("\\{[A-Za-z][A-Za-z0-9_-]{0,63}}", "").contains("}"))
            throw new IllegalArgumentException("Path parameters");
        if (!(m.get("jsonBody") instanceof Boolean bodyAllowed) || bodyAllowed && Set.of("GET", "HEAD", "OPTIONS").contains(method))
            throw new IllegalArgumentException("Body not allowed");
        String tokenEnv = Json.str(m, "tokenEnv");
        if (!tokenEnv.isEmpty() && !tokenEnv.matches("AGENT_CONNECTOR_[A-Z0-9_]{1,80}"))
            throw new IllegalArgumentException("Credential scope");
        var args = new TreeMap<String, String>();
        p.forEach((k, v) -> args.put("path_" + k, v));
        q.forEach((k, v) -> args.put("query_" + k, v));
        if (bodyAllowed) args.put("body", "JSON object or array per approved interface schema");
        if (args.size() > 20) throw new IllegalArgumentException("Too many arguments");
        var http = new HttpTransport();
        return Tools.of(id, desc, args, Set.of("GET", "HEAD", "OPTIONS").contains(method) ? Tool.Effect.READ_ONLY : Tool.Effect.WRITE, a -> {
            String resolved = path;
            for (String k : p.keySet()) {
                String value = a.get("path_" + k);
                if (value.isBlank() || value.length() > 1000 || value.equals(".") || value.equals("..") || value.contains("/") || value.contains("\\"))
                    throw new IllegalArgumentException("Path value");
                resolved = resolved.replace("{" + k + "}", HttpTransport.segment(value));
            }
            StringJoiner query = new StringJoiner("&");
            for (String k : q.keySet())
                query.add(HttpTransport.segment(k) + "=" + HttpTransport.segment(a.get("query_" + k)));
            URI uri = URI.create(base.toASCIIString().replaceAll("/+$", "") + resolved + (q.isEmpty() ? "" : "?" + query));
            String body = null;
            if (bodyAllowed) {
                body = a.get("body");
                Object parsed = Json.parse(body);
                if (!(parsed instanceof Map<?, ?> || parsed instanceof List<?>))
                    throw new IllegalArgumentException("Expected JSON body");
            }
            String token = HttpTransport.secret(tokenEnv);
            var headers = new HashMap<>(HttpTransport.headers(token.isEmpty() ? "" : "Bearer " + token));
            if (auth != null) headers.putAll(auth.headers(method, uri, body));
            return http.send(uri, method, headers, body, 250000).body();
        });
    }

    private static Map<String, String> names(Map<String, Object> raw) {
        var result = new TreeMap<String, String>();
        for (String k : raw.keySet()) {
            if (!k.matches("[A-Za-z][A-Za-z0-9_-]{0,63}")) throw new IllegalArgumentException("Parameter name");
            String v = Json.str(raw, k);
            if (v.length() > 200) throw new IllegalArgumentException("Parameter description");
            result.put(k, v);
        }
        return result;
    }
}
