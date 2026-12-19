package com.exchange.dmr.cn;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.AuthenticationFailureException;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.Delivery;
import com.rabbitmq.client.GetResponse;
import com.rabbitmq.client.ShutdownSignalException;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.amqp.RabbitAutoConfiguration;
import org.springframework.boot.autoconfigure.amqp.RabbitProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.listener.api.ChannelAwareMessageListener;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * Java 21 / Spring Boot 3.4.5 / RabbitMQ 4.2.x integration tests.
 * Uses the real configured AMQP ingress. No production resource is purged,
 * no administrative API is invoked, and no broker is restarted.
 * Run: mvn test -Dtest=RabbitMQIntegrationTest
 */
@SpringBootTest(classes = RabbitMQIntegrationTest.RabbitOnlyConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(value = 90, threadMode = Timeout.ThreadMode.SAME_THREAD)
class RabbitMQIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(RabbitAutoConfiguration.class)
    static class RabbitOnlyConfig {}

    @Autowired RabbitProperties properties;
    @Autowired RabbitTemplate template;

    private static final long WAIT_MS = 15_000;
    private static final int QUEUE_IDLE_MS = 600_000;
    private static final AMQP.BasicProperties PERSISTENT = new AMQP.BasicProperties.Builder()
            .contentType("text/plain").contentEncoding("UTF-8").deliveryMode(2).build();
    private final String prefix = "ai-it-" + UUID.randomUUID().toString().replace("-", "") + "-";
    private final Set<String> queues = new LinkedHashSet<>();
    private final Set<String> exchanges = new LinkedHashSet<>();
    private ConnectionFactory factory;
    private Connection connection;
    private int sequence;

    @BeforeAll
    void init() {
        factory = newFactory();
        // Configure the Spring-managed connection factory too, not just the direct Java client.
        if (template.getConnectionFactory() instanceof org.springframework.amqp.rabbit.connection.CachingConnectionFactory springFactory) {
            ConnectionFactory client = springFactory.getRabbitConnectionFactory();
            client.setConnectionTimeout(Math.max(15_000, client.getConnectionTimeout()));
            client.setHandshakeTimeout(20_000);
            client.setChannelRpcTimeout(15_000);
        }
        assertEquals("ai", factory.getVirtualHost(), "当前部署的 virtual-host 必须为 ai");
        assertNotEquals("guest", factory.getUsername(), "请使用部署时创建的业务账号");
    }

    private ConnectionFactory newFactory() {
        ConnectionFactory f = new ConnectionFactory();
        f.setHost(properties.determineHost());
        f.setPort(properties.determinePort());
        f.setUsername(properties.determineUsername());
        f.setPassword(properties.determinePassword());
        f.setVirtualHost(properties.determineVirtualHost());
        Duration timeout = properties.getConnectionTimeout();
        f.setConnectionTimeout(Math.max(15_000, timeout == null ? 5000 : Math.toIntExact(timeout.toMillis())));
        f.setHandshakeTimeout(20_000);
        f.setChannelRpcTimeout(15_000);
        f.setShutdownTimeout(5_000);
        f.setRequestedHeartbeat(30);
        // Fail rather than masking network errors by automatic recovery during an assertion.
        f.setAutomaticRecoveryEnabled(false);
        f.setTopologyRecoveryEnabled(false);
        return f;
    }

    private Connection connect(String role) throws Exception {
        for(int attempt=0;;attempt++) {
            try{return factory.newConnection(prefix + role);}
            catch(IOException | java.util.concurrent.TimeoutException failure){
                boolean temporary=false;
                for(Throwable t=failure;t!=null;t=t.getCause()){
                    if(t instanceof AuthenticationFailureException || t instanceof com.rabbitmq.client.PossibleAuthenticationFailureException)throw failure;
                    if(t instanceof java.util.concurrent.TimeoutException || t instanceof java.net.SocketException || t instanceof java.net.SocketTimeoutException || t instanceof java.io.EOFException)temporary=true;
                    if(t.getCause()==t)break;
                }
                if(!temporary||attempt>=2)throw failure;
                Thread.sleep(300L*(attempt+1));
            }
        }
    }

    @BeforeEach
    void open() throws Exception { connection = connect("main"); }

    @AfterEach
    void cleanup() throws Exception {
        List<Exception> failures = new ArrayList<>();
        try { if (connection != null && connection.isOpen()) connection.close(); }
        catch (Exception ex) { failures.add(ex); }
        finally { connection = null; }
        if (!queues.isEmpty() || !exchanges.isEmpty()) {
            try (Connection clean = connect("cleanup")) {
                for (String q : List.copyOf(queues)) {
                    try { delete(clean, q, true); queues.remove(q); }
                    catch (Exception ex) { failures.add(new IOException("Cleanup queue: " + q, ex)); }
                }
                for (String e : List.copyOf(exchanges)) {
                    try { delete(clean, e, false); exchanges.remove(e); }
                    catch (Exception ex) { failures.add(new IOException("Cleanup exchange: " + e, ex)); }
                }
            } catch (Exception ex) { failures.add(ex); }
        }
        if (!failures.isEmpty()) {
            IOException ex = new IOException("测试资源清理失败；只检查 ai-it- 前缀的本次资源: " + prefix);
            failures.forEach(ex::addSuppressed);
            throw ex;
        }
    }

    @AfterAll
    void finalCleanup() throws Exception { if(!queues.isEmpty()||!exchanges.isEmpty())cleanup(); }

    private void delete(Connection c, String name, boolean queue) throws Exception {
        assertTrue(name.startsWith(prefix));
        Channel ch = c.createChannel();
        try {
            if (queue) ch.queueDelete(name); else ch.exchangeDelete(name);
        } catch (IOException ex) {
            if (!hasReplyCode(ex, 404)) throw ex;
        } finally { if (ch.isOpen()) ch.close(); }
    }

    private static boolean hasReplyCode(Throwable e, int code) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ShutdownSignalException s) {
                if (s.getReason() instanceof AMQP.Channel.Close c && c.getReplyCode() == code) return true;
                if (s.getReason() instanceof AMQP.Connection.Close c && c.getReplyCode() == code) return true;
            }
        }
        return false;
    }

    private String name(String label) { return prefix + (++sequence) + "-" + label; }
    private String queue(Channel ch, String type, Map<String, Object> extras) throws IOException {
        String q = name(type); queues.add(q);
        Map<String, Object> args = new HashMap<>();
        args.put("x-queue-type", type);
        if (!type.equals("stream")) args.put("x-expires", QUEUE_IDLE_MS);
        args.putAll(extras);
        ch.queueDeclare(q, true, false, false, args);
        return q;
    }
    private String classic(Channel ch) throws IOException { return queue(ch, "classic", Map.of()); }
    private String quorum(Channel ch) throws IOException { return queue(ch, "quorum", Map.of()); }
    private String exchange(Channel ch, String type) throws IOException {
        String ex = name(type); exchanges.add(ex); ch.exchangeDeclare(ex, type, true); return ex;
    }
    private static byte[] bytes(String s) { return s.getBytes(StandardCharsets.UTF_8); }
    private static String text(byte[] b) { return new String(b, StandardCharsets.UTF_8); }
    private static void send(Channel ch, String exchange, String key, String body) throws IOException {
        ch.basicPublish(exchange, key, true, PERSISTENT, bytes(body));
    }
    private static void confirmed(Channel ch) throws Exception { ch.waitForConfirmsOrDie(WAIT_MS); }
    private static GetResponse get(Channel ch, String q) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS);
        do {
            GetResponse m = ch.basicGet(q, false);
            if (m != null) return m;
            Thread.sleep(100);
        } while (System.nanoTime() < deadline);
        throw new AssertionError("No delivery from " + q);
    }
    private static String take(Channel ch, String q) throws Exception {
        GetResponse m = get(ch, q);
        ch.basicAck(m.getEnvelope().getDeliveryTag(), false);
        return text(m.getBody());
    }
    private static Delivery delivery(BlockingQueue<Delivery> inbox) throws InterruptedException {
        Delivery d = inbox.poll(WAIT_MS, TimeUnit.MILLISECONDS);
        assertNotNull(d, "等待 push delivery 超时"); return d;
    }
    private static String consume(Channel ch, String q, BlockingQueue<Delivery> inbox) throws IOException {
        return ch.basicConsume(q, false, (tag, d) -> inbox.add(d), tag -> {});
    }
    private static void ack(Channel ch, Delivery d) throws IOException { ch.basicAck(d.getEnvelope().getDeliveryTag(), false); }

    @Test @Order(1) @DisplayName("01 AMQP 连接、版本与认证")
    void connectionAndAuthentication() throws Exception {
        assertTrue(connection.isOpen());
        assertEquals("RabbitMQ", String.valueOf(connection.getServerProperties().get("product")));
        String version = String.valueOf(connection.getServerProperties().get("version"));
        assertTrue(version.startsWith("4.2."), "预期当前部署的 4.2.x，实际: " + version);
        try (Channel ch = connection.createChannel()) { assertTrue(ch.isOpen()); }
        System.out.printf("RabbitMQ %s, %s:%d, vhost=%s%n", version, factory.getHost(), factory.getPort(), factory.getVirtualHost());
    }

    @Test @Order(2) @DisplayName("02 错误密码拒绝")
    void wrongPassword() {
        ConnectionFactory bad = newFactory(); bad.setPassword(UUID.randomUUID().toString());
        assertThrows(AuthenticationFailureException.class, () -> {
            try (Connection ignored = bad.newConnection(prefix + "invalid-auth")) { /* must fail */ }
        });
    }

    private void connectSpringBeforePublish() throws Exception {
        for (int attempt = 1; ; attempt++) {
            try (org.springframework.amqp.rabbit.connection.Connection ignored = template.getConnectionFactory().createConnection()) { return; }
            catch (org.springframework.amqp.AmqpException failure) {
                boolean temporary = false;
                for (Throwable t = failure; t != null; t = t.getCause()) {
                    if (t instanceof AuthenticationFailureException || t instanceof com.rabbitmq.client.PossibleAuthenticationFailureException || t instanceof javax.net.ssl.SSLException) throw failure;
                    if (t instanceof java.util.concurrent.TimeoutException || t instanceof java.net.SocketTimeoutException || t instanceof java.net.SocketException || t instanceof java.io.EOFException) temporary = true;
                    if (t.getCause() == t) break;
                }
                if (!temporary || attempt >= 3) throw failure;
                System.err.println("Spring AMQP connection establishment retry " + attempt + "/2: " + failure.getClass().getSimpleName());
                Thread.sleep(500L * attempt);
            }
        }
    }

    @Test @Order(3) @DisplayName("03 Spring RabbitTemplate 发布确认与消费")
    void springTemplate() throws Exception {
        connectSpringBeforePublish();
        try (Channel ch = connection.createChannel()) {
            String q = quorum(ch);
            CorrelationData cd = new CorrelationData(UUID.randomUUID().toString());
            template.convertAndSend("", q, "Spring 智能体消息", cd);
            assertTrue(cd.getFuture().get(WAIT_MS, TimeUnit.MILLISECONDS).isAck(),
                    "请启用 publisher-confirm-type: correlated");
            assertNull(cd.getReturned());
            assertEquals("Spring 智能体消息", template.receiveAndConvert(q, WAIT_MS));
            // A missing routing key returns the message even though the exchange confirms it.
            CorrelationData missing = new CorrelationData(UUID.randomUUID().toString());
            template.convertAndSend("", name("missing-routing-key"), "return-me", missing);
            assertTrue(missing.getFuture().get(WAIT_MS, TimeUnit.MILLISECONDS).isAck());
            assertNotNull(missing.getReturned(), "请启用 publisher-returns 和 template.mandatory");
            assertEquals(312, missing.getReturned().getReplyCode());
        }
    }

    @Test @Order(4) @DisplayName("04 默认交换机、Quorum Queue、UTF-8、消息属性")
    void persistentMessage() throws Exception {
        try (Channel p = connection.createChannel(); Connection sub = connect("consumer"); Channel c = sub.createChannel()) {
            String q = quorum(p); p.confirmSelect();
            byte[] payload = bytes("中文任务：自主智能体 🚀");
            AMQP.BasicProperties props = new AMQP.BasicProperties.Builder().deliveryMode(2)
                    .contentType("text/plain").contentEncoding("UTF-8").messageId("m1")
                    .correlationId("trace-1").headers(Map.of("attempt", 1)).build();
            p.basicPublish("", q, true, props, payload); confirmed(p);
            GetResponse m = get(c, q); assertArrayEquals(payload, m.getBody());
            assertEquals(2, m.getProps().getDeliveryMode().intValue());
            assertEquals("m1", m.getProps().getMessageId());
            assertEquals("trace-1", m.getProps().getCorrelationId());
            assertEquals(1, ((Number)m.getProps().getHeaders().get("attempt")).intValue());
            c.basicAck(m.getEnvelope().getDeliveryTag(), false);
            assertNull(c.basicGet(q, false));
        }
    }

    @Test @Order(5) @DisplayName("05 Direct Exchange 精确路由")
    void direct() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ex = exchange(ch, "direct"), a = classic(ch), b = classic(ch);
            ch.queueBind(a, ex, "task.a"); ch.queueBind(b, ex, "task.b");
            ch.confirmSelect(); send(ch, ex, "task.a", "A"); confirmed(ch);
            assertEquals("A", take(ch, a)); assertNull(ch.basicGet(b, false));
        }
    }

    @Test @Order(6) @DisplayName("06 Topic Exchange 通配符")
    void topic() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ex = exchange(ch, "topic"), a = classic(ch), b = classic(ch);
            ch.queueBind(a, ex, "agent.*.done"); ch.queueBind(b, ex, "agent.#");
            ch.confirmSelect(); send(ch, ex, "agent.worker.done", "done");
            send(ch, ex, "agent.worker.step.failed", "failed"); confirmed(ch);
            assertEquals("done", take(ch, a)); assertNull(ch.basicGet(a, false));
            assertEquals("done", take(ch, b)); assertEquals("failed", take(ch, b));
        }
    }

    @Test @Order(7) @DisplayName("07 Fanout Exchange 广播")
    void fanout() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ex = exchange(ch, "fanout"), a = classic(ch), b = quorum(ch);
            ch.queueBind(a, ex, ""); ch.queueBind(b, ex, ""); ch.confirmSelect();
            send(ch, ex, "ignored", "event"); confirmed(ch);
            assertEquals("event", take(ch, a)); assertEquals("event", take(ch, b));
        }
    }

    @Test @Order(8) @DisplayName("08 Headers Exchange 头部匹配")
    void headers() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ex = exchange(ch, "headers"), a = classic(ch), b = classic(ch);
            ch.queueBind(a, ex, "", Map.of("x-match", "all", "kind", "task", "region", "cn"));
            ch.queueBind(b, ex, "", Map.of("x-match", "any", "kind", "other", "region", "cn"));
            ch.confirmSelect();
            ch.basicPublish(ex, "", true, new AMQP.BasicProperties.Builder().deliveryMode(2)
                    .headers(Map.of("kind", "task", "region", "cn")).build(), bytes("match"));
            confirmed(ch); assertEquals("match", take(ch, a)); assertEquals("match", take(ch, b));
        }
    }

    @Test @Order(9) @DisplayName("09 Publisher Confirm + Mandatory 不可路由退回")
    void mandatoryReturn() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ex = exchange(ch, "direct");
            var returned = new CompletableFuture<com.rabbitmq.client.Return>();
            ch.addReturnListener(r -> returned.complete(r));
            ch.confirmSelect(); send(ch, ex, "no-binding", "unroutable"); confirmed(ch);
            var r = returned.get(WAIT_MS, TimeUnit.MILLISECONDS);
            assertEquals(312, r.getReplyCode()); assertEquals(ex, r.getExchange());
            assertEquals("unroutable", text(r.getBody()));
        }
    }

    @Test @Order(10) @DisplayName("10 NACK 重回队列、redelivered、ACK")
    void nackAndRedelivery() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String q = quorum(ch); ch.confirmSelect(); send(ch, "", q, "retry"); confirmed(ch);
            var first = get(ch, q); assertFalse(first.getEnvelope().isRedeliver());
            ch.basicNack(first.getEnvelope().getDeliveryTag(), false, true);
            var again = get(ch, q); assertTrue(again.getEnvelope().isRedeliver());
            assertEquals("retry", text(again.getBody())); ch.basicAck(again.getEnvelope().getDeliveryTag(), false);
            assertNull(ch.basicGet(q, false));
        }
    }

    @Test @Order(11) @DisplayName("11 消费连接关闭后未确认消息重新投递")
    void unackedConnectionClose() throws Exception {
        try (Channel p = connection.createChannel()) {
            String q = quorum(p); p.confirmSelect(); send(p, "", q, "unacked"); confirmed(p);
            try (Connection first = connect("lost-consumer"); Channel c = first.createChannel()) {
                assertEquals("unacked", text(get(c, q).getBody())); // intentionally no ACK
            }
            try (Connection second = connect("new-consumer"); Channel c = second.createChannel()) {
                var m = get(c, q); assertTrue(m.getEnvelope().isRedeliver());
                assertEquals("unacked", text(m.getBody())); c.basicAck(m.getEnvelope().getDeliveryTag(), false);
            }
        }
    }

    @Test @Order(12) @DisplayName("12 Reject + DLX 死信队列")
    void deadLetter() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String dead = quorum(ch);
            String q = queue(ch, "quorum", Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", dead));
            ch.confirmSelect(); send(ch, "", q, "reject-me"); confirmed(ch);
            ch.basicReject(get(ch, q).getEnvelope().getDeliveryTag(), false);
            var m = get(ch, dead); assertEquals("reject-me", text(m.getBody()));
            assertTrue(m.getProps().getHeaders().containsKey("x-death"));
            ch.basicAck(m.getEnvelope().getDeliveryTag(), false);
        }
    }

    @Test @Order(13) @DisplayName("13 消息 TTL + DLX 延迟投递（无需插件）")
    void ttlDelay() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String ready = quorum(ch);
            String delay = queue(ch, "classic", Map.of("x-message-ttl", 1200,
                    "x-dead-letter-exchange", "", "x-dead-letter-routing-key", ready));
            ch.confirmSelect(); long begin = System.nanoTime(); send(ch, "", delay, "delayed"); confirmed(ch);
            assertEquals("delayed", take(ch, ready));
            assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin) >= 1100);
            assertNull(ch.basicGet(delay, false));
        }
    }

    @Test @Order(14) @DisplayName("14 单消息 expiration 与队列清空")
    void messageExpiry() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String dead = classic(ch);
            String q = queue(ch, "classic", Map.of("x-dead-letter-exchange", "", "x-dead-letter-routing-key", dead));
            ch.confirmSelect();
            ch.basicPublish("", q, true, new AMQP.BasicProperties.Builder().deliveryMode(2)
                    .expiration("700").build(), bytes("expire")); confirmed(ch);
            assertEquals("expire", take(ch, dead)); assertNull(ch.basicGet(q, false));
        }
    }

    @Test @Order(15) @DisplayName("15 Push Consumer / Prefetch=1 背压")
    void prefetch() throws Exception {
        try (Channel p = connection.createChannel(); Connection sub = connect("prefetch"); Channel c = sub.createChannel()) {
            String q = quorum(p); p.confirmSelect(); send(p, "", q, "one"); send(p, "", q, "two"); confirmed(p);
            c.basicQos(1); var inbox = new LinkedBlockingQueue<Delivery>(); String tag = consume(c, q, inbox);
            var one = delivery(inbox); assertEquals("one", text(one.getBody()));
            assertNull(inbox.poll(400, TimeUnit.MILLISECONDS), "未 ACK 前不应收到第二条");
            ack(c, one); var two = delivery(inbox); assertEquals("two", text(two.getBody())); ack(c, two);
            c.basicCancel(tag);
        }
    }

    @Test @Order(16) @DisplayName("16 AMQP 事务 Commit / Rollback")
    void transaction() throws Exception {
        try (Channel p = connection.createChannel(); Connection sub = connect("tx-reader"); Channel c = sub.createChannel()) {
            String q = classic(p); p.txSelect();
            send(p, "", q, "rollback"); p.txRollback();
            send(p, "", q, "commit"); p.txCommit();
            assertEquals("commit", take(c, q)); assertNull(c.basicGet(q, false));
        }
    }

    @Test @Order(17) @DisplayName("17 多消费者竞争与消息分配")
    void competingConsumers() throws Exception {
        try (Channel p = connection.createChannel(); Connection a = connect("consumer-a"); Channel ca = a.createChannel();
             Connection b = connect("consumer-b"); Channel cb = b.createChannel()) {
            String q = quorum(p); ca.basicQos(1); cb.basicQos(1);
            var ia = new LinkedBlockingQueue<Delivery>(); var ib = new LinkedBlockingQueue<Delivery>();
            String ta = consume(ca, q, ia), tb = consume(cb, q, ib);
            p.confirmSelect(); send(p, "", q, "A"); send(p, "", q, "B"); confirmed(p);
            var da = delivery(ia); var db = delivery(ib);
            assertEquals(Set.of("A", "B"), new HashSet<>(List.of(text(da.getBody()), text(db.getBody()))));
            ack(ca, da); ack(cb, db); ca.basicCancel(ta); cb.basicCancel(tb);
        }
    }

    @Test @Order(18) @DisplayName("18 并发生产者、批量 Confirm、消息完整性")
    void concurrentPublishers() throws Exception {
        try (Channel reader = connection.createChannel()) {
            String q = quorum(reader); int producers = 3, perProducer = 8;
            try (ExecutorService pool = Executors.newFixedThreadPool(producers)) {
                List<Future<Void>> tasks = new ArrayList<>();
                for (int i = 0; i < producers; i++) {
                    int id = i;
                    tasks.add(pool.submit(() -> {
                        try (Connection c = connect("parallel-" + id); Channel p = c.createChannel()) {
                            p.confirmSelect();
                            for (int j = 0; j < perProducer; j++) send(p, "", q, id + ":" + j);
                            confirmed(p);
                        }
                        return null;
                    }));
                }
                for (Future<Void> f : tasks) f.get(30, TimeUnit.SECONDS);
            }
            Set<String> expected = new HashSet<>(), actual = new HashSet<>();
            for (int i = 0; i < producers; i++) for (int j = 0; j < perProducer; j++) expected.add(i + ":" + j);
            for (int i = 0; i < expected.size(); i++) assertTrue(actual.add(take(reader, q)), "重复消息");
            assertEquals(expected, actual); assertNull(reader.basicGet(q, false));
        }
    }

    @Test @Order(19) @DisplayName("19 Classic Queue 优先级")
    void priority() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String q = queue(ch, "classic", Map.of("x-max-priority", 5)); ch.confirmSelect();
            for (int priority : new int[]{1, 5, 3}) {
                ch.basicPublish("", q, true, new AMQP.BasicProperties.Builder().deliveryMode(2)
                        .priority(priority).build(), bytes("p" + priority));
            }
            confirmed(ch); assertEquals("p5", take(ch, q)); assertEquals("p3", take(ch, q)); assertEquals("p1", take(ch, q));
        }
    }

    @Test @Order(20) @DisplayName("20 队列长度限制与 drop-head")
    void maxLength() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String q = queue(ch, "classic", Map.of("x-max-length", 2, "x-overflow", "drop-head"));
            ch.confirmSelect(); for (int i = 1; i <= 3; i++) send(ch, "", q, "m" + i); confirmed(ch);
            assertEquals("m2", take(ch, q)); assertEquals("m3", take(ch, q)); assertNull(ch.basicGet(q, false));
        }
    }

    @Test @Order(21) @DisplayName("21 Exclusive 临时队列连接生命周期")
    void exclusiveQueue() throws Exception {
        String q = name("exclusive"); queues.add(q);
        try (Connection owner = connect("exclusive-owner"); Channel ch = owner.createChannel()) {
            ch.queueDeclare(q, false, true, true, Map.of("x-queue-type", "classic", "x-expires", QUEUE_IDLE_MS));
            ch.confirmSelect(); send(ch, "", q, "private"); confirmed(ch); assertEquals("private", take(ch, q));
        }
        // Passive declares on a missing queue close that channel. Use a fresh channel each attempt.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        do {
            Channel ch = connection.createChannel();
            try { ch.queueDeclarePassive(q); }
            catch (IOException ex) { if (hasReplyCode(ex, 404)) return; if (!hasReplyCode(ex, 405)) throw ex; }
            finally { if (ch.isOpen()) ch.close(); }
            Thread.sleep(150);
        } while (System.nanoTime() < deadline);
        fail("Exclusive queue not deleted: " + q);
    }

    @Test @Order(22) @DisplayName("22 RPC 请求响应、replyTo 与 correlationId")
    void requestReply() throws Exception {
        try (Channel client = connection.createChannel(); Connection worker = connect("rpc-worker"); Channel server = worker.createChannel()) {
            String req = quorum(client), reply = classic(client), id = UUID.randomUUID().toString();
            client.confirmSelect(); server.confirmSelect();
            client.basicPublish("", req, true, new AMQP.BasicProperties.Builder().deliveryMode(2)
                    .replyTo(reply).correlationId(id).build(), bytes("2+3")); confirmed(client);
            var request = get(server, req); assertEquals("2+3", text(request.getBody()));
            assertEquals(reply, request.getProps().getReplyTo());
            server.basicPublish("", request.getProps().getReplyTo(), true,
                    new AMQP.BasicProperties.Builder().correlationId(request.getProps().getCorrelationId()).build(), bytes("5"));
            confirmed(server); server.basicAck(request.getEnvelope().getDeliveryTag(), false);
            var result = get(client, reply); assertEquals(id, result.getProps().getCorrelationId());
            assertEquals("5", text(result.getBody())); client.basicAck(result.getEnvelope().getDeliveryTag(), false);
        }
    }

    @Test @Order(23) @DisplayName("23 持久化 Quorum 消息跨客户端连接保留")
    void durableReconnect() throws Exception {
        String q;
        try (Connection pub = connect("durable-pub"); Channel p = pub.createChannel()) {
            q = quorum(p); p.confirmSelect(); send(p, "", q, "persisted"); confirmed(p);
        }
        try (Connection sub = connect("durable-sub"); Channel c = sub.createChannel()) {
            c.queueDeclarePassive(q); assertEquals("persisted", take(c, q));
        }
    }

    @Test @Order(24) @DisplayName("24 Single Active Consumer 主消费者切换")
    void singleActiveConsumer() throws Exception {
        try (Channel p = connection.createChannel(); Connection a = connect("sac-a"); Channel ca = a.createChannel();
             Connection b = connect("sac-b"); Channel cb = b.createChannel()) {
            String q = queue(p, "quorum", Map.of("x-single-active-consumer", true));
            ca.basicQos(1); cb.basicQos(1);
            var ia = new LinkedBlockingQueue<Delivery>(); var ib = new LinkedBlockingQueue<Delivery>();
            String ta = consume(ca, q, ia);
            p.confirmSelect(); send(p, "", q, "first"); confirmed(p);
            var first = delivery(ia); assertEquals("first", text(first.getBody())); ack(ca, first);
            String tb = consume(cb, q, ib);
            send(p, "", q, "still-active"); confirmed(p);
            var active = delivery(ia); assertEquals("still-active", text(active.getBody())); ack(ca, active);
            assertNull(ib.poll(300, TimeUnit.MILLISECONDS)); ca.basicCancel(ta);
            send(p, "", q, "after-switch"); confirmed(p);
            var second = delivery(ib); assertEquals("after-switch", text(second.getBody())); ack(cb, second); cb.basicCancel(tb);
        }
    }

    @Test @Order(25) @DisplayName("25 Stream Queue：AMQP 消费与历史消息重放")
    void streamReplay() throws Exception {
        try (Channel p = connection.createChannel()) {
            String q = queue(p, "stream", Map.of("x-max-age", "10m", "x-max-length-bytes", 10_000_000L,
                    "x-stream-max-segment-size-bytes", 1_000_000));
            p.confirmSelect(); send(p, "", q, "s1"); send(p, "", q, "s2"); confirmed(p);
            for (int i = 0; i < 2; i++) {
                try (Connection sub = connect("stream-" + i); Channel c = sub.createChannel()) {
                    c.basicQos(2); var inbox = new LinkedBlockingQueue<Delivery>();
                    String tag = c.basicConsume(q, false, Map.of("x-stream-offset", "first"),
                            (consumerTag, d) -> inbox.add(d), consumerTag -> {});
                    for (String expected : List.of("s1", "s2")) {
                        var d = delivery(inbox); assertEquals(expected, text(d.getBody())); ack(c, d);
                    }
                    c.basicCancel(tag);
                }
            }
        }
    }

    @Test @Order(26) @DisplayName("26 Queue / Exchange 声明、绑定解除与删除")
    void topologyLifecycle() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String q = classic(ch), ex = exchange(ch, "direct");
            ch.exchangeDeclarePassive(ex); ch.queueDeclarePassive(q); ch.queueBind(q, ex, "task");
            ch.confirmSelect(); send(ch, ex, "task", "bound"); confirmed(ch); assertEquals("bound", take(ch, q));
            ch.queueUnbind(q, ex, "task");
            var returned = new CompletableFuture<com.rabbitmq.client.Return>(); ch.addReturnListener(r -> returned.complete(r));
            send(ch, ex, "task", "unbound"); confirmed(ch); assertEquals(312, returned.get(WAIT_MS, TimeUnit.MILLISECONDS).getReplyCode());
            ch.queueDelete(q); ch.exchangeDelete(ex); // names remain registered for idempotent cleanup
        }
        // Check absence on sacrificial channels; 404 is the expected response.
        for (String resource : List.of(queues.iterator().next(), exchanges.iterator().next())) {
            Channel ch = connection.createChannel();
            try {
                IOException ex = assertThrows(IOException.class, () -> {
                    if (queues.contains(resource)) ch.queueDeclarePassive(resource); else ch.exchangeDeclarePassive(resource);
                });
                assertTrue(hasReplyCode(ex, 404), "预期 404 NOT_FOUND");
            } finally { if (ch.isOpen()) ch.close(); }
        }
    }
    @Test @Order(27) @DisplayName("27 Spring Listener Container 手动 ACK")
    void springListener() throws Exception {
        try (Channel ch = connection.createChannel()) {
            String q = quorum(ch);
            var received = new CompletableFuture<String>();
            var listener = new SimpleMessageListenerContainer(template.getConnectionFactory());
            listener.setQueueNames(q);
            listener.setConcurrentConsumers(1);
            listener.setPrefetchCount(1);
            listener.setAcknowledgeMode(AcknowledgeMode.MANUAL);
            listener.setShutdownTimeout(5000);
            listener.setMessageListener((ChannelAwareMessageListener) (message, channel) -> {
                try {
                    channel.basicAck(message.getMessageProperties().getDeliveryTag(), false);
                    received.complete(text(message.getBody()));
                } catch (Exception ex) { received.completeExceptionally(ex); throw ex; }
            });
            try {
                listener.afterPropertiesSet();
                listener.start();
                ch.confirmSelect(); send(ch, "", q, "listener-ack"); confirmed(ch);
                assertEquals("listener-ack", received.get(WAIT_MS, TimeUnit.MILLISECONDS));
            } finally { listener.destroy(); }
            assertNull(ch.basicGet(q, false));
        }
    }
}
