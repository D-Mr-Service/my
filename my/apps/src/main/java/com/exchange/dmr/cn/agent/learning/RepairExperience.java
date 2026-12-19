package com.exchange.dmr.cn.agent.learning;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.*;

/**
 * Durable, tenant-scoped statistics from trusted Java repair receipts only.
 * Low-performing hints are retired, not deleted. No model-supplied repair script or permission.
 */
public final class RepairExperience {
    private static final ManagedRecords.Kind KIND = ManagedRecords.Kind.REPAIR_EXPERIENCE;
    private final ManagedRecords records;

    public RepairExperience(ManagedRecords records) {
        this.records = records;
    }

    private static long number(Map<String, Object> m, String k) {
        return m.get(k) instanceof Number n ? n.longValue() : 0L;
    }

    public static String confidence(long success, long failure) {
        long total = success + failure;
        if (total >= 5 && success * 5 < total * 2) return "RETIRED";
        if (total >= 2 && success * 5 >= total * 3) return "ACTIVE";
        return "CANDIDATE";
    }

    private static final long MAX_HINT_AGE = 90L * 86400000;

    public static String lifecycle(Map<String, Object> row, long now) {
        String state = Json.str(row, "state");
        long updated = number(row, "updated");
        return "ACTIVE".equals(state) && (updated <= 0 || updated > now || now - updated > MAX_HINT_AGE) ? "EXPIRED" : state;
    }

    private static String stat(String tool) {
        return "stat-" + tool;
    }

    /**
     * Called only with receipt metadata produced by ResultArchive. Idempotent across task resumes.
     */
    public void record(String task, List<?> episodes) throws Exception {
        if (!task.matches("[A-Za-z0-9_-]{1,80}") || episodes.size() > 64)
            throw new IllegalArgumentException("Repair receipt bounds");
        if (episodes.isEmpty()) return;
        records.locked(KIND, s -> {
            for (Object v : episodes) {
                var e = Json.obj(v);
                String tool = Json.str(e, "tool"), outcome = Json.str(e, "outcome");
                long failure = number(e, "failureRef"), followup = number(e, "followupRef");
                if (!tool.matches("[a-z][a-z0-9_.-]{0,79}") || !"TOOL_REJECTED_BEFORE_EXECUTION".equals(e.get("code")) || failure < 1 || followup <= failure || !Set.of("RETURNED_AFTER_CORRECTION", "RETURNED_WITHOUT_CHANGED_ARGS", "REJECTED_AGAIN", "UNRESOLVED").contains(outcome))
                    throw new IllegalArgumentException("Invalid repair receipt");
                String key = "receipt-" + com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(task + ":" + failure + ":" + followup);
                if (s.get(key) != null) continue;
                String revision = String.valueOf(e.getOrDefault("revision", ""));
                var row = s.get(stat(tool));
                if (row != null && !revision.equals(row.getOrDefault("revision", ""))) row = null;
                if (row == null)
                    row = Json.map("tool", tool, "code", "TOOL_REJECTED_BEFORE_EXECUTION", "success", 0L, "failure", 0L, "other", 0L);
                String count = outcome.equals("RETURNED_AFTER_CORRECTION") ? "success" : outcome.equals("REJECTED_AGAIN") ? "failure" : "other";
                row.put(count, Math.addExact(number(row, count), 1));
                row.put("state", confidence(number(row, "success"), number(row, "failure")));
                row.put("updated", System.currentTimeMillis());
                row.put("revision", revision);
                s.put(stat(tool), row);
                s.put(key, Json.map("task", task, "tool", tool, "failureRef", failure, "followupRef", followup, "outcome", outcome));
            }
            return null;
        });
    }

    public List<Map<String, Object>> stats(int offset, int limit) throws Exception {
        return records.locked(KIND, s -> s.prefix("stat-", "", offset, limit).stream().map(row -> {
            var view = new LinkedHashMap<>(row);
            view.put("state", lifecycle(row, System.currentTimeMillis()));
            return (Map<String, Object>) view;
        }).toList());
    }

    /**
     * Only exact registered-style middleware IDs in current task/outcome; max three hints.
     */
    public List<Map<String, Object>> hints(String goal) throws Exception {
        return hints(goal, "");
    }

    public List<Map<String, Object>> hints(String goal, String revision) throws Exception {
        var out = new ArrayList<Map<String, Object>>();
        var seen = new HashSet<String>();
        var m = java.util.regex.Pattern.compile("\\b(?:db|redis|es|amqp|mq|project)\\.[a-z][a-z0-9_.-]{0,70}\\b").matcher(goal);
        int lookups = 0;
        while (m.find() && lookups < 3) {
            String tool = m.group();
            if (!seen.add(tool)) continue;
            lookups++;
            var row = records.get(KIND, stat(tool));
            if (row != null && revision.equals(row.getOrDefault("revision", "")) && "ACTIVE".equals(lifecycle(row, System.currentTimeMillis())))
                out.add(Json.map("tool", tool, "observedCorrectedReturns", row.get("success"), "observedRepeatRejections", row.get("failure"), "hint", "After a preflight rejection, inspect the exact current registered argument contract and correct only the invalid arguments. Never replay uncertain writes.", "businessVerification", "NOT_ESTABLISHED"));
        }
        return out;
    }
}
