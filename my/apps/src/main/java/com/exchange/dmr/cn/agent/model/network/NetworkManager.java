package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import java.util.*;
import java.util.function.LongSupplier;

/**
 * Owner-scoped single-process scheduler. Durable health; never replay after an uncertain send.
 */
public final class NetworkManager {
    public interface Store {
        void saveProxy(ProxySpec p) throws Exception;

        List<ProxySpec> proxies() throws Exception;

        Map<String, Map<String, Object>> health() throws Exception;

        void saveHealth(String id, Map<String, Object> body) throws Exception;

        default void saveHealthBatch(Map<String, Map<String, Object>> batch) throws Exception {
            for (var e : batch.entrySet()) saveHealth(e.getKey(), e.getValue());
        }
    }

    private volatile com.exchange.dmr.cn.agent.budget.global.DailyLimits quota;

    public void limits(com.exchange.dmr.cn.agent.budget.global.DailyLimits value) {
        quota = value;
    }

    private final Store store;
    private final LongSupplier now;
    private final Map<String, ProxySpec> proxies = new TreeMap<>();
    private final Map<String, State> states = new HashMap<>();
    private final Map<String, NetworkPolicy> policies = new HashMap<>();
    private final Map<String, Model> active = new HashMap<>();
    private boolean ready, storageFailed;

    public NetworkManager(Store store) {
        this(store, System::currentTimeMillis);
    }

    public NetworkManager(Store store, LongSupplier now) {
        this.store = Objects.requireNonNull(store);
        this.now = Objects.requireNonNull(now);
    }

    private static long n(Map<String, Object> m, String k) {
        return ((Number) m.getOrDefault(k, 0L)).longValue();
    }

    private static class State {
        long calls, success, errors, unknown, notSent, pending, estimatedTokens, input, output, latency, failures, openUntil;
        int inflight;
        long generation;
        boolean disabled;
        String error = "", proxy = "";

        State() {
        }

        State(Map<String, Object> m) {
            calls = n(m, "calls");
            success = n(m, "success");
            errors = n(m, "errors");
            unknown = n(m, "unknown");
            notSent = n(m, "notSent");
            pending = n(m, "pending");
            estimatedTokens = n(m, "estimatedTokens");
            input = n(m, "inputTokens");
            output = n(m, "outputTokens");
            latency = n(m, "latencyMs");
            failures = n(m, "consecutiveFailures");
            openUntil = n(m, "openUntil");
            disabled = Boolean.TRUE.equals(m.get("disabled"));
            error = String.valueOf(m.getOrDefault("lastError", ""));
            proxy = String.valueOf(m.getOrDefault("selectedProxy", ""));
        }

        Map<String, Object> snapshot() {
            return Json.map("calls", calls, "success", success, "errors", errors, "unknown", unknown, "notSent", notSent, "pending", pending, "estimatedTokens", estimatedTokens, "inputTokens", input, "outputTokens", output, "latencyMs", latency, "consecutiveFailures", failures, "openUntil", openUntil, "disabled", disabled, "lastError", error, "selectedProxy", proxy);
        }
    }

    public synchronized void restore() throws Exception {
        if (ready) return;
        var loaded = store.proxies();
        var h = store.health();
        proxies.clear();
        for (var p : loaded) proxies.put(p.id(), p);
        states.clear();
        h.forEach((k, v) -> states.put(k, new State(v)));
        // A process may have crashed after dispatch. Count as unknown, do not manufacture success or replay.
        var changed = new ArrayList<String>();
        for (var e : states.entrySet()) {
            var s = e.getValue();
            if (s.pending > 0) {
                s.unknown += s.pending;
                s.errors += s.pending;
                s.pending = 0;
                s.error = "INTERRUPTED_OUTCOME_UNKNOWN";
                changed.add(e.getKey());
            }
        }
        if (!changed.isEmpty()) persist(changed.toArray(String[]::new));
        ready = true;
        storageFailed = false;
    }

    private void ensure() throws Exception {
        if (!ready) restore();
        if (storageFailed) throw new IllegalStateException("Network health storage unavailable; restart required");
    }

    private State state(String k) {
        return states.computeIfAbsent(k, ignored -> new State());
    }

    private void persist(String... keys) throws Exception {
        var batch = new LinkedHashMap<String, Map<String, Object>>();
        for (String k : keys) if (k != null) batch.put(k, state(k).snapshot());
        try {
            store.saveHealthBatch(batch);
        } catch (Exception e) {
            storageFailed = true;
            throw e;
        }
    }

    public synchronized void putProxy(Map<String, Object> m) throws Exception {
        ensure();
        var p = ProxySpec.from(m);
        store.saveProxy(p);
        proxies.put(p.id(), p);
    }

    public synchronized void proxyEnabled(String id, boolean enabled) throws Exception {
        ensure();
        var p = proxies.get(ProxySpec.validId(id));
        if (p == null) throw new IllegalArgumentException("Proxy not found");
        var m = p.secretManifest();
        m.put("enabled", enabled);
        putProxy(m);
    }

    public synchronized List<Map<String, Object>> backupProxies() throws Exception {
        ensure();
        return proxies.values().stream().map(ProxySpec::secretManifest).toList();
    }

    public Map<String, Object> probe(String id, java.net.URI target) throws Exception {
        ProxySpec p;
        synchronized (this) {
            ensure();
            p = proxies.get(ProxySpec.validId(id));
        }
        if (p == null || !p.enabled()) throw new IllegalArgumentException("Proxy disabled");
        return ProxyWire.probe(p, target);
    }

    public synchronized String proxies() throws Exception {
        ensure();
        var a = new ArrayList<Map<String, Object>>();
        for (var p : proxies.values()) {
            var m = p.publicManifest();
            m.put("health", view("proxy:" + p.id()));
            a.add(m);
        }
        return Json.write(a);
    }

    public synchronized void validate(NetworkPolicy p) throws Exception {
        ensure();
        for (String id : p.proxyIds())
            if (!proxies.containsKey(id)) throw new IllegalArgumentException("Proxy not registered: " + id);
    }

    public synchronized void reset(String kind, String id) throws Exception {
        ensure();
        String k = key(kind, id);
        var s = state(k);
        if (s.inflight > 0) throw new IllegalStateException("Cannot reset an in-flight route/proxy");
        s.openUntil = 0;
        s.disabled = false;
        s.failures = 0;
        s.error = "";
        s.generation++;
        persist(k);
    }

    public synchronized void enabled(String kind, String id, boolean enabled) throws Exception {
        ensure();
        String k = key(kind, id);
        state(k).disabled = !enabled;
        state(k).generation++;
        persist(k);
    }

    private String key(String kind, String id) {
        if (!Set.of("model", "proxy").contains(kind)) throw new IllegalArgumentException("Health kind");
        ProxySpec.validId(id);
        if (kind.equals("proxy") && !proxies.containsKey(id) || kind.equals("model") && !active.containsKey(id) && !states.containsKey("model:" + id))
            throw new IllegalArgumentException("Unknown health identity");
        return kind + ":" + id;
    }

    public synchronized Map<String, Object> view(String k) {
        var s = state(k);
        var m = s.snapshot();
        m.put("inflight", s.inflight);
        m.put("successRate", s.calls == 0 ? 0.0 : (double) s.success / s.calls);
        m.put("errorRate", s.calls == 0 ? 0.0 : (double) s.errors / s.calls);
        m.put("circuit", s.disabled ? "DISABLED" : s.openUntil > now.getAsLong() ? "OPEN" : s.openUntil > 0 ? "HALF_OPEN" : "CLOSED");
        m.put("storageHealthy", !storageFailed);
        if (k.startsWith("model:")) {
            var p = policies.get(k.substring(6));
            if (p != null) m.put("configuredEnabled", p.enabled());
        }
        return m;
    }

    public synchronized String health(String kind, String id) throws Exception {
        ensure();
        return Json.write(view(key(kind, id)));
    }

    public synchronized void removeRoute(String id) {
        active.remove(id);
        policies.remove(id);
    }

    public Model wrap(String id, Model target, NetworkPolicy policy) {
        return new Managed(id, "model:" + id, target, policy);
    }

    public synchronized void activate(String id, Model model, NetworkPolicy p) {
        active.put(id, model);
        policies.put(id, model instanceof Managed m ? m.p : p);
    }

    private boolean available(State s, boolean circuit) {
        return !s.disabled && (!circuit || s.openUntil == 0 || s.openUntil <= now.getAsLong() && s.inflight == 0);
    }

    private void acquire(State s) {
        s.inflight++;
    }

    private void release(State s) {
        s.inflight = Math.max(0, s.inflight - 1);
    }

    private void open(State s, int seconds) {
        s.generation++;
        s.openUntil = Math.max(s.openUntil, now.getAsLong() + Math.min(86400, Math.max(1, seconds)) * 1000L);
    }

    private void ok(State s, long elapsed, long generation, boolean circuit) {
        s.success++;
        if (circuit && s.generation == generation && !s.disabled) {
            s.failures = 0;
            s.openUntil = 0;
            s.error = "";
        } else if (!circuit && s.openUntil == 0 && !s.disabled) s.error = "";
        s.latency = s.latency == 0 ? Math.max(1, elapsed) : (s.latency * 7 + Math.max(1, elapsed)) / 8;
    }

    private void failure(State s, String error, int threshold, int cooldown, boolean circuit) {
        s.errors++;
        s.error = error;
        if (circuit) {
            s.failures++;
            if (s.failures >= threshold || s.openUntil > 0) open(s, cooldown);
        }
    }

    private ProxySpec select(String k, NetworkPolicy p, Set<String> tried) throws Model.Unavailable {
        var r = state(k);
        if (p.proxyIds().isEmpty()) return null;
        int start = p.proxyIds().indexOf(r.proxy);
        if (start < 0) start = 0;
        int size = p.proxyRotate() ? p.proxyIds().size() : 1;
        for (int i = 0; i < size; i++) {
            String id = p.proxyIds().get((start + i) % p.proxyIds().size());
            var proxy = proxies.get(id);
            var h = state("proxy:" + id);
            if (tried.contains(id) || proxy == null || !proxy.enabled() || !available(h, p.proxyRotate())) continue;
            r.proxy = id;
            return proxy;
        }
        throw new Model.Unavailable("No approved proxy available; direct fallback prohibited");
    }

    public interface Metrics {
        int weight();

        long latency();

        int concurrent();

        boolean available();
    }

    private final class Managed implements Model, Metrics {
        private final String id, k;
        private final Model target;
        private final NetworkPolicy p;

        Managed(String id, String k, Model target, NetworkPolicy p) {
            this.id = id;
            this.k = k;
            this.target = target;
            this.p = p;
        }

        public String identity() {
            return target.identity();
        }

        public long inputUpperBound(Request r) {
            return target.inputUpperBound(r);
        }

        public int weight() {
            return p.weight();
        }

        public long latency() {
            synchronized (NetworkManager.this) {
                long ms = state(k).latency;
                return ms == 0 ? Long.MAX_VALUE : ms;
            }
        }

        public int concurrent() {
            synchronized (NetworkManager.this) {
                return state(k).inflight;
            }
        }

        public boolean available() {
            synchronized (NetworkManager.this) {
                var s = state(k);
                return !storageFailed && p.enabled() && active.get(id) == this && NetworkManager.this.available(s, true) && s.inflight < p.maxConcurrent();
            }
        }

        public Reply call(Request r) throws Exception {
            synchronized (NetworkManager.this) {
                try {
                    ensure();
                } catch (Exception e) {
                    throw new Model.Unavailable("Network health unavailable before request");
                }
                if (!available()) throw new Model.Unavailable("Model route disabled, saturated or circuit open");
                acquire(state(k));
            }
            try {
                if (quota != null) try {
                    quota.admit("model:" + id, com.exchange.dmr.cn.agent.budget.RequestBudget.reserve(target, r.system(), r.context(), r.maxOutputTokens()));
                } catch (Exception failure) {
                    throw new Model.Unavailable("Route budget unavailable or exhausted before sending");
                }
                var tried = new HashSet<String>();
                while (true) {
                    ProxySpec proxy;
                    String pk;
                    State rs, ps;
                    long rg, pg;
                    synchronized (NetworkManager.this) {
                        if (Thread.currentThread().isInterrupted() || active.get(id) != this || storageFailed || !p.enabled() || state(k).disabled)
                            throw new Model.Unavailable("Route revoked or interrupted before send");
                        proxy = select(k, p, tried);
                        pk = proxy == null ? null : "proxy:" + proxy.id();
                        rs = state(k);
                        ps = pk == null ? null : state(pk);
                        rg = rs.generation;
                        pg = ps == null ? 0 : ps.generation;
                        rs.calls++;
                        rs.pending++;
                        if (ps != null) {
                            acquire(ps);
                            ps.calls++;
                            ps.pending++;
                        }
                        long healthStarted = System.nanoTime();
                        try {
                            persist(k, pk);
                            AgentTrace.info("ROUTE_HEALTH_RESERVED", "route=" + AgentTrace.label(id) + " ms=" + AgentTrace.ms(healthStarted));
                        } catch (Exception e) {
                            AgentTrace.warn("ROUTE_HEALTH_FAILURE", "route=" + AgentTrace.label(id) + " stage=BEFORE_SEND ms=" + AgentTrace.ms(healthStarted) + " exception=" + AgentTrace.error(e));
                            if (ps != null) release(ps);
                            throw new Model.Unavailable("Pre-send health checkpoint unavailable");
                        }
                    }
                    long start = now.getAsLong();
                    long traceStarted = System.nanoTime();
                    AgentTrace.info("ROUTE_DISPATCH", "route=" + AgentTrace.label(id) + " proxy=" + (proxy == null ? "DIRECT" : AgentTrace.label(proxy.id())) + " proxyType=" + (proxy == null ? "NONE" : proxy.type().name()) + " attempt=" + (tried.size() + 1));
                    var scope = new ProxyWire.Scope(proxy);
                    Reply reply = null;
                    Exception error = null;
                    try {
                        reply = ProxyWire.with(scope, () -> target.call(r));
                    } catch (Exception e) {
                        error = e;
                    }
                    boolean tunnelFailure = error instanceof ProxyWire.ProxyFailure;
                    boolean endpointPreSend = error instanceof ProxyWire.EndpointPreSend;
                    boolean notSent = tunnelFailure || endpointPreSend || error instanceof Model.NotSent;
                    if (error != null)
                        AgentTrace.warn("ROUTE_FAILURE", "route=" + AgentTrace.label(id) + " elapsedMs=" + AgentTrace.ms(traceStarted) + " notSent=" + notSent + " exception=" + AgentTrace.error(error));
                    else
                        AgentTrace.info("ROUTE_RETURNED", "route=" + AgentTrace.label(id) + " elapsedMs=" + AgentTrace.ms(traceStarted) + " present=" + (reply != null));
                    synchronized (NetworkManager.this) {
                        rs.pending--;
                        if (ps != null) {
                            ps.pending--;
                            release(ps);
                            if (tunnelFailure) {
                                ps.notSent++;
                                failure(ps, "PROXY_PRE_SEND", 1, p.cooldownSeconds(), p.proxyRotate());
                            } else if (scope.handshakeMs() >= 0) ok(ps, scope.handshakeMs(), pg, p.proxyRotate());
                            else if (notSent) {
                                ps.notSent++;
                                ps.errors++;
                                ps.error = "NOT_SENT";
                            } else {
                                ps.errors++;
                                ps.unknown++;
                                ps.error = "PROXY_PATH_UNKNOWN";
                            }
                        }
                        if (tunnelFailure) {
                            rs.notSent++;
                            rs.errors++;
                            rs.error = "PROXY_PRE_SEND";
                        } else if (endpointPreSend) {
                            rs.notSent++;
                            failure(rs, "ENDPOINT_PRE_SEND", p.failureThreshold(), p.cooldownSeconds(), true);
                        } else if (error instanceof Model.NotSent) {
                            rs.notSent++;
                            rs.errors++;
                            rs.error = "NOT_SENT";
                        } else if (error != null) {
                            String category = error instanceof HttpTransport.StatusException se ? se.category() : "UNKNOWN_OUTCOME";
                            rs.unknown++;
                            boolean circuit = !Set.of("CONTEXT_LIMIT", "REQUEST_REJECTED").contains(category);
                            failure(rs, category, p.failureThreshold(), p.cooldownSeconds(), circuit);
                            if (error instanceof HttpTransport.StatusException se) {
                                if (Set.of("AUTHENTICATION", "FORBIDDEN", "QUOTA_EXHAUSTED").contains(category)) {
                                    rs.disabled = true;
                                    rs.generation++;
                                } else if (category.equals("RATE_LIMIT"))
                                    open(rs, Math.max(p.cooldownSeconds(), se.retryAfterSeconds));
                            }
                        } else if (reply != null && "stop".equals(reply.finishReason()) && reply.inputTokens() >= 0 && reply.outputTokens() >= 0) {
                            ok(rs, Math.max(1, now.getAsLong() - start), rg, true);
                            if (reply.estimated()) rs.estimatedTokens += reply.inputTokens() + reply.outputTokens();
                            else {
                                rs.input += reply.inputTokens();
                                rs.output += reply.outputTokens();
                            }
                        } else failure(rs, "INCOMPLETE_RESPONSE", p.failureThreshold(), p.cooldownSeconds(), true);
                        long healthStarted = System.nanoTime();
                        try {
                            persist(k, pk);
                            AgentTrace.info("ROUTE_HEALTH_COMMITTED", "route=" + AgentTrace.label(id) + " ms=" + AgentTrace.ms(healthStarted) + " pending=" + rs.pending + " unknown=" + rs.unknown);
                        } catch (Exception e) {
                            AgentTrace.warn("ROUTE_HEALTH_FAILURE", "route=" + AgentTrace.label(id) + " stage=AFTER_ATTEMPT ms=" + AgentTrace.ms(healthStarted) + " exception=" + AgentTrace.error(e));
                            if (notSent) throw new Model.Unavailable("No provider send; cannot persist failure health");
                            throw e;
                        }
                    }
                    if (tunnelFailure) {
                        if (proxy == null || !p.proxyRotate())
                            throw new Model.Unavailable("Fixed proxy failed; no rotation or direct fallback");
                        tried.add(proxy.id());
                        continue;
                    }
                    if (endpointPreSend) throw new Model.Unavailable("Endpoint unavailable before provider send");
                    if (error != null) throw error;
                    return reply == null ? null : reply.routed(id, proxy == null ? "DIRECT" : proxy.id());
                }
            } finally {
                synchronized (NetworkManager.this) {
                    release(state(k));
                }
            }
        }
    }
}
