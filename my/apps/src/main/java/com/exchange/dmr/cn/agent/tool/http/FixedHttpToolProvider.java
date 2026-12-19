package com.exchange.dmr.cn.agent.tool.http;

import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolProvider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Optional operator-configured read-only API. Model cannot supply or change destination.
 */
public final class FixedHttpToolProvider implements ToolProvider {
    public Collection<Tool> tools(Path workspace) {
        String value = System.getenv("AGENT_READ_API_URL");
        if (value == null || value.isBlank()) return List.of();
        URI uri = URI.create(value);
        if (!"https".equals(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null || uri.getFragment() != null)
            throw new IllegalArgumentException("Approved API requires HTTPS");
        String token = System.getenv("AGENT_READ_API_TOKEN");
        HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        return List.of(new Tool() {
            public String id() {
                return "api.read";
            }

            public String description() {
                return "Read data from the operator-approved fixed API endpoint";
            }

            public Map<String, String> arguments() {
                return Map.of();
            }

            public String execute(Map<String, String> a) throws Exception {
                var b = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30)).GET();
                if (token != null && !token.isBlank()) b.header("Authorization", "Bearer " + token);
                var r = client.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
                try (InputStream in = r.body()) {
                    if (r.statusCode() < 200 || r.statusCode() >= 300) throw new IOException("API response failure");
                    byte[] data = in.readNBytes(16001);
                    if (data.length > 16000) throw new IOException("API response too large");
                    return new String(data, StandardCharsets.UTF_8);
                }
            }
        });
    }
}
