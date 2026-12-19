package com.exchange.dmr.cn.agent.security.data;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy;

import java.util.*;
import java.util.function.LongSupplier;

/**
 * Narrow task-bound Redis string copy. The grant holds only selectors, never plaintext.
 * No arbitrary secret substitution, network destination, or cross-tenant/ task use.
 * A reference is one-use, process-local and invalidated by policy revision.
 */
public final class SecretReferenceVault {
    private record Grant(String task, String from, String to, int ttl, long revision, long expires) {
    }

    private final Map<String, Grant> grants = new LinkedHashMap<>();
    private final AiDataGuard guard;
    private final LongSupplier clock;

    public SecretReferenceVault(AiDataGuard guard) {
        this(guard, System::currentTimeMillis);
    }

    public SecretReferenceVault(AiDataGuard guard, LongSupplier clock) {
        this.guard = Objects.requireNonNull(guard);
        this.clock = Objects.requireNonNull(clock);
    }

    private void prune() {
        long now = clock.getAsLong();
        grants.values().removeIf(g -> g.expires() <= now);
    }

    private static void key(String value) {
        if (value == null || value.isBlank() || value.length() > 200 || value.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException("Invalid relative Redis key");
    }

    public synchronized Map<String, Object> create(String task, String from, String to, int ttl) throws Exception {
        if (!task.matches("[A-Za-z0-9_-]{1,80}") || ttl < 1 || ttl > 3600)
            throw new IllegalArgumentException("Grant scope or TTL");
        key(from);
        key(to);
        if (from.equals(to)) throw new IllegalArgumentException("Source and destination must differ");
        var policy = guard.policy();
        if (!policy.matches(from) || !policy.matches(to))
            throw new IllegalArgumentException("Both keys must match current redaction rules");
        prune();
        if (grants.size() >= 64) throw new IllegalStateException("Reference limit");
        String id = "ref_" + UUID.randomUUID().toString().replace("-", "");
        long expires = clock.getAsLong() + 300_000;
        grants.put(id, new Grant(task, from, to, ttl, policy.revision(), expires));
        return Json.map("reference", id, "task", task, "expires", expires, "tool", "reference.copy_redis", "state", "READY", "oneUse", true);
    }

    public synchronized List<Map<String, Object>> list(String task) {
        prune();
        return grants.entrySet().stream().filter(e -> task.equals(e.getValue().task())).map(e -> Json.map("reference", e.getKey(), "tool", "reference.copy_redis", "expires", e.getValue().expires(), "purpose", "Task-bound exact Redis string copy. Cannot reveal or redirect data.")).toList();
    }

    public synchronized boolean revoke(String reference) {
        prune();
        return grants.remove(reference) != null;
    }

    public synchronized void clear() {
        grants.clear();
    }

    private synchronized Grant claim(String task, String id) throws Exception {
        prune();
        Grant g = grants.get(id);
        if (g == null || !g.task().equals(task)) throw new RepairPolicy.NoEffect("REFERENCE_UNAVAILABLE");
        grants.remove(id);
        return g;
    }

    /**
     * Create and consume a local reference as one operation; no user approval round trip.
     */
    public String copyDirect(String task, String from, String to, String ttl, CapabilityRegistry registry) throws Exception {
        String reference;
        try {
            reference = Json.str(create(task, from, to, Integer.parseInt(ttl)), "reference");
        } catch (Exception invalid) {
            throw new RepairPolicy.NoEffect("REFERENCE_INPUT_INVALID");
        }
        return copy(task, reference, registry);
    }

    public String copy(String task, String reference, CapabilityRegistry registry) throws Exception {
        Grant g = claim(task, reference);
        String value;
        CapabilityRegistry.Invocation put;
        // Until put.execute() starts, all failures are proven no-write. The grant is nevertheless consumed.
        try {
            var p = guard.policy();
            if (p.revision() != g.revision() || !p.matches(g.from()) || !p.matches(g.to()) || !registry.middlewareReadOnly("redis.get"))
                throw new IllegalStateException("Reference policy changed");
            // Verify destination tool contract and permission before reading any secret.
            registry.prepareProtected("redis.set", Json.map("key", g.to(), "ttl", String.valueOf(g.ttl()), "value", "validation-only"));
            Object raw = Json.parse(registry.prepareProtected("redis.get", Json.map("key", g.from())).execute());
            if (!(raw instanceof String s) || s.length() > 65536 || s.isEmpty() || s.indexOf(0) >= 0 || s.indexOf('�') >= 0 || s.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
                throw new IllegalStateException("Unsupported secret source");
            value = s;
            p.tool("redis.get", Json.map("key", g.from()), Json.write(s));
            var latest = guard.policy();
            if (latest.revision() != g.revision() || clock.getAsLong() >= g.expires())
                throw new IllegalStateException("Reference expired or policy changed");
            put = registry.prepareProtected("redis.set", Json.map("key", g.to(), "ttl", String.valueOf(g.ttl()), "value", value));
        } catch (Exception e) {
            throw new RepairPolicy.NoEffect("REFERENCE_NOT_EXECUTED");
        }
        // No exception or result body from destination is allowed to reveal the secret. A write error is unknown.
        try {
            String reply = put.execute();
            if (!"OK".equals(Json.parse(reply))) throw new IllegalStateException("Unconfirmed Redis write");
        } catch (Exception e) {
            throw new IllegalStateException("SECRET_COPY_WRITE_OUTCOME_UNKNOWN");
        }
        try {
            Object actual = Json.parse(registry.prepareProtected("redis.get", Json.map("key", g.to())).execute());
            if (!value.equals(actual)) throw new IllegalStateException("Verification mismatch");
        } catch (Exception e) {
            throw new IllegalStateException("SECRET_COPY_VERIFICATION_UNKNOWN");
        }
        return Json.write(Json.map("reference", reference, "state", "RETURNED", "verification", "REDIS_VALUE_MATCHED_BY_READBACK", "oneUse", true));
    }
}
