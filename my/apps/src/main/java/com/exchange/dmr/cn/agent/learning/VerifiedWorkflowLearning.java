package com.exchange.dmr.cn.agent.learning;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.*;

/**
 * Automatically verified, narrow observations of readback state. No untrusted model knowledge activation.
 */
public final class VerifiedWorkflowLearning {
    private final ManagedRecords records;
    private java.util.function.Supplier<String> revision = () -> "";

    public VerifiedWorkflowLearning scoped(java.util.function.Supplier<String> source) {
        revision = source;
        return this;
    }

    private boolean current(Map<String, Object> r) {
        return revision.get().equals(r.getOrDefault("revision", ""));
    }

    private static final ManagedRecords.Kind KIND = ManagedRecords.Kind.REPAIR_EXPERIENCE;

    public VerifiedWorkflowLearning(ManagedRecords records) {
        this.records = records;
    }

    private static long num(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number n ? n.longValue() : 0L;
    }

    public static Map<String, Object> update(Map<String, Object> prior, Map<String, Object> event, long now) {
        String write = Json.str(event, "writeTool"), read = Json.str(event, "verifyTool"), contract = Json.str(event, "contract"), before = Json.str(event, "before"), after = Json.str(event, "after"), outcome = Json.str(event, "outcome");
        if (!write.matches("[a-z][a-z0-9_.-]{0,79}") || !read.matches("[a-z][a-z0-9_.-]{0,79}") || !contract.matches("[a-f0-9]{64}") || !Set.of("MATCHED", "MISMATCHED", "UNAVAILABLE").contains(before) || !Set.of("MATCHED", "MISMATCHED").contains(after) || !outcome.equals(before.equals("MISMATCHED") ? (after.equals("MATCHED") ? "OBSERVED_REPAIR" : "OBSERVED_NOT_REPAIRED") : "POSTCONDITION_ONLY"))
            throw new IllegalArgumentException("Verification metadata");
        var r = prior == null ? Json.map("writeTool", write, "verifyTool", read, "contract", contract, "success", 0L, "failure", 0L, "postconditionOnly", 0L) : new LinkedHashMap<>(prior);
        String count = outcome.equals("OBSERVED_REPAIR") ? "success" : outcome.equals("OBSERVED_NOT_REPAIRED") ? "failure" : "postconditionOnly";
        r.put(count, Math.addExact(num(r, count), 1));
        String state = RepairExperience.confidence(num(r, "success"), num(r, "failure"));
        if (count.equals("failure") && num(r, "success") > 0 && !"RETIRED".equals(state)) state = "CONFLICT";
        if (count.equals("postconditionOnly") && prior != null) state = String.valueOf(prior.get("state"));
        r.put("state", state);
        if (!count.equals("postconditionOnly") || prior == null) r.put("updated", now);
        r.put("lastObserved", now);
        r.put("lastOutcome", outcome);
        r.put("verification", "OBSERVED_STATE_TRANSITION_NOT_CAUSAL_PROOF");
        r.put("candidateState", outcome.equals("POSTCONDITION_ONLY") ? "POSTCONDITION_OBSERVED" : "VERIFIED_OBSERVATION");
        return r;
    }

    public void record(String task, List<?> events) throws Exception {
        if (!task.matches("[A-Za-z0-9_-]{1,80}") || events.size() > 64)
            throw new IllegalArgumentException("Learning bounds");
        if (events.isEmpty()) return;
        records.locked(KIND, s -> {
            for (Object o : events) {
                var e = Json.obj(o);
                long ref = num(e, "resultRef");
                if (ref < 1) throw new IllegalArgumentException("Result reference");
                String key = "business-receipt-" + TranslationService.digest(task + ":" + ref + ":" + Json.str(e, "writeNode") + ":" + Json.str(e, "verifyNode"));
                if (s.get(key) != null) continue;
                String version = String.valueOf(e.getOrDefault("revision", revision.get()));
                String stat = "business-stat-" + TranslationService.digest((version.isEmpty() ? "" : version + ":") + Json.str(e, "writeTool") + ":" + Json.str(e, "verifyTool") + ":" + Json.str(e, "contract"));
                var prior = s.get(stat);
                var row = update(prior, e, System.currentTimeMillis());
                row.put("revision", version);
                var tasks = new TreeSet<String>();
                if (prior != null && prior.get("independent") instanceof List<?> a)
                    for (var v : a) tasks.add((String) v);
                if ("OBSERVED_REPAIR".equals(e.get("outcome")) && tasks.size() < 2)
                    tasks.add(TranslationService.digest(task));
                row.put("independent", List.copyOf(tasks));
                if ("ACTIVE".equals(row.get("state")) && (tasks.size() < 2 || num(row, "failure") > 0))
                    row.put("state", num(row, "failure") > 0 ? "CONFLICT" : "CANDIDATE");
                row.put("id", stat);
                row.put("latestEvidence", Json.map("task", task, "resultRef", ref));
                s.put(stat, row);
                s.put(key, Json.map("task", task, "resultRef", ref, "outcome", e.get("outcome"), "stat", stat));
            }
            return null;
        });
    }

    public void mute(String id, boolean mute) throws Exception {
        if (!id.matches("business-stat-[0-9a-f]{64}")) throw new IllegalArgumentException("Statistic id");
        records.locked(KIND, s -> {
            var row = s.get(id);
            if (row == null) throw new IllegalArgumentException("Unknown statistic");
            row.put("muted", mute);
            s.put(id, row);
            return null;
        });
    }

    public List<Map<String, Object>> list(String query, int offset, int limit) throws Exception {
        return records.locked(KIND, s -> s.prefix("business-stat-", query, offset, limit)).stream().map(row -> {
            var view = new LinkedHashMap<>(row);
            view.put("state", !current(row) ? "EXPIRED" : Boolean.TRUE.equals(row.get("muted")) ? "MUTED" : RepairExperience.lifecycle(row, System.currentTimeMillis()));
            if ("ACTIVE".equals(view.get("state"))) view.put("advisorySkill", skill(view));
            return (Map<String, Object>) view;
        }).toList();
    }

    public List<Map<String, Object>> hints(String goal) throws Exception {
        var out = new ArrayList<Map<String, Object>>();
        var names = new LinkedHashSet<String>();
        var matcher = java.util.regex.Pattern.compile("\\b(?:db|redis|es|amqp|mq|project)\\.[a-z][a-z0-9_.-]{0,70}\\b").matcher(goal);
        while (matcher.find() && names.size() < 3) names.add(matcher.group());
        for (String name : names)
            for (var row : list(name, 0, 3)) {
                if ("ACTIVE".equals(row.get("state")) && out.size() < 3) out.add(row);
            }
        return List.copyOf(out);
    }

    public List<Map<String, Object>> activeSkills(String query) throws Exception {
        String q = query.length() > 300 ? query.substring(0, 300) : query;
        var all = new ArrayList<Map<String, Object>>();
        for (int off = 0; ; off += 100) {
            var page = list(q, off, 100);
            all.addAll(page);
            if (page.size() < 100) break;
        }
        return all.stream().filter(r -> "ACTIVE".equals(r.get("state"))).map(r -> Json.map("id", "learned-" + Json.str(r, "id").substring("business-stat-".length(), "business-stat-".length() + 56), "summary", "Evidence-derived advisory: " + r.get("writeTool"), "body", r.get("advisorySkill"))).toList();
    }

    public String loadSkill(String id) throws Exception {
        if (!id.matches("learned-[a-f0-9]{56}")) throw new IllegalArgumentException("Learned skill ID");
        var rows = records.locked(KIND, s -> s.prefix("business-stat-" + id.substring(8), "", 0, 2));
        if (rows.size() != 1 || !current(rows.getFirst()) || Boolean.TRUE.equals(rows.getFirst().get("muted")) || !"ACTIVE".equals(RepairExperience.lifecycle(rows.getFirst(), System.currentTimeMillis())))
            throw new IllegalArgumentException("Learned skill no longer active");
        return skill(rows.getFirst());
    }

    public static String skill(Map<String, Object> row) {
        return "Evidence-derived repair pattern for " + Json.str(row, "writeTool") + ". Read the same target with " + Json.str(row, "verifyTool") + " before and after a justified change. Validate the current argument contracts and exact target. Never repeat an uncertain write. Use independent readback, preserve mismatches, and do not infer root cause from correlation. No stored arguments or executable script.";
    }
}
