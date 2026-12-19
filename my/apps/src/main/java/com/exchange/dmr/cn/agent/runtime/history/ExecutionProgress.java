package com.exchange.dmr.cn.agent.runtime.history;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Bounded per-frame receipt ledger. No raw values, no inferred business success, no write deduplication.
 */
public final class ExecutionProgress {
    private ExecutionProgress() {
    }

    private static final int MAX = 24;

    private static String key(String fingerprint) {
        return TranslationService.digest(fingerprint);
    }

    public static void record(Map<String, Object> s, Map<String, Object> index) {
        var rows = HistoryIndex.list(s, "executionProgress");
        String kind = String.valueOf(index.get("kind"));
        String status = String.valueOf(index.get("status"));
        // Invalidate on writes or unknown effects. Proven read-only tools do not alter the epoch.
        if ((kind.equals("CALL_TOOL") && !Boolean.TRUE.equals(s.get("committedReadOnly"))) || Set.of("RUN_WORKFLOW", "PARALLEL_SUBTASKS", "SUBTASK_RESULT", "EVENT").contains(kind))
            for (int i = 0; i < rows.size(); i++) {
                var row = new LinkedHashMap<>(Json.obj(rows.get(i)));
                if ("RUN_READ_WORKFLOW".equals(row.get("kind"))) row.put("reuseEligible", false);
                rows.set(i, row);
            }
        var row = Json.map("id", index.get("id"), "kind", kind, "name", index.get("name"), "status", status, "code", index.get("code"));
        if (index.containsKey("sourceResultId")) row.put("sourceResultId", index.get("sourceResultId"));
        if ("RUN_READ_WORKFLOW".equals(kind) && "RETURNED".equals(status)) {
            row.put("key", key(String.valueOf(s.getOrDefault("lastAction", ""))));
            row.put("reuseEligible", true);
        }
        rows.add(row);
        while (rows.size() > MAX) rows.removeFirst();
        s.put("executionProgress", rows);
    }

    public static boolean repeatedWorkflow(Map<String, Object> s, String fingerprint) {
        String k = key(fingerprint);
        return HistoryIndex.list(s, "executionProgress").stream().map(Json::obj).filter(r -> Boolean.TRUE.equals(r.get("reuseEligible")) && k.equals(r.get("key"))).count() >= 2;
    }

    public static List<Map<String, Object>> view(Map<String, Object> s) {
        var rows = HistoryIndex.list(s, "executionProgress");
        return rows.stream().skip(Math.max(0, rows.size() - 12)).map(Json::obj).<Map<String, Object>>map(r -> {
            var v = new LinkedHashMap<>(r);
            v.remove("key");
            v.remove("reuseEligible");
            return v;
        }).toList();
    }
}
