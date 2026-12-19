package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.LongAdder;

/**
 * Optional acceleration only. SQL remains authoritative; cache never drives execution or replay.
 */
public final class ChatEventCache implements AutoCloseable {
    public interface Redis {
        String get(String key) throws Exception;

        void set(String key, String value) throws Exception;
    }

    private record Item(int seq, Map<String, Object> event, int size) {
    }

    private static final int MAX_BYTES = 8 * 1024 * 1024, MAX_TASKS = 128, MAX_PER_TASK = 128;
    private final LinkedHashMap<String, ArrayDeque<Item>> live = new LinkedHashMap<>(16, .75f, true);
    private int bytes;
    private volatile Redis redis;
    private volatile long retryAt;
    private final LongAdder hits = new LongAdder(), redisHits = new LongAdder(), misses = new LongAdder(), failures = new LongAdder();
    private final ThreadPoolExecutor io = new ThreadPoolExecutor(2, 2, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(32), r -> {
        var t = new Thread(r, "agent-ui-cache");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.AbortPolicy());

    public void redis(Redis backend) {
        redis = backend;
        retryAt = 0;
    }

    public synchronized void append(String task, int seq, Map<String, Object> event) {
        int size = event == null ? 32 : Json.write(event).length() * 2 + 128;
        if (size > MAX_BYTES / 4) {
            discard(task);
            return;
        }
        var q = live.get(task);
        if (q != null && !q.isEmpty() && q.getLast().seq() + 1 != seq) {
            discard(task);
            q = null;
        }
        if (q == null) {
            q = new ArrayDeque<>();
            live.put(task, q);
        }
        q.addLast(new Item(seq, event, size));
        bytes += size;
        while (q.size() > MAX_PER_TASK) bytes -= q.removeFirst().size();
        while (bytes > MAX_BYTES || live.size() > MAX_TASKS) discard(live.keySet().iterator().next());
    }

    public synchronized void invalidate(String task) {
        discard(task);
    }

    private void discard(String task) {
        var q = live.remove(task);
        if (q != null) for (var i : q) bytes -= i.size();
    }

    public synchronized Map<String, Object> livePage(String task, int after, int limit) {
        var q = live.get(task);
        if (q == null || q.isEmpty() || after < q.getFirst().seq() - 1 || after > q.getLast().seq()) {
            misses.increment();
            return null;
        }
        var events = new ArrayList<Map<String, Object>>();
        int cursor = after, seen = 0, size = 0;
        boolean more = false;
        for (var i : q) {
            if (i.seq() <= after) continue;
            if (seen >= limit || (seen > 0 && size + i.size() > 1_200_000)) {
                more = true;
                break;
            }
            seen++;
            size += i.size();
            cursor = i.seq();
            if (i.event() != null) events.add(i.event());
        }
        hits.increment();
        return Json.map("events", events, "cursor", cursor, "more", more);
    }

    private boolean available() {
        return redis != null && System.currentTimeMillis() >= retryAt;
    }

    private void failed() {
        failures.increment();
        retryAt = System.currentTimeMillis() + 30_000;
    }

    public Map<String, Object> read(String key) {
        if (!available()) return null;
        Future<String> f = null;
        try {
            Redis b = redis;
            f = io.submit(() -> b.get(key));
            String raw = f.get(1500, TimeUnit.MILLISECONDS);
            if (raw == null || raw.length() > 1_200_000) return null;
            var p = Json.obj(Json.parse(raw));
            if (!(p.get("events") instanceof List<?>) || !(p.get("cursor") instanceof Long) || !(p.get("more") instanceof Boolean))
                return null;
            redisHits.increment();
            return p;
        } catch (InterruptedException e) {
            if (f != null) f.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (Exception e) {
            if (f != null) f.cancel(true);
            failed();
            return null;
        }
    }

    public void write(String key, Map<String, Object> value) {
        if (!available()) return;
        String raw = Json.write(value);
        if (raw.length() > 1_200_000) return;
        try {
            Redis b = redis;
            io.execute(() -> {
                try {
                    b.set(key, raw);
                } catch (Exception e) {
                    failed();
                }
            });
        } catch (RejectedExecutionException ignored) {
        }
    }

    public synchronized Map<String, Object> stats() {
        return Json.map("redisConfigured", redis != null, "redisCoolingDown", System.currentTimeMillis() < retryAt, "localHits", hits.sum(), "redisHits", redisHits.sum(), "misses", misses.sum(), "failures", failures.sum(), "localBytes", bytes);
    }

    @Override
    public void close() {
        io.shutdownNow();
    }
}
