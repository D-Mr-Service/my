package com.exchange.dmr.cn.agent.runtime.history;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Compact durable metadata; raw payloads remain in the checkpoint archive.
 */
public final class HistoryIndex {
    private HistoryIndex() {
    }

    public static List<Object> list(Map<String, Object> state, String key) {
        Object raw = state.get(key);
        return raw instanceof List<?> l ? new ArrayList<>(l) : new ArrayList<>();
    }

    public static void append(Map<String, Object> state, String key, Object item) {
        var list = list(state, key);
        list.add(item);
        state.put(key, list);
    }

    public static String page(List<?> entries, String offset, String limit) {
        int o = Integer.parseInt(offset), n = Integer.parseInt(limit);
        if (o < 0 || o > entries.size() || n < 1 || n > 20) throw new IllegalArgumentException("Page bounds");
        int end = Math.min(entries.size(), o + n);
        return Json.write(Json.map("offset", o, "nextOffset", end, "total", entries.size(), "items", entries.subList(o, end)));
    }
}
