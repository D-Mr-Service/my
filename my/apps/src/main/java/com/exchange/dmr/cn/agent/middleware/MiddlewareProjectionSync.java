package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;
import com.exchange.dmr.cn.agent.runtime.chat.ChatEventCache;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/**
 * Owner-only read projection. PostgreSQL remains authoritative; no cache value is used to authorize or execute a task.
 */
public final class MiddlewareProjectionSync implements AutoCloseable {
    @FunctionalInterface
    public interface Read {
        String get() throws Exception;
    }

    @FunctionalInterface
    public interface MetadataSink {
        void put(String id, String json) throws Exception;
    }

    private record Entry(String value, long at, long generation, int bytes) {
    }

    private static final int MAX_ENTRIES = 128, MAX_BYTES = 8 * 1024 * 1024, MAX_VALUE = 600_000;
    private final byte[] macKey = new byte[32];
    private final String prefix, scope;
    private final Map<String, Entry> entries = new LinkedHashMap<>(32, .75f, true);
    private final Set<String> refreshing = ConcurrentHashMap.newKeySet();
    private int bytes;
    private long generation;
    private final LinkedHashMap<String, Long> indexedVersions = new LinkedHashMap<>(32, .75f, true);
    private final Set<String> indexing = ConcurrentHashMap.newKeySet();
    private volatile ProjectionOutbox.Sink durableEs;
    private volatile long outboxRedisRetryAt, outboxEsRetryAt;
    private final LongAdder durableDelivered = new LongAdder(), durableErrors = new LongAdder();
    private volatile ChatEventCache.Redis redis;
    private volatile MetadataSink es;
    private volatile long redisRetryAt, esRetryAt;
    private final LongAdder hits = new LongAdder(), staleHits = new LongAdder(), misses = new LongAdder(), redisHits = new LongAdder(), errors = new LongAdder(), indexed = new LongAdder(), dropped = new LongAdder();
    private final ThreadPoolExecutor refreshPool = pool("agent-ui-refresh", 2, 32), redisPool = pool("agent-ui-redis", 1, 32), esPool = pool("agent-ui-es", 1, 64);

    private static ThreadPoolExecutor pool(String name, int n, int q) {
        return new ThreadPoolExecutor(n, n, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(q), r -> {
            var t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    public MiddlewareProjectionSync(String tenant) {
        scope = tenant;
        prefix = "agent-ui:v14:" + tenant + ":" + UUID.randomUUID() + ":";
        new java.security.SecureRandom().nextBytes(macKey);
    }

    public void redis(ChatEventCache.Redis r) {
        redis = r;
    }

    public void metadata(MetadataSink sink) {
        es = sink;
    }

    public void durableMetadata(ProjectionOutbox.Sink sink) {
        durableEs = sink;
    }

    /**
     * One bounded drain per configured sink. Versioned Redis cache keys cannot overwrite newer values.
     */
    public void drain(ProjectionOutbox outbox) {
        long now = System.currentTimeMillis();
        var r = redis;
        var e = durableEs;
        if (r != null && now >= outboxRedisRetryAt) {
            try {
                durableDelivered.add(outbox.drain(ProjectionOutbox.Target.REDIS, (event, body) -> r.set("agent-ui:projection:v20:" + scope + ":" + event.task() + ":" + event.version(), body), 4));
            } catch (Exception x) {
                durableErrors.increment();
                outboxRedisRetryAt = now + 30_000;
            }
        }
        if (e != null && now >= outboxEsRetryAt) {
            try {
                durableDelivered.add(outbox.drain(ProjectionOutbox.Target.ES, e, 4));
            } catch (Exception x) {
                durableErrors.increment();
                outboxEsRetryAt = now + 30_000;
            }
        }
    }

    public synchronized void invalidate() {
        generation++;
        entries.clear();
        bytes = 0;
    }

    private synchronized long stamp() {
        return generation;
    }

    private synchronized Entry entry(String key) {
        return entries.get(key);
    }

    private static String digest(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String signature(String key, long at, String value) {
        try {
            var mac = javax.crypto.Mac.getInstance("HmacSHA256");
            mac.init(new javax.crypto.spec.SecretKeySpec(macKey, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((key + "\n" + at + "\n" + value).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String redisKey(String key, long g) {
        return prefix + g + ":" + digest(key);
    }

    private synchronized boolean remember(String key, Entry e) {
        if (e.generation() != generation || e.bytes() > MAX_VALUE) return false;
        var prior = entries.put(key, e);
        if (prior != null) bytes -= prior.bytes();
        bytes += e.bytes();
        while (entries.size() > MAX_ENTRIES || bytes > MAX_BYTES) {
            var k = entries.keySet().iterator().next();
            bytes -= entries.remove(k).bytes();
        }
        return true;
    }

    private void mirror(String key, Entry e) {
        var b = redis;
        if (b == null || System.currentTimeMillis() < redisRetryAt || !SourcePolicy.safe(e.value())) return;
        try {
            redisPool.execute(() -> {
                try {
                    if (stamp() == e.generation())
                        b.set(redisKey(key, e.generation()), Json.write(Json.map("at", e.at(), "value", e.value(), "signature", signature(redisKey(key, e.generation()), e.at(), e.value()))));
                } catch (Exception ex) {
                    errors.increment();
                    redisRetryAt = System.currentTimeMillis() + 30_000;
                }
            });
        } catch (RejectedExecutionException ex) {
            dropped.increment();
        }
    }

    private Entry fromRedis(String key, long g, long maxAge) {
        var b = redis;
        if (b == null || System.currentTimeMillis() < redisRetryAt) return null;
        Future<String> f = null;
        try {
            f = redisPool.submit(() -> b.get(redisKey(key, g)));
            String raw = f.get(120, TimeUnit.MILLISECONDS);
            if (raw == null || raw.length() > MAX_VALUE * 2) return null;
            var p = Json.obj(Json.parse(raw));
            long at = Json.num(p, "at"), age = System.currentTimeMillis() - at;
            String value = Json.str(p, "value");
            if (!MessageDigest.isEqual(signature(redisKey(key, g), at, value).getBytes(StandardCharsets.US_ASCII), Json.str(p, "signature").getBytes(StandardCharsets.US_ASCII)))
                return null;
            if (age < 0 || age > maxAge || value.length() * 2 > MAX_VALUE) return null;
            Json.parse(value);
            var e = new Entry(value, at, g, value.length() * 2);
            if (!remember(key, e)) return null;
            redisHits.increment();
            return e;
        } catch (InterruptedException ex) {
            if (f != null) f.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception ex) {
            if (f != null) f.cancel(true);
            errors.increment();
            redisRetryAt = System.currentTimeMillis() + 10_000;
            return null;
        }
    }

    private String load(String key, long g, Read source) throws Exception {
        String value = source.get(); // do not cache failure envelopes or non-JSON responses
        try {
            Object decoded = Json.parse(value);
            if (decoded instanceof Map<?, ?> m && Set.of("FAILURE", "UNKNOWN").contains(String.valueOf(m.get("status"))))
                return value;
        } catch (Exception invalid) {
            return value;
        }
        var e = new Entry(value, System.currentTimeMillis(), g, value.length() * 2);
        if (remember(key, e)) mirror(key, e);
        return value;
    }

    private void refresh(String key, long g, Read source) {
        if (!refreshing.add(key)) return;
        try {
            refreshPool.execute(() -> {
                try {
                    if (stamp() == g) load(key, g, source);
                } catch (Exception ex) {
                    errors.increment();
                } finally {
                    refreshing.remove(key);
                }
            });
        } catch (RejectedExecutionException ex) {
            refreshing.remove(key);
            dropped.increment();
        }
    }

    /**
     * Prewarm hot pages without blocking UI or execution.
     */
    public void warm(String key, long ageMs, Read source) {
        var e = entry(key);
        if (e == null || System.currentTimeMillis() - e.at() > ageMs) refresh(key, stamp(), source);
    }

    /**
     * fresh bypass is used by explicit reloads / read-after-write checks. Cache age is bounded.
     */
    public String read(String key, long freshMs, long maxAgeMs, boolean fresh, Read source) throws Exception {
        long g = stamp();
        if (!fresh) {
            var e = entry(key);
            if (e == null) e = fromRedis(key, g, maxAgeMs);
            if (e != null && e.generation() == g) {
                long age = System.currentTimeMillis() - e.at();
                if (age >= 0 && age <= maxAgeMs) {
                    if (age > freshMs) {
                        staleHits.increment();
                        refresh(key, g, source);
                    } else hits.increment();
                    return e.value();
                }
            }
        }
        misses.increment();
        return load(key, g, source);
    }

    /**
     * Idempotent, bounded, asynchronous ES projection: IDs/status/timestamps only; never prompt, answer, key or token.
     */
    public void projectTurn(String id, String chat, String state, long updated) {
        var sink = es;
        if (sink == null || System.currentTimeMillis() < esRetryAt) return;
        if (!id.matches("[a-zA-Z0-9_-]{1,80}") || !chat.matches("[a-zA-Z0-9_-]{1,80}") || !Set.of("COMPLETE", "BLOCKED", "WAITING", "CANCELLED", "INTERRUPTED").contains(state))
            return;
        synchronized (indexedVersions) {
            if (indexedVersions.getOrDefault(id, -1L) >= updated) return;
        }
        if (!indexing.add(id)) return;
        String body = Json.write(Json.map("task", id, "chat", chat, "state", state, "updated", updated));
        try {
            esPool.execute(() -> {
                try {
                    if (System.currentTimeMillis() < esRetryAt) return;
                    sink.put(id, body);
                    synchronized (indexedVersions) {
                        indexedVersions.put(id, updated);
                        while (indexedVersions.size() > 512)
                            indexedVersions.remove(indexedVersions.keySet().iterator().next());
                    }
                    indexed.increment();
                } catch (Exception ex) {
                    errors.increment();
                    esRetryAt = System.currentTimeMillis() + 30_000;
                } finally {
                    indexing.remove(id);
                }
            });
        } catch (RejectedExecutionException ex) {
            indexing.remove(id);
            dropped.increment();
        }
    }

    public synchronized Map<String, Object> stats() {
        return Json.map("localEntries", entries.size(), "localBytes", bytes, "hits", hits.sum(), "staleHits", staleHits.sum(), "misses", misses.sum(), "redisHits", redisHits.sum(), "redisConfigured", redis != null, "redisCoolingDown", System.currentTimeMillis() < redisRetryAt, "esConfigured", es != null, "esIndexed", indexed.sum(), "esCoolingDown", System.currentTimeMillis() < esRetryAt, "errors", errors.sum(), "dropped", dropped.sum(), "maxStaleMs", 10000, "authority", "POSTGRESQL", "mode", "DISPLAY_ONLY", "outboxRedisConfigured", redis != null, "outboxEsConfigured", durableEs != null, "outboxDelivered", durableDelivered.sum(), "outboxErrors", durableErrors.sum());
    }

    @Override
    public void close() {
        refreshPool.shutdownNow();
        redisPool.shutdownNow();
        esPool.shutdownNow();
        invalidate();
    }
}
