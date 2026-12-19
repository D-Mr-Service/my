package com.exchange.dmr.cn.agent.persistence.schema;

import com.exchange.dmr.cn.agent.persistence.connection.ConnectionSource;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.*;

/**
 * Only additive, transactional DDL in an agent-owned schema. No arbitrary SQL from a model.
 */
public final class ManagedSchema {
    public static final String SCHEMA = "agent_runtime";

    public enum Type {
        TEXT("text"), INTEGER("bigint"), DECIMAL("numeric"), BOOLEAN("boolean"), JSON("jsonb"), TIME("timestamp with time zone");
        public final String sql;

        Type(String sql) {
            this.sql = sql;
        }

        public static Type parse(String s) {
            return valueOf(s.toUpperCase(Locale.ROOT));
        }
    }

    public record Field(String name, Type type) {
        public Field {
            identifier(name);
            Objects.requireNonNull(type);
        }
    }

    private final ConnectionSource connections;

    public ManagedSchema(ConnectionSource connections) {
        this.connections = connections;
    }

    public static String identifier(String s) {
        if (s == null || !s.matches("[a-z][a-z0-9_]{0,47}"))
            throw new IllegalArgumentException("Invalid SQL identifier");
        return s;
    }

    public static String q(String s) {
        return "\"" + identifier(s) + "\"";
    }

    public static String businessTable(String name) {
        if (name == null || !name.matches("[a-z][a-z0-9_]{0,39}"))
            throw new IllegalArgumentException("Invalid data table name");
        return "data_" + name;
    }

    public static String table(String s) {
        return q(SCHEMA) + "." + q(s);
    }

    @FunctionalInterface
    public interface Work<T> {
        T run(Connection c) throws Exception;
    }

    /**
     * One read statement without writer locks or SET LOCAL round trips. Call only with read-only work and bounded query timeout.
     */
    public <T> T read(Work<T> work) throws Exception {
        try (Connection c = connections.open()) {
            if (!c.getAutoCommit()) c.setAutoCommit(true);
            return work.run(c);
        }
    }

    public <T> T transaction(Work<T> work) throws Exception {
        try (Connection c = connections.open()) {
            c.setAutoCommit(false);
            try {
                exec(c, "SET LOCAL lock_timeout = '5s'");
                exec(c, "SET LOCAL statement_timeout = '15s'");
                T value = work.run(c);
                c.commit();
                return value;
            } catch (Exception | Error e) {
                try {
                    c.rollback();
                } catch (SQLException x) {
                    e.addSuppressed(x);
                }
                throw e;
            }
        }
    }

    private static void exec(Connection c, String sql) throws SQLException {
        try (var s = c.createStatement()) {
            s.execute(sql);
        }
    }

    private static void lock(Connection c) throws SQLException {
        try (var s = c.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?,0))")) {
            s.setString(1, "dmr-agent-schema-v3");
            s.execute();
        }
    }

    /**
     * Single source of truth for startup DDL and immutable model-facing schema metadata.
     */
    public record FixedTable(String name, List<Field> fields, List<String> primaryKey) {
        public FixedTable {
            identifier(name);
            fields = List.copyOf(fields);
            primaryKey = List.copyOf(primaryKey);
        }
    }

    private static final Map<String, FixedTable> FIXED_TABLES = buildFixedTables();

    private static Map<String, FixedTable> buildFixedTables() {
        var tables = new LinkedHashMap<String, FixedTable>();
        tables.put("checkpoint", new FixedTable("checkpoint", List.of(new Field("tenant_id", Type.TEXT), new Field("task_id", Type.TEXT), new Field("seq", Type.INTEGER), new Field("payload", Type.JSON)), List.of("tenant_id", "task_id", "seq")));
        tables.put("knowledge", new FixedTable("knowledge", List.of(new Field("tenant_id", Type.TEXT), new Field("doc_id", Type.TEXT), new Field("title", Type.TEXT), new Field("body", Type.TEXT), new Field("source_ref", Type.TEXT), new Field("updated_at", Type.TIME)), List.of("tenant_id", "doc_id")));
        tables.put("workspace", new FixedTable("workspace", List.of(new Field("tenant_id", Type.TEXT), new Field("task_id", Type.TEXT), new Field("path", Type.TEXT), new Field("body", Type.TEXT)), List.of("tenant_id", "task_id", "path")));
        tables.put("skill", new FixedTable("skill", List.of(new Field("tenant_id", Type.TEXT), new Field("skill_id", Type.TEXT), new Field("body", Type.TEXT)), List.of("tenant_id", "skill_id")));
        tables.put("capability", new FixedTable("capability", List.of(new Field("tenant_id", Type.TEXT), new Field("capability_id", Type.TEXT), new Field("kind", Type.TEXT), new Field("body", Type.JSON)), List.of("tenant_id", "capability_id")));
        tables.put("model_proxy", new FixedTable("model_proxy", List.of(new Field("tenant_id", Type.TEXT), new Field("proxy_id", Type.TEXT), new Field("proxy_type", Type.TEXT), new Field("host", Type.TEXT), new Field("port", Type.INTEGER), new Field("enabled", Type.BOOLEAN), new Field("credentials", Type.JSON)), List.of("tenant_id", "proxy_id")));
        tables.put("model_network_health", new FixedTable("model_network_health", List.of(new Field("tenant_id", Type.TEXT), new Field("health_id", Type.TEXT), new Field("body", Type.JSON)), List.of("tenant_id", "health_id")));
        tables.put("chat_session", new FixedTable("chat_session", List.of(new Field("tenant_id", Type.TEXT), new Field("chat_id", Type.TEXT), new Field("title", Type.TEXT), new Field("updated_at", Type.TIME), new Field("archived", Type.BOOLEAN)), List.of("tenant_id", "chat_id")));
        tables.put("chat_turn", new FixedTable("chat_turn", List.of(new Field("tenant_id", Type.TEXT), new Field("task_id", Type.TEXT), new Field("chat_id", Type.TEXT), new Field("state", Type.TEXT), new Field("created_at", Type.TIME), new Field("updated_at", Type.TIME), new Field("body", Type.JSON)), List.of("tenant_id", "task_id")));
        tables.put("projection_outbox", new FixedTable("projection_outbox", List.of(new Field("tenant_id", Type.TEXT), new Field("task_id", Type.TEXT), new Field("version", Type.INTEGER), new Field("redis_version", Type.INTEGER), new Field("es_version", Type.INTEGER), new Field("updated_at", Type.TIME), new Field("payload", Type.JSON)), List.of("tenant_id", "task_id")));
        var businessOutboxFields = new ArrayList<Field>(List.of(new Field("tenant_id", Type.TEXT), new Field("table_name", Type.TEXT), new Field("row_id", Type.TEXT), new Field("version", Type.INTEGER), new Field("operation", Type.TEXT), new Field("updated_at", Type.TIME)));
        for (String sink : List.of("redis", "es", "mq"))
            for (String suffix : List.of("_version", "_failures", "_due"))
                businessOutboxFields.add(new Field(sink + suffix, Type.INTEGER));
        tables.put("business_outbox", new FixedTable("business_outbox", businessOutboxFields, List.of("tenant_id", "table_name", "row_id")));
        for (var kind : com.exchange.dmr.cn.agent.persistence.record.ManagedRecords.Kind.values()) {
            String name = kind.name().toLowerCase(Locale.ROOT);
            tables.put(name, new FixedTable(name, List.of(new Field("tenant_id", Type.TEXT), new Field("record_id", Type.TEXT), new Field("body", Type.JSON)), List.of("tenant_id", "record_id")));
        }
        return Collections.unmodifiableMap(tables);
    }

    public static Map<String, FixedTable> fixedTables() {
        return FIXED_TABLES;
    }

    private static void ensureFixed(Connection c, String name) throws SQLException {
        var spec = FIXED_TABLES.get(name);
        ensure(c, spec.name(), spec.fields(), spec.primaryKey());
    }

    public void initialize() throws Exception {
        transaction(c -> {
            lock(c);
            exec(c, "CREATE SCHEMA IF NOT EXISTS " + q(SCHEMA));
            ensureFixed(c, "checkpoint");
            ensureFixed(c, "knowledge");
            ensureFixed(c, "workspace");
            ensureFixed(c, "skill");
            ensureFixed(c, "capability");
            ensureFixed(c, "model_proxy");
            ensureFixed(c, "model_network_health");
            ensureFixed(c, "chat_session");
            ensureFixed(c, "chat_turn");
            exec(c, "CREATE INDEX IF NOT EXISTS agent_chat_queue_idx ON agent_runtime.chat_turn (tenant_id,state,created_at,task_id)");
            exec(c, "CREATE INDEX IF NOT EXISTS agent_chat_turn_idx ON agent_runtime.chat_turn (tenant_id,chat_id,created_at,task_id)");
            ensureFixed(c, "projection_outbox");
            exec(c, "CREATE INDEX IF NOT EXISTS agent_projection_redis_idx ON agent_runtime.projection_outbox (tenant_id,updated_at,task_id) WHERE redis_version<version");
            exec(c, "CREATE INDEX IF NOT EXISTS agent_projection_es_idx ON agent_runtime.projection_outbox (tenant_id,updated_at,task_id) WHERE es_version<version");
            ensureFixed(c, "business_outbox");
            for (String sink : List.of("redis", "es", "mq"))
                exec(c, "CREATE INDEX IF NOT EXISTS agent_business_" + sink + "_idx ON agent_runtime.business_outbox (tenant_id," + sink + "_due,updated_at) WHERE " + sink + "_version<version");
            for (var kind : com.exchange.dmr.cn.agent.persistence.record.ManagedRecords.Kind.values())
                ensureFixed(c, kind.name().toLowerCase(Locale.ROOT));
            return null;
        });
    }

    public void ensureBusiness(String name, List<Field> fields) throws Exception {
        validateBusiness(name, fields);
        transaction(c -> {
            ensureBusiness(c, name, fields);
            return null;
        });
    }

    public void ensureBusiness(Connection c, String name, List<Field> fields) throws SQLException {
        validateBusiness(name, fields);
        var all = new ArrayList<Field>();
        all.add(new Field("tenant_id", Type.TEXT));
        all.add(new Field("row_id", Type.TEXT));
        all.addAll(fields);
        lock(c);
        ensure(c, businessTable(name), all, List.of("tenant_id", "row_id"));
    }

    public static void validateBusiness(String name, List<Field> fields) {
        businessTable(name);
        if (fields.isEmpty() || fields.size() > 32) throw new IllegalArgumentException("1..32 fields required");
        var seen = new HashSet<>(Set.of("tenant_id", "row_id"));
        for (Field f : fields) if (!seen.add(f.name())) throw new IllegalArgumentException("Duplicate/reserved field");
    }

    private static Map<String, String> columns(Connection c, String table) throws SQLException {
        var cols = new LinkedHashMap<String, String>();
        try (var s = c.prepareStatement("SELECT column_name,data_type FROM information_schema.columns WHERE table_schema=? AND table_name=? ORDER BY ordinal_position")) {
            s.setString(1, SCHEMA);
            s.setString(2, table);
            try (var r = s.executeQuery()) {
                while (r.next()) cols.put(r.getString(1), r.getString(2));
            }
        }
        return cols;
    }

    public Map<String, String> businessColumns(Connection c, String name) throws SQLException {
        return columns(c, businessTable(name));
    }

    private static void ensure(Connection c, String name, List<Field> fields, List<String> pk) throws SQLException {
        var definitions = new ArrayList<String>();
        for (Field f : fields)
            definitions.add(q(f.name()) + " " + f.type().sql + (pk.contains(f.name()) ? " NOT NULL" : ""));
        definitions.add("PRIMARY KEY (" + String.join(",", pk.stream().map(ManagedSchema::q).toList()) + ")");
        Map<String, String> current = columns(c, name);
        if (current.isEmpty())
            exec(c, "CREATE TABLE IF NOT EXISTS " + table(name) + " (" + String.join(",", definitions) + ")");
        current = columns(c, name);
        // Existing identity columns cannot be silently reconstructed; that would risk duplicate records.
        for (String key : pk)
            if (!current.containsKey(key)) throw new SQLException("Missing identity column in managed table " + name);
        var actualPk = new ArrayList<String>();
        try (var s = c.prepareStatement("SELECT k.column_name FROM information_schema.table_constraints t JOIN information_schema.key_column_usage k ON t.constraint_catalog=k.constraint_catalog AND t.constraint_schema=k.constraint_schema AND t.constraint_name=k.constraint_name AND t.table_schema=k.table_schema AND t.table_name=k.table_name WHERE t.table_schema=? AND t.table_name=? AND t.constraint_type='PRIMARY KEY' ORDER BY k.ordinal_position")) {
            s.setString(1, SCHEMA);
            s.setString(2, name);
            try (var r = s.executeQuery()) {
                while (r.next()) actualPk.add(r.getString(1));
            }
        }
        if (!actualPk.equals(pk)) throw new SQLException("Incompatible primary key in managed table " + name);
        for (Field f : fields) {
            String existing = current.get(f.name());
            if (existing == null)
                exec(c, "ALTER TABLE " + table(name) + " ADD COLUMN IF NOT EXISTS " + q(f.name()) + " " + f.type().sql);
            else if (!existing.equals(f.type().sql))
                throw new SQLException("Incompatible field type: " + name + "." + f.name());
        }
        Map<String, String> checked = columns(c, name);
        for (Field f : fields)
            if (!f.type().sql.equals(checked.get(f.name()))) throw new SQLException("Schema verification failed");
        if (checked.size() > 66) throw new SQLException("Managed table field limit");
    }
}
