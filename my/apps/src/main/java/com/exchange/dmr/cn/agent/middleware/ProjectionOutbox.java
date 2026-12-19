package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.connection.ConnectionSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Coalescing transactional outbox for CHAT METADATA only. SQL is authoritative.
 * No secrets, prompt, answer, or arbitrary business data. Per-sink CAS acknowledgements.
 * Single backend instance; a failed delivery is retried on the next scheduled drain.
 */
public final class ProjectionOutbox {
    private static final String TABLE = "agent_runtime.projection_outbox";

    public enum Target {
        REDIS("redis_version"), ES("es_version");
        final String column;

        Target(String c) {
            column = c;
        }
    }

    public record Event(String task, long version, String payload) {
    }

    private final ConnectionSource connections;
    private final String tenant;

    private record Retry(long version, int failures, long due) {
    }

    private final Map<String, Retry> retries = new LinkedHashMap<>();

    public ProjectionOutbox(ConnectionSource c, String tenant) {
        if (!tenant.matches("[a-z][a-z0-9_-]{0,39}")) throw new IllegalArgumentException("Scope");
        connections = c;
        this.tenant = tenant;
    }

    /**
     * Must be invoked in the same JDBC transaction as the chat state mutation.
     */
    public static void enqueue(Connection c, String tenant, String task) throws SQLException {
        if (c.getAutoCommit()) throw new IllegalStateException("Outbox requires transaction");
        String sql = "INSERT INTO " + TABLE + " AS o (tenant_id,task_id,version,redis_version,es_version,updated_at,payload) SELECT tenant_id,task_id,1,0,0,updated_at,jsonb_build_object('task',task_id,'chat',chat_id,'state',state,'updated',(extract(epoch from updated_at)*1000)::bigint) FROM agent_runtime.chat_turn WHERE tenant_id=? AND task_id=? ON CONFLICT(tenant_id,task_id) DO UPDATE SET version=o.version+1,updated_at=EXCLUDED.updated_at,payload=EXCLUDED.payload";
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setString(2, task);
            if (s.executeUpdate() != 1) throw new SQLException("Missing chat projection source");
        }
    }

    public List<Event> pending(Target target, int limit) throws Exception {
        if (limit < 1 || limit > 32) throw new IllegalArgumentException("Outbox page");
        try (var c = connections.open(); var s = c.prepareStatement("SELECT task_id,version,payload FROM " + TABLE + " WHERE tenant_id=? AND " + target.column + "<version ORDER BY updated_at,task_id LIMIT ?")) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setInt(2, limit);
            var rows = new ArrayList<Event>();
            try (var r = s.executeQuery()) {
                while (r.next()) rows.add(new Event(r.getString(1), r.getLong(2), r.getString(3)));
            }
            return rows;
        }
    }

    public boolean acknowledge(Target target, Event e) throws Exception {
        try (var c = connections.open(); var s = c.prepareStatement("UPDATE " + TABLE + " SET " + target.column + "=? WHERE tenant_id=? AND task_id=? AND version=? AND " + target.column + "<?")) {
            s.setQueryTimeout(15);
            s.setLong(1, e.version());
            s.setString(2, tenant);
            s.setString(3, e.task());
            s.setLong(4, e.version());
            s.setLong(5, e.version());
            boolean updated = s.executeUpdate() == 1;
            if (!c.getAutoCommit()) c.commit();
            return updated;
        }
    }

    /**
     * Strict projection payload; rejects foreign or unexpected fields before any network I/O.
     */
    public static String wire(Event e) {
        var body = Json.obj(Json.parse(e.payload()));
        if (!body.keySet().equals(Set.of("task", "chat", "state", "updated")) || !e.task().equals(body.get("task")) || !e.task().matches("[A-Za-z0-9_-]{1,80}") || !Json.str(body, "chat").matches("[A-Za-z0-9_-]{1,80}") || !Set.of("INTERACTING", "QUEUED", "RUNNING", "CANCEL_REQUESTED", "COMPLETE", "BLOCKED", "WAITING", "CANCELLED", "INTERRUPTED").contains(body.get("state")) || !(body.get("updated") instanceof Number) || e.version() < 1)
            throw new IllegalArgumentException("Invalid projection event");
        body.put("version", e.version());
        return Json.write(body);
    }

    @FunctionalInterface
    public interface Sink {
        void put(Event event, String body) throws Exception;
    }

    /**
     * Delivery-before-ack: crash may redeliver the same version, never lose an acknowledged source mutation.
     */
    public synchronized int drain(Target target, Sink sink, int limit) throws Exception {
        int delivered = 0;
        Exception first = null;
        for (Event e : pending(target, limit)) {
            if (Thread.currentThread().isInterrupted()) break;
            String key = target.name() + ":" + e.task();
            Retry old = retries.get(key);
            if (old != null && old.version() == e.version() && old.due() > System.currentTimeMillis()) continue;
            try {
                sink.put(e, wire(e));
                acknowledge(target, e);
                retries.remove(key);
                delivered++;
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (Exception failure) {
                int n = old != null && old.version() == e.version() ? Math.min(10, old.failures() + 1) : 1;
                retries.put(key, new Retry(e.version(), n, System.currentTimeMillis() + Math.min(60000L, 1000L << n)));
                while (retries.size() > 1024) retries.remove(retries.keySet().iterator().next());
                if (first == null) first = failure;
            }
        }
        if (first != null) throw first;
        return delivered;
    }
}
