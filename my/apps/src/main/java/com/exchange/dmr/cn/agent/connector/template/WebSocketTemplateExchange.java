package com.exchange.dmr.cn.agent.connector.template;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

/**
 * Bounded one-request/one-text-message exchange; subscriptions use a ProtocolProvider.
 */
final class WebSocketTemplateExchange {
    static String send(URI uri, Map<String, String> headers, String request) throws Exception {
        var answer = new CompletableFuture<String>();
        var listener = new WebSocket.Listener() {
            final StringBuilder text = new StringBuilder();

            public void onOpen(WebSocket ws) {
                ws.request(1);
            }

            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                if (text.length() + data.length() > 500000) {
                    answer.completeExceptionally(new IllegalArgumentException("WebSocket response limit"));
                    ws.abort();
                } else {
                    text.append(data);
                    if (last) answer.complete(text.toString());
                    else ws.request(1);
                }
                return CompletableFuture.completedFuture(null);
            }

            public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
                answer.completeExceptionally(new java.io.IOException("Socket closed"));
                return CompletableFuture.completedFuture(null);
            }

            public void onError(WebSocket ws, Throwable e) {
                answer.completeExceptionally(e);
            }

            public CompletionStage<?> onBinary(WebSocket ws, java.nio.ByteBuffer data, boolean last) {
                answer.completeExceptionally(new IllegalArgumentException("Binary message requires adapter"));
                ws.abort();
                return CompletableFuture.completedFuture(null);
            }
        };
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(8)).followRedirects(HttpClient.Redirect.NEVER).build().newWebSocketBuilder().connectTimeout(Duration.ofSeconds(8));
        headers.forEach((k, v) -> {
            if (!k.equalsIgnoreCase("Content-Type")) builder.header(k, v);
        });
        var ws = builder.buildAsync(uri, listener).get(10, TimeUnit.SECONDS);
        try {
            ws.sendText(request, true).get(10, TimeUnit.SECONDS);
            return answer.get(30, TimeUnit.SECONDS);
        } finally {
            ws.abort();
        }
    }
}
