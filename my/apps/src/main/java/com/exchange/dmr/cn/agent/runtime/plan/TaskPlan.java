package com.exchange.dmr.cn.agent.runtime.plan;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.role.ContextIsolation;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import java.util.*;

/**
 * Per-frame, checkpointed objective DAG. The model proposes goals, not executable commands.
 * A reported completion is a model assertion with committed references, never a Java PASS verdict.
 */
public final class TaskPlan {
    private TaskPlan() {
    }

    private static final int MAX = 24;
    private static final Set<String> TERMINAL = Set.of("REPORTED_COMPLETE", "FAILED", "SKIPPED", "BLOCKED");

    private static List<Map<String, Object>> rows(Map<String, Object> s) {
        return HistoryIndex.list(s, "objectivePlan").stream().map(v -> new LinkedHashMap<>(Json.obj(v))).<Map<String, Object>>map(v -> v).collect(java.util.stream.Collectors.toCollection(ArrayList::new));
    }

    public static boolean exists(Map<String, Object> s) {
        return s.containsKey("objectivePlan");
    }

    public static String create(Map<String, Object> s, String text) {
        if (exists(s))
            throw new IllegalArgumentException("Plan already exists; update the active objective, do not recreate completed work");
        if (text.length() > 12000 || !(Json.parse(text) instanceof List<?> list) || list.isEmpty() || list.size() > MAX)
            throw new IllegalArgumentException("Plan must be 1..24 objectives");
        var out = new ArrayList<Map<String, Object>>();
        var ids = new HashSet<String>();
        for (Object item : list) {
            var m = Json.obj(item);
            if (!m.keySet().equals(Set.of("id", "goal", "after")))
                throw new IllegalArgumentException("Objective requires id, goal, after");
            String id = Json.str(m, "id"), goal = Json.str(m, "goal");
            if (!id.matches("[a-z][a-z0-9_-]{0,39}") || !ids.add(id) || goal.isBlank() || goal.length() > 480 || !(m.get("after") instanceof List<?> deps) || deps.size() > MAX)
                throw new IllegalArgumentException("Invalid objective ID, goal or dependencies");
            var after = new ArrayList<String>();
            for (Object d : deps) {
                if (!(d instanceof String v) || v.equals(id) || after.contains(v))
                    throw new IllegalArgumentException("Invalid objective dependency");
                after.add(v);
            }
            out.add(Json.map("id", id, "goal", goal, "after", after, "status", "PENDING"));
        }
        var done = new HashSet<String>();
        while (done.size() < out.size()) {
            int before = done.size();
            for (var row : out) if (done.containsAll((List<?>) row.get("after"))) done.add(Json.str(row, "id"));
            if (before == done.size()) throw new IllegalArgumentException("Unknown or cyclic objective dependency");
        }
        advance(s, out);
        AgentTrace.info("PLAN_CREATED", "objectives=" + out.size() + " activeRef=" + AgentTrace.hash(String.valueOf(s.getOrDefault("activeObjective", ""))));
        return Json.write(view(s));
    }

    private static void advance(Map<String, Object> s, List<Map<String, Object>> rows) {
        var byId = new HashMap<String, Map<String, Object>>();
        for (var row : rows) byId.put(Json.str(row, "id"), row);
        boolean changed;
        do {
            changed = false;
            for (var row : rows)
                if ("PENDING".equals(row.get("status")) && ((List<?>) row.get("after")).stream().map(byId::get).anyMatch(d -> Set.of("FAILED", "SKIPPED", "BLOCKED").contains(d.get("status")))) {
                    row.put("status", "SKIPPED");
                    row.put("reason", "Dependency did not complete; not executed");
                    changed = true;
                }
        } while (changed);
        s.remove("activeObjective");
        for (var row : rows)
            if ("PENDING".equals(row.get("status")) && ((List<?>) row.get("after")).stream().map(byId::get).allMatch(d -> "REPORTED_COMPLETE".equals(d.get("status")))) {
                row.put("status", "ACTIVE");
                row.put("startAfter", s.getOrDefault("lastResultId", 0L));
                s.put("activeObjective", row.get("id"));
                break;
            }
        s.put("objectivePlan", rows);
        s.remove("objectiveReplans");
        s.remove("replanFingerprint");
        AgentTrace.info("PLAN_ADVANCE", "activeRef=" + AgentTrace.hash(String.valueOf(s.getOrDefault("activeObjective", ""))) + " pending=" + rows.stream().filter(r -> "PENDING".equals(r.get("status"))).count() + " completeReported=" + rows.stream().filter(r -> "REPORTED_COMPLETE".equals(r.get("status"))).count() + " blocked=" + rows.stream().filter(r -> "BLOCKED".equals(r.get("status"))).count() + " skipped=" + rows.stream().filter(r -> "SKIPPED".equals(r.get("status"))).count() + " failed=" + rows.stream().filter(r -> "FAILED".equals(r.get("status"))).count());
    }

    public static String update(Map<String, Object> s, String id, String status, String evidence, String reason) {
        if (!Objects.equals(id, s.get("activeObjective")) || !Set.of("REPORTED_COMPLETE", "FAILED", "SKIPPED", "BLOCKED").contains(status) || reason.isBlank() || reason.length() > 600)
            throw new IllegalArgumentException("Update active objective with REPORTED_COMPLETE, FAILED, SKIPPED or BLOCKED and reason");
        if (!(Json.parse(evidence) instanceof List<?> refs) || refs.size() > 12)
            throw new IllegalArgumentException("Evidence must be JSON array of committed result IDs, at most 12");
        var list = rows(s);
        var row = list.stream().filter(v -> id.equals(v.get("id"))).findFirst().orElseThrow();
        long start = ((Number) row.getOrDefault("startAfter", 0L)).longValue();
        var valid = new LinkedHashSet<Long>();
        boolean returned = false;
        for (Object ref : refs) {
            if (!(ref instanceof Long n) || n.longValue() <= start || !valid.add(n.longValue()))
                throw new IllegalArgumentException("Evidence must be distinct results committed during this objective");
            long num = n.longValue();
            var record = ContextIsolation.history(s, "results").stream().map(Json::obj).filter(v -> Objects.equals(v.get("scope"), s.getOrDefault("activeTask", "root")) && v.get("id") instanceof Number r && r.longValue() == num).findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown or out-of-frame evidence"));
            if (Set.of("SET_PLAN", "UPDATE_PLAN", "READ_PLAN", "LIST_RESULTS", "READ_RESULT", "LIST_TASKS", "LIST_RESPONSES", "READ_RESPONSE", "REMEMBER_FACT", "READ_FACT", "LIST_FACTS", "SEARCH_HISTORY").contains(record.get("kind")))
                throw new IllegalArgumentException("Use original execution evidence, not plan or read wrappers");
            if ("RETURNED".equals(record.get("status"))) returned = true;
        }
        if ("REPORTED_COMPLETE".equals(status) && !returned)
            throw new IllegalArgumentException("Completion needs at least one original returned evidence reference; not an automatic business PASS");
        row.put("status", status);
        row.put("evidence", List.copyOf(valid));
        row.put("reason", reason);
        AgentTrace.info("OBJECTIVE_UPDATE", "objectiveRef=" + AgentTrace.hash(id) + " status=" + status + " evidenceCount=" + valid.size());
        advance(s, list);
        return Json.write(view(s));
    }

    public static boolean stall(Map<String, Object> s, String reason) {
        if (!(s.get("activeObjective") instanceof String id)) return false;
        var list = rows(s);
        for (var row : list)
            if (id.equals(row.get("id"))) {
                row.put("status", "BLOCKED");
                AgentTrace.warn("OBJECTIVE_STALLED", "objectiveRef=" + AgentTrace.hash(id));
                row.put("reason", reason);
                row.put("lastResultId", s.getOrDefault("lastResultId", 0L));
                advance(s, list);
                return true;
            }
        return false;
    }

    public static boolean incomplete(Map<String, Object> s) {
        return exists(s) && rows(s).stream().anyMatch(r -> !"REPORTED_COMPLETE".equals(r.get("status")));
    }

    public static Map<String, Object> view(Map<String, Object> s) {
        var list = rows(s);
        var counts = new TreeMap<String, Long>();
        for (var r : list) counts.merge(Json.str(r, "status"), 1L, Long::sum);
        var active = list.stream().filter(r -> "ACTIVE".equals(r.get("status"))).findFirst().orElse(Map.of());
        return Json.map("active", active, "counts", counts, "objectives", list, "verification", "MODEL_REPORTED_NOT_AUTOMATIC_PASS");
    }

    public static String activeGoal(Map<String, Object> s) {
        return rows(s).stream().filter(r -> "ACTIVE".equals(r.get("status"))).map(r -> Json.str(r, "goal")).findFirst().orElse("");
    }

    public static Map<String, Object> compact(Map<String, Object> s) {
        var v = view(s);
        return Json.map("active", v.get("active"), "counts", v.get("counts"), "next", rows(s).stream().filter(r -> "PENDING".equals(r.get("status"))).limit(3).map(r -> Json.map("id", r.get("id"), "goal", r.get("goal"))).toList(), "verification", v.get("verification"));
    }
}
