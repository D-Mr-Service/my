package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Per-route model transport policy. Connector calls outside model scope retain their own limits.
 */
public record ModelTimeouts(int connectMs, int readMs, int totalMs) {
    public static final ModelTimeouts LEGACY = new ModelTimeouts(15000, 45000, 90000);
    private static final ThreadLocal<ModelTimeouts> CURRENT = new ThreadLocal<>();

    public ModelTimeouts {
        if (connectMs < 100 || connectMs > 120000 || readMs < 100 || readMs > 900000 || totalMs < Math.max(connectMs, readMs) || totalMs > 1800000)
            throw new IllegalArgumentException("Invalid model timeout range");
    }

    private static int num(Map<String, Object> m, String k, int fallback) {
        return m.containsKey(k) ? Math.toIntExact(Json.num(m, k)) : fallback;
    }

    public static ModelTimeouts from(Map<String, Object> mapping) {
        var m = mapping.containsKey("timeouts") ? Json.obj(mapping.get("timeouts")) : Map.<String, Object>of();
        if (!Set.of("connectMs", "readMs", "totalMs").containsAll(m.keySet()))
            throw new IllegalArgumentException("Unknown model timeout field");
        return new ModelTimeouts(num(m, "connectMs", 15000), num(m, "readMs", Boolean.TRUE.equals(mapping.get("thinking")) ? 300000 : 120000), num(m, "totalMs", 600000));
    }

    public static com.exchange.dmr.cn.agent.api.Model wrap(com.exchange.dmr.cn.agent.api.Model target, ModelTimeouts timeouts) {
        return new com.exchange.dmr.cn.agent.api.Model() {
            public String identity() {
                return target.identity();
            }

            public long inputUpperBound(Request r) {
                return target.inputUpperBound(r);
            }

            public Reply call(Request r) throws Exception {
                return with(timeouts, () -> target.call(r));
            }
        };
    }

    public static ModelTimeouts current() {
        return CURRENT.get();
    }

    public static <T> T with(ModelTimeouts value, Callable<T> work) throws Exception {
        var old = CURRENT.get();
        CURRENT.set(value);
        try {
            return work.call();
        } finally {
            if (old == null) CURRENT.remove();
            else CURRENT.set(old);
        }
    }
}
