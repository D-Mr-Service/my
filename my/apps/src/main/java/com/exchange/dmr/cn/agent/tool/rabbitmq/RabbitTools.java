package com.exchange.dmr.cn.agent.tool.rabbitmq;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.tool.api.*;

import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

/**
 * RabbitMQ management HTTP API; fixed vhost/queue/exchange. No destructive purge or broker admin.
 */
public final class RabbitTools {
    private final URI base;
    private final Map<String, String> headers;
    private final String vhost, queue, exchange, routing;
    private final HttpTransport http = new HttpTransport();

    public RabbitTools(String endpoint, String vhost, String queue, String exchange, String routing, String auth, boolean local) {
        base = HttpTransport.endpoint(endpoint, local);
        if (base.getRawQuery() != null || queue.isBlank() || exchange.isBlank())
            throw new IllegalArgumentException("Fixed queue/exchange required");
        this.vhost = HttpTransport.segment(vhost);
        this.queue = HttpTransport.segment(queue);
        this.exchange = HttpTransport.segment(exchange);
        this.routing = routing;
        headers = HttpTransport.headers(auth);
    }

    private String send(String path, String method, Object body) throws Exception {
        return http.send(URI.create(base.toString().replaceFirst("/+$", "") + "/api/" + path), method, headers, body == null ? null : Json.write(body), 200000).body();
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        String q = "queues/" + vhost + "/" + queue;
        t.add(Tools.of("mq.queue", "Inspect approved RabbitMQ queue", Map.of(), a -> send(q, "GET", null)));
        if (writes) {
            t.add(Tools.of("mq.peek", "Get up to 5 messages and requeue (may affect ordering)", Map.of("count", "1..5"), a -> {
                int n = Integer.parseInt(a.get("count"));
                if (n < 1 || n > 5) throw new IllegalArgumentException("Count");
                return send(q + "/get", "POST", Json.map("count", n, "ackmode", "ack_requeue_true", "encoding", "auto", "truncate", 10000));
            }));
            t.add(Tools.of("mq.publish", "Publish to approved exchange/routing key", Map.of("payload", "message", "messageId", "stable message id"), a -> {
                String r = send("exchanges/" + vhost + "/" + exchange + "/publish", "POST", Json.map("properties", Json.map("message_id", a.get("messageId"), "delivery_mode", 2), "routing_key", routing, "payload", a.get("payload"), "payload_encoding", "string"));
                if (!Boolean.TRUE.equals(Json.obj(Json.parse(r)).get("routed")))
                    throw new IllegalStateException("Message not routed");
                return r;
            }));
        }
        return t.stream().map(tool -> tool.id().equals("mq.peek") ? Tools.checked(Tools.typedFields(tool, Map.of("count", ToolContract.Type.INTEGER)), a -> {
            try {
                ResourceArguments.integer(a.get("count"), 1, 5);
            } catch (IllegalArgumentException e) {
                throw ToolInputException.invalid("count", "Integer 1..5");
            }
        }) : tool).toList();
    }
}
