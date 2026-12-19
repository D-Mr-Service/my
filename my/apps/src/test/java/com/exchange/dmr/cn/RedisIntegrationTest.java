package com.exchange.dmr.cn;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.Consumer;
import io.lettuce.core.GeoArgs;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.SetArgs;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TransactionResult;
import io.lettuce.core.XReadArgs;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.pubsub.RedisPubSubAdapter;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisAutoConfiguration;
import org.springframework.boot.autoconfigure.data.redis.RedisProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;

/** Real Redis integration tests. Add your project's package declaration if needed. */
@SpringBootTest(classes = RedisIntegrationTest.RedisOnlyConfig.class,
        webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Execution(ExecutionMode.SAME_THREAD)
@Timeout(90)
class RedisIntegrationTest {
    @Configuration(proxyBeanMethods = false)
    @ImportAutoConfiguration(RedisAutoConfiguration.class)
    static class RedisOnlyConfig {}

    @Autowired StringRedisTemplate template;
    @Autowired RedisProperties properties;

    private static final long TTL = 120;
    private final String prefix = "__ai_it:" + UUID.randomUUID() + ":";
    private final Set<String> keys = new LinkedHashSet<>();
    private RedisClient client;
    private StatefulRedisConnection<String, String> connection;
    private RedisCommands<String, String> r;

    @BeforeAll
    void init() {
        // Read the existing spring.data.redis.* configuration; never embed credentials.
        var builder = RedisURI.Builder.redis(properties.getHost(), properties.getPort())
                .withDatabase(properties.getDatabase())
                .withTimeout(Duration.ofMillis(Math.max(15_000,Objects.requireNonNullElse(properties.getTimeout(), Duration.ofSeconds(5)).toMillis())));
        if (properties.getPassword() != null) {
            if (properties.getUsername() != null) {
                builder.withAuthentication(properties.getUsername(), properties.getPassword());
            } else {
                builder.withPassword(properties.getPassword().toCharArray());
            }
        }
        client = RedisClient.create(builder.build());
        client.setOptions(ClientOptions.builder().socketOptions(SocketOptions.builder()
                .connectTimeout(Duration.ofMillis(Math.max(10_000,Objects.requireNonNullElse(properties.getConnectTimeout(), Duration.ofSeconds(3)).toMillis())))
                .build()).build());
    }

    @BeforeEach
    void open() {
        // New physical connection per test: transactions and unknown commands pin it to primary.
        connection = connect();
        r = connection.sync();
    }

    private static boolean transientConnection(Throwable error) {
        boolean temporary=false;
        for(Throwable t=error;t!=null;t=t.getCause()) {
            if(t instanceof io.lettuce.core.RedisCommandExecutionException)return false;
            if(t instanceof io.lettuce.core.RedisCommandTimeoutException||t instanceof java.net.SocketException||t instanceof java.net.SocketTimeoutException||t instanceof java.io.EOFException||t instanceof java.util.concurrent.TimeoutException)temporary=true;
            if(t.getCause()==t)break;
        }
        return temporary;
    }
    private static void pauseRetry(int attempt,RuntimeException error){
        try{Thread.sleep(300L*(attempt+1));}catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw error;}
    }
    private StatefulRedisConnection<String,String> connect() {
        for(int attempt=0;;attempt++) {
            try{return client.connect();}
            catch(io.lettuce.core.RedisConnectionException e){if(!transientConnection(e)||attempt>=2)throw e;pauseRetry(attempt,e);}
        }
    }
    private String key(String name) { return register(prefix + name); }
    private String protectedKey(String kind, String name) { return register(kind + ":" + prefix + name); }
    private String register(String key) { keys.add(key); return key; }
    private void put(String key, String value) { assertEquals("OK", r.setex(key, TTL, value)); }
    private void expire(String key) { assertTrue(r.expire(key, TTL)); }

    @AfterEach
    void cleanup() {
        // DEL of exact owned keys is idempotent; do not retry workload commands.
        try { if(connection!=null)connection.close(); }
        finally { connection=null; if(!keys.isEmpty())deleteOwnedKeys(); }
    }
    private void deleteOwnedKeys(){
        String[] owned=keys.toArray(String[]::new);
        for(int attempt=0;;attempt++){
            try(var clean=client.connect()){clean.sync().del(owned);keys.clear();return;}
            catch(io.lettuce.core.RedisConnectionException | io.lettuce.core.RedisCommandTimeoutException temporary){
                if(!transientConnection(temporary)||attempt>=2)throw temporary;
                pauseRetry(attempt,temporary);
            }
        }
    }
    @AfterAll
    void shutdown() { if(client!=null)try{if(!keys.isEmpty())deleteOwnedKeys();}finally{client.shutdown();} }

    private static void await(BooleanSupplier predicate, Duration limit) throws InterruptedException {
        long end = System.nanoTime() + limit.toNanos();
        do {
            if (predicate.getAsBoolean()) return;
            Thread.sleep(50);
        } while (System.nanoTime() < end);
        fail("Condition not satisfied within " + limit);
    }

    @Test @DisplayName("01 - Spring Boot connection, ACL authentication and PING")
    void connectionAndSpringTemplate() {
        assertEquals("PONG", r.ping());
        String k = key("spring");
        template.opsForValue().set(k, "中文-Redis", Duration.ofSeconds(TTL));
        assertEquals("中文-Redis", template.opsForValue().get(k));
        assertEquals("中文-Redis", r.get(k));
        assertTrue(Boolean.TRUE.equals(template.delete(k)));
        assertNull(r.get(k));
    }

    @Test @DisplayName("02 - String, MSET/MGET, NX, EXISTS, DEL")
    void strings() {
        String a = key("str:a"), b = key("str:b");
        assertEquals("OK", r.mset(Map.of(a, "one", b, "two")));
        expire(a); expire(b);
        assertEquals(List.of("one", "two"), r.mget(a, b).stream().map(v -> v.getValue()).toList());
        assertNull(r.set(a, "duplicate", SetArgs.Builder.nx().ex(TTL)));
        assertEquals(2L, r.exists(a, b));
        assertEquals(2L, r.del(a, b));
        assertNull(r.get(a));
    }

    @Test @DisplayName("03 - TTL and expiration")
    void ttl() throws InterruptedException {
        String k = key("ttl");
        put(k, "expire");
        assertTrue(r.pttl(k) > 0);
        assertTrue(r.pexpire(k, 700));
        await(() -> r.get(k) == null, Duration.ofSeconds(5));
        assertEquals(-2L, r.ttl(k));
    }

    @Test @DisplayName("04 - Atomic INCR, DECR, INCRBY")
    void counters() {
        String k = key("counter"); put(k, "0");
        assertEquals(1L, r.incr(k));
        assertEquals(11L, r.incrby(k, 10));
        assertEquals(10L, r.decr(k));
        assertEquals("10", r.get(k));
    }

    @Test @DisplayName("05 - Hash")
    void hash() {
        String k = key("hash");
        assertEquals(2L, r.hset(k, Map.of("name", "agent", "count", "1"))); expire(k);
        assertEquals(3L, r.hincrby(k, "count", 2));
        assertEquals(Map.of("name", "agent", "count", "3"), r.hgetall(k));
        assertEquals(1L, r.hdel(k, "name"));
        assertFalse(r.hexists(k, "name"));
    }

    @Test @DisplayName("06 - List / FIFO queue")
    void list() {
        String k = key("list");
        assertEquals(3L, r.rpush(k, "a", "b", "c")); expire(k);
        assertEquals(List.of("a", "b", "c"), r.lrange(k, 0, -1));
        assertEquals("a", r.lpop(k));
        assertEquals("c", r.rpop(k));
        assertEquals(1L, r.llen(k));
    }

    @Test @DisplayName("07 - Set, membership and deduplication")
    void set() {
        String k = key("set");
        assertEquals(2L, r.sadd(k, "a", "b", "a")); expire(k);
        assertEquals(Set.of("a", "b"), r.smembers(k));
        assertTrue(r.sismember(k, "a"));
        assertEquals(1L, r.srem(k, "a"));
        assertEquals(1L, r.scard(k));
    }

    @Test @DisplayName("08 - Sorted Set ranking / scheduling")
    void sortedSet() {
        String k = key("zset");
        r.zadd(k, 20, "b"); expire(k);
        r.zadd(k, 10, "a");
        assertEquals(List.of("a", "b"), r.zrange(k, 0, -1));
        assertEquals(0L, r.zrank(k, "a"));
        assertEquals(20.0, r.zscore(k, "b"), 0.001);
        assertEquals(1L, r.zrem(k, "a"));
    }

    @Test @DisplayName("09 - Bitmap")
    void bitmap() {
        String k = key("bitmap");
        r.setbit(k, 5, 1); expire(k);
        r.setbit(k, 12, 1);
        assertEquals(1L, r.getbit(k, 5));
        assertEquals(0L, r.getbit(k, 6));
        assertEquals(2L, r.bitcount(k));
    }

    @Test @DisplayName("10 - HyperLogLog")
    void hyperLogLog() {
        String k = key("hll");
        r.pfadd(k, "a", "b", "c", "a"); expire(k);
        assertEquals(3L, r.pfcount(k));
    }

    @Test @DisplayName("11 - GEO")
    void geo() {
        String k = key("geo");
        r.geoadd(k, 116.397, 39.908, "a"); expire(k);
        r.geoadd(k, 116.407, 39.908, "b");
        double km = r.geodist(k, "a", "b", GeoArgs.Unit.km);
        assertTrue(km > 0.5 && km < 1.5, "Unexpected distance: " + km);
    }

    @Test @DisplayName("12 - Streams, consumer group and ACK")
    void stream() {
        String k = key("stream"), group = "group";
        String id = r.xadd(k, Map.of("task", "agent-job")); expire(k);
        assertEquals("OK", r.xgroupCreate(XReadArgs.StreamOffset.from(k, "0-0"), group));
        var messages = r.xreadgroup(Consumer.from(group, "worker"),
                XReadArgs.Builder.count(1), XReadArgs.StreamOffset.lastConsumed(k));
        assertEquals(1, messages.size());
        assertEquals(id, messages.getFirst().getId());
        assertEquals("agent-job", messages.getFirst().getBody().get("task"));
        assertEquals(1L, r.xack(k, group, id));
        assertEquals(0L, r.xack(k, group, id));
    }

    @Test @DisplayName("13 - Pub/Sub with independent subscriber")
    void pubSub() throws Exception {
        String channel = prefix + "channel";
        var received = new CompletableFuture<String>();
        try (var subscriber = client.connectPubSub()) {
            subscriber.addListener(new RedisPubSubAdapter<String, String>() {
                @Override public void message(String ch, String value) {
                    if (channel.equals(ch)) received.complete(value);
                }
            });
            subscriber.sync().subscribe(channel);
            assertTrue(r.publish(channel, "event") >= 1);
            assertEquals("event", received.get(5, TimeUnit.SECONDS));
            subscriber.sync().unsubscribe(channel);
        }
    }

    @Test @DisplayName("14 - MULTI / EXEC")
    void transaction() {
        String k = key("tx"); put(k, "0");
        assertEquals("OK", r.multi());
        r.incr(k); r.incrby(k, 2); r.get(k);
        TransactionResult result = r.exec();
        assertFalse(result.wasDiscarded());
        assertEquals(3, result.size());
        assertEquals("3", result.get(2));
        assertEquals("3", r.get(k));
    }

    @Test @DisplayName("15 - WATCH optimistic locking and conflict")
    void watchConflict() {
        String k = key("watch"); put(k, "old");
        assertEquals("OK", r.watch(k));
        try (var other = client.connect()) { other.sync().setex(k, TTL, "changed"); }
        r.multi(); r.setex(k, TTL, "must-not-commit");
        assertTrue(r.exec().wasDiscarded());
        assertEquals("changed", r.get(k));
    }

    @Test @DisplayName("16 - Lua EVAL / SCRIPT LOAD / EVALSHA")
    void lua() {
        String k = key("lua"); put(k, "1");
        String script = "return redis.call('INCRBY', KEYS[1], ARGV[1])";
        assertEquals(3L, (Long) r.eval(script, ScriptOutputType.INTEGER, new String[]{k}, "2"));
        String sha = r.scriptLoad(script);
        assertEquals(6L, (Long) r.evalsha(sha, ScriptOutputType.INTEGER, new String[]{k}, "3"));
        assertEquals("6", r.get(k));
    }

    @Test @DisplayName("17 - Distributed lock: NX/PX and owner-only release")
    void distributedLock() {
        String k = protectedKey("lock", "task");
        String owner = UUID.randomUUID().toString();
        assertEquals("OK", r.set(k, owner, SetArgs.Builder.nx().px(30_000)));
        String release = "if redis.call('GET',KEYS[1]) == ARGV[1] then " +
                "return redis.call('DEL',KEYS[1]) else return 0 end";
        try (var other = client.connect()) {
            assertNull(other.sync().set(k, "other", SetArgs.Builder.nx().px(30_000)));
            assertEquals(0L, (Long) other.sync().eval(release, ScriptOutputType.INTEGER, new String[]{k}, "other"));
        }
        assertEquals(owner, r.get(k));
        assertEquals(1L, (Long) r.eval(release, ScriptOutputType.INTEGER, new String[]{k}, owner));
        assertNull(r.get(k));
    }

    @Test @DisplayName("18 - Atomic fixed-window rate limit with Lua")
    void rateLimit() {
        String k = protectedKey("quota", "request");
        String script = "local n=redis.call('INCR',KEYS[1]); " +
                "if n==1 then redis.call('PEXPIRE',KEYS[1],ARGV[1]) end; " +
                "if n<=tonumber(ARGV[2]) then return 1 else return 0 end";
        for (long expected : new long[]{1, 1, 1, 0}) {
            assertEquals(expected, (Long) r.eval(script, ScriptOutputType.INTEGER, new String[]{k}, "60000", "3"));
        }
        assertTrue(r.pttl(k) > 0);
        assertEquals("4", r.get(k));
    }

    @Test @DisplayName("19 - Pipelined asynchronous commands")
    void pipeline() throws Exception {
        String k = key("pipeline"); put(k, "0");
        var async = connection.async();
        var futures = new ArrayList<CompletableFuture<Long>>();
        for (int i = 0; i < 20; i++) futures.add(async.incr(k).toCompletableFuture());
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).get(15, TimeUnit.SECONDS);
        for (int i = 0; i < 20; i++) assertEquals(i + 1L, futures.get(i).join());
        assertEquals("20", r.get(k));
    }

    @Test @DisplayName("20 - Concurrent atomic counters, four connections")
    void concurrency() throws Exception {
        String k = key("concurrent"); put(k, "0");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            var tasks = new ArrayList<Callable<Void>>();
            for (int i = 0; i < 4; i++) tasks.add(() -> {
                try (var c = client.connect()) {
                    for (int j = 0; j < 10; j++) c.sync().incr(k);
                }
                return null;
            });
            for (var f : pool.invokeAll(tasks, 25, TimeUnit.SECONDS)) f.get();
            assertEquals("40", r.get(k));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(5, TimeUnit.SECONDS));
        }
    }

    @Test @DisplayName("21 - Read-after-write, replication WAIT and primary INFO")
    void replication() {
        String k = key("replication");
        // Read from separate connections before WAIT (WAIT itself pins its connection to primary).
        try (var reader = client.connect()) {
            for (int i = 0; i < 8; i++) {
                String value = "v" + i; put(k, value);
                assertEquals(value, reader.sync().get(k));
            }
        }
        assertTrue(r.waitForReplication(1, 3000) >= 1, "No replica acknowledged the write");
        String info = r.info("replication");
        assertTrue(info.lines().anyMatch("role:master"::equals));
        int replicas = info.lines().filter(s -> s.startsWith("connected_slaves:"))
                .mapToInt(s -> Integer.parseInt(s.substring(s.indexOf(':') + 1).trim()))
                .findFirst().orElse(0);
        assertTrue(replicas >= 1);
        // These assertions verify results and replication, not the physical node serving GET.
    }

    @Test @DisplayName("22 - ACL prevents administrative CONFIG GET")
    void acl() {
        // Read-only administrative probe: does not alter any configuration.
        var error = assertThrows(RedisCommandExecutionException.class, () -> r.configGet("maxmemory"));
        assertTrue(error.getMessage().contains("NOPERM"));
    }

    @Test @DisplayName("23 - Blocking list consumer and independent producer")
    void blockingQueue() throws Exception {
        String k = key("blocking");
        var pending = connection.async().blpop(3L, k);
        try (var producer = client.connect()) {
            // Use a different connection: the consumer may be blocked on the primary.
            producer.sync().rpush(k, "job");
            // The key might already have disappeared when BLPOP consumes the only item.
            producer.sync().expire(k, TTL);
            var item = pending.get(5, TimeUnit.SECONDS);
            assertTrue(item.hasValue());
            assertEquals(k, item.getKey());
            assertEquals("job", item.getValue());
        }
    }

    @Test @DisplayName("24 - AOF configuration and memory policy (read-only INFO)")
    void persistenceAndMemoryPolicy() {
        String k = key("persistence"); put(k, "persisted-value");
        String info = r.info("persistence");
        assertTrue(info.lines().anyMatch("aof_enabled:1"::equals), "AOF not enabled");
        assertTrue(info.lines().anyMatch("aof_last_write_status:ok"::equals), "AOF write status not OK");
        assertTrue(info.lines().anyMatch("rdb_last_bgsave_status:ok"::equals), "RDB status not OK");
        String memory = r.info("memory");
        assertTrue(memory.lines().anyMatch("maxmemory_policy:noeviction"::equals));
        // INFO alone is not a crash recovery / restart durability test.
    }
}
