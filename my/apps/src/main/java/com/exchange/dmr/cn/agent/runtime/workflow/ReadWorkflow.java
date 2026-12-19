package com.exchange.dmr.cn.agent.runtime.workflow;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;
import com.exchange.dmr.cn.agent.security.data.AiDataGuard;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;

import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/**
 * A bounded DAG of explicitly read-only middleware operations. No variable interpolation,
 * writes, model fan-out or automatic replay. All definitions are preflighted before execution.
 */
public final class ReadWorkflow {
    private ReadWorkflow() {
    }

    public static final int MAX_NODES = 8, MAX_RESULT = 24000;

    public record Node(String id, String tool, Map<String, Object> args, List<String> after) {
    }

    public interface Permit {
        void release();
    }

    public static List<Node> parse(String text) {
        if (text.length() > 32000)
            throw ToolInputException.invalid("plan", "Workflow JSON size limit is 32000 characters.");
        Object parsed;
        try {
            parsed = Json.parse(text);
        } catch (IllegalArgumentException invalid) {
            throw ToolInputException.invalid("plan", "Expected a JSON array of 1..8 read-only nodes.");
        }
        if (!(parsed instanceof List<?> list) || list.isEmpty() || list.size() > MAX_NODES)
            throw ToolInputException.invalid("plan", "Expected 1..8 workflow nodes.");
        var nodes = new ArrayList<Node>();
        var ids = new HashSet<String>();
        for (Object item : list) {
            Map<String, Object> m;
            try {
                m = Json.obj(item);
            } catch (IllegalArgumentException invalid) {
                throw ToolInputException.invalid("plan", "Node " + (nodes.size() + 1) + " must be an object.");
            }
            if (!m.keySet().containsAll(Set.of("id", "tool", "args")) || !Set.of("id", "tool", "args", "after").containsAll(m.keySet()))
                throw ToolInputException.invalid("plan", "Node " + (nodes.size() + 1) + " requires id, tool, args; after is optional for independent read-only nodes.");
            String id, tool;
            try {
                id = Json.str(m, "id");
                tool = Json.str(m, "tool");
            } catch (IllegalArgumentException invalid) {
                throw ToolInputException.invalid("plan", "Node " + (nodes.size() + 1) + " requires string id and tool.");
            }
            if (!id.matches("[a-z][a-z0-9_-]{0,39}") || !ids.add(id))
                throw ToolInputException.invalid("id", "Node " + (nodes.size() + 1) + " requires unique lower-case ID of 1..40 characters.");
            if (!tool.matches("[a-z][a-z0-9_.-]{0,79}"))
                throw ToolInputException.invalid("tool", "Node " + (nodes.size() + 1) + " requires an exact registered tool ID.");
            Map<String, Object> args;
            try {
                args = Json.obj(m.get("args"));
            } catch (IllegalArgumentException invalid) {
                throw ToolInputException.invalid("args", "Expected an object with exact registered tool parameters.").atNode(id, tool);
            }
            if (args.size() > 20)
                throw ToolInputException.invalid("args", "At most 20 tool arguments.").atNode(id, tool);
            for (Object v : args.values()) {
                String wire = v instanceof String str ? str : Json.write(v);
                if (v == null || wire.length() > 8000 || wire.indexOf(0) >= 0 || wire.contains(AiDataGuard.MASK) || wire.contains(AiDataGuard.WITHHELD))
                    throw ToolInputException.invalid("args", "Non-null arguments up to 8000 characters; no redaction placeholders.").atNode(id, tool);
            }
            if (!(m.getOrDefault("after", List.of()) instanceof List<?> deps) || deps.size() > MAX_NODES)
                throw ToolInputException.invalid("after", "Expected array of prerequisite IDs.").atNode(id, tool);
            var after = new ArrayList<String>();
            for (Object d : deps) {
                if (!(d instanceof String v) || !v.matches("[a-z][a-z0-9_-]{0,39}") || after.contains(v) || id.equals(v))
                    throw ToolInputException.invalid("after", "Dependencies must be unique existing IDs; no self dependency.").atNode(id, tool);
                after.add(v);
            }
            var call = com.exchange.dmr.cn.agent.registry.Domains.resolve(tool, args);
            nodes.add(new Node(id, call.tool(), Map.copyOf(call.args()), List.copyOf(after)));
        }
        for (Node n : nodes)
            if (!ids.containsAll(n.after()))
                throw ToolInputException.invalid("after", "Dependency references an undeclared node.").atNode(n.id(), n.tool());
        var done = new HashSet<String>();
        while (done.size() < nodes.size()) {
            int before = done.size();
            for (Node n : nodes) if (done.containsAll(n.after())) done.add(n.id());
            if (before == done.size())
                throw ToolInputException.invalid("after", "Workflow contains a dependency cycle; use an acyclic plan.");
        }
        return List.copyOf(nodes);
    }

    public static String run(String plan, CapabilityRegistry registry, long deadline, BooleanSupplier cancelled, Supplier<Permit> extraPermit) throws Exception {
        return executePlan(plan, registry, deadline, cancelled, extraPermit, false, Map.of());
    }

    public static String runIsolated(String plan, CapabilityRegistry registry, long deadline, BooleanSupplier cancelled, Supplier<Permit> extraPermit) throws Exception {
        return executePlan(plan, registry, deadline, cancelled, extraPermit, true, Map.of());
    }

    public static String resumeReads(String plan, CapabilityRegistry registry, long deadline, BooleanSupplier cancelled, Supplier<Permit> extraPermit, Map<String, Object> previous) throws Exception {
        return executePlan(plan, registry, deadline, cancelled, extraPermit, true, previous);
    }

    private static String readKey(Node n) {
        return com.exchange.dmr.cn.agent.extension.ProjectExtensions.hash(List.of(n.tool(), n.args()));
    }

    /**
     * Live state (orders, stock, health, etc.) must always be read again, even on immediate retry.
     */
    private static boolean reusable(Node n) {
        return n.after().isEmpty() && Set.of("calculator", "system.project").contains(n.tool());
    }

    public static Map<String, Object> reuse(String plan, String raw, String revision, String scope, long ref) {
        var reads = new TreeMap<String, Object>();
        try {
            var nodes = parse(plan);
            var rows = (List<?>) Json.obj(Json.parse(raw)).get("nodes");
            if (rows.size() != nodes.size() || rows.stream().allMatch(v -> "RETURNED".equals(Json.obj(v).get("status"))))
                return Map.of();
            for (int i = 0; i < nodes.size(); i++) {
                var n = nodes.get(i);
                var row = Json.obj(rows.get(i));
                if (!n.id().equals(row.get("id")) || !n.tool().equals(row.get("tool"))) return Map.of();
                if (reusable(n) && "RETURNED".equals(row.get("status")) && row.get("raw") instanceof String v && v.length() < 2048 && !row.containsKey("reusedFrom") && com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.clean(v))
                    reads.put(readKey(n), Json.map("value", v, "ref", ref));
            }
            if (reads.isEmpty()) return Map.of();
            return Json.map("expires", System.currentTimeMillis() + 30000, "revision", revision, "scope", scope, "reads", reads);
        } catch (Exception e) {
            return Map.of();
        }
    }

    public static Map<String, Object> eligible(Map<String, Object> state, String revision, String scope) {
        if (state.get("resumeReads") instanceof Map<?, ?> p && scope.equals(p.get("scope")) && revision.equals(p.get("revision")) && p.get("expires") instanceof Number n && n.longValue() > System.currentTimeMillis())
            return Json.obj(p.get("reads"));
        return Map.of();
    }

    private static String executePlan(String plan, CapabilityRegistry registry, long deadline, BooleanSupplier cancelled, Supplier<Permit> extraPermit, boolean isolate, Map<String, Object> previous) throws Exception {
        List<Node> nodes = parse(plan);
        AgentTrace.info("READ_WORKFLOW_START", "nodes=" + nodes.size() + " planRef=" + AgentTrace.hash(plan));
        var inv = new LinkedHashMap<String, CapabilityRegistry.Invocation>();
        var errors = new ArrayList<Map<String, Object>>();
        ToolInputException firstError = null;
        for (Node n : nodes) {
            try {
                if (!(isolate ? registry.staticReadOnly(n.tool()) : registry.middlewareReadOnly(n.tool())))
                    throw ToolInputException.invalid("tool", "Only registered static read-only tools permitted in RUN_READ_WORKFLOW.");
                inv.put(n.id(), registry.prepare(n.tool(), n.args(), true));
            } catch (IllegalArgumentException invalid) {
                var e = (invalid instanceof ToolInputException typed ? typed : ToolInputException.invalid("args", "Check the exact registered tool contract.")).atNode(n.id(), n.tool());
                if (firstError == null) firstError = e;
                errors.add(e.detail());
            }
        }
        if (firstError != null && (!isolate || inv.isEmpty())) {
            AgentTrace.warn("READ_WORKFLOW_REJECTED", "nodes=" + nodes.size() + " invalidNodes=" + errors.size());
            throw firstError.withNodeErrors(errors);
        }
        var result = new LinkedHashMap<String, Map<String, Object>>();
        for (var err : errors)
            result.put(String.valueOf(err.get("node")), Json.map("id", err.get("node"), "tool", err.get("tool"), "status", "REJECTED", "error", err, "sideEffect", "NONE"));
        for (Node n : nodes)
            if (reusable(n) && inv.containsKey(n.id()) && !cancelled.getAsBoolean() && System.currentTimeMillis() < deadline && previous.get(readKey(n)) instanceof Map<?, ?> old && old.get("value") instanceof String value) {
                var r = receipt(n, "RETURNED", value);
                r.put("reusedFrom", old.get("ref"));
                result.put(n.id(), r);
            }
        while (result.size() < nodes.size()) {
            var ready = nodes.stream().filter(n -> !result.containsKey(n.id()) && result.keySet().containsAll(n.after())).toList();
            for (Node n : ready)
                if (n.after().stream().anyMatch(d -> !"RETURNED".equals(result.get(d).get("status"))))
                    result.put(n.id(), receipt(n, "SKIPPED_DEPENDENCY", null));
            var wave = ready.stream().filter(n -> !result.containsKey(n.id())).toList();
            for (int i = 0; i < wave.size(); ) {
                Node first = wave.get(i++);
                if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= deadline) {
                    result.put(first.id(), receipt(first, "NOT_RUN", null));
                    continue;
                }
                Node second = i < wave.size() ? wave.get(i) : null;
                Permit permit = second == null ? null : extraPermit.get();
                FutureTask<Map<String, Object>> future = null;
                if (permit != null) {
                    i++;
                    Node n = second;
                    future = new FutureTask<>(AgentTrace.propagate(() -> execute(n, inv.get(n.id()), deadline, cancelled)));
                    var f = future;
                    try {
                        Thread.startVirtualThread(() -> {
                            try {
                                f.run();
                            } finally {
                                permit.release();
                            }
                        });
                    } catch (RuntimeException | Error e) {
                        permit.release();
                        throw e;
                    }
                }
                try {
                    result.put(first.id(), execute(first, inv.get(first.id()), deadline, cancelled));
                    if (future != null) {
                        try {
                            result.put(second.id(), future.get(Math.max(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS));
                        } catch (TimeoutException e) {
                            future.cancel(true);
                            result.put(second.id(), receipt(second, "UNKNOWN_READ", null));
                        }
                    }
                } finally {
                    if (future != null && !future.isDone()) future.cancel(true);
                }
            }
        }
        AgentTrace.info("READ_WORKFLOW_END", "nodes=" + nodes.size() + " returned=" + result.values().stream().filter(r -> "RETURNED".equals(r.get("status"))).count());
        return Json.write(Json.map("workflowVersion", 1, "nodes", nodes.stream().map(n -> result.get(n.id())).toList(), "businessVerification", "NOT_ESTABLISHED_BY_RETURNED"));
    }

    private static Map<String, Object> receipt(Node n, String status, String raw) {
        var m = Json.map("id", n.id(), "tool", n.tool(), "status", status);
        if (raw != null) {
            m.put("chars", raw.length());
            if (raw.length() <= MAX_RESULT && raw.indexOf(0) < 0 && !raw.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
                m.put("raw", raw);
            else {
                m.put("rawOmitted", true);
                m.put("sha256", com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(raw));
            }
        }
        return m;
    }

    private static Map<String, Object> execute(Node n, CapabilityRegistry.Invocation invocation, long deadline, BooleanSupplier cancelled) {
        if (cancelled.getAsBoolean() || Thread.currentThread().isInterrupted() || System.currentTimeMillis() >= deadline)
            return receipt(n, "NOT_RUN", null);
        long start = System.nanoTime();
        Map<String, Object> m;
        try {
            m = receipt(n, "RETURNED", invocation.execute());
        } catch (Exception e) {
            m = receipt(n, "UNKNOWN_READ", null);
            m.put("failure", ExecutionOutcome.failure(e));
        }
        m.put("elapsedMs", (System.nanoTime() - start) / 1_000_000L);
        AgentTrace.info("READ_WORKFLOW_NODE", "nodeRef=" + AgentTrace.hash(n.id()) + " status=" + AgentTrace.label(m.get("status")) + " ms=" + AgentTrace.ms(start));
        return m;
    }

    private static Object healthProjection(Node n, String raw, AiDataGuard.Policy policy) {
        try {
            if (!Set.of("db.schemas", "db.all_tables", "db.columns", "db.connections", "db.replication", "db.locks", "db.count", "db.health", "es.health", "redis.health", "amqp.health").contains(n.tool()))
                return AiDataGuard.WITHHELD;
            Object v = Json.parse(policy.tool(n.tool(), n.args(), raw));
            return switch (n.tool()) {
                case "db.schemas" -> metadata(v, Set.of("schema_name"));
                case "db.all_tables" -> metadata(v, Set.of("table_schema", "table_name", "table_type"));
                case "db.columns" -> metadata(v, Set.of("column_name", "data_type", "is_nullable", "ordinal_position"));
                case "db.connections" -> metadata(v, Set.of("state", "count"));
                case "db.replication" -> metadata(v, Set.of("state", "sync_state", "replay_bytes"));
                case "db.locks" -> metadata(v, Set.of("locktype", "mode", "granted", "count"));
                case "db.count" -> metadata(v, Set.of("count"));
                case "redis.health" -> "PONG".equals(v) ? "PONG" : AiDataGuard.WITHHELD;
                case "db.health" -> {
                    if (!(v instanceof List<?> rows) || rows.size() != 1) yield AiDataGuard.WITHHELD;
                    var m = Json.obj(rows.getFirst());
                    yield m.get("recovery") instanceof Boolean b ? Json.map("recovery", b, "queryReturned", true) : AiDataGuard.WITHHELD;
                }
                case "es.health" -> {
                    var m = Json.obj(v);
                    yield Set.of("green", "yellow", "red").contains(m.get("status")) ? Json.map("status", m.get("status")) : AiDataGuard.WITHHELD;
                }
                case "amqp.health" -> {
                    var m = Json.obj(v);
                    yield m.get("connected") instanceof Boolean c && m.get("channelOpen") instanceof Boolean b ? Json.map("connected", c, "channelOpen", b) : AiDataGuard.WITHHELD;
                }
                default -> AiDataGuard.WITHHELD;
            };
        } catch (RuntimeException unsafe) {
            return AiDataGuard.WITHHELD;
        }
    }

    private static Object metadata(Object v, Set<String> fields) {
        if (!(v instanceof List<?> rows) || rows.size() > 100) return AiDataGuard.WITHHELD;
        var out = new ArrayList<Object>();
        for (Object value : rows) {
            var row = Json.obj(value);
            if (!row.keySet().equals(fields)) return AiDataGuard.WITHHELD;
            for (Object item : row.values())
                if (item != null && !(item instanceof Number) && !(item instanceof Boolean) && (!(item instanceof String t) || t.length() > 128 || !t.matches("[A-Za-z0-9_ .-]+")))
                    return AiDataGuard.WITHHELD;
            out.add(row);
        }
        return out;
    }

    /**
     * No model sees a workflow's raw nested payload. Match the complete plan and receipts first.
     * Entire raw results are withheld, even for unlabelled aliases crossing node boundaries.
     */
    public static String safeView(String plan, String raw, AiDataGuard.Policy policy) {
        try {
            var nodes = parse(plan);
            var doc = Json.obj(Json.parse(raw));
            if (!(doc.get("nodes") instanceof List<?> items) || items.size() != nodes.size())
                return AiDataGuard.WITHHELD;
            var safe = new ArrayList<Map<String, Object>>();
            for (int i = 0; i < nodes.size(); i++) {
                var n = nodes.get(i);
                var m = Json.obj(items.get(i));
                if (!n.id().equals(m.get("id")) || !n.tool().equals(m.get("tool"))) return AiDataGuard.WITHHELD;
                var v = Json.map("id", n.id(), "tool", n.tool(), "status", m.get("status"));
                if ("REJECTED".equals(m.get("status")) && m.get("error") instanceof Map<?, ?> error) {
                    v.put("error", Json.map("code", error.get("code"), "parameter", error.get("parameter"), "guidance", error.get("guidance"), "sideEffect", "NONE"));
                }
                for (String k : List.of("chars", "rawOmitted", "elapsedMs", "failure", "reusedFrom"))
                    if (m.containsKey(k)) v.put(k, m.get(k));
                if (m.get("raw") instanceof String rawValue) v.put("data", healthProjection(n, rawValue, policy));
                safe.add(v);
            }
            return policy.filter(Json.write(Json.map("workflowVersion", 1, "nodes", safe, "notice", "Read-only workflow raw outputs are owner-only; typed health/metadata facts are projected when recognized. Use CALL_TOOL only for missing required content, not already visible facts.", "businessVerification", "NOT_ESTABLISHED")));
        } catch (RuntimeException e) {
            return AiDataGuard.WITHHELD;
        }
    }
}
