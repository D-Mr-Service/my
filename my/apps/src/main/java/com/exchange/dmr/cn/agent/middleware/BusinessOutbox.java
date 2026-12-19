package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.persistence.connection.ConnectionSource;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Transactional, coalescing business-row mutation notifications for managed db.put/delete.
 * SQL is authoritative. Optional guarded row snapshot, never raw unfiltered values.
 * Each destination has independent durable retries and monotonic acknowledgement.
 */
public final class BusinessOutbox {
    private static final String TABLE = "agent_runtime.business_outbox";

    public enum Target {
        REDIS("redis"), ES("es"), MQ("mq");
        final String column;

        Target(String c) {
            column = c;
        }
    }

    public record Event(String table, String row, long version, String operation, int failures) {
        public String identity() {
            return TranslationService.digest(Json.write(List.of(table, row)));
        }
    }

    @FunctionalInterface
    public interface Projection {
        String guard(Event event, String row) throws Exception;
    }

    @FunctionalInterface
    public interface Sink {
        void deliver(Event event, String body) throws Exception;
    }

    private final ConnectionSource connections;
    private final String scope;

    public BusinessOutbox(ConnectionSource connections, String scope) {
        this.connections = Objects.requireNonNull(connections);
        if (!scope.matches("[a-z][a-z0-9_-]{0,39}")) throw new IllegalArgumentException("Scope");
        this.scope = scope;
    }

    public static void enqueue(Connection c, String scope, String table, String row, String operation) throws SQLException {
        if (c.getAutoCommit()) throw new IllegalStateException("Business outbox requires caller transaction");
        ManagedSchema.businessTable(table);
        if (row == null || row.isBlank() || row.length() > 120 || !Set.of("UPSERT", "DELETE").contains(operation))
            throw new IllegalArgumentException("Business event");
        String sql = "INSERT INTO " + TABLE + " AS o (tenant_id,table_name,row_id,version,operation,updated_at,redis_version,es_version,mq_version,redis_failures,es_failures,mq_failures,redis_due,es_due,mq_due) VALUES(?,?,?,1,?,now(),0,0,0,0,0,0,0,0,0) ON CONFLICT(tenant_id,table_name,row_id) DO UPDATE SET version=o.version+1,operation=EXCLUDED.operation,updated_at=now(),redis_failures=0,es_failures=0,mq_failures=0,redis_due=0,es_due=0,mq_due=0";
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(15);
            s.setString(1, scope);
            s.setString(2, table);
            s.setString(3, row);
            s.setString(4, operation);
            if (s.executeUpdate() != 1) throw new SQLException("Business outbox enqueue failed");
        }
    }

    public static String wire(Event event) {
        ManagedSchema.businessTable(event.table());
        if (event.version() < 1 || event.row().isBlank() || event.row().length() > 120 || !Set.of("UPSERT", "DELETE").contains(event.operation()))
            throw new IllegalArgumentException("Business event");
        return Json.write(Json.map("record", event.identity(), "version", event.version(), "operation", event.operation(), "type", "BUSINESS_ROW_CHANGED", "dataIncluded", false));
    }

    /**
     * Coherent snapshot: only the current event version may emit a data projection.
     */
    private String currentRow(Event e) throws Exception {
        String table = ManagedSchema.table(ManagedSchema.businessTable(e.table()));
        String sql = "SELECT (to_jsonb(t)-'tenant_id'-'row_id')::text FROM " + table + " t JOIN " + TABLE + " o ON o.tenant_id=t.tenant_id AND o.row_id=t.row_id WHERE t.tenant_id=? AND t.row_id=? AND o.table_name=? AND o.version=? AND o.operation='UPSERT'";
        try (var c = connections.open(); var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(15);
            s.setString(1, scope);
            s.setString(2, e.row());
            s.setString(3, e.table());
            s.setLong(4, e.version());
            try (var r = s.executeQuery()) {
                if (!r.next()) return null;
                String result = r.getString(1);
                if (r.next() || result == null || result.length() > 120000)
                    throw new IllegalStateException("Business projection bounds");
                return result;
            }
        }
    }

    public static String projectedWire(Event event, String safe) {
        var m = Json.obj(Json.parse(wire(event)));
        if ("DELETE".equals(event.operation())) {
            m.put("type", "BUSINESS_ROW_TOMBSTONE");
            return Json.write(m);
        }
        if (safe == null || safe.length() > 120000 || safe.contains(com.exchange.dmr.cn.agent.security.data.AiDataGuard.WITHHELD))
            throw new IllegalArgumentException("Business projection unavailable");
        var row = new LinkedHashMap<>(Json.obj(Json.parse(safe)));
        row.remove("tenant_id");
        row.remove("row_id");
        m.put("type", "BUSINESS_ROW_SAFE_PROJECTION");
        m.put("dataIncluded", true);
        m.put("data", row);
        return Json.write(m);
    }

    public static long delay(int failures) {
        if (failures < 1) throw new IllegalArgumentException("Failure count");
        return Math.min(300000L, 1000L << Math.min(failures, 18));
    }

    private List<Event> pending(Target target, int limit, long now) throws Exception {
        String col = target.column;
        try (var c = connections.open(); var s = c.prepareStatement("SELECT table_name,row_id,version,operation," + col + "_failures FROM " + TABLE + " WHERE tenant_id=? AND " + col + "_version<version AND " + col + "_due<=? ORDER BY updated_at,table_name,row_id LIMIT ?")) {
            s.setQueryTimeout(15);
            s.setString(1, scope);
            s.setLong(2, now);
            s.setInt(3, limit);
            var result = new ArrayList<Event>();
            try (var r = s.executeQuery()) {
                while (r.next())
                    result.add(new Event(r.getString(1), r.getString(2), r.getLong(3), r.getString(4), r.getInt(5)));
            }
            return result;
        }
    }

    private void finish(Target target, Event event, boolean success) throws Exception {
        String col = target.column;
        String sql = success ? "UPDATE " + TABLE + " SET " + col + "_version=?," + col + "_failures=0," + col + "_due=0 WHERE tenant_id=? AND table_name=? AND row_id=? AND version=? AND " + col + "_version<?" : "UPDATE " + TABLE + " SET " + col + "_failures=?," + col + "_due=? WHERE tenant_id=? AND table_name=? AND row_id=? AND version=? AND " + col + "_version<?";
        try (var c = connections.open(); var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(15);
            int i = 1;
            if (success) s.setLong(i++, event.version());
            else {
                int failures = Math.min(100, event.failures() + 1);
                s.setInt(i++, failures);
                s.setLong(i++, System.currentTimeMillis() + delay(failures));
            }
            s.setString(i++, scope);
            s.setString(i++, event.table());
            s.setString(i++, event.row());
            s.setLong(i++, event.version());
            s.setLong(i, event.version());
            s.executeUpdate();
            if (!c.getAutoCommit()) c.commit();
        }
    }

    public synchronized int drain(Target target, Sink sink, int limit) throws Exception {
        return drain(target, sink, limit, null);
    }

    public synchronized int drain(Target target, Sink sink, int limit, Projection projection) throws Exception {
        if (limit < 1 || limit > 32) throw new IllegalArgumentException("Business outbox limit");
        int count = 0;
        for (Event e : pending(target, limit, System.currentTimeMillis())) {
            if (Thread.currentThread().isInterrupted()) break;
            try {
                String body;
                if (projection == null) body = wire(e);
                else if ("DELETE".equals(e.operation())) body = projectedWire(e, null);
                else {
                    String raw = currentRow(e);
                    if (raw == null) throw new IllegalStateException("Row missing or superseded");
                    body = projectedWire(e, projection.guard(e, raw));
                }
                sink.deliver(e, body);
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
                throw stopped;
            } catch (Exception failed) {
                finish(target, e, false);
                continue;
            }
            finish(target, e, true);
            count++;
        }
        return count;
    }
}
