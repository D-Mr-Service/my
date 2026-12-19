package com.exchange.dmr.cn.agent.learning;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.runtime.repair.WriteReadback;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Independently repeated structured observations, not truth inferred from model prose.
 */
public final class ObservedKnowledge {
    private final ManagedRecords records;

    public ObservedKnowledge(ManagedRecords records) {
        this.records = records;
    }

    public static boolean supports(String tool) {
        return tool != null && tool.matches("[a-z][a-z0-9_.-]{0,79}") && !tool.startsWith("learning.") && !tool.startsWith("tool.") && !tool.startsWith("runtime.") && !tool.startsWith("history.");
    }

    public static Map<String, Object> advance(Map<String, Object> prior, String tool, String target, String fingerprint, String task, long ref, long now) {
        if (!supports(tool) || !target.matches("[a-f0-9]{64}") || !fingerprint.matches("[a-f0-9]{64}") || !task.matches("[A-Za-z0-9_-]{1,80}") || ref < 1)
            throw new IllegalArgumentException("Observation identity");
        var current = prior == null ? Json.map("tool", tool, "target", target, "state", "CANDIDATE", "fingerprint", fingerprint, "firstTask", task, "lastTask", task, "lastRef", ref, "samples", 1L, "updated", now, "seen", Json.map(task, ref), "conflicts", 0L) : new LinkedHashMap<>(prior);
        if (prior == null) return current;
        if (!Objects.equals(prior.get("target"), target) || !Objects.equals(prior.get("tool"), tool))
            throw new IllegalArgumentException("Observation target mismatch");
        var seen = prior.get("seen") instanceof Map<?, ?> m ? new LinkedHashMap<>(Json.obj(m)) : Json.map(String.valueOf(prior.get("lastTask")), prior.get("lastRef"));
        if (seen.get(task) instanceof Number n && ref <= n.longValue()) return current;
        // Bounded dedupe: never silently drop an old task and count its replay as independent evidence.
        if (seen.size() >= 256 && !seen.containsKey(task)) {
            current.put("state", "EVIDENCE_CAP_REACHED");
            return current;
        }
        boolean independent = !seen.containsKey(task);
        seen.put(task, ref);
        current.put("seen", seen);
        boolean expired = now - ((Number) prior.getOrDefault("updated", 0L)).longValue() > 30L * 86400000L;
        if (!fingerprint.equals(prior.get("fingerprint")) || expired) {
            current.put("state", expired ? "CANDIDATE" : "CONFLICT");
            current.put("fingerprint", fingerprint);
            current.put("firstTask", task);
            current.put("samples", 1L);
            if (!expired)
                current.put("conflicts", Math.addExact(((Number) prior.getOrDefault("conflicts", 0L)).longValue(), 1L));
        } else if (independent) {
            current.put("state", "VERIFIED_OBSERVATION");
            current.put("samples", Math.min(1_000_000L, ((Number) prior.get("samples")).longValue() + 1));
        }
        current.put("lastTask", task);
        current.put("lastRef", ref);
        current.put("updated", now);
        return current;
    }

    public void observe(String task, String tool, Map<String, Object> args, String safe, long ref) throws Exception {
        if (!supports(tool) || !WriteReadback.clean(Json.write(args)) || !WriteReadback.clean(safe)) return;
        Object actual;
        if (WriteReadback.readSupported(tool)) actual = WriteReadback.project(WriteReadback.shape(tool), safe);
        else {
            try {
                actual = Json.parse(safe);
            } catch (IllegalArgumentException plain) {
                actual = safe;
            }
        }
        String target = WriteReadback.targetKey(tool, args);
        String fp = WriteReadback.digest(actual);
        String id = "observed-" + target;
        // Persist evidence IDs and digests only, never raw contents or model-generated instructions.
        records.locked(ManagedRecords.Kind.LEARNING, s -> {
            var prior = s.get(id);
            var row = advance(prior, tool, target, fp, task, ref, System.currentTimeMillis());
            row.put("id", id);
            row.put("source", "COMMITTED_READBACK");
            row.put("verification", "REPEATED_OBSERVATION_NOT_GENERAL_TRUTH");
            s.put(id, row);
            return null;
        });
    }

    /**
     * Resolve only a currently corroborated observation. The actual content remains in its original journal.
     */
    public Map<String, Object> evidence(String id) throws Exception {
        if (!id.matches("observed-[a-f0-9]{64}")) throw new IllegalArgumentException("Observation ID");
        var row = records.get(ManagedRecords.Kind.LEARNING, id);
        if (row == null || !"VERIFIED_OBSERVATION".equals(row.get("state")) || System.currentTimeMillis() - ((Number) row.getOrDefault("updated", 0L)).longValue() > 30L * 86400000L)
            throw new IllegalArgumentException("Observation unavailable or needs new verification");
        return Json.map("id", id, "tool", row.get("tool"), "target", row.get("target"), "task", row.get("lastTask"), "ref", row.get("lastRef"), "updated", row.get("updated"));
    }

    public List<Map<String, Object>> list(String query, int offset, int limit) throws Exception {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Observation limit");
        return records.locked(ManagedRecords.Kind.LEARNING, s -> s.prefix("observed-", query, offset, limit)).stream().map(row -> {
            var view = new LinkedHashMap<>(row);
            if (System.currentTimeMillis() - ((Number) view.getOrDefault("updated", 0L)).longValue() > 30L * 86400000L)
                view.put("state", "EXPIRED");
            view.remove("fingerprint");
            view.remove("seen");
            return (Map<String, Object>) view;
        }).toList();
    }
}
