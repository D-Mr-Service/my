package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;

import java.util.List;
import java.util.Map;

/**
 * Frame-visible evidence. Parent can inspect the final evidence reference of a completed child, not its raw model responses.
 */
public final class ContextIsolation {
    private ContextIsolation() {
    }

    public static boolean isolated(Map<String, Object> s) {
        return AgentRouter.current(s).isolated();
    }

    public static List<Object> history(Map<String, Object> s, String key) {
        var rows = HistoryIndex.list(s, key);
        if (!isolated(s)) return rows;
        String scope = String.valueOf(s.getOrDefault("activeTask", "root"));
        return rows.stream().filter(x -> {
            var row = Json.obj(x);
            return scope.equals(row.get(key.equals("tasks") ? "parent" : "scope"));
        }).toList();
    }

    public static String reference(Map<String, Object> s, String type, String id) {
        if (!isolated(s)) return id;
        long ref = Long.parseLong(id);
        boolean own = history(s, type).stream().anyMatch(x -> Json.obj(x).get("id") instanceof Number n && n.longValue() == ref);
        boolean child = type.equals("results") && history(s, "tasks").stream().anyMatch(x -> Json.obj(x).get("resultRef") instanceof Number n && n.longValue() == ref && ref > 0);
        if (!own && !child) throw new IllegalArgumentException("Evidence outside active agent frame");
        return id;
    }

    public static String goal(Map<String, Object> s) {
        return com.exchange.dmr.cn.agent.runtime.subtask.TaskTree.goal(s);
    }
}
