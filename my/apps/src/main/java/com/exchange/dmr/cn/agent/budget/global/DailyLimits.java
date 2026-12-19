package com.exchange.dmr.cn.agent.budget.global;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeMap;

import static com.exchange.dmr.cn.agent.persistence.record.ManagedRecords.Kind.USAGE;

/**
 * Per-route and SDK admission counters. Conservative limits, never provider billing figures.
 */
public final class DailyLimits {
    private final ManagedRecords records;
    private volatile Map<String, Object> limits;
    private static final String KEY = "v35-component-limits";

    public DailyLimits(ManagedRecords records) {
        this.records = records;
    }

    private synchronized Map<String, Object> config() throws Exception {
        if (limits == null) {
            var row = records.get(USAGE, KEY);
            limits = row == null ? Map.of() : Map.copyOf(row);
        }
        return limits;
    }

    public synchronized void change(String key, long calls, long tokens) throws Exception {
        if (!key.matches("(model|project):[a-zA-Z0-9_.-]{1,80}") || calls < 0 || tokens < 0 || calls > 10000000L || tokens > 1000000000000L)
            throw new IllegalArgumentException("Limits");
        var next = new TreeMap<>(config());
        if (calls == 0 && tokens == 0) next.remove(key);
        else next.put(key, Json.map("calls", calls, "tokens", tokens));
        if (next.size() > 500) throw new IllegalArgumentException("Too many entries");
        records.put(USAGE, KEY, next);
        limits = Map.copyOf(next);
    }

    private static String day() {
        return "components-" + LocalDate.now(ZoneOffset.UTC);
    }

    public Map<String, Object> view() throws Exception {
        return Json.map("limits", config(), "admittedTodayUTC", records.get(USAGE, day()));
    }

    public static boolean permits(long calls, long tokens, long used, long reserved, long request) {
        return (calls == 0 || used < calls) && (tokens == 0 || request <= tokens - reserved);
    }

    public void admit(String key, long estimate) throws Exception {
        if (!config().containsKey(key)) return;
        records.locked(USAGE, s -> {
            String day = day();
            var daily = s.get(day);
            if (daily == null) daily = new TreeMap<>();
            var entry = Json.obj(daily.getOrDefault(key, Json.map("calls", 0L, "tokens", 0L)));
            var cap = limits.get(key);
            if (cap == null) return null;
            long calls = Json.num(entry, "calls"), tokens = Json.num(entry, "tokens");
            if (estimate < 0 || !permits(Json.num(Json.obj(cap), "calls"), Json.num(Json.obj(cap), "tokens"), calls, tokens, estimate))
                throw new Model.NotSent("Component daily budget exhausted");
            daily.put(key, Json.map("calls", Math.addExact(calls, 1), "tokens", Math.addExact(tokens, estimate)));
            s.put(day, daily);
            return null;
        });
    }
}
