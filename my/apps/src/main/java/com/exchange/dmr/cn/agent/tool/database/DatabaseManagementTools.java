package com.exchange.dmr.cn.agent.tool.database;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

import static com.exchange.dmr.cn.agent.tool.api.ResourceArguments.*;

/**
 * Metadata and typed management. Never accepts SQL text from a model.
 */
public final class DatabaseManagementTools {
    private final ManagedSchema schema;
    private final String tenant;

    public DatabaseManagementTools(ManagedSchema schema, String tenant) {
        this.schema = schema;
        this.tenant = tenant;
    }

    private String rows(String sql, Object... args) throws Exception {
        return schema.transaction(c -> rows(c, sql, args));
    }

    private static String rows(Connection c, String sql, Object... args) throws Exception {
        try (var s = c.prepareStatement(sql)) {
            s.setQueryTimeout(15);
            for (int i = 0; i < args.length; i++) s.setObject(i + 1, args[i]);
            try (var r = s.executeQuery()) {
                var m = r.getMetaData();
                var out = new ArrayList<Object>();
                int size = 0;
                while (r.next()) {
                    var row = new LinkedHashMap<String, Object>();
                    for (int i = 1; i <= m.getColumnCount(); i++) {
                        Object v = r.getObject(i);
                        row.put(m.getColumnLabel(i), v == null || v instanceof Number || v instanceof Boolean ? v : r.getString(i));
                    }
                    size += Json.write(row).length();
                    if (size > 100000 || out.size() >= 200)
                        throw new SQLException("Result too large; use a smaller page");
                    out.add(row);
                }
                return Json.write(out);
            }
        }
    }

    private static String table(String n) {
        return ManagedSchema.table(ManagedSchema.businessTable(n));
    }

    private static String field(String n) {
        if (Set.of("tenant_id", "row_id").contains(n)) throw new IllegalArgumentException("Reserved identity field");
        return ManagedSchema.q(n);
    }

    private void lockOwned(Connection c, String table) throws SQLException {
        try (var s = c.createStatement()) {
            s.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
        }
        try (var s = c.prepareStatement("SELECT 1 FROM " + table + " WHERE tenant_id<>? LIMIT 1")) {
            s.setString(1, tenant);
            try (var r = s.executeQuery()) {
                if (r.next()) throw new SecurityException("Shared table structure cannot be changed");
            }
        }
    }

    private String bulk(String logical, String next, String ddl) throws Exception {
        return schema.transaction(c -> {
            String n = table(logical);
            if (ddl != null) lockOwned(c, n);
            var ids = new ArrayList<String>();
            String statement = ddl == null ? "DELETE FROM " + n + " WHERE tenant_id=? RETURNING row_id" : "SELECT row_id FROM " + n + " WHERE tenant_id=?";
            try (var s = c.prepareStatement(statement)) {
                s.setString(1, tenant);
                s.setFetchSize(500);
                try (var rows = s.executeQuery()) {
                    while (rows.next()) {
                        if (ids.size() >= 50000)
                            throw new SQLException("Batch limit exceeded, use smaller transactions");
                        ids.add(rows.getString(1));
                    }
                }
            }
            if (ddl != null) try (var s = c.createStatement()) {
                s.execute(ddl);
            }
            for (String id : ids) {
                com.exchange.dmr.cn.agent.middleware.BusinessOutbox.enqueue(c, tenant, logical, id, "DELETE");
                if (next != null)
                    com.exchange.dmr.cn.agent.middleware.BusinessOutbox.enqueue(c, tenant, next, id, "UPSERT");
            }
            return Json.write(Json.map("applied", true, "affected", ids.size(), "sync", "ENQUEUED"));
        });
    }

    private String change(String table, String sql) throws Exception {
        return schema.transaction(c -> {
            lockOwned(c, table);
            try (var s = c.createStatement()) {
                s.execute(sql);
            }
            return Json.write(Json.map("applied", true));
        });
    }

    private String alterVerified(String logical, String column, ManagedSchema.Type type) throws Exception {
        String n = table(logical), col = field(column);
        return schema.transaction(c -> {
            lockOwned(c, n);
            String before = schema.businessColumns(c, logical).get(column);
            if (before == null) throw new SQLException("Column does not exist");
            boolean changed = !type.sql.equals(before);
            if (changed) {
                try (var statement = c.createStatement()) {
                    statement.execute("ALTER TABLE " + n + " ALTER COLUMN " + col + " TYPE " + type.sql + " USING " + col + "::" + type.sql);
                }
            }
            String after = schema.businessColumns(c, logical).get(column);
            if (!type.sql.equals(after)) throw new SQLException("DDL postcondition mismatch");
            return Json.write(Json.map("applied", true, "changed", changed, "verified", true, "column", column, "requestedType", type.name(), "expectedPhysicalType", type.sql, "actualPhysicalType", after, "verification", "TRANSACTIONAL_SCHEMA_READBACK"));
        });
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(read("db.health", "PostgreSQL SQL connectivity and current database identity", Map.of(), a -> rows("SELECT current_database() AS database, version() AS version, pg_is_in_recovery() AS recovery, current_setting('max_connections') AS max_connections")));
        t.add(read("db.schemas", "List visible schema names; metadata only", Map.of(), a -> rows("SELECT schema_name FROM information_schema.schemata ORDER BY schema_name LIMIT 200")));
        t.add(Tools.wire("db.all_tables", "List visible table metadata, including internal table names (no data)", new ToolContract(Map.of("schema", ToolContract.required(ToolContract.Type.STRING, "exact schema"), "offset", ToolContract.optional(ToolContract.Type.INTEGER, "page offset 0..1000000", "0"), "limit", ToolContract.optional(ToolContract.Type.INTEGER, "1..100", "50"))), Tool.Effect.READ_ONLY, a -> rows("SELECT table_schema,table_name,table_type FROM information_schema.tables WHERE table_schema=? ORDER BY table_name LIMIT ? OFFSET ?", a.get("schema"), integer(a.get("limit"), 1, 100), integer(a.get("offset"), 0, 1000000))));
        t.add(read("db.columns", "List visible column metadata only", Map.of("schema", "schema", "table", "physical table"), a -> rows("SELECT column_name,data_type,is_nullable,ordinal_position FROM information_schema.columns WHERE table_schema=? AND table_name=? ORDER BY ordinal_position LIMIT 200", a.get("schema"), a.get("table"))));
        t.add(read("db.connections", "Aggregate current backend states; no query text or credentials", Map.of(), a -> rows("SELECT COALESCE(state,'unknown') AS state,count(*) AS count FROM pg_stat_activity GROUP BY state ORDER BY state")));
        t.add(read("db.replication", "Inspect visible replication state (empty may mean no privilege or no replicas)", Map.of(), a -> rows("SELECT state,sync_state,pg_wal_lsn_diff(sent_lsn,replay_lsn) AS replay_bytes FROM pg_stat_replication LIMIT 100")));
        t.add(read("db.pool_status", "Pgpool process capacity and backend state; requires Pgpool endpoint", Map.of(), a -> schema.transaction(c -> {
            var nodes = Json.parse(rows(c, "SHOW pool_nodes"));
            var processes = Json.parse(rows(c, "SHOW pool_processes"));
            return Json.write(Json.map("nodes", nodes, "processes", processes));
        })));
        t.add(read("db.locks", "Aggregate database lock counts", Map.of(), a -> rows("SELECT locktype,mode,granted,count(*) AS count FROM pg_locks GROUP BY locktype,mode,granted ORDER BY locktype,mode,granted LIMIT 200")));
        t.add(read("db.indexes", "List indexes on a managed business table", Map.of("table", "logical table"), a -> rows("SELECT indexname,indexdef FROM pg_indexes WHERE schemaname=? AND tablename=? ORDER BY indexname LIMIT 200", ManagedSchema.SCHEMA, ManagedSchema.businessTable(a.get("table")))));
        t.add(read("db.count", "Count current tenant rows", Map.of("table", "logical table"), a -> rows("SELECT count(*) AS count FROM " + table(a.get("table")) + " WHERE tenant_id=?", tenant)));
        t.add(Tools.wire("db.query", "Filter tenant rows by exact JSON field equality, ordered by row ID", new ToolContract(Map.of("table", ToolContract.required(ToolContract.Type.STRING, "logical table"), "filter", ToolContract.optional(ToolContract.Type.OBJECT, "exact field matches", "{}"), "offset", ToolContract.optional(ToolContract.Type.INTEGER, "page offset", "0"), "limit", ToolContract.optional(ToolContract.Type.INTEGER, "1..50", "20"))), Tool.Effect.READ_ONLY, a -> {
            var filter = object(a.get("filter"));
            for (String k : filter.keySet()) if (!k.equals("row_id")) field(k);
            return rows("SELECT to_jsonb(t)-'tenant_id' AS row FROM " + table(a.get("table")) + " t WHERE tenant_id=? AND to_jsonb(t) @> CAST(? AS jsonb) ORDER BY row_id LIMIT ? OFFSET ?", tenant, Json.write(filter), integer(a.get("limit"), 1, 50), integer(a.get("offset"), 0, 1000000));
        }));
        if (writes) {
            t.add(write("db.unique", "Add per-owner unique field constraint", Map.of("table", "logical table", "column", "field", "name", "constraint name"), a -> {
                String n = table(a.get("table"));
                return change(n, "ALTER TABLE " + n + " ADD CONSTRAINT " + ManagedSchema.q("uq_" + ManagedSchema.identifier(a.get("name"))) + " UNIQUE(tenant_id," + field(a.get("column")) + ")");
            }));
            t.add(write("db.foreign_key", "Link to another managed row in same scope", Map.of("table", "logical table", "column", "text row reference", "name", "constraint name", "parent", "parent logical table"), a -> {
                String n = table(a.get("table"));
                return change(n, "ALTER TABLE " + n + " ADD CONSTRAINT " + ManagedSchema.q("fk_" + ManagedSchema.identifier(a.get("name"))) + " FOREIGN KEY(tenant_id," + field(a.get("column")) + ") REFERENCES " + table(a.get("parent")) + "(tenant_id,row_id) ON DELETE RESTRICT");
            }));
            t.add(write("db.drop_constraint", "Remove only explicit uq_ or fk_ constraint", Map.of("table", "logical table", "name", "full constraint name", "confirm", "repeat name"), a -> {
                String k = a.get("name");
                target(k, a.get("confirm"));
                if (!k.matches("(uq|fk)_[a-z0-9_]+")) throw new IllegalArgumentException("constraint");
                String n = table(a.get("table"));
                return change(n, "ALTER TABLE " + n + " DROP CONSTRAINT " + ManagedSchema.q(k) + " RESTRICT");
            }));
            t.add(write("db.clear", "Delete all rows of current tenant in exact managed table", Map.of("table", "logical table", "confirm", "repeat exact table"), a -> {
                target(a.get("table"), a.get("confirm"));
                return bulk(a.get("table"), null, null);
            }));
            t.add(write("db.drop_table", "Drop exact managed table, only if no other tenant rows; no CASCADE", Map.of("table", "logical table", "confirm", "repeat exact table"), a -> {
                target(a.get("table"), a.get("confirm"));
                String n = table(a.get("table"));
                return bulk(a.get("table"), null, "DROP TABLE " + n + " RESTRICT");
            }));
            t.add(write("db.rename_table", "Rename managed business table", Map.of("table", "logical table", "newName", "new logical table"), a -> {
                String n = table(a.get("table"));
                return bulk(a.get("table"), a.get("newName"), "ALTER TABLE " + n + " RENAME TO " + ManagedSchema.q(ManagedSchema.businessTable(a.get("newName"))));
            }));
            t.add(write("db.drop_column", "Drop exact nonidentity field; no CASCADE", Map.of("table", "logical table", "column", "field", "confirm", "repeat exact field"), a -> {
                target(a.get("column"), a.get("confirm"));
                String n = table(a.get("table"));
                return change(n, "ALTER TABLE " + n + " DROP COLUMN " + field(a.get("column")) + " RESTRICT");
            }));
            t.add(write("db.rename_column", "Rename exact nonidentity field", Map.of("table", "logical table", "column", "old field", "newName", "new field"), a -> {
                String n = table(a.get("table"));
                return change(n, "ALTER TABLE " + n + " RENAME COLUMN " + field(a.get("column")) + " TO " + field(a.get("newName")));
            }));
            t.add(write("db.alter_column", "Convert nonidentity field; INTEGER=bigint, DECIMAL=numeric, TIME=timestamp with time zone; verified physical type, no-op if matched, no CASCADE", Map.of("table", "logical table", "column", "field", "type", "TEXT=text; INTEGER=bigint; DECIMAL=numeric; BOOLEAN=boolean; JSON=jsonb; TIME=timestamp with time zone", "confirm", "repeat exact field"), a -> {
                target(a.get("column"), a.get("confirm"));
                var type = ManagedSchema.Type.parse(a.get("type"));
                return alterVerified(a.get("table"), a.get("column"), type);
            }));
            t.add(write("db.create_index", "Create a nonunique index on tenant and exact field", Map.of("table", "logical table", "column", "field"), a -> {
                String n = table(a.get("table"));
                return change(n, "CREATE INDEX ON " + n + " (tenant_id," + field(a.get("column")) + ")");
            }));
            t.add(write("db.analyze", "Refresh planner statistics for managed business table", Map.of("table", "logical table"), a -> schema.transaction(c -> {
                try (var s = c.createStatement()) {
                    s.execute("ANALYZE " + table(a.get("table")));
                }
                return Json.write(Json.map("analyzed", true));
            })));
        }
        return t.stream().map(DatabasePreflight::checked).toList();
    }
}
