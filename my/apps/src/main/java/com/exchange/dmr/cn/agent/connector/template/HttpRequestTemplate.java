package com.exchange.dmr.cn.agent.connector.template;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Owner-authored data-only HTTP template. Fixed origin; placeholders never execute code.
 */
public final class HttpRequestTemplate {
    private static final Pattern VAR = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9_.-]{0,99})}");
    private static final Set<String> FORBIDDEN = Set.of("host", "content-length", "connection", "transfer-encoding", "upgrade", "expect", "proxy-authorization", "te", "trailer");

    public record Prepared(URI uri, String method, Map<String, String> headers, String body) {
        public long upperBytes() {
            return (long) uri.toASCIIString().getBytes(StandardCharsets.UTF_8).length + method.length() + Json.write(headers).getBytes(StandardCharsets.UTF_8).length + (body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length);
        }

        @Override
        public String toString() {
            return "Prepared HTTP request (redacted)";
        }
    }

    private final HttpTransport transport = new HttpTransport();
    private final URI endpoint;
    private final String method, format;
    private final Map<String, Object> headers, query;
    private final Object body;

    public HttpRequestTemplate(URI endpoint, boolean local, Map<String, Object> request) {
        if (!Set.of("method", "headers", "query", "body", "bodyType").containsAll(request.keySet()))
            throw new IllegalArgumentException("Unknown HTTP template field");
        this.endpoint = HttpTransport.endpoint(endpoint.toString(), local);
        method = string(request, "method", "POST").toUpperCase(Locale.ROOT);
        if (!Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS").contains(method))
            throw new IllegalArgumentException("HTTP method");
        format = string(request, "bodyType", request.containsKey("body") ? "json" : "none");
        if (!Set.of("json", "text", "form", "none").contains(format))
            throw new IllegalArgumentException("HTTP body type");
        headers = object(request, "headers");
        query = object(request, "query");
        body = request.get("body");
        if (headers.size() > 80 || query.size() > 80 || Json.write(request).length() > 180000)
            throw new IllegalArgumentException("Template size");
        if (format.equals("none") && body != null || !format.equals("none") && body == null || Set.of("GET", "HEAD").contains(method) && !format.equals("none"))
            throw new IllegalArgumentException("HTTP body and method mismatch");
        if (format.equals("form") && !(body instanceof Map<?, ?>) || format.equals("text") && !(body instanceof String))
            throw new IllegalArgumentException("HTTP body format");
        var seen = new HashSet<String>();
        for (String h : headers.keySet()) {
            String lower = h.toLowerCase(Locale.ROOT);
            if (!h.matches("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}") || FORBIDDEN.contains(lower) || !seen.add(lower))
                throw new IllegalArgumentException("Invalid or duplicate header");
        }
    }

    private static Map<String, Object> object(Map<String, Object> m, String key) {
        return m.containsKey(key) ? Json.obj(m.get(key)) : Map.of();
    }

    private static String string(Map<String, Object> m, String key, String def) {
        return m.containsKey(key) ? Json.str(m, key) : def;
    }

    public static Object render(Object node, Map<String, Object> values) {
        if (node instanceof String s) {
            var match = VAR.matcher(s);
            if (match.matches()) {
                if (!values.containsKey(match.group(1)))
                    throw new IllegalArgumentException("Unknown template variable: " + match.group(1));
                return values.get(match.group(1));
            }
            var out = new StringBuilder();
            while (match.find()) {
                if (!values.containsKey(match.group(1)))
                    throw new IllegalArgumentException("Unknown template variable: " + match.group(1));
                match.appendReplacement(out, Matcher.quoteReplacement(scalar(values.get(match.group(1)))));
            }
            match.appendTail(out);
            return out.toString();
        }
        if (node instanceof Map<?, ?>) {
            var m = new LinkedHashMap<String, Object>();
            Json.obj(node).forEach((k, v) -> m.put(k, render(v, values)));
            return m;
        }
        if (node instanceof List<?> l) return l.stream().map(v -> render(v, values)).toList();
        return node;
    }

    private static String scalar(Object o) {
        if (o instanceof String s) return s;
        if (o instanceof Number || o instanceof Boolean) return String.valueOf(o);
        throw new IllegalArgumentException("Scalar template value required");
    }

    private static String encode(Map<String, Object> source, Map<String, Object> vars) {
        var q = new StringJoiner("&");
        for (var e : source.entrySet()) {
            Object v = render(e.getValue(), vars);
            if (v == null) continue;
            for (Object item : v instanceof List<?> list ? list : List.of(v))
                q.add(HttpTransport.segment(e.getKey()) + "=" + HttpTransport.segment(scalar(item)));
        }
        return q.toString();
    }

    public Prepared prepare(Map<String, Object> values) {
        var h = new TreeMap<String, String>(String.CASE_INSENSITIVE_ORDER);
        for (var e : headers.entrySet()) {
            String v = scalar(render(e.getValue(), values));
            if (v.length() > 16384 || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0 || v.indexOf(0) >= 0)
                throw new IllegalArgumentException("Invalid header value");
            h.put(e.getKey(), v);
        }
        String payload = switch (format) {
            case "json" -> Json.write(render(body, values));
            case "text" -> scalar(render(body, values));
            case "form" -> encode(Json.obj(body), values);
            default -> null;
        };
        if (payload != null) h.putIfAbsent("Content-Type", switch (format) {
            case "json" -> "application/json";
            case "form" -> "application/x-www-form-urlencoded";
            default -> "text/plain; charset=utf-8";
        });
        String q = encode(query, values), url = endpoint.toASCIIString();
        if (!q.isEmpty()) url += (endpoint.getRawQuery() == null ? "?" : "&") + q;
        var p = new Prepared(URI.create(url), method, Map.copyOf(h), payload);
        if (p.upperBytes() > 2_000_000) throw new IllegalArgumentException("Rendered request size");
        return p;
    }

    public HttpTransport.Response send(Prepared p, int limit) throws Exception {
        return transport.send(p.uri(), p.method(), p.headers(), p.body(), limit);
    }
}
