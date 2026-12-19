package com.exchange.dmr.cn.agent.budget.global;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Shared tenant budget across processes and model/translation calls; uncertain sends retain reservation.
 */
public final class DurableModelBudget {
    private final ManagedRecords records;
    private final long ceiling;
    private final long callCeiling;
    private final com.exchange.dmr.cn.agent.security.data.AiDataGuard guard;

    public DurableModelBudget(ManagedRecords records, long ceiling, long calls) {
        this(records, ceiling, calls, null);
    }

    public DurableModelBudget(ManagedRecords records, long ceiling, long calls, com.exchange.dmr.cn.agent.security.data.AiDataGuard guard) {
        this.guard = guard;
        if (ceiling < 1 || calls < 1) throw new IllegalArgumentException("Budget");
        this.records = records;
        this.ceiling = ceiling;
        callCeiling = calls;
    }

    public Map<String, Object> settings() throws Exception {
        var saved = records.get(ManagedRecords.Kind.USAGE, "limits-v35");
        var today = records.get(ManagedRecords.Kind.USAGE, "day-" + java.time.LocalDate.now(java.time.ZoneOffset.UTC));
        var result = saved == null ? Json.map("tokens", ceiling, "calls", callCeiling) : new LinkedHashMap<>(saved);
        result.put("todayUTC", today == null ? Json.map("tokens", 0L, "reserved", 0L, "calls", 0L) : today);
        return result;
    }

    public void limits(long tokens, long calls) throws Exception {
        if (tokens < 1 || calls < 1 || tokens > 1000000000000L || calls > 10000000L)
            throw new IllegalArgumentException("Budget bounds");
        records.put(ManagedRecords.Kind.USAGE, "limits-v35", Json.map("tokens", tokens, "calls", calls, "state", "SETTINGS"));
    }

    public Model wrap(Model target) {
        return wrap(target, null, "OTHER");
    }

    public Model wrap(Model target, String task, String stage) {
        return new Model() {
            public String identity() {
                return target.identity();
            }

            public long inputUpperBound(Request r) {
                return target.inputUpperBound(r);
            }

            public Reply call(Request r) throws Exception {
                if (guard != null) {
                    Request safe = guard.request(r);
                    if (RequestBudget.reserve(target, safe.system(), safe.context(), safe.maxOutputTokens()) > RequestBudget.reserve(target, r.system(), r.context(), r.maxOutputTokens()))
                        throw new com.exchange.dmr.cn.agent.security.data.AiDataGuard.Denied();
                    r = safe;
                }
                long reserve = RequestBudget.reserve(target, r.system(), r.context(), r.maxOutputTokens());
                String id = UUID.randomUUID().toString();
                String purpose = stage.equals("DELIVERY") ? (r.system().equals(com.exchange.dmr.cn.agent.language.translation.TranslationService.STYLE_SYSTEM) ? "STYLE" : "TRANSLATION") : stage;
                String day = "day-" + java.time.LocalDate.now(java.time.ZoneOffset.UTC);
                records.locked(ManagedRecords.Kind.USAGE, s -> {
                    var cfg = s.get("limits-v35");
                    long ceiling = cfg == null ? DurableModelBudget.this.ceiling : Json.num(cfg, "tokens"), callCeiling = cfg == null ? DurableModelBudget.this.callCeiling : Json.num(cfg, "calls");
                    var m = s.get(day);
                    if (m == null) m = Json.map("tokens", 0L, "reserved", 0L, "calls", 0L);
                    long used = Json.num(m, "tokens"), held = Json.num(m, "reserved"), calls = Json.num(m, "calls");
                    if (calls >= callCeiling || used > ceiling || held > ceiling - used || reserve > ceiling - used - held)
                        throw new Model.NotSent("Daily scope budget exhausted");
                    m.put("reserved", held + reserve);
                    m.put("calls", calls + 1);
                    s.put(day, m);
                    s.put(id, Json.map("id", id, "task", task == null ? AgentTrace.currentTask() : task, "stage", purpose, "state", "PENDING", "day", day, "reserved", reserve, "route", target.identity(), "createdAt", System.currentTimeMillis()));
                    return null;
                });
                AgentTrace.info("BUDGET_RESERVED", "reservationId=" + id + " reserved=" + reserve + " routeRef=" + AgentTrace.hash(target.identity()));
                Reply reply;
                try {
                    if (guard != null) r = guard.request(r);
                    reply = target.call(r);
                } catch (Model.NotSent e) {
                    settle(id, day, reserve, 0, "NOT_SENT");
                    AgentTrace.info("BUDGET_SETTLED", "reservationId=" + id + " state=NOT_SENT actual=0");
                    throw e;
                } catch (Exception e) {
                    AgentTrace.warn("BUDGET_RETAINED", "reservationId=" + id + " reserved=" + reserve + " exception=" + AgentTrace.error(e));
                    throw e;
                }
                if (reply != null && reply.inputTokens() >= 0 && reply.outputTokens() >= 0 && reply.inputTokens() <= Long.MAX_VALUE - reply.outputTokens()) {
                    settle(id, day, reserve, reply.inputTokens() + reply.outputTokens(), reply.estimated() ? "ESTIMATED" : "SETTLED");
                    AgentTrace.info("BUDGET_SETTLED", "reservationId=" + id + " actual=" + (reply.inputTokens() + reply.outputTokens()) + " estimated=" + reply.estimated());
                } else
                    AgentTrace.warn("BUDGET_RETAINED", "reservationId=" + id + " reserved=" + reserve + " cause=UNMETERED_REPLY");
                return reply;
            }
        };
    }

    /**
     * Convert old unknown reservations into conservative charges, not claims of actual provider usage.
     * Legacy records without a creation time are retained. Late actual usage replaces this charge.
     */
    public int ageUnknown(long now, int limit) throws Exception {
        if (now < 86400000L || limit < 1 || limit > 100) throw new IllegalArgumentException("Usage maintenance bounds");
        return records.locked(ManagedRecords.Kind.USAGE, s -> {
            int count = 0;
            for (var request : s.staleUsage(now - 86400000L, limit)) {
                String id = Json.str(request, "id");
                long held = Json.num(request, "reserved");
                apply(s, id, held, "CONSERVATIVE_UNKNOWN", null);
                count++;
            }
            return count;
        });
    }

    public void reconcile(String requestId, long actualTokens, String evidence) throws Exception {
        if (actualTokens < 0 || evidence == null || evidence.isBlank() || evidence.length() > 1000)
            throw new IllegalArgumentException("Reconciliation evidence");
        records.locked(ManagedRecords.Kind.USAGE, s -> {
            apply(s, requestId, actualTokens, "RECONCILED", evidence);
            return null;
        });
    }

    private static void apply(ManagedRecords.Session s, String id, long actual, String state, String evidence) throws Exception {
        var request = s.get(id);
        if (request == null || !Set.of("PENDING", "CONSERVATIVE_UNKNOWN").contains(request.get("state")))
            throw new IllegalArgumentException("Not pending");
        String day = Json.str(request, "day");
        var m = s.get(day);
        if (m == null) throw new IllegalStateException("Missing daily usage");
        long held = Json.num(request, "reserved");
        if ("PENDING".equals(request.get("state"))) {
            long remaining = Math.subtractExact(Json.num(m, "reserved"), held);
            if (remaining < 0) throw new IllegalStateException("Invalid reservation balance");
            m.put("reserved", remaining);
        } else {
            long remaining = Math.subtractExact(Json.num(m, "tokens"), Json.num(request, "actual"));
            if (remaining < 0) throw new IllegalStateException("Invalid usage balance");
            m.put("tokens", remaining);
        }
        m.put("tokens", Math.addExact(Json.num(m, "tokens"), actual));
        request.put("state", state);
        request.put("actual", actual);
        if (evidence != null) request.put("evidenceRef", evidence);
        s.put(day, m);
        s.put(id, request);
    }

    private void settle(String id, String day, long reserved, long actual, String state) throws Exception {
        records.locked(ManagedRecords.Kind.USAGE, s -> {
            var request = s.get(id);
            if (request == null || !day.equals(request.get("day")) || reserved != Json.num(request, "reserved"))
                throw new IllegalStateException("Usage receipt missing");
            apply(s, id, actual, state, null);
            return null;
        });
    }
}
