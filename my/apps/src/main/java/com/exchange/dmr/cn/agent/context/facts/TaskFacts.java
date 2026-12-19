package com.exchange.dmr.cn.agent.context.facts;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;

import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;

/**
 * Explicit immutable task facts. These are model notes with provenance, not verified evidence.
 */
public final class TaskFacts {
    private TaskFacts() {
    }

    public static Map<String, Object> facts(Map<String, Object> s) {
        return s.get("facts") instanceof Map<?, ?> m ? new TreeMap<>(Json.obj(m)) : new TreeMap<>();
    }

    public static String remember(Map<String, Object> s, CheckpointJournal j, String key, String value, String source) throws Exception {
        if (!key.matches("[a-zA-Z0-9_.-]{1,64}") || value.isBlank() || value.length() > 1600 || value.indexOf(0) >= 0)
            throw new IllegalArgumentException("Fact bounds");
        if (!source.equals("goal")) {
            int id = Integer.parseInt(source);
            var r = j.record(id);
            if (!"READY".equals(r.get("phase")) || !(r.get("lastResultId") instanceof Number n) || n.intValue() != id)
                throw new IllegalArgumentException("Unknown source result");
        }
        var f = facts(s);
        var v = Json.map("value", value, "source", source, "scope", s.getOrDefault("activeTask", "root"), "status", "UNVERIFIED_NOTE");
        Object old = f.get(key);
        if (old != null && !old.equals(v))
            throw new IllegalArgumentException("Fact immutable; choose a new key for a revision");
        if (old == null && f.size() >= 64)
            throw new IllegalArgumentException("Fact limit; use a knowledge document or result reference");
        f.put(key, v);
        s.put("facts", f);
        return "Saved task fact " + key;
    }

    public static String read(Map<String, Object> s, String key) {
        Object v = facts(s).get(key);
        if (v == null) throw new IllegalArgumentException("Unknown fact");
        return Json.write(Json.map("key", key, "fact", v));
    }

    public static String search(Map<String, Object> s, String q, String offset, String limit) {
        if (q.length() > 200) throw new IllegalArgumentException("Query limit");
        String query = q.toLowerCase(Locale.ROOT);
        var rows = facts(s).entrySet().stream().filter(e -> query.isBlank() || e.getKey().toLowerCase(Locale.ROOT).contains(query) || Json.str(Json.obj(e.getValue()), "value").toLowerCase(Locale.ROOT).contains(query)).map(e -> Json.map("key", e.getKey(), "source", Json.obj(e.getValue()).get("source"))).toList();
        return HistoryIndex.page(rows, offset, limit);
    }
}
