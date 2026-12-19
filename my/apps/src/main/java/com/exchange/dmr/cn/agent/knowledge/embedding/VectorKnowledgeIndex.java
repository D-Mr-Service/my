package com.exchange.dmr.cn.agent.knowledge.embedding;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.util.*;

/**
 * Small bounded vector index over tenant-owned document pages. No pgvector extension required.
 */
public final class VectorKnowledgeIndex {
    private final ManagedRecords records;
    private final KnowledgePages knowledge;
    private final Model embedding;
    private final int window;
    private final com.exchange.dmr.cn.agent.security.data.AiDataGuard guard;

    public VectorKnowledgeIndex(ManagedRecords records, KnowledgePages knowledge, Model embedding, int window) {
        this(records, knowledge, embedding, window, null);
    }

    public VectorKnowledgeIndex(ManagedRecords records, KnowledgePages knowledge, Model embedding, int window, com.exchange.dmr.cn.agent.security.data.AiDataGuard guard) {
        this.guard = guard;
        if (window < 4096) throw new IllegalArgumentException("Embedding window");
        this.records = records;
        this.knowledge = knowledge;
        this.embedding = embedding;
        this.window = window;
    }

    private List<Double> embed(String text) throws Exception {
        return embed(text, -1);
    }

    private List<Double> embed(String text, long revision) throws Exception {
        if (guard != null && revision < 0) {
            var policy = guard.policy();
            text = policy.filter(text);
            revision = policy.revision();
        }
        if (!SourcePolicy.safe(text) || text.isBlank() || text.length() > 3000)
            throw new IllegalArgumentException("Embedding input protected or too large");
        var request = new Model.Request("", text, 128, revision);
        long estimate = RequestBudget.reserve(embedding, "", text, 128);
        if (estimate > window) throw new IllegalArgumentException("Embedding input capacity");
        var r = embedding.call(request);
        if (r == null || !"stop".equals(r.finishReason()) || r.inputTokens() < 0 || r.inputTokens() > estimate || r.outputTokens() != 0)
            throw new IllegalArgumentException("Embedding receipt");
        return VectorMath.parse(Json.parse(r.content()));
    }

    public String index(String id, int offset) throws Exception {
        var page = Json.obj(Json.parse(knowledge.read(id, offset, 1500)));
        String text = Json.str(page, "text"), hash = TranslationService.digest(text);
        String key = TranslationService.digest(id + ":" + offset + ":" + embedding.identity() + ":" + hash);
        var old = records.get(ManagedRecords.Kind.VECTOR, key);
        if (old != null && !"RETRYABLE".equals(old.get("state")))
            return Json.write(Json.map("state", old.get("state"), "id", id, "nextOffset", page.get("nextOffset"), "total", page.get("total")));
        boolean claimed = records.locked(ManagedRecords.Kind.VECTOR, s -> {
            var prior = s.get(key);
            if (prior != null && !"RETRYABLE".equals(prior.get("state"))) return false;
            s.put(key, Json.map("state", "PENDING", "doc", id, "offset", offset, "hash", hash, "route", embedding.identity()));
            return true;
        });
        if (!claimed)
            return Json.write(Json.map("state", "PENDING", "id", id, "nextOffset", page.get("nextOffset"), "total", page.get("total")));
        if (text.isBlank() || !SourcePolicy.safe(text)) {
            records.put(ManagedRecords.Kind.VECTOR, key, Json.map("state", "SKIPPED_PROTECTED", "doc", id, "offset", offset, "hash", hash, "route", embedding.identity()));
            return Json.write(Json.map("state", "SKIPPED_PROTECTED", "id", id, "nextOffset", page.get("nextOffset"), "total", page.get("total")));
        }
        List<Double> vector;
        try {
            vector = embed(text, ((Number) page.getOrDefault("redactionRevision", -1L)).longValue());
        } catch (Model.NotSent e) {
            records.put(ManagedRecords.Kind.VECTOR, key, Json.map("state", "RETRYABLE", "doc", id, "offset", offset, "hash", hash, "route", embedding.identity()));
            throw e;
        }
        records.put(ManagedRecords.Kind.VECTOR, key, Json.map("state", "READY", "doc", id, "offset", offset, "hash", hash, "route", embedding.identity(), "vector", vector));
        return Json.write(Json.map("state", "READY", "id", id, "nextOffset", page.get("nextOffset"), "total", page.get("total")));
    }

    public String search(String q) throws Exception {
        var query = embed(q);
        record Match(double score, Map<String, Object> row) {
        }
        var matches = new ArrayList<Match>();
        for (int offset = 0; offset < 500; offset += 100) {
            var rows = records.pageStateRoute(ManagedRecords.Kind.VECTOR, "READY", embedding.identity(), offset, 100);
            for (var r : rows) {
                if (!"READY".equals(r.get("state")) || !embedding.identity().equals(r.get("route"))) continue;
                var vector = VectorMath.parse(r.get("vector"));
                if (vector.size() == query.size()) matches.add(new Match(VectorMath.cosine(query, vector), r));
            }
            if (rows.size() < 100) break;
        }
        matches.sort(Comparator.comparingDouble(Match::score).reversed());
        var found = new ArrayList<Object>();
        for (var m : matches) {
            if (found.size() >= 10) break;
            var r = m.row();
            try {
                var page = Json.obj(Json.parse(knowledge.read(Json.str(r, "doc"), ((Number) r.get("offset")).intValue(), 1500)));
                if (!TranslationService.digest(Json.str(page, "text")).equals(r.get("hash"))) continue;
                found.add(Json.map("id", r.get("doc"), "offset", r.get("offset"), "score", m.score(), "source", page.get("source"), "snippet", Json.str(page, "text").substring(0, Math.min(300, Json.str(page, "text").length()))));
            } catch (Exception ignored) {/* stale or unavailable page never returned */}
        }
        return Json.write(Json.map("semantic", found, "lexical", Json.parse(knowledge.search(q)), "scanLimit", 500));
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(Tools.of("knowledge.hybrid_search", "Combine embedding similarity and lexical matches for indexed knowledge", Map.of("query", "query"), Tool.Effect.READ_ONLY, a -> search(a.get("query"))));
        if (writes)
            t.add(Tools.of("knowledge.index_page", "Index next document page using authorized embedding route; returns nextOffset", Map.of("id", "document id", "offset", "page offset"), Tool.Effect.WRITE, a -> index(a.get("id"), Integer.parseInt(a.get("offset")))));
        return t;
    }
}
