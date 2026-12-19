package com.exchange.dmr.cn.agent.runtime.event;

import com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry;
import com.exchange.dmr.cn.agent.runtime.service.ManagedAgentService;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Background DB inbox polling is deterministic. The model runs only when a trusted event wakes a waiting task.
 */
public final class EventDispatcher implements AutoCloseable {
    private final ScheduledExecutorService executor, maintenance;

    public EventDispatcher(ManagedAgentService agent, ModelRouteRegistry routes, boolean enabled) {
        executor = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "agent-event-dispatch");
            t.setDaemon(true);
            return t;
        });
        maintenance = Executors.newSingleThreadScheduledExecutor(r -> {
            var t = new Thread(r, "agent-maintenance");
            t.setDaemon(true);
            return t;
        });
        if (enabled) executor.scheduleWithFixedDelay(() -> {
            try {
                if (!routes.isEmpty()) agent.dispatchEvent(routes::byIdentity);
            } catch (Exception e) {
                System.err.println("Agent event dispatch: " + e.getClass().getSimpleName());
            }
        }, 2, 2, TimeUnit.SECONDS);
        {
            maintenance.scheduleWithFixedDelay(() -> {
                try {
                    agent.maintainCheckpoints();
                } catch (Exception e) {
                    System.err.println("Checkpoint migration: " + e.getClass().getSimpleName());
                }
            }, 10, 10, TimeUnit.SECONDS);
            maintenance.scheduleWithFixedDelay(() -> {
                try {
                    agent.maintainUsage();
                } catch (Exception e) {
                    System.err.println("Usage maintenance: " + e.getClass().getSimpleName());
                }
            }, 30, 60, TimeUnit.SECONDS);
            maintenance.scheduleWithFixedDelay(() -> {
                try {
                    agent.maintainBusinessOutbox();
                } catch (Exception e) {
                    System.err.println("Business outbox: " + e.getClass().getSimpleName());
                }
            }, 5, 5, TimeUnit.SECONDS);
        }
    }

    public void close() {
        executor.shutdownNow();
        maintenance.shutdownNow();
    }
}
