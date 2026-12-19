package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * RabbitMQ carries only a wake hint, never task input or authority. A missed or duplicate hint is harmless.
 */
public final class DispatchWake implements AutoCloseable {
    public interface Broker {
        void publish() throws Exception;

        boolean receive() throws Exception;
    }

    private final Broker broker;
    private final Runnable wake;
    private final ExecutorService listener = Executors.newSingleThreadExecutor(r -> {
        var t = new Thread(r, "agent-mq-wake-listener");
        t.setDaemon(true);
        return t;
    });
    private final ThreadPoolExecutor sender = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(1), r -> {
        var t = new Thread(r, "agent-mq-wake-publisher");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.AbortPolicy());
    private final AtomicBoolean pending = new AtomicBoolean(), closed = new AtomicBoolean();
    private final LongAdder published = new LongAdder(), received = new LongAdder(), failures = new LongAdder();

    public DispatchWake(Broker broker, Runnable wake) {
        this.broker = broker;
        this.wake = wake;
        listener.submit(() -> {
            while (!closed.get()) {
                try {
                    if (broker.receive()) {
                        received.increment();
                        wake.run();
                    } else Thread.sleep(750);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                } catch (Exception e) {
                    failures.increment();
                    try {
                        Thread.sleep(5000);
                    } catch (InterruptedException x) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        });
    }

    public void signal() {
        if (closed.get() || !pending.compareAndSet(false, true)) return;
        try {
            sender.execute(() -> {
                try {
                    broker.publish();
                    published.increment();
                } catch (Exception ex) {
                    failures.increment();
                } finally {
                    pending.set(false);
                }
            });
        } catch (RejectedExecutionException ex) {
            pending.set(false);
            failures.increment();
        }
    }

    public Map<String, Object> stats() {
        return Json.map("configured", true, "published", published.sum(), "received", received.sum(), "failures", failures.sum(), "delivery", "WAKE_HINT_SQL_FALLBACK", "publishedMeaning", "CLIENT_PUBLISH_RETURNED_NOT_BROKER_CONFIRMED");
    }

    @Override
    public void close() {
        closed.set(true);
        listener.shutdownNow();
        sender.shutdownNow();
    }
}
