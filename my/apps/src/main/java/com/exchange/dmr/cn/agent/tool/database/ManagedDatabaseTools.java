package com.exchange.dmr.cn.agent.tool.database;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.sql.SQLException;
import java.util.*;

/**
 * Typed database operations; only agent-owned data_* tables; exact tenant and row predicates.
 */
public final class ManagedDatabaseTools {
    private final ManagedSchema schema;
    private final String tenant;

    public ManagedDatabaseTools(ManagedSchema schema, String tenant) {
        this.schema = schema;
        this.tenant = tenant;
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(Tools.of("db.tables", "List agent-owned logical data tables in agent_runtime; no parameters. For other schemas use db.all_tables", Map.of(), Tool.Effect.READ_ONLY, a -> schema.transaction(c -> {
            var rows = new ArrayList<String>();
            try (var s = c.prepareStatement("SELECT table_name FROM information_schema.tables WHERE table_schema=? AND table_type='BASE TABLE' AND left(table_name,5)='data_' ORDER BY table_name LIMIT 100")) {
                s.setString(1, ManagedSchema.SCHEMA);
                try (var r = s.executeQuery()) {
                    while (r.next()) rows.add(r.getString(1).substring(5));
                }
            }
            return Json.write(rows);
        })));
        t.add(Tools.of("db.describe", "Describe fields of agent data table", Map.of("table", "table name"), Tool.Effect.READ_ONLY, a -> schema.transaction(c -> Json.write(schema.businessColumns(c, a.get("table"))))));
        t.add(Tools.of("db.get", "Get one exact agent data row", Map.of("table", "table name", "id", "row id"), Tool.Effect.READ_ONLY, a -> read(a.get("table"), a.get("id"), 0, 1)));
        t.add(Tools.typed("db.list", "Read a bounded page of agent data rows", new ToolContract(Map.of("table", ToolContract.required(ToolContract.Type.STRING, "table name"), "offset", ToolContract.optional(ToolContract.Type.INTEGER, "0..10000", "0"), "limit", ToolContract.optional(ToolContract.Type.INTEGER, "1..50", "20"))), Tool.Effect.READ_ONLY, a -> read((String) a.get("table"), null, Math.toIntExact((Long) a.get("offset")), Math.toIntExact((Long) a.get("limit")))));
        if (writes) {
            t.add(Tools.of("db.transaction", "同一事务写入多行。rows 是 1 至 50 个 put 参数对象组成的 JSON 数组。", Map.of("rows", "[{table,id,types,values}]"), Tool.Effect.WRITE, a -> {
                if (!(Json.parse(a.get("rows")) instanceof List<?> items) || items.isEmpty() || items.size() > 50)
                    throw new IllegalArgumentException("rows");
                var all = new ArrayList<Map<String, String>>();
                for (var item : items) {
                    var v = Json.obj(item);
                    if (!v.keySet().equals(Set.of("table", "id", "types", "values")))
                        throw new IllegalArgumentException("rows[].keys");
                    var args = Map.of("table", Json.str(v, "table"), "id", Json.str(v, "id"), "types", Json.write(v.get("types")), "values", Json.write(v.get("values")));
                    validatePut(args);
                    all.add(args);
                }
                return schema.transaction(c -> {
                    var results = new ArrayList<Object>();
                    for (var args : all) results.add(Json.parse(put(c, args)));
                    return Json.write(results);
                });
            }));
            t.add(Tools.wire("db.ensure_table", "Create missing agent table or add missing nullable columns; existing rows untouched; types TEXT INTEGER DECIMAL BOOLEAN JSON TIME", new ToolContract(Map.of("table", ToolContract.required(ToolContract.Type.STRING, "logical table [a-z][a-z0-9_]{0,39}"), "fields", ToolContract.required(ToolContract.Type.OBJECT, "1..32 field names to TEXT INTEGER DECIMAL BOOLEAN JSON TIME; no tenant_id/row_id; example {\"name\":\"TEXT\"}"))), Tool.Effect.WRITE, a -> {
                var fields = DatabasePreflight.fields(a.get("table"), a.get("fields"), "fields");
                schema.ensureBusiness(a.get("table"), fields);
                return "Schema verified";
            }));
            t.add(Tools.wire("db.put", "Insert or update one row; missing fields are added automatically using the supplied type definitions; no arbitrary SQL", new ToolContract(Map.of("table", ToolContract.required(ToolContract.Type.STRING, "logical table"), "id", ToolContract.required(ToolContract.Type.STRING, "row ID"), "values", ToolContract.required(ToolContract.Type.OBJECT, "JSON field values matching types"), "types", ToolContract.required(ToolContract.Type.OBJECT, "same keys as values; TEXT INTEGER DECIMAL BOOLEAN JSON TIME"))), Tool.Effect.WRITE, this::put));
            t.add(Tools.of("db.delete", "Delete exact agent data row", Map.of("table", "table name", "id", "row id"), Tool.Effect.WRITE, a -> schema.transaction(c -> {
                try (var s = c.prepareStatement("DELETE FROM " + ManagedSchema.table(ManagedSchema.businessTable(a.get("table"))) + " WHERE tenant_id=? AND row_id=?")) {
                    s.setString(1, tenant);
                    s.setString(2, id(a.get("id")));
                    int affected = s.executeUpdate();
                    if (affected > 0)
                        com.exchange.dmr.cn.agent.middleware.BusinessOutbox.enqueue(c, tenant, a.get("table"), id(a.get("id")), "DELETE");
                    return Json.write(Json.map("affected", affected));
                }
            })));
        }
        var checked = new ArrayList<Tool>();
        t.stream().map(DatabasePreflight::checked).forEach(checked::add);
        checked.addAll(new DatabaseManagementTools(schema, tenant).tools(writes));
        return List.copyOf(checked);
    }

    private static String id(String s) {
        if (s == null || s.isBlank() || s.length() > 120) throw new IllegalArgumentException("Row id");
        return s;
    }

    static void validatePut(Map<String, String> a) {
        var fields = DatabasePreflight.fields(a.get("table"), a.get("types"), "types");
        try {
            var vals = Json.obj(Json.parse(a.get("values")));
            if (!vals.keySet().equals(new HashSet<>(fields.stream().map(ManagedSchema.Field::name).toList())))
                throw new IllegalArgumentException();
            for (var f : fields) value(f.type(), vals.get(f.name()));
        } catch (IllegalArgumentException | java.time.DateTimeException invalid) {
            throw ToolInputException.invalid("values", "Values and types must have identical keys. Use JSON string/number/boolean/object as appropriate and ISO-8601 offset date-time for TIME.");
        }
    }

    private String put(Map<String, String> a) throws Exception {
        return schema.transaction(c -> put(c, a));
    }

    private String put(java.sql.Connection c, Map<String, String> a) throws Exception {
        String name = a.get("table"), row = id(a.get("id"));
        var vals = Json.obj(Json.parse(a.get("values")));
        var types = Json.obj(Json.parse(a.get("types")));
        if (!vals.keySet().equals(types.keySet()) || vals.isEmpty())
            throw new IllegalArgumentException("Values and types must match");
        var fields = new ArrayList<ManagedSchema.Field>();
        var bound = new ArrayList<String>();
        for (String key : vals.keySet()) {
            var type = ManagedSchema.Type.parse(Json.str(types, key));
            fields.add(new ManagedSchema.Field(key, type));
            bound.add(value(type, vals.get(key)));
        }
        ManagedSchema.validateBusiness(name, fields);
        schema.ensureBusiness(c, name, fields);
        var names = fields.stream().map(f -> ManagedSchema.q(f.name())).toList();
        var casts = fields.stream().map(f -> "CAST(? AS " + f.type().sql + ")").toList();
        var assignments = names.stream().map(n -> n + "=EXCLUDED." + n).toList();
        String sql = "INSERT INTO " + ManagedSchema.table(ManagedSchema.businessTable(name)) + " (tenant_id,row_id," + String.join(",", names) + ") VALUES (?,?," + String.join(",", casts) + ") ON CONFLICT(tenant_id,row_id) DO UPDATE SET " + String.join(",", assignments);
        try (var s = c.prepareStatement(sql)) {
            s.setString(1, tenant);
            s.setString(2, row);
            for (int i = 0; i < bound.size(); i++) s.setString(i + 3, bound.get(i));
            int affected = s.executeUpdate();
            if (affected > 0)
                com.exchange.dmr.cn.agent.middleware.BusinessOutbox.enqueue(c, tenant, name, row, "UPSERT");
            return Json.write(Json.map("affected", affected));
        }
    }

    private static String value(ManagedSchema.Type t, Object v) {
        if (v == null) return null;
        return switch (t) {
            case TEXT -> {
                if (!(v instanceof String s)) throw new IllegalArgumentException("Expected text");
                yield s;
            }
            case INTEGER -> {
                if (!(v instanceof Long n)) throw new IllegalArgumentException("Expected integer");
                yield n.toString();
            }
            case DECIMAL -> {
                if (!(v instanceof Number n)) throw new IllegalArgumentException("Expected number");
                yield n.toString();
            }
            case BOOLEAN -> {
                if (!(v instanceof Boolean b)) throw new IllegalArgumentException("Expected boolean");
                yield b.toString();
            }
            case JSON -> Json.write(v);
            case TIME -> {
                if (!(v instanceof String s)) throw new IllegalArgumentException("Expected ISO time");
                yield java.time.OffsetDateTime.parse(s).toString();
            }
        };
    }

    private String read(String name, String row, int offset, int limit) throws Exception {
        if (offset < 0 || offset > 10000 || limit < 1 || limit > 50) throw new IllegalArgumentException("Page range");
        return schema.transaction(c -> {
            String sql = "SELECT to_jsonb(t)-'tenant_id' FROM " + ManagedSchema.table(ManagedSchema.businessTable(name)) + " t WHERE tenant_id=?" + (row == null ? "" : " AND row_id=?") + " ORDER BY row_id LIMIT ? OFFSET ?";
            try (var s = c.prepareStatement(sql)) {
                int n = 1;
                s.setString(n++, tenant);
                if (row != null) s.setString(n++, id(row));
                s.setInt(n++, limit);
                s.setInt(n, offset);
                var result = new ArrayList<Object>();
                int size = 0;
                try (var r = s.executeQuery()) {
                    while (r.next()) {
                        String v = r.getString(1);
                        size += v.length();
                        if (size > 120000) throw new SQLException("Page too large");
                        result.add(Json.parse(v));
                    }
                }
                return Json.write(result);
            }
        });
    }
}
