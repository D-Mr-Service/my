package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Browser-independent FIFO worker scheduler, single JVM. Durable jobs are claimed before execution.
 */
public final class ChatDispatcher implements AutoCloseable {
    @FunctionalInterface
    public interface Operation {
        String run(String name, Map<String, Object> p) throws Exception;
    }

    private final ChatStore store;
    private final AdaptiveSlots slots;
    private final Operation operation;
    private final java.util.function.Predicate<String> cancelRuntime;
    private final ScheduledExecutorService dispatcher = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "agent-chat-dispatch");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private volatile Runnable changed = () -> {
    };
    private volatile java.util.function.Consumer<Map<String, Object>> projected = row -> {
    };
    private volatile com.exchange.dmr.cn.agent.middleware.DispatchWake broker;
    private final AtomicBoolean wakePending = new AtomicBoolean();
    private volatile long lastReconcile;

    private record Pending(String state, Map<String, Object> result, String error, long attempt) {
    }

    private final Map<String, Pending> pending = new ConcurrentHashMap<>();

    public void onChange(Runnable callback, java.util.function.Consumer<Map<String, Object>> projection) {
        changed = callback;
        projected = projection;
    }

    public void broker(com.exchange.dmr.cn.agent.middleware.DispatchWake value) {
        broker = value;
    }

    public Map<String, Object> brokerStats() {
        return broker == null ? Map.of("configured", false, "delivery", "SQL_POLL_FALLBACK") : broker.stats();
    }

    public void wake() {
        if (closed || !wakePending.compareAndSet(false, true)) return;
        try {
            dispatcher.execute(() -> {
                wakePending.set(false);
                pump();
            });
        } catch (RejectedExecutionException ex) {
            wakePending.set(false);
        }
    }

    private void signal() {
        wake();
        var b = broker;
        if (b != null) b.signal();
    }

    private void project(Map<String, Object> row) {
        changed.run();
        try {
            projected.accept(row);
        } catch (RuntimeException ignored) {
        }
    }

    private void persist(String id, Pending p) throws Exception {
        if ("INTERRUPTED".equals(p.state())) {
            var row = store.reconcile(id, p.attempt());
            if (!Set.of("RUNNING", "CANCEL_REQUESTED", "INTERRUPTED").contains(row.get("state"))) {
                project(row);
                return;
            }
        }
        store.finish(id, p.state(), p.result(), p.error(), p.attempt());
        changed.run();
        try {
            projected.accept(store.get(id));
        } catch (Exception ignored) {
        }
    }

    private void finish(String id, Pending p) {
        try {
            persist(id, p);
            pending.remove(id);
        } catch (Exception ex) {
            pending.put(id, p);
            System.err.println("Agent chat result persistence deferred: " + ex.getClass().getSimpleName());
        }
    }

    private void reconcilePending() {
        for (var e : pending.entrySet().stream().limit(256).toList()) {
            try {
                persist(e.getKey(), e.getValue());
                pending.remove(e.getKey(), e.getValue());
            } catch (Exception ignored) {
                continue;
            }
        }
        if (System.currentTimeMillis() - lastReconcile < 30000) return;
        lastReconcile = System.currentTimeMillis();
        try {
            for (String id : store.interruptedTerminal(4)) if (!active.containsKey(id)) project(store.reconcile(id));
            for (var row : store.recentTerminal(20)) projected.accept(row);
        } catch (Exception ignored) {
        }
    }

    private final Map<String, AtomicBoolean> active = new ConcurrentHashMap<>();
    private volatile boolean closed;

    public ChatDispatcher(ChatStore store, AdaptiveSlots slots, Operation operation, java.util.function.Predicate<String> cancelRuntime) throws Exception {
        this.store = store;
        this.slots = slots;
        this.operation = operation;
        this.cancelRuntime = cancelRuntime;
        try {
            store.recover();
        } catch (Exception e) {
            dispatcher.shutdownNow();
            workers.shutdownNow();
            throw e;
        }
        dispatcher.scheduleWithFixedDelay(this::pump, 0, 4, TimeUnit.SECONDS);
    }

    private synchronized void pump() {
        if (closed) return;
        try {
            reconcilePending();
            while (!closed && pending.size() < 240 && slots.availablePermits() > 0) {
                if (!store.hasQueued()) break;
                Map<String, Object> row;
                boolean[] admitted = {false};
                try {
                    row = store.claim(() -> admitted[0] = slots.tryAcquire());
                } catch (Exception e) {
                    if (admitted[0]) slots.release();
                    throw e;
                }
                if (row == null) {
                    if (admitted[0]) slots.release();
                    break;
                }
                changed.run();
                String id = Json.str(row, "id");
                var flag = new AtomicBoolean();
                active.put(id, flag);
                try {
                    workers.submit(() -> {
                        try {
                            slots.runReserved(() -> work(row, flag), flag::get);
                        } finally {
                            if (!closed) wake();
                        }
                    });
                } catch (RejectedExecutionException e) {
                    active.remove(id);
                    slots.release();
                    finish(id, new Pending("INTERRUPTED", null, "Worker unavailable", ChatStore.attempt(row)));
                    break;
                }
            }
        } catch (Exception e) {
            System.err.println("Agent chat dispatch deferred: " + e.getClass().getSimpleName());
        }
    }

    private void work(Map<String, Object> row, AtomicBoolean flag) {
        String id = Json.str(row, "id");
        try {
            if (flag.get()) {
                finish(id, new Pending("CANCELLED", null, null, ChatStore.attempt(row)));
                return;
            }
            var opts = new LinkedHashMap<>(Json.obj(row.get("options")));
            opts.put("task", id);
            String op = Json.str(row, "operation");
            if (op.equals("run")) opts.put("goal", Json.str(row, "goal"));
            var result = Json.obj(Json.parse(operation.run(op, opts)));
            finish(id, new Pending(Json.str(result, "status"), result, null, ChatStore.attempt(row)));
        } catch (Exception ex) {
            System.err.println("Agent chat execution interrupted: " + ex.getClass().getSimpleName() + " SQLState=" + (ex instanceof java.sql.SQLException sql ? sql.getSQLState() : "n/a"));
            finish(id, new Pending("INTERRUPTED", null, "Execution interrupted (" + ex.getClass().getSimpleName() + "); check durable events before resuming. No automatic replay.", ChatStore.attempt(row)));
        } finally {
            active.remove(id);
        }
    }

    private static int num(Map<String, Object> p, String k, int fallback) {
        return p.containsKey(k) ? Math.toIntExact(Json.num(p, k)) : fallback;
    }

    public String operate(String name, Map<String, Object> p) throws Exception {
        Object value = switch (name) {
            case "chat.create" -> store.create(Json.str(p, "chat"), ChatStore.text(p, "title", "New chat"));
            case "chat.list" -> store.list(num(p, "offset", 0), num(p, "limit", 50));
            case "chat.turns" -> store.turns(Json.str(p, "chat"), num(p, "offset", 0), num(p, "limit", 30));
            case "chat.submit" -> {
                var v = store.submit(Json.str(p, "chat"), Json.str(p, "task"), Json.str(p, "prompt"), p);
                changed.run();
                signal();
                yield v;
            }
            case "chat.resume", "chat.extend" -> {
                var v = store.retry(Json.str(p, "task"), name.substring(5), p);
                changed.run();
                signal();
                yield v;
            }
            case "chat.cancel" -> {
                String id = Json.str(p, "task");
                String state;
                synchronized (this) {
                    state = store.cancel(id);
                    var f = active.get(id);
                    if (f != null) f.set(true);
                    if ("CANCEL_REQUESTED".equals(state)) cancelRuntime.test(id);
                }
                yield Json.map("state", state);
            }
            case "chat.archive" -> {
                store.archive(Json.str(p, "chat"));
                yield Json.map("archived", true);
            }
            case "chat.events" -> store.events(Json.str(p, "task"), num(p, "after", 0), num(p, "limit", 20));
            case "chat.failures" -> store.failures(num(p, "offset", 0), num(p, "limit", 30));
            case "chat.result" ->
                    Json.parse(store.result(Json.str(p, "task"), num(p, "seq", 0), num(p, "offset", 0), num(p, "limit", 2000)));
            case "chat.capacity" -> {
                var v = slots.snapshot();
                v.put("cache", store.cacheStats());
                yield v;
            }
            default -> throw new IllegalArgumentException("Unknown chat operation");
        };
        return Json.write(value);
    }

    @Override
    public void close() {
        closed = true;
        var b = broker;
        if (b != null) b.close();
        dispatcher.shutdownNow();
        for (var e : active.entrySet()) {
            e.getValue().set(true);
            cancelRuntime.test(e.getKey());
        }
        workers.shutdown();
        try {
            if (!workers.awaitTermination(10, TimeUnit.SECONDS)) workers.shutdownNow();
        } catch (InterruptedException e) {
            workers.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }
}
