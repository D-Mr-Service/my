package com.exchange.dmr.cn.agent.context;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.knowledge.embedding.LocalFeatureEmbedding;
import com.exchange.dmr.cn.agent.knowledge.embedding.VectorMath;
import com.exchange.dmr.cn.agent.role.ContextIsolation;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;
import com.exchange.dmr.cn.agent.runtime.history.ResultArchive;
import com.exchange.dmr.cn.agent.security.data.AiDataGuard;

import java.util.*;

/**
 * A paged protected view of real committed evidence, with lexical vectors and optional neural re-ranking.
 */
public final class HistoryVectorRecall {
    private HistoryVectorRecall() {
    }

    public record Evidence(long id, String text) {
    }

    public static List<Evidence> page(CheckpointJournal j, Map<String, Object> s, int offset, int count, AiDataGuard.Policy policy) throws Exception {
        if (policy == null || count < 1 || count > 24) throw new IllegalArgumentException("History page bounds");
        var rows = ContextIsolation.history(s, "results");
        if (offset < 0 || offset > rows.size()) throw new IllegalArgumentException("History offset");
        var out = new ArrayList<Evidence>();
        for (int i = offset; i < Math.min(rows.size(), offset + count); i++) {
            var row = Json.obj(rows.get(i));
            if (Boolean.TRUE.equals(s.get("managedProgress")) && Set.of("READ_RESULT", "READ_RESPONSE", "SEARCH_HISTORY", "LIST_RESULTS", "LIST_RESPONSES", "LIST_TASKS").contains(String.valueOf(row.get("kind"))))
                continue;
            if (!(row.get("id") instanceof Number n) || n.longValue() < 1) continue;
            long id = n.longValue();
            try {
                Object preview = "Large result: use protected READ_RESULT pages";
                if (!(row.get("chars") instanceof Number size) || size.longValue() <= 120000) {
                    var p = Json.obj(Json.parse(ResultArchive.readProtected(j, ContextIsolation.reference(s, "results", Long.toString(id)), "0", "600", false, policy)));
                    preview = p.get("text");
                }
                String text = policy.filter(Json.write(Json.map("tool", row.get("name"), "kind", row.get("kind"), "status", row.get("status"), "text", preview)));
                if (!text.contains(AiDataGuard.WITHHELD) && !text.isBlank()) out.add(new Evidence(id, text));
            } catch (Exception unavailable) {/* cannot cite evidence not retrieved */}
        }
        return List.copyOf(out);
    }

    public static List<Map<String, Object>> rank(List<Double> query, Map<Long, List<Double>> vectors, int limit) {
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Rank limit");
        var q = VectorMath.parse(query);
        record Match(long id, double score) {
        }
        var out = new ArrayList<Match>();
        for (var e : vectors.entrySet()) {
            var v = VectorMath.parse(e.getValue());
            if (v.size() != q.size()) throw new IllegalArgumentException("Embedding dimension changed");
            out.add(new Match(e.getKey(), VectorMath.cosine(q, v)));
        }
        return out.stream().sorted(Comparator.comparingDouble(Match::score).reversed().thenComparing(Comparator.comparingLong(Match::id).reversed())).limit(limit).map(x -> Json.map("id", x.id(), "score", x.score())).toList();
    }

    public static List<Map<String, Object>> local(String query, List<Evidence> evidence, int limit) {
        var docs = new LinkedHashMap<Long, List<Double>>();
        for (var e : evidence) docs.put(e.id(), LocalFeatureEmbedding.vector(e.text()));
        return rank(LocalFeatureEmbedding.vector(query), docs, limit);
    }

    public static String search(CheckpointJournal j, Map<String, Object> s, String query, int offset, int limit, AiDataGuard.Policy policy) throws Exception {
        if (query.isBlank() || query.length() > 1000 || limit < 1 || limit > 20 || policy == null)
            throw new IllegalArgumentException("History query bounds");
        String q = policy.filter(query);
        if (q.contains(AiDataGuard.WITHHELD)) throw new IllegalArgumentException("Protected query");
        var evidence = page(j, s, offset, 24, policy);
        int total = ContextIsolation.history(s, "results").size();
        return Json.write(Json.map("mode", "LOCAL_LEXICAL_VECTOR", "scope", s.getOrDefault("activeTask", "root"), "offset", offset, "nextOffset", Math.min(total, offset + 24), "total", total, "matches", local(q, evidence, limit), "note", "Ranked evidence IDs only. Use READ_RESULT to inspect current protected evidence. Page through all receipts as needed."));
    }
}
