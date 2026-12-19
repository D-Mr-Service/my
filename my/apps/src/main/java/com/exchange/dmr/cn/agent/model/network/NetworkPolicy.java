package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Sticky ordered proxy pool; fixed means never rotate and never open a proxy breaker on this route.
 */
public record NetworkPolicy(List<String> proxyIds, boolean proxyRotate, boolean enabled, int weight,
                            int failureThreshold, int cooldownSeconds, int maxConcurrent) {
    public static final Set<String> FIELDS = Set.of("proxyIds", "proxyRotate", "enabled", "weight", "failureThreshold", "cooldownSeconds", "maxConcurrent");

    public NetworkPolicy {
        proxyIds = List.copyOf(proxyIds);
        if (proxyIds.size() > 100 || new HashSet<>(proxyIds).size() != proxyIds.size())
            throw new IllegalArgumentException("Duplicate/too many proxy IDs");
        proxyIds.forEach(ProxySpec::validId);
        if (!proxyRotate && proxyIds.size() > 1)
            throw new IllegalArgumentException("Fixed route requires at most one proxy");
        if (weight < 1 || weight > 1000 || failureThreshold < 1 || failureThreshold > 100 || cooldownSeconds < 1 || cooldownSeconds > 3600 || maxConcurrent < 1 || maxConcurrent > 1000)
            throw new IllegalArgumentException("Network policy limits");
    }

    private static boolean flag(Map<String, Object> m, String k, boolean d) {
        if (!m.containsKey(k)) return d;
        if (!(m.get(k) instanceof Boolean b)) throw new IllegalArgumentException(k);
        return b;
    }

    private static int num(Map<String, Object> m, String k, int d) {
        return m.containsKey(k) ? Math.toIntExact(Json.num(m, k)) : d;
    }

    public static NetworkPolicy from(Map<String, Object> m) {
        var ids = new ArrayList<String>();
        if (m.containsKey("proxyIds")) {
            if (!(m.get("proxyIds") instanceof List<?> l)) throw new IllegalArgumentException("proxyIds list");
            for (Object o : l) {
                if (!(o instanceof String s)) throw new IllegalArgumentException("Proxy ID");
                ids.add(s);
            }
        }
        return new NetworkPolicy(ids, flag(m, "proxyRotate", false), flag(m, "enabled", true), num(m, "weight", 1), num(m, "failureThreshold", 3), num(m, "cooldownSeconds", 60), num(m, "maxConcurrent", 8));
    }

    public Map<String, Object> publicManifest() {
        return Json.map("proxyIds", proxyIds, "proxyRotate", proxyRotate, "enabled", enabled, "weight", weight, "failureThreshold", failureThreshold, "cooldownSeconds", cooldownSeconds, "maxConcurrent", maxConcurrent);
    }
}
