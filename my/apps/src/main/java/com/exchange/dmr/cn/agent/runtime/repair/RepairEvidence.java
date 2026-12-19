package com.exchange.dmr.cn.agent.runtime.repair;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Observe actual committed preflight rejections and the next attempt at the same tool.
 * RETURNED_AFTER_CORRECTION is proof of adapter return, NOT proof of the business result.
 * Never derive a retry authorization from these statistics.
 */
public final class RepairEvidence {
    private RepairEvidence() {
    }

    public static String resource(Map<String, Object> state, String tool, Map<String, Object> args) {
        var identity = new TreeMap<String, Object>();
        for (var entry : Json.obj(args).entrySet())
            if (entry.getKey().equals(state.get("identityField")) || entry.getKey().matches("(?i).*id|key|field|index|queue|path|table|exchange|object|target|resource|name|operation"))
                identity.put(entry.getKey(), entry.getValue());
        if (identity.isEmpty()) identity.putAll(Json.obj(args));
        return com.exchange.dmr.cn.agent.extension.ProjectExtensions.hash(List.of(tool, state.getOrDefault("projectRevision", ""), identity));
    }

    public static void observe(Map<String, Object> state, Map<String, Object> result) {
        if (!"CALL_TOOL".equals(result.get("kind")) || !(state.get("publicAction") instanceof Map<?, ?> a) || !(a.get("args") instanceof Map<?, ?> args) || !(result.get("id") instanceof Number ref))
            return;
        String tool = String.valueOf(result.get("name")), scope = String.valueOf(result.get("scope"));
        if (!tool.matches("[a-z][a-z0-9_.-]{0,79}") || !scope.matches("root|s[0-9]+")) return;
        String status = String.valueOf(result.get("status")), code = String.valueOf(result.get("code")), key = scope + ":" + tool;
        String revision = String.valueOf(state.getOrDefault("projectRevision", ""));
        String target = resource(state, tool, Json.obj(args));
        key += ":" + revision + ":" + target;
        String hash = com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(Json.write(new TreeMap<>(Json.obj(args))));
        var pending = state.get("repairPending") instanceof Map<?, ?> m ? new LinkedHashMap<>(Json.obj(m)) : new LinkedHashMap<String, Object>();
        if (pending.remove(key) instanceof Map<?, ?> old) {
            var events = HistoryIndex.list(state, "repairEpisodes");
            if (events.size() < 64) {
                String outcome = "RETURNED".equals(status) ? hash.equals(old.get("fingerprint")) ? "RETURNED_WITHOUT_CHANGED_ARGS" : "RETURNED_AFTER_CORRECTION" : "FAILURE".equals(status) ? "REJECTED_AGAIN" : "UNRESOLVED";
                events.add(Json.map("revision", revision, "target", target, "repairId", old.get("ref"), "tool", tool, "scope", scope, "code", "TOOL_REJECTED_BEFORE_EXECUTION", "failureRef", old.get("ref"), "followupRef", ref.longValue(), "outcome", outcome));
                state.put("repairEpisodes", events);
            }
        }
        if ("FAILURE".equals(status) && "TOOL_REJECTED_BEFORE_EXECUTION".equals(code) && pending.size() < 16)
            pending.put(key, Json.map("ref", ref.longValue(), "fingerprint", hash));
        if (pending.isEmpty()) state.remove("repairPending");
        else state.put("repairPending", pending);
    }

    public static List<Object> episodes(Map<String, Object> state) {
        return HistoryIndex.list(state, "repairEpisodes");
    }
}
