package com.exchange.dmr.cn.agent.connector.transport;

import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.*;

import static com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.Stage.HTTP_CLIENT_WAIT_HEADERS;
import static com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.Stage.RESPONSE_BODY;

public final class HttpTransport {
    public static final class StatusException extends IOException {
        public final int status, retryAfterSeconds;
        private final String category;

        public StatusException(int status) {
            this(status, 0, classify(status, ""));
        }

        private StatusException(int status, int retry, String category) {
            super("HTTP status " + status + " (" + category + ")");
            this.status = status;
            this.retryAfterSeconds = retry;
            this.category = category;
        }

        public String category() {
            return category;
        }
    }

    private static String classify(int status, String body) {
        String code = "";
        try {
            var m = com.exchange.dmr.cn.agent.api.Json.obj(com.exchange.dmr.cn.agent.api.Json.parse(body));
            Object e = m.get("error");
            if (e instanceof Map<?, ?> raw) {
                Object c = raw.get("code");
                Object t = raw.get("type");
                Object st = raw.get("status");
                code = (String.valueOf(c) + " " + String.valueOf(t) + " " + String.valueOf(st)).toLowerCase(Locale.ROOT);
            }
        } catch (Exception ignored) {
        }
        if (code.contains("insufficient_quota") || code.contains("billing_hard_limit") || code.contains("quota_exceeded") || code.contains("credit_balance"))
            return "QUOTA_EXHAUSTED";
        if (code.contains("context_length_exceeded") || code.contains("context_window_exceeded") || code.contains("max_context_length"))
            return "CONTEXT_LIMIT";
        if (status == 401) return "AUTHENTICATION";
        if (status == 403) return "FORBIDDEN";
        if (status == 429) return "RATE_LIMIT";
        if (status >= 500) return "PROVIDER_ERROR";
        return "REQUEST_REJECTED";
    }

    public static StatusException status(int status, Map<String, List<String>> headers, String body) {
        int retry = 0;
        try {
            String v = headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase("Retry-After")).flatMap(e -> e.getValue().stream()).findFirst().orElse("0");
            try {
                retry = (int) Math.min(86400, Math.max(0, Long.parseLong(v)));
            } catch (NumberFormatException e) {
                retry = (int) Math.min(86400, Math.max(0, Duration.between(Instant.now(), ZonedDateTime.parse(v, java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant()).toSeconds() + 1));
            }
        } catch (Exception ignored) {
        }
        return new StatusException(status, retry, classify(status, body));
    }

    public record Response(int status, String body, Map<String, List<String>> headers) {
        public String header(String name) {
            return headers.entrySet().stream().filter(e -> e.getKey().equalsIgnoreCase(name)).flatMap(e -> e.getValue().stream()).findFirst().orElse("");
        }
    }

    private static final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build();
    // Limited to synchronous construction of one explicitly approved model adapter.
    private static final ThreadLocal<String> APPROVED = new ThreadLocal<>();

    public static <T> T forModel(String endpoint, String grant, java.util.function.Supplier<T> factory) {
        if (grant.isEmpty()) return factory.get();
        if (!endpoint.equals(grant) || !endpoint.startsWith("http://"))
            throw new IllegalArgumentException("HTTP approval must match this exact URL");
        String old = APPROVED.get();
        APPROVED.set(endpoint);
        try {
            return factory.get();
        } finally {
            if (old == null) APPROVED.remove();
            else APPROVED.set(old);
        }
    }

    public static URI endpoint(String value, boolean local) {
        URI u = URI.create(value);
        if (u.getPort() == 0 || u.getPort() > 65535 || u.getRawAuthority() == null || u.getRawAuthority().endsWith(":") || u.getHost() == null || u.getUserInfo() != null || u.getFragment() != null || !(value.equals(APPROVED.get()) || "https".equals(u.getScheme()) || (local && "http".equals(u.getScheme()) && Set.of("127.0.0.1", "localhost", "[::1]").contains(u.getHost()))))
            throw new IllegalArgumentException("请检查地址和端口，HTTP 接口需要单独授权");
        return u;
    }

    public Response send(URI uri, String method, Map<String, String> headers, String body, int limit) throws Exception {
        var scope = com.exchange.dmr.cn.agent.model.network.ProxyWire.current();
        if (scope != null || com.exchange.dmr.cn.agent.model.network.ModelTimeouts.current() != null)
            return com.exchange.dmr.cn.agent.model.network.ProxyWire.send(scope == null ? null : scope.proxy(), uri, method, headers, body, limit);
        var b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(45));
        headers.forEach(b::header);
        b.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body));
        var wire = new AgentTrace.Wire(uri, "JDK_HTTP_CLIENT", method, body == null ? 0 : body.getBytes(StandardCharsets.UTF_8).length, limit, 8000, 45000, -1);
        try {
            wire.stage(HTTP_CLIENT_WAIT_HEADERS);
            var r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
            wire.headers(r.statusCode());
            wire.stage(RESPONSE_BODY);
            try (var in = r.body()) {
                if (r.statusCode() < 200 || r.statusCode() >= 300)
                    throw status(r.statusCode(), r.headers().map(), new String(in.readNBytes(8192), StandardCharsets.UTF_8));
                byte[] data = in.readNBytes(limit + 1);
                if (data.length > limit) throw new IOException("Response too large; use a paged endpoint");
                wire.done(r.statusCode(), data.length);
                return new Response(r.statusCode(), new String(data, StandardCharsets.UTF_8), r.headers().map());
            }
        } catch (Exception e) {
            wire.failure(e);
            throw e;
        }
    }

    public static String segment(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    public static String secret(String env) {
        if (env.isEmpty()) return "";
        if (!env.matches("AGENT_[A-Z0-9_]{1,100}")) throw new IllegalArgumentException("Invalid secret reference");
        String s = System.getenv(env);
        if (s == null || s.isBlank()) throw new IllegalArgumentException("Missing configured secret: " + env);
        return s;
    }

    public static Map<String, String> headers(String auth) {
        var m = new HashMap<String, String>();
        m.put("Content-Type", "application/json");
        if (!auth.isEmpty()) m.put("Authorization", auth);
        return m;
    }
}
