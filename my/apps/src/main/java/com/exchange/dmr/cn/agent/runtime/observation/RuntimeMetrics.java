package com.exchange.dmr.cn.agent.runtime.observation;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;

/**
 * Process-local, bounded stage timings. No content, credential or request identifier recorded.
 */
public final class RuntimeMetrics {
    private static final Set<String> STAGES = Set.of("modelWithBudget", "action", "context", "checkpoint", "uiRead", "submitCommit");

    private static final class Sample {
        final LongAdder count = new LongAdder(), nanos = new LongAdder();
        final AtomicLong max = new AtomicLong(), last = new AtomicLong();
    }

    private final Map<String, Sample> data = new ConcurrentHashMap<>();

    public void record(String stage, long nanos) {
        if (!STAGES.contains(stage)) return;
        var s = data.computeIfAbsent(stage, k -> new Sample());
        long n = Math.max(0, nanos);
        s.count.increment();
        s.nanos.add(n);
        s.last.set(n);
        s.max.accumulateAndGet(n, Math::max);
    }

    public Map<String, Object> snapshot() {
        var out = new TreeMap<String, Object>();
        data.forEach((k, s) -> {
            long n = s.count.sum(), total = s.nanos.sum();
            out.put(k, Json.map("count", n, "meanMs", n == 0 ? 0 : total / n / 1_000_000, "lastMs", s.last.get() / 1_000_000, "maxMs", s.max.get() / 1_000_000, "totalMs", total / 1_000_000));
        });
        return out;
    }
}
