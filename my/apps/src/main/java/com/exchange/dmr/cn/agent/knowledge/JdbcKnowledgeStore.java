package com.exchange.dmr.cn.agent.knowledge;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.connection.ConnectionSource;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Tenant-authorized PostgreSQL knowledge repository; bounded lexical search, no embedding charges.
 */
public final class JdbcKnowledgeStore implements KnowledgeRepository, com.exchange.dmr.cn.agent.knowledge.embedding.KnowledgePages {
    private final ConnectionSource connections;
    private final String tenant, table;
    private final com.exchange.dmr.cn.agent.security.data.AiDataGuard guard;

    public JdbcKnowledgeStore(ConnectionSource c, String tenant) {
        this(c, tenant, false);
    }

    public JdbcKnowledgeStore(ConnectionSource c, String tenant, boolean managed) {
        this(c, tenant, managed, null);
    }

    public JdbcKnowledgeStore(ConnectionSource c, String tenant, boolean managed, com.exchange.dmr.cn.agent.security.data.AiDataGuard guard) {
        this.guard = guard;
        connections = c;
        this.tenant = tenant;
        this.table = managed ? "agent_runtime.knowledge" : "public.agent_knowledge_v2";
    }

    private static void id(String id) {
        if (!id.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid document id");
    }

    public void put(String id, String title, String text, String source) throws Exception {
        id(id);
        if (title.length() > 300 || source.isBlank() || source.length() > 1000 || text.getBytes(StandardCharsets.UTF_8).length > 240000)
            throw new IllegalArgumentException("Document too large");
        try (Connection c = connections.open(); var s = c.prepareStatement("INSERT INTO " + table + "(tenant_id,doc_id,title,body,source_ref,updated_at) VALUES(?,?,?,?,?,now()) ON CONFLICT(tenant_id,doc_id) DO UPDATE SET title=EXCLUDED.title,body=EXCLUDED.body,source_ref=EXCLUDED.source_ref,updated_at=now()")) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setString(2, id);
            s.setString(3, title);
            s.setString(4, text);
            s.setString(5, source);
            s.executeUpdate();
        }
    }

    public String read(String id, int offset, int limit) throws Exception {
        id(id);
        if (offset < 0 || limit < 1 || limit > 3000) throw new IllegalArgumentException("Invalid page");
        try (Connection c = connections.open(); var s = c.prepareStatement("SELECT title,body,source_ref FROM " + table + " WHERE tenant_id=? AND doc_id=?")) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setString(2, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Document not found");
                String body = r.getString(2);
                long policyRevision = -1;
                String title = r.getString(1), source = r.getString(3);
                if (guard != null) {
                    var policy = guard.policy();
                    policyRevision = policy.revision();
                    body = policy.filter(body);
                    title = policy.filter(title);
                    source = policy.filter(source);
                }
                if (offset > body.length()) throw new IllegalArgumentException("Offset");
                if (offset > 0 && offset < body.length() && Character.isLowSurrogate(body.charAt(offset)))
                    throw new IllegalArgumentException("Invalid Unicode page offset");
                int end = Math.min(body.length(), offset + limit);
                if (end < body.length() && end > offset && Character.isHighSurrogate(body.charAt(end - 1))) end--;
                if (end == offset && offset < body.length())
                    throw new IllegalArgumentException("Page too small for Unicode code point");
                return Json.write(Json.map("id", id, "title", title, "source", source, "offset", offset, "nextOffset", end, "total", body.length(), "text", body.substring(offset, end), "redactionRevision", policyRevision));
            }
        }
    }

    public java.util.List<String> documentsAfter(String after, int limit) throws Exception {
        if (after == null || after.length() > 80 || limit < 1 || limit > 50)
            throw new IllegalArgumentException("Document page");
        try (var c = connections.open(); var s = c.prepareStatement("SELECT doc_id FROM " + table + " WHERE tenant_id=? AND doc_id>? ORDER BY doc_id LIMIT ?")) {
            s.setString(1, tenant);
            s.setString(2, after);
            s.setInt(3, limit);
            s.setQueryTimeout(15);
            try (var r = s.executeQuery()) {
                var out = new java.util.ArrayList<String>();
                while (r.next()) out.add(r.getString(1));
                return out;
            }
        }
    }

    public String search(String query) throws Exception {
        return search(query, 0, 10, false);
    }

    public String searchPage(String query, int offset, int limit) throws Exception {
        return search(query, offset, limit, true);
    }

    private String search(String query, int offset, int limit, boolean paged) throws Exception {
        if (query.isBlank() || query.length() > 300 || offset < 0 || limit < 1 || limit > 20)
            throw new IllegalArgumentException("Query/page bounds");
        String where = " FROM " + table + " WHERE tenant_id=? AND (strpos(lower(title),lower(?))>0 OR strpos(lower(body),lower(?))>0)";
        try (Connection c = connections.open()) {
            long total = 0;
            if (paged) try (var s = c.prepareStatement("SELECT count(*)" + where)) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, query);
                s.setString(3, query);
                try (var r = s.executeQuery()) {
                    r.next();
                    total = r.getLong(1);
                }
            }
            if (paged && offset > total) throw new IllegalArgumentException("Offset");
            try (var s = c.prepareStatement("SELECT doc_id,title,source_ref,substring(body FROM greatest(1,strpos(lower(body),lower(?))-80) FOR 300)" + where + " ORDER BY CASE WHEN lower(title)=lower(?) THEN 0 ELSE 1 END,updated_at DESC,doc_id LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, query);
                s.setString(2, tenant);
                s.setString(3, query);
                s.setString(4, query);
                s.setString(5, query);
                s.setInt(6, limit);
                s.setInt(7, offset);
                var rows = new ArrayList<>();
                try (var r = s.executeQuery()) {
                    while (r.next())
                        rows.add(Json.map("id", r.getString(1), "title", r.getString(2), "source", r.getString(3), "snippet", r.getString(4)));
                }
                return Json.write(paged ? Json.map("offset", offset, "nextOffset", offset + rows.size(), "total", total, "items", rows) : rows);
            }
        }
    }

    @Override
    public Collection<com.exchange.dmr.cn.agent.tool.api.Tool> tools(boolean writes) {
        var result = new ArrayList<>(KnowledgeRepository.super.tools(writes));
        result.add(com.exchange.dmr.cn.agent.tool.api.Tools.of("knowledge.search_page", "Search relevant knowledge snippets by keyword with pagination", Map.of("query", "keyword", "offset", "offset", "limit", "1..20"), a -> searchPage(a.get("query"), Integer.parseInt(a.get("offset")), Integer.parseInt(a.get("limit")))));
        return List.copyOf(result);
    }
}
