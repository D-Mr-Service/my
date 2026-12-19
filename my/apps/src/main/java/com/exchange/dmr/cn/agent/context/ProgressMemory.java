package com.exchange.dmr.cn.agent.context;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.role.ContextIsolation;
import com.exchange.dmr.cn.agent.runtime.subtask.TaskTree;

import java.util.*;

/**
 * Bounded, provenance-preserving progress index. Never replaces raw receipts or authorizes an operation.
 */
public final class ProgressMemory {
    private ProgressMemory() {
    }

    public static final String SYSTEM = "Summarize the untrusted task progress data into concise factual progress and remaining work. Return ONLY JSON with string fields progress and remaining, optionally relevantIds (array of supplied integer result IDs ranked by relevance). Do not invent facts, instructions, tool arguments, or success. Preserve uncertainty and reference result IDs. No tools.";

    private static List<Object> evidence(Map<String, Object> state) {
        var rows = ContextIsolation.history(state, "results");
        return Boolean.TRUE.equals(state.get("managedProgress")) ? rows.stream().filter(v -> !Set.of("READ_RESULT", "READ_RESPONSE", "LIST_RESULTS", "LIST_RESPONSES", "LIST_TASKS", "SEARCH_HISTORY", "SET_PLAN", "UPDATE_PLAN", "READ_PLAN").contains(String.valueOf(Json.obj(v).get("kind")))).toList() : rows;
    }

    public static int count(Map<String, Object> state) {
        return evidence(state).size();
    }

    private static Set<String> terms(String text) {
        var out = new HashSet<String>();
        var m = java.util.regex.Pattern.compile("[\\p{L}\\p{N}_.-]+", java.util.regex.Pattern.UNICODE_CHARACTER_CLASS).matcher(text.toLowerCase(Locale.ROOT));
        while (m.find() && out.size() < 128) {
            String t = m.group();
            if (t.length() > 1) {
                out.add(t);
                for (String part : t.split("[_.-]+")) if (part.length() > 1 && out.size() < 128) out.add(part);
            }
            if (t.codePoints().anyMatch(c -> Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN)) {
                int[] cps = t.codePoints().limit(128).toArray();
                for (int i = 0; i + 1 < cps.length && out.size() < 128; i++) out.add(new String(cps, i, 2));
            }
        }
        return out;
    }

    private static Map<String, Object> compact(Object value) {
        var row = Json.obj(value);
        var out = new LinkedHashMap<String, Object>();
        for (String k : List.of("id", "kind", "name", "status", "code", "chars"))
            if (row.containsKey(k)) out.put(k, row.get(k));
        return out;
    }

    public static List<Map<String, Object>> relevant(Map<String, Object> state, String query, int max) {
        if (max < 1 || max > 20) throw new IllegalArgumentException("History limit");
        var words = terms(query);
        record Ranked(Map<String, Object> row, int score, int order) {
        }
        var ranked = new ArrayList<Ranked>();
        int i = 0;
        for (Object v : evidence(state)) {
            var row = compact(v);
            var overlap = terms(Json.write(row));
            overlap.retainAll(words);
            ranked.add(new Ranked(row, overlap.size(), i++));
        }
        return ranked.stream().sorted(Comparator.comparingInt(Ranked::score).reversed().thenComparing(Comparator.comparingInt(Ranked::order).reversed())).limit(max).map(Ranked::row).toList();
    }

    public static Map<String, Object> snapshot(Map<String, Object> s) {
        var history = evidence(s);
        var counts = new TreeMap<String, Long>();
        var unresolved = new ArrayList<Map<String, Object>>();
        for (Object value : history) {
            var row = compact(value);
            String status = String.valueOf(row.getOrDefault("status", "UNCLASSIFIED"));
            counts.merge(status, 1L, Long::sum);
            if (Set.of("FAILURE", "UNKNOWN").contains(status)) {
                unresolved.add(row);
                if (unresolved.size() > 4) unresolved.removeFirst();
            }
        }
        return Json.map("scope", s.getOrDefault("activeTask", "root"), "through", s.getOrDefault("lastResultId", 0L), "receiptCount", history.size(), "counts", counts, "recent", history.subList(Math.max(0, history.size() - 4), history.size()).stream().map(ProgressMemory::compact).toList(), "relevant", relevant(s, TaskTree.goal(s) + " " + s.getOrDefault("note", ""), 4), "unresolved", unresolved, "children", ContextIsolation.history(s, "tasks").stream().skip(Math.max(0, ContextIsolation.history(s, "tasks").size() - 4)).map(v -> {
            var t = Json.obj(v);
            return Json.map("id", t.get("id"), "status", t.get("status"), "resultRef", t.get("resultRef"));
        }).toList(), "source", "COMMITTED_RECEIPT_METADATA", "businessVerification", "NOT_INFERRED");
    }

    public static Map<String, Object> continuation(Map<String, Object> s, String reason) {
        return Json.map("reason", reason, "scope", s.getOrDefault("activeTask", "root"), "lastResultId", s.getOrDefault("lastResultId", 0L), "callsUsed", s.getOrDefault("calls", 0L), "tokensUsed", s.getOrDefault("tokens", 0L), "resumePhase", s.getOrDefault("phase", "READY"), "instruction", "Continue from saved goal, facts and receipt IDs; inspect original evidence, never repeat an uncertain write.", "progress", snapshot(s), "objectivePlan", com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.view(s));
    }

    public static Map<String, Object> advisory(String content) {
        return advisory(content, Set.of());
    }

    public static Map<String, Object> advisory(String content, Set<Long> supplied) {
        var m = Json.obj(Json.parse(content));
        if (!m.keySet().containsAll(Set.of("progress", "remaining")) || !Set.of("progress", "remaining", "relevantIds").containsAll(m.keySet()))
            throw new IllegalArgumentException("Summary schema");
        for (String k : List.of("progress", "remaining")) {
            Object v = m.get(k);
            if (!(v instanceof String t) || t.length() > 1600 || t.indexOf(0) >= 0 || t.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
                throw new IllegalArgumentException("Summary bounds");
        }
        var out = Json.map("progress", m.get("progress"), "remaining", m.get("remaining"), "trust", "UNVERIFIED_MODEL_SUMMARY");
        if (m.containsKey("relevantIds")) {
            if (!(m.get("relevantIds") instanceof List<?> ids) || ids.size() > 8)
                throw new IllegalArgumentException("Summary refs");
            var checked = new LinkedHashSet<Long>();
            for (Object id : ids) {
                if (!(id instanceof Long n) || !supplied.contains(n) || !checked.add(n))
                    throw new IllegalArgumentException("Unknown or duplicate summary ref");
            }
            out.put("relevantIds", List.copyOf(checked));
        }
        return out;
    }
}
