package com.exchange.dmr.cn.agent.tool.http;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolProvider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * Operator-approved declarative API connectors. The model never controls the destination or secrets.
 */
public final class ManifestHttpToolProvider implements ToolProvider {
    @Override
    public Collection<Tool> tools(Path workspace) throws Exception {
        return List.of(); // managed connectors are registered from PostgreSQL, never from external directories
    }

    public static List<Tool> discover(Path directory) throws IOException {
        return discover(directory, false);
    }

    public static List<Tool> discover(Path directory, boolean local) throws IOException {
        if (!Files.exists(directory)) return List.of();
        if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory))
            throw new IOException("Unsafe connector directory");
        List<Tool> result = new ArrayList<>();
        try (var paths = Files.list(directory)) {
            for (Path file : paths.filter(p -> p.getFileName().toString().endsWith(".json")).sorted().toList()) {
                if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 16000)
                    throw new IOException("Unsafe connector manifest");
                var manifest = Json.obj(Json.parse(Files.readString(file)));
                result.add(load(manifest, local));
            }
        }
        return List.copyOf(result);
    }

    public static Tool load(Map<String, Object> manifest) {
        return load(manifest, false);
    }

    public static Tool load(Map<String, Object> manifest, boolean local) {
        if (!manifest.keySet().equals(Set.of("id", "description", "url", "method", "query", "tokenEnv")))
            throw new IllegalArgumentException("Unknown/missing connector fields");
        String id = Json.str(manifest, "id"), description = Json.str(manifest, "description");
        URI base = com.exchange.dmr.cn.agent.connector.transport.HttpTransport.endpoint(Json.str(manifest, "url"), local);
        if (!"GET".equals(Json.str(manifest, "method"))
                || base.getHost() == null || base.getUserInfo() != null || base.getFragment() != null
                || base.getRawQuery() != null)
            throw new IllegalArgumentException("Only approved fixed HTTPS GET endpoints without embedded query are allowed");
        var raw = Json.obj(manifest.get("query"));
        Map<String, String> query = new TreeMap<>();
        for (String key : raw.keySet()) {
            if (!key.matches("[a-zA-Z0-9_-]{1,64}")) throw new IllegalArgumentException("Invalid query name");
            query.put(key, Json.str(raw, key));
        }
        String tokenEnv = Json.str(manifest, "tokenEnv");
        if (!tokenEnv.isEmpty() && !tokenEnv.matches("AGENT_CONNECTOR_[A-Z0-9_]{1,80}"))
            throw new IllegalArgumentException("Only dedicated connector credentials are permitted");
        String token = tokenEnv.isEmpty() ? null : System.getenv(tokenEnv);
        if (!tokenEnv.isEmpty() && (token == null || token.isBlank()))
            throw new IllegalArgumentException("Missing configured connector credential");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER).build();
        return new Tool() {
            @Override
            public Tool.Effect effect() {
                return Tool.Effect.READ_ONLY;
            }

            @Override
            public String id() {
                return id;
            }

            @Override
            public String description() {
                return description;
            }

            @Override
            public Map<String, String> arguments() {
                return Map.copyOf(query);
            }

            @Override
            public String execute(Map<String, String> args) throws Exception {
                if (!args.keySet().equals(query.keySet()))
                    throw new IllegalArgumentException("Invalid query arguments");
                StringJoiner params = new StringJoiner("&");
                for (String k : query.keySet()) {
                    String value = args.get(k);
                    if (value.length() > 1000) throw new IllegalArgumentException("Query value too long");
                    params.add(k + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
                }
                URI uri = URI.create(base.toASCIIString() + (query.isEmpty() ? "" : "?" + params));
                var request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
                if (token != null) request.header("Authorization", "Bearer " + token);
                var response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = response.body()) {
                    if (response.statusCode() < 200 || response.statusCode() >= 300)
                        throw new IOException("Connector HTTP status " + response.statusCode());
                    byte[] body = in.readNBytes(16001);
                    if (body.length > 16000) throw new IOException("Connector response exceeds size limit");
                    return new String(body, StandardCharsets.UTF_8);
                }
            }
        };
    }
}
