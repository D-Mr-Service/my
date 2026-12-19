package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Bounded background indexing; restart safely scans cached pages, never repeats an unknown embedding send.
 */
public final class AutoKnowledgeIndexer implements AutoCloseable {
    private final KnowledgePages store;
    private final java.util.function.Supplier<VectorKnowledgeIndex> vectors;
    private VectorKnowledgeIndex lastVector;
    private final ScheduledExecutorService scheduler;
    private String last = "", active = "";
    private int offset = 0;

    public AutoKnowledgeIndexer(KnowledgePages store, VectorKnowledgeIndex vector, boolean enabled) {
        this(store, () -> vector, enabled);
    }

    public AutoKnowledgeIndexer(KnowledgePages store, java.util.function.Supplier<VectorKnowledgeIndex> vectors, boolean enabled) {
        this.store = store;
        this.vectors = vectors;
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agent-knowledge-index");
            t.setDaemon(true);
            return t;
        });
        if (enabled) scheduler.scheduleWithFixedDelay(() -> {
            try {
                tick(4);
            } catch (Exception e) {
                System.err.println("Agent indexing deferred: " + e.getClass().getSimpleName());
            }
        }, 3, 10, TimeUnit.SECONDS);
    }

    public synchronized int tick(int pages) throws Exception {
        if (pages < 1 || pages > 20) throw new IllegalArgumentException("Index batch");
        var vector = Objects.requireNonNull(vectors.get());
        if (vector != lastVector) {
            lastVector = vector;
            last = "";
            active = "";
            offset = 0;
        }
        int count = 0;
        while (count < pages) {
            if (active.isEmpty()) {
                var docs = store.documentsAfter(last, 1);
                if (docs.isEmpty()) {
                    last = "";
                    break;
                }
                active = docs.getFirst();
                offset = 0;
            }
            try {
                var r = Json.obj(Json.parse(vector.index(active, offset)));
                int next = ((Number) r.get("nextOffset")).intValue(), total = ((Number) r.get("total")).intValue();
                count++;
                if (next >= total || next <= offset) {
                    last = active;
                    active = "";
                    offset = 0;
                } else offset = next;
            } catch (Exception ex) {
                last = active;
                active = "";
                offset = 0;
                throw ex;
            }
        }
        return count;
    }

    @Override
    public void close() {
        scheduler.shutdownNow();
    }
}
