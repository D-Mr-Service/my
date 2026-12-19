package com.exchange.dmr.cn.agent.learning;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.role.ContextIsolation;
import com.exchange.dmr.cn.agent.runtime.repair.WriteReadback;

import java.util.*;

/**
 * Exact-target, consecutive read/change/read evidence. State transitions are evidence, not causal proof.
 */
public final class ObservedTransitions {
    private ObservedTransitions() {
    }

    public static boolean observe(Map<String, Object> state, String tool, Map<String, Object> args, String safe, long ref, boolean write) {
        return observe(state, tool, args, safe, ref, write, null);
    }

    public static boolean observe(Map<String, Object> state, String tool, Map<String, Object> args, String safe, long ref, boolean write, com.exchange.dmr.cn.agent.registry.CapabilityRegistry registry) {
        String scope = String.valueOf(state.getOrDefault("activeTask", "root"));
        var history = ContextIsolation.history(state, "results");
        if (history.isEmpty()) return false;
        var last = Json.obj(history.getLast());
        if (!Objects.equals(last.get("id"), ref) || !"RETURNED".equals(last.get("status"))) return false;
        long previous = history.size() < 2 ? 0 : ((Number) Json.obj(history.get(history.size() - 2)).get("id")).longValue();
        var old = state.get("observedTransition") instanceof Map<?, ?> m ? Json.obj(m) : Map.<String, Object>of();
        boolean adjacent = scope.equals(old.get("scope")) && Objects.equals(old.get("ref"), previous);
        try {
            if (write) {
                var plan = registry == null ? WriteReadback.plan(tool, args) : registry.readback(tool, args);
                if (!adjacent || !"READ".equals(old.get("stage")) || plan.isEmpty() || plan.get().subset() || !Objects.equals(plan.get().target(), old.get("target"))) {
                    return state.remove("observedTransition") != null;
                }
                var p = plan.get();
                String expected = WriteReadback.digest(p.expected());
                if (expected.equals(old.get("digest"))) return state.remove("observedTransition") != null;
                String contract = TranslationService.digest(state.getOrDefault("projectRevision", "") + "|" + tool + "\n" + p.tool() + "\n" + p.shape() + "\n" + String.join(",", new TreeSet<>(args.keySet())));
                state.put("observedTransition", Json.map("stage", "WRITE", "scope", scope, "ref", ref, "beforeRef", previous, "target", p.target(), "expectedDigest", expected, "writeTool", tool, "verifyTool", p.tool(), "contract", contract));
                return true;
            }
            if (!WriteReadback.readSupported(tool) && (registry == null || !registry.staticReadOnly(tool)))
                return state.remove("observedTransition") != null;
            String target = WriteReadback.targetKey(tool, args);
            var shape = WriteReadback.readSupported(tool) ? WriteReadback.shape(tool) : WriteReadback.Shape.JSON;
            String digest = WriteReadback.digest(WriteReadback.project(shape, safe));
            if (adjacent && "WRITE".equals(old.get("stage")) && target.equals(old.get("target"))) {
                var episodes = new ArrayList<Object>();
                if (state.get("verifiedWorkflowEpisodes") instanceof List<?> rows) episodes.addAll(rows);
                if (episodes.size() < 64) {
                    boolean matched = digest.equals(old.get("expectedDigest"));
                    episodes.add(Json.map("revision", state.getOrDefault("projectRevision", ""), "writeTool", old.get("writeTool"), "verifyTool", tool, "contract", old.get("contract"), "before", "MISMATCHED", "after", matched ? "MATCHED" : "MISMATCHED", "outcome", matched ? "OBSERVED_REPAIR" : "OBSERVED_NOT_REPAIRED", "writeNode", "receipt-" + old.get("ref"), "verifyNode", "receipt-" + ref, "resultRef", ref, "beforeRef", old.get("beforeRef"), "writeRef", old.get("ref"), "evidenceType", "CONSECUTIVE_STATE_TRANSITION"));
                    state.put("verifiedWorkflowEpisodes", episodes);
                }
            }
            state.put("observedTransition", Json.map("stage", "READ", "scope", scope, "ref", ref, "target", target, "digest", digest));
            return true;
        } catch (RuntimeException invalid) {
            return state.remove("observedTransition") != null;
        }
    }
}
