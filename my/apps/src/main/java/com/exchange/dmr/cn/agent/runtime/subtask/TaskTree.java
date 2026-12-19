package com.exchange.dmr.cn.agent.runtime.subtask;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Depth-first delegation, one shared root ledger. Each frame has its own goal and working state.
 */
public final class TaskTree {
    private TaskTree() {
    }

    private static final List<String> ISOLATED = List.of("facts", "learnedReferences", "actionError", "actionRepairCount", "lastOutcome", "failureDetail", "publicAction", "responseId", "plainFinal", "agentRole", "repairCounts", "delegation", "protectedPage", "parallelProgress", "parallelReservation", "workflowResume", "workflowProgress");

    private static List<String> frame(Map<String, Object> s) {
        var keys = new ArrayList<>(FRAME);
        if (com.exchange.dmr.cn.agent.role.ContextIsolation.isolated(s)) keys.addAll(ISOLATED);
        return keys;
    }

    private static final List<String> FRAME = List.of("activeTask", "activeGoal", "note", "observation", "lastResultId", "lastKind", "lastName", "lastAction", "repeat", "callCeiling", "tokenCeiling", "lastProgress", "progressSamples", "progressMemory", "summaryThrough", "recoveryModel", "contextRetries", "routeRetries", "contextReduced", "repairStrategy", "diagnostic", "diagnosticAttempts", "buildEvidence", "buildReplans", "noProgressReplans", "replanAdvice", "replanFingerprint", "sourceResultId", "executionProgress", "committedReadOnly", "objectivePlan", "activeObjective", "objectiveReplans", "replanHistory", "evidenceCoverage", "catalogEvidenceId", "retainedEvidence", "visibleCompleteEvidence", "visibleEvidenceRevision");

    public static void init(Map<String, Object> s) {
        s.putIfAbsent("activeTask", "root");
        s.putIfAbsent("parents", List.of());
        s.putIfAbsent("tasks", List.of());
        s.putIfAbsent("childSeq", 0L);
    }

    public static boolean isChild(Map<String, Object> s) {
        return !"root".equals(s.getOrDefault("activeTask", "root"));
    }

    public static long callCeiling(Map<String, Object> s, Limits l) {
        return isChild(s) ? Math.min(l.maxCalls(), Json.num(s, "callCeiling")) : l.maxCalls();
    }

    public static long tokenCeiling(Map<String, Object> s, Limits l) {
        return isChild(s) ? Math.min(l.totalTokens(), Json.num(s, "tokenCeiling")) : l.totalTokens();
    }

    public static String goal(Map<String, Object> s) {
        return isChild(s) ? Json.str(s, "activeGoal") : Json.str(s, "goal");
    }

    public static String create(Map<String, Object> s, Limits l, String goal, String calls, String tokens) {
        var parents = HistoryIndex.list(s, "parents");
        long seq = Json.num(s, "childSeq"), c = Long.parseLong(calls), t = Long.parseLong(tokens), used = Json.num(s, "tokens"), usedCalls = Json.num(s, "calls");
        if (goal.isBlank() || goal.getBytes(StandardCharsets.UTF_8).length > 1800 || goal.indexOf(0) >= 0 || parents.size() >= 3 || seq >= 32)
            throw new IllegalArgumentException("Subtask size/depth/count limit");
        if (c < 1 || c >= callCeiling(s, l) - usedCalls || t < 1 || t >= tokenCeiling(s, l) - used)
            throw new IllegalArgumentException("Child must leave parent budget");
        String parent = Json.str(s, "activeTask");
        if (goal.equals(goal(s))) throw new IllegalArgumentException("Repeated subtask goal");
        for (Object x : parents) {
            var f = Json.obj(x);
            if (goal.equals(f.get("activeGoal"))) throw new IllegalArgumentException("Recursive subtask goal");
        }
        if (goal.equals(s.get("goal"))) throw new IllegalArgumentException("Recursive root goal");
        for (Object x : HistoryIndex.list(s, "tasks")) {
            var f = Json.obj(x);
            if (parent.equals(f.get("parent")) && goal.equals(f.get("goal")))
                throw new IllegalArgumentException("Subtask already completed or blocked; inspect LIST_TASKS");
        }
        var frame = new LinkedHashMap<String, Object>();
        var keys = frame(s);
        for (String k : keys) if (s.containsKey(k)) frame.put(k, s.get(k));
        parents.add(frame);
        s.put("parents", parents);
        s.put("childSeq", seq + 1);
        for (String k : keys) s.remove(k);
        String id = "s" + (seq + 1);
        s.put("activeTask", id);
        s.put("activeGoal", goal);
        s.put("note", "");
        s.put("observation", "");
        s.put("lastAction", "");
        s.put("repeat", 0L);
        s.put("callCeiling", usedCalls + c);
        s.put("tokenCeiling", used + t);
        return id;
    }

    public static String finish(Map<String, Object> s, String status, String answer) {
        var parents = HistoryIndex.list(s, "parents");
        if (parents.isEmpty()) throw new IllegalStateException("No parent frame");
        String id = Json.str(s, "activeTask"), goal = goal(s);
        var frame = Json.obj(parents.removeLast());
        String parent = Json.str(frame, "activeTask");
        var item = Json.map("id", id, "parent", parent, "goal", goal, "status", status, "resultRef", s.getOrDefault("lastResultId", 0L));
        HistoryIndex.append(s, "tasks", item);
        for (String k : frame(s)) s.remove(k);
        s.putAll(frame);
        s.put("parents", parents);
        return Json.write(Json.map("subtask", id, "status", status, "answer", answer, "evidenceRef", item.get("resultRef")));
    }
}
