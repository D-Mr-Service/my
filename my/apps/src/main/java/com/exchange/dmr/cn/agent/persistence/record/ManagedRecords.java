package com.exchange.dmr.cn.agent.persistence.record;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Scoped durable records. Every update is parameterized; no model-selected SQL or table names.
 */
public final class ManagedRecords {
    public enum Kind {LANGUAGE, TRANSLATION, LEARNING, USAGE, EVENT, AUDIT, VECTOR, CONTROL, REDACTION_RULE, REPAIR_EXPERIENCE, MESSAGE_RECEIPT}

    private final ManagedSchema schema;
    private final String tenant;

    public ManagedRecords(ManagedSchema schema, String tenant) {
        this.schema = schema;
        if (!tenant.matches("[a-z][a-z0-9_-]{0,39}")) throw new IllegalArgumentException("Scope");
        this.tenant = tenant;
    }

    private static String table(Kind kind) {
        return ManagedSchema.table(kind.name().toLowerCase(Locale.ROOT));
    }

    public interface Work<T> {
        T run(Session session) throws Exception;
    }

    public <T> T locked(Kind kind, Work<T> work) throws Exception {
        return schema.transaction(c -> {
            try (var s = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
                s.setString(1, "agent-v5:" + tenant + ":" + kind);
                s.execute();
            }
            return work.run(new Session(c, kind));
        });
    }

    public Map<String, Object> get(Kind kind, String key) throws Exception {
        return schema.read(c -> new Session(c, kind).get(key));
    }

    public void put(Kind kind, String key, Map<String, Object> body) throws Exception {
        locked(kind, s -> {
            s.put(key, body);
            return null;
        });
    }

    public List<Map<String, Object>> page(Kind kind, int offset, int limit) throws Exception {
        return schema.read(c -> new Session(c, kind).page(offset, limit));
    }

    public List<Map<String, Object>> pageStateRoute(Kind kind, String state, String route, int offset, int limit) throws Exception {
        return schema.read(c -> new Session(c, kind).pageStateRoute(state, route, offset, limit));
    }

    public final class Session {
        private final Connection c;
        private final Kind kind;

        private Session(Connection c, Kind k) {
            this.c = c;
            kind = k;
        }

        /**
         * Trusted native catalog mutations share the record transaction. Never expose this to models.
         */
        public Connection connection() {
            return c;
        }

        public void delete(String key) throws Exception {
            try (var s = c.prepareStatement("DELETE FROM " + table(kind) + " WHERE tenant_id=? AND record_id=?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, key);
                s.executeUpdate();
            }
        }

        public List<Map<String, Object>> prefix(String prefix, String query, int offset, int limit) throws Exception {
            if (offset < 0 || limit < 1 || limit > 100 || query.length() > 300)
                throw new IllegalArgumentException("Page bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND left(record_id,length(?))=? AND (strpos(lower(body::text),lower(?))>0 OR ?='') ORDER BY record_id LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, prefix);
                s.setString(3, prefix);
                s.setString(4, query);
                s.setString(5, query);
                s.setInt(6, limit);
                s.setInt(7, offset);
                var out = new ArrayList<Map<String, Object>>();
                try (var rows = s.executeQuery()) {
                    while (rows.next()) out.add(Json.obj(Json.parse(rows.getString(1))));
                }
                return out;
            }
        }

        public Map<String, Object> get(String key) throws Exception {
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND record_id=?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, key);
                try (var r = s.executeQuery()) {
                    return r.next() ? Json.obj(Json.parse(r.getString(1))) : null;
                }
            }
        }

        public void put(String key, Map<String, Object> body) throws Exception {
            if (key == null || key.length() > 200 || key.isBlank()) throw new IllegalArgumentException("Record key");
            String json = Json.write(body);
            if (json.length() > 500000) throw new IllegalArgumentException("Record size");
            try (var s = c.prepareStatement("INSERT INTO " + table(kind) + "(tenant_id,record_id,body) VALUES(?,?,CAST(? AS jsonb)) ON CONFLICT(tenant_id,record_id) DO UPDATE SET body=EXCLUDED.body")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, key);
                s.setString(3, json);
                s.executeUpdate();
            }
        }

        public List<Map<String, Object>> page(int offset, int limit) throws Exception {
            if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("Page bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? ORDER BY record_id LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setInt(2, limit);
                s.setInt(3, offset);
                var rows = new ArrayList<Map<String, Object>>();
                try (var r = s.executeQuery()) {
                    while (r.next()) rows.add(Json.obj(Json.parse(r.getString(1))));
                }
                return rows;
            }
        }

        public List<Map<String, Object>> pageStateRoute(String state, String route, int offset, int limit) throws Exception {
            if (offset < 0 || limit < 1 || limit > 100) throw new IllegalArgumentException("Page bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND body->>'state'=? AND body->>'route'=? ORDER BY record_id LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, state);
                s.setString(3, route);
                s.setInt(4, limit);
                s.setInt(5, offset);
                var out = new ArrayList<Map<String, Object>>();
                try (var r = s.executeQuery()) {
                    while (r.next()) out.add(Json.obj(Json.parse(r.getString(1))));
                }
                return out;
            }
        }

        /**
         * Fixed event query: delayed records must not block immediately due records.
         */
        public List<Map<String, Object>> dueEvents(long now, int limit) throws Exception {
            if (kind != Kind.EVENT || now < 0 || limit < 1 || limit > 20)
                throw new IllegalArgumentException("Event bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND body->>'state'='READY' AND COALESCE((body->>'due')::bigint,0)<=? ORDER BY COALESCE((body->>'due')::bigint,0),record_id LIMIT ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setLong(2, now);
                s.setInt(3, limit);
                var out = new ArrayList<Map<String, Object>>();
                try (var rows = s.executeQuery()) {
                    while (rows.next()) out.add(Json.obj(Json.parse(rows.getString(1))));
                }
                return out;
            }
        }

        /**
         * Timestamp from PostgreSQL-written usage records; legacy unknowns intentionally excluded.
         */
        public List<Map<String, Object>> staleUsage(long cutoff, int limit) throws Exception {
            if (kind != Kind.USAGE || cutoff < 0 || limit < 1 || limit > 100)
                throw new IllegalArgumentException("Usage bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND body->>'state'='PENDING' AND (body->>'createdAt')::bigint<=? ORDER BY (body->>'createdAt')::bigint,record_id LIMIT ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setLong(2, cutoff);
                s.setInt(3, limit);
                var out = new ArrayList<Map<String, Object>>();
                try (var rows = s.executeQuery()) {
                    while (rows.next()) out.add(Json.obj(Json.parse(rows.getString(1))));
                }
                return out;
            }
        }

        public List<Map<String, Object>> searchState(String state, String query, int limit) throws Exception {
            if (query.length() > 300 || limit < 1 || limit > 20) throw new IllegalArgumentException("Search bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND body->>'state'=? AND (strpos(lower(body::text),lower(?))>0 OR ?='') ORDER BY record_id LIMIT ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, state);
                s.setString(3, query);
                s.setString(4, query);
                s.setInt(5, limit);
                var rows = new ArrayList<Map<String, Object>>();
                try (var r = s.executeQuery()) {
                    while (r.next()) rows.add(Json.obj(Json.parse(r.getString(1))));
                }
                return rows;
            }
        }

        public List<Map<String, Object>> search(String query, int offset, int limit) throws Exception {
            if (query.isBlank() || query.length() > 300 || offset < 0 || limit < 1 || limit > 20)
                throw new IllegalArgumentException("Search bounds");
            try (var s = c.prepareStatement("SELECT body FROM " + table(kind) + " WHERE tenant_id=? AND strpos(lower(body::text),lower(?))>0 ORDER BY record_id LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, query);
                s.setInt(3, limit);
                s.setInt(4, offset);
                var rows = new ArrayList<Map<String, Object>>();
                try (var r = s.executeQuery()) {
                    while (r.next()) rows.add(Json.obj(Json.parse(r.getString(1))));
                }
                return rows;
            }
        }
    }
}
