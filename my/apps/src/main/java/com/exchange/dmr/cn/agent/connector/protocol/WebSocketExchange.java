package com.exchange.dmr.cn.agent.connector.protocol;

import com.exchange.dmr.cn.agent.api.Json;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * One bounded request/response exchange. Asynchronous subscriptions require a separate provider.
 */
public final class WebSocketExchange {
    public static URI endpoint(String s, boolean loop) {
        URI u = URI.create(s);
        if (u.getHost() == null || u.getUserInfo() != null || u.getFragment() != null || !("wss".equals(u.getScheme()) || (loop && "ws".equals(u.getScheme()) && Set.of("127.0.0.1", "localhost", "[::1]").contains(u.getHost()))))
            throw new IllegalArgumentException("WSS required except explicit loopback");
        return u;
    }

    public static String send(URI uri, String auth, String request, String id) throws Exception {
        var response = new CompletableFuture<String>();
        var listener = new WebSocket.Listener() {
            StringBuilder buf = new StringBuilder();
            int messages = 0;

            public void onOpen(WebSocket ws) {
                ws.request(1);
            }

            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                try {
                    if (buf.length() + data.length() > 250000) throw new IllegalArgumentException("WS response limit");
                    buf.append(data);
                    if (last) {
                        if (++messages > 50) throw new IllegalArgumentException("WS message limit");
                        String raw = buf.toString();
                        buf.setLength(0);
                        var m = Json.obj(Json.parse(raw));
                        if (Objects.equals(id, m.get("id"))) response.complete(raw);
                    }
                    if (!response.isDone()) ws.request(1);
                } catch (Exception e) {
                    response.completeExceptionally(e);
                    ws.abort();
                }
                return CompletableFuture.completedFuture(null);
            }

            public CompletionStage<?> onBinary(WebSocket ws, java.nio.ByteBuffer b, boolean last) {
                response.completeExceptionally(new IllegalArgumentException("Unexpected binary frame"));
                ws.abort();
                return CompletableFuture.completedFuture(null);
            }

            public CompletionStage<?> onClose(WebSocket ws, int code, String reason) {
                response.completeExceptionally(new java.io.IOException("Socket closed"));
                return CompletableFuture.completedFuture(null);
            }

            public void onError(WebSocket ws, Throwable e) {
                response.completeExceptionally(e);
            }
        };
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build().newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8));
        if (!auth.isEmpty()) builder.header("Authorization", auth);
        WebSocket ws = builder.buildAsync(uri, listener).get(10, TimeUnit.SECONDS);
        try {
            ws.sendText(request, true).get(10, TimeUnit.SECONDS);
            return response.get(30, TimeUnit.SECONDS);
        } finally {
            ws.abort();
        }
    }
}
