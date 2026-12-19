package com.exchange.dmr.cn.agent.tool.rabbitmq;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.exchange.dmr.cn.agent.tool.api.ResourceArguments.*;

/**
 * Uses the host's existing RabbitMQ Java client when present. No new dependency in the standalone core.
 */
public final class AmqpTools {
    private final String host, user, password, vhost, queue, exchange, routing;
    private final int port;
    private final boolean tls, managed;

    public AmqpTools(String host, int port, String user, String password, String vhost, String queue, String exchange, String routing, boolean tls) {
        this(host, port, user, password, vhost, queue, exchange, routing, tls, false);
    }

    public AmqpTools(String host, int port, String user, String password, String vhost, String queue, String exchange, String routing, boolean tls, boolean managed) {
        this.managed = managed;
        this.host = host;
        this.port = port;
        this.user = user;
        this.password = password;
        this.vhost = vhost;
        this.queue = queue;
        this.exchange = exchange;
        this.routing = routing;
        this.tls = tls;
        if (port < 1 || port > 65535 || queue.isBlank() || (!managed && exchange.isBlank()))
            throw new IllegalArgumentException("Fixed AMQP resources required");
    }

    private static Object invoke(Object o, String method, Class<?>[] types, Object... args) throws Exception {
        try {
            return o.getClass().getMethod(method, types).invoke(o, args);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            if (c instanceof Exception x) throw x;
            throw e;
        }
    }

    private static Object one(Object o, String method, Class<?> type, Object arg) throws Exception {
        return invoke(o, method, new Class<?>[]{type}, arg);
    }

    private static Object zero(Object o, String method) throws Exception {
        return invoke(o, method, new Class<?>[0]);
    }

    // Retry connection establishment only. Never retry queue operations or a published message.
    private static Object connect(Object factory) throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return zero(factory, "newConnection");
            } catch (Exception failure) {
                boolean temporary = false;
                for (Throwable t = failure; t != null; t = t.getCause()) {
                    String name = t.getClass().getName();
                    if (name.equals("com.rabbitmq.client.AuthenticationFailureException") || name.equals("com.rabbitmq.client.PossibleAuthenticationFailureException") || t instanceof javax.net.ssl.SSLException || t instanceof InterruptedException)
                        throw failure;
                    if (t instanceof java.util.concurrent.TimeoutException || t instanceof java.net.SocketTimeoutException || t instanceof java.net.SocketException || t instanceof java.io.EOFException)
                        temporary = true;
                    if (t.getCause() == t) break;
                }
                if (!temporary || attempt >= 3) throw failure;
                System.err.println("AMQP connection establishment retry " + attempt + "/2: " + failure.getClass().getSimpleName());
                try {
                    Thread.sleep(500L * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                }
            }
        }
    }

    @FunctionalInterface
    private interface Work {
        String run(Object channel) throws Exception;
    }

    private String run(Work work, boolean declare) throws Exception {
        Class<?> factoryType = Class.forName("com.rabbitmq.client.ConnectionFactory");
        Object factory = factoryType.getConstructor().newInstance();
        one(factory, "setHost", String.class, host);
        one(factory, "setPort", int.class, port);
        one(factory, "setUsername", String.class, user);
        one(factory, "setPassword", String.class, password);
        one(factory, "setVirtualHost", String.class, vhost);
        one(factory, "setConnectionTimeout", int.class, 15000);
        one(factory, "setHandshakeTimeout", int.class, 20000);
        one(factory, "setChannelRpcTimeout", int.class, 15000);
        one(factory, "setShutdownTimeout", int.class, 5000);
        one(factory, "setRequestedHeartbeat", int.class, 30);
        one(factory, "setAutomaticRecoveryEnabled", boolean.class, false);
        if (tls) {
            one(factory, "useSslProtocol", javax.net.ssl.SSLContext.class, javax.net.ssl.SSLContext.getDefault());
            zero(factory, "enableHostnameVerification");
        }
        Object conn = connect(factory);
        try {
            Object channel = zero(conn, "createChannel");
            try {
                if (managed && declare)
                    invoke(channel, "queueDeclare", new Class<?>[]{String.class, boolean.class, boolean.class, boolean.class, Map.class}, queue, true, false, false, Map.of());
                return work.run(channel);
            } finally {
                try {
                    zero(channel, "close");
                } catch (Exception ignored) {
                }
            }
        } finally {
            try {
                zero(conn, "close");
            } catch (Exception ignored) {
            }
        }
    }

    public Collection<Tool> tools(boolean writes) {
        var result = new ArrayList<Tool>();
        result.add(Tools.of("amqp.queue", "Inspect default RabbitMQ queue; in managed write mode declare it if missing", Map.of(), managed && writes ? Tool.Effect.WRITE : Tool.Effect.READ_ONLY, a -> run(ch -> {
            Object v = one(ch, "queueDeclarePassive", String.class, queue);
            return Json.write(Json.map("messages", zero(v, "getMessageCount"), "consumers", zero(v, "getConsumerCount")));
        }, writes)));
        if (writes) {
            result.add(Tools.of("amqp.publish", "Publish to configured AMQP exchange with mandatory routing and publisher confirm", Map.of("payload", "message", "messageId", "message id (not deduplication)"), Tool.Effect.WRITE, a -> run(ch -> {
                zero(ch, "confirmSelect");
                Class<?> callback = Class.forName("com.rabbitmq.client.ReturnCallback");
                AtomicBoolean returned = new AtomicBoolean();
                Object handler = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback}, (obj, method, args) -> {
                    if (method.getName().equals("handle")) returned.set(true);
                    return null;
                });
                one(ch, "addReturnListener", callback, handler);
                Class<?> props = Class.forName("com.rabbitmq.client.AMQP$BasicProperties"), builderType = Class.forName("com.rabbitmq.client.AMQP$BasicProperties$Builder");
                Object builder = builderType.getConstructor().newInstance();
                one(builder, "messageId", String.class, a.get("messageId"));
                one(builder, "deliveryMode", Integer.class, 2);
                Object properties = zero(builder, "build");
                invoke(ch, "basicPublish", new Class<?>[]{String.class, String.class, boolean.class, props, byte[].class}, exchange, routing, true, properties, a.get("payload").getBytes(StandardCharsets.UTF_8));
                one(ch, "waitForConfirmsOrDie", long.class, 10000L);
                if (returned.get()) throw new IllegalStateException("AMQP message returned as unroutable");
                return Json.write(Json.map("confirmed", true, "messageId", a.get("messageId")));
            }, true)));
            result.add(Tools.of("amqp.peek", "Get one message then requeue; can affect ordering", Map.of(), Tool.Effect.WRITE, a -> run(ch -> {
                Object msg = invoke(ch, "basicGet", new Class<?>[]{String.class, boolean.class}, queue, false);
                if (msg == null) return "null";
                long tag = ((Number) zero(zero(msg, "getEnvelope"), "getDeliveryTag")).longValue();
                byte[] data = (byte[]) zero(msg, "getBody");
                invoke(ch, "basicNack", new Class<?>[]{long.class, boolean.class, boolean.class}, tag, false, true);
                if (data.length > 16000) throw new IllegalStateException("Message too large");
                return Json.write(Json.map("bodyBase64", Base64.getEncoder().encodeToString(data), "requeued", true));
            }, true)));
        }
        if (managed) result.addAll(management(writes));
        return result.stream().map(this::checked).toList();
    }

    /**
     * Internal fixed queue publisher with mandatory routing and broker confirm.
     */
    public void publishConfirmed(String body, String messageId) throws Exception {
        run(ch -> publish(ch, exchange, routing, Map.of("payload", body, "messageId", messageId)), true);
    }

    /**
     * These tools use an encrypted database inbox. ACK is sent only after its transaction commits.
     */
    public Collection<Tool> durableTools(DurableMessageInbox inbox, boolean business) {
        String prefix = business ? "amqp.business_" : "amqp.";
        var tools = new ArrayList<Tool>();
        tools.add(write(prefix + "consume_durable", "Consume one message from configured queue into encrypted durable inbox, deduplicate by stable messageId and ACK after commit", Map.of(), a -> consumeDurable(queue, inbox, true)));
        if (!business) {
            tools.add(write("amqp.consume_custom_durable", "Consume one message from exact custom queue into encrypted durable inbox, ACK after commit", Map.of("queue", "logical queue"), a -> consumeDurable(resource(a.get("queue")), inbox, false)));
            tools.add(read("amqp.inbox_read", "Read one stored encrypted message receipt through normal AI data redaction", Map.of("id", "receipt ID"), a -> inbox.read(a.get("id"))));
            tools.add(read("amqp.inbox_list", "List durable message receipt IDs without bodies", Map.of("offset", "page offset", "limit", "1..100"), a -> inbox.list(integer(a.get("offset"), 0, 1000000), integer(a.get("limit"), 1, 100))));
        }
        return tools.stream().map(this::checked).toList();
    }

    private String consumeDurable(String q, DurableMessageInbox inbox, boolean declare) throws Exception {
        return run(ch -> {
            Object msg = invoke(ch, "basicGet", new Class<?>[]{String.class, boolean.class}, q, false);
            if (msg == null) return Json.write(Json.map("empty", true));
            long tag = ((Number) zero(zero(msg, "getEnvelope"), "getDeliveryTag")).longValue();
            byte[] data = (byte[]) zero(msg, "getBody");
            String id = (String) zero(zero(msg, "getProps"), "getMessageId");
            DurableMessageInbox.Receipt receipt;
            try {
                receipt = inbox.accept(q, id, data);
            } catch (Exception bad) {
                invoke(ch, "basicNack", new Class<?>[]{long.class, boolean.class, boolean.class}, tag, false, true);
                throw bad;
            }
            invoke(ch, "basicAck", new Class<?>[]{long.class, boolean.class}, tag, false);
            return Json.write(Json.map("status", "DURABLE_ACK_SENT", "receipt", receipt.id(), "duplicate", receipt.duplicate()));
        }, declare);
    }

    private String resource(String logical) {
        return queue + "." + name(logical);
    }

    private Tool checked(Tool t) {
        var types = new LinkedHashMap<String, ToolContract.Type>();
        for (String k : List.of("offset", "limit"))
            if (t.arguments().containsKey(k)) types.put(k, ToolContract.Type.INTEGER);
        return Tools.checked(Tools.typedFields(t, types), a -> {
            for (String k : List.of("queue", "exchange"))
                if (a.containsKey(k)) try {
                    String v = resource(a.get(k));
                    if (v.getBytes(StandardCharsets.UTF_8).length > 255) throw new IllegalArgumentException();
                } catch (IllegalArgumentException e) {
                    throw ToolInputException.invalid(k, "Exact logical name, lower-case letters, digits, underscore or hyphen; no wildcard.");
                }
            if (a.containsKey("confirm") && !Objects.equals(a.get("confirm"), a.get(a.containsKey("queue") ? "queue" : "exchange")))
                throw ToolInputException.invalid("confirm", "Must exactly match the target resource name.");
            if (a.containsKey("type") && !Set.of("direct", "topic", "fanout", "headers").contains(a.get("type")))
                throw ToolInputException.invalid("type", "direct, topic, fanout or headers.");
            if (a.containsKey("mode") && !Set.of("peek", "consume").contains(a.get("mode")))
                throw ToolInputException.invalid("mode", "peek or consume.");
            for (String k : List.of("routing", "messageId"))
                if (a.containsKey(k) && a.get(k).getBytes(StandardCharsets.UTF_8).length > 255)
                    throw ToolInputException.invalid(k, "AMQP short string at most 255 UTF-8 bytes.");
            for (String k : types.keySet())
                try {
                    integer(a.get(k), k.equals("offset") ? 0 : 1, k.equals("offset") ? 1000000 : 100);
                } catch (IllegalArgumentException e) {
                    throw ToolInputException.invalid(k, k.equals("offset") ? "Integer 0..1000000" : "Integer 1..100");
                }
        });
    }

    private Collection<Tool> management(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(read("amqp.health", "Open AMQP connection and channel without declaring resources", Map.of(), a -> run(ch -> Json.write(Json.map("connected", true, "channelOpen", zero(ch, "isOpen"))), false)));
        t.add(read("amqp.queue_info", "Inspect exact managed custom queue without creating it", Map.of("queue", "logical queue"), a -> run(ch -> {
            Object v = one(ch, "queueDeclarePassive", String.class, resource(a.get("queue")));
            return Json.write(Json.map("messages", zero(v, "getMessageCount"), "consumers", zero(v, "getConsumerCount")));
        }, false)));
        t.add(read("amqp.exchange_info", "Verify exact managed custom exchange exists", Map.of("exchange", "logical exchange"), a -> run(ch -> {
            one(ch, "exchangeDeclarePassive", String.class, resource(a.get("exchange")));
            return Json.write(Json.map("exists", true));
        }, false)));
        if (writes) {
            t.add(write("amqp.queue_create", "Declare durable managed custom queue", Map.of("queue", "logical queue"), a -> run(ch -> {
                invoke(ch, "queueDeclare", new Class<?>[]{String.class, boolean.class, boolean.class, boolean.class, Map.class}, resource(a.get("queue")), true, false, false, Map.of());
                return Json.write(Json.map("declared", true));
            }, false)));
            t.add(write("amqp.exchange_create", "Declare durable managed custom exchange", Map.of("exchange", "logical exchange", "type", "direct/topic/fanout/headers"), a -> {
                String type = a.get("type");
                if (!Set.of("direct", "topic", "fanout", "headers").contains(type))
                    throw new IllegalArgumentException("Exchange type");
                return run(ch -> {
                    invoke(ch, "exchangeDeclare", new Class<?>[]{String.class, String.class, boolean.class}, resource(a.get("exchange")), type, true);
                    return Json.write(Json.map("declared", true));
                }, false);
            }));
            t.add(write("amqp.bind", "Bind managed custom queue and exchange", Map.of("queue", "logical queue", "exchange", "logical exchange", "routing", "routing key"), a -> binding(a, "queueBind")));
            t.add(write("amqp.unbind", "Remove exact queue/exchange binding", Map.of("queue", "logical queue", "exchange", "logical exchange", "routing", "routing key"), a -> binding(a, "queueUnbind")));
            t.add(write("amqp.queue_delete", "Delete custom queue only if empty and unused", Map.of("queue", "logical queue", "confirm", "repeat exact logical queue"), a -> {
                target(a.get("queue"), a.get("confirm"));
                return run(ch -> {
                    Object v = invoke(ch, "queueDelete", new Class<?>[]{String.class, boolean.class, boolean.class}, resource(a.get("queue")), true, true);
                    return Json.write(Json.map("deleted", true, "messages", zero(v, "getMessageCount")));
                }, false);
            }));
            t.add(write("amqp.queue_purge", "Purge ready messages from exact custom queue (irreversible)", Map.of("queue", "logical queue", "confirm", "repeat exact logical queue"), a -> {
                target(a.get("queue"), a.get("confirm"));
                return run(ch -> {
                    Object v = one(ch, "queuePurge", String.class, resource(a.get("queue")));
                    return Json.write(Json.map("purged", zero(v, "getMessageCount")));
                }, false);
            }));
            t.add(write("amqp.exchange_delete", "Delete exact custom exchange only if unused", Map.of("exchange", "logical exchange", "confirm", "repeat exact logical exchange"), a -> {
                target(a.get("exchange"), a.get("confirm"));
                return run(ch -> {
                    invoke(ch, "exchangeDelete", new Class<?>[]{String.class, boolean.class}, resource(a.get("exchange")), true);
                    return Json.write(Json.map("deleted", true));
                }, false);
            }));
            t.add(write("amqp.send", "Publish to exact custom exchange with mandatory routing and confirms", Map.of("exchange", "logical exchange", "routing", "routing key", "payload", "UTF-8 message", "messageId", "stable id (not deduplication)"), a -> run(ch -> publish(ch, resource(a.get("exchange")), a.get("routing"), a), false)));
            t.add(write("amqp.receive", "Read one custom queue message: peek requeues, consume acknowledges", Map.of("queue", "logical queue", "mode", "peek or consume"), a -> {
                String mode = a.get("mode");
                if (!Set.of("peek", "consume").contains(mode)) throw new IllegalArgumentException("Receive mode");
                return run(ch -> {
                    Object msg = invoke(ch, "basicGet", new Class<?>[]{String.class, boolean.class}, resource(a.get("queue")), false);
                    if (msg == null) return Json.write(Json.map("empty", true));
                    long tag = ((Number) zero(zero(msg, "getEnvelope"), "getDeliveryTag")).longValue();
                    byte[] data = (byte[]) zero(msg, "getBody");
                    if (data.length > 16000) {
                        invoke(ch, "basicNack", new Class<?>[]{long.class, boolean.class, boolean.class}, tag, false, true);
                        throw new IllegalStateException("Message too large; requeued");
                    }
                    if (mode.equals("consume"))
                        invoke(ch, "basicAck", new Class<?>[]{long.class, boolean.class}, tag, false);
                    else
                        invoke(ch, "basicNack", new Class<?>[]{long.class, boolean.class, boolean.class}, tag, false, true);
                    return Json.write(Json.map("bodyBase64", Base64.getEncoder().encodeToString(data), "mode", mode, "acknowledged", mode.equals("consume")));
                }, false);
            }));
        }
        return t;
    }

    private String binding(Map<String, String> a, String method) throws Exception {
        return run(ch -> {
            invoke(ch, method, new Class<?>[]{String.class, String.class, String.class}, resource(a.get("queue")), resource(a.get("exchange")), a.get("routing"));
            return Json.write(Json.map("applied", true));
        }, false);
    }

    private static String publish(Object ch, String exchange, String routing, Map<String, String> a) throws Exception {
        zero(ch, "confirmSelect");
        Class<?> callback = Class.forName("com.rabbitmq.client.ReturnCallback");
        AtomicBoolean returned = new AtomicBoolean();
        Object handler = Proxy.newProxyInstance(callback.getClassLoader(), new Class<?>[]{callback}, (obj, method, args) -> {
            if (method.getName().equals("handle")) returned.set(true);
            return null;
        });
        one(ch, "addReturnListener", callback, handler);
        Class<?> props = Class.forName("com.rabbitmq.client.AMQP$BasicProperties"), builderType = Class.forName("com.rabbitmq.client.AMQP$BasicProperties$Builder");
        Object builder = builderType.getConstructor().newInstance();
        one(builder, "messageId", String.class, a.get("messageId"));
        one(builder, "deliveryMode", Integer.class, 2);
        invoke(ch, "basicPublish", new Class<?>[]{String.class, String.class, boolean.class, props, byte[].class}, exchange, routing, true, zero(builder, "build"), a.get("payload").getBytes(StandardCharsets.UTF_8));
        one(ch, "waitForConfirmsOrDie", long.class, 10000L);
        if (returned.get()) throw new IllegalStateException("AMQP message returned as unroutable");
        return Json.write(Json.map("confirmed", true, "messageId", a.get("messageId")));
    }

}
