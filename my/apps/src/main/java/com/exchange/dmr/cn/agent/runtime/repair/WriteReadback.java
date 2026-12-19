package com.exchange.dmr.cn.agent.runtime.repair;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;

import java.util.*;

/**
 * Read-only postcondition probes. A matching current state is NOT proof a particular write executed.
 */
public final class WriteReadback {
    private WriteReadback() {
    }

    public enum Shape {SCALAR, EXISTS, ROW, DOCUMENT, FILE, JSON, COLUMN_ABSENT, COLUMN_RENAMED}

    public record Plan(String tool, Map<String, Object> args, Shape shape, Object expected, Object prior,
                       boolean subset) {
        public Plan {
            args = Map.copyOf(args);
        }

        public String target() {
            return targetKey(tool, args);
        }
    }

    public static String targetKey(String tool, Map<String, Object> args) {
        return TranslationService.digest(tool + "\n" + Json.write(new TreeMap<>(args)));
    }

    private static Object jsonArg(Map<String, Object> a, String k) {
        Object v = a.get(k);
        return v instanceof String s ? Json.parse(s) : v;
    }

    private static Map<String, Object> pick(Map<String, Object> a, String... names) {
        var r = new LinkedHashMap<String, Object>();
        for (String n : names) r.put(n, Json.str(a, n));
        return r;
    }

    private static Plan scalar(String tool, Map<String, Object> a, Object expected, Object prior, String... keys) {
        return new Plan(tool, pick(a, keys), Shape.SCALAR, expected, prior, false);
    }

    public static Optional<Plan> plan(String tool, Map<String, Object> a) {
        try {
            return Optional.ofNullable(switch (tool) {
                case "redis.set", "redis.set_value" -> scalar("redis.get", a, Json.str(a, "value"), null, "key");
                case "redis.delete" -> new Plan("redis.exists", pick(a, "key"), Shape.EXISTS, 0L, null, false);
                case "redis.hset" -> scalar("redis.hget", a, Json.str(a, "value"), null, "key", "field");
                case "redis.hdel" -> scalar("redis.hget", a, null, null, "key", "field");
                case "redis.compare_hash" ->
                        scalar("redis.hget", a, Json.str(a, "replacement"), Json.str(a, "expected"), "key", "field");
                case "db.ensure_table" -> {
                    var expected = new LinkedHashMap<String, Object>();
                    expected.put("tenant_id", "text");
                    expected.put("row_id", "text");
                    for (var e : Json.obj(jsonArg(a, "fields")).entrySet()) {
                        var f = new com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema.Field(e.getKey(), com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema.Type.parse((String) e.getValue()));
                        if (expected.putIfAbsent(f.name(), f.type().sql) != null)
                            throw new IllegalArgumentException("reserved");
                    }
                    yield new Plan("db.describe", pick(a, "table"), Shape.JSON, expected, null, true);
                }
                case "db.alter_column" ->
                        new Plan("db.describe", pick(a, "table"), Shape.JSON, Map.of(Json.str(a, "column"), com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema.Type.parse(Json.str(a, "type")).sql), null, true);
                case "db.drop_column" ->
                        new Plan("db.describe", pick(a, "table"), Shape.COLUMN_ABSENT, Json.str(a, "column"), null, false);
                case "db.rename_column" ->
                        new Plan("db.describe", pick(a, "table"), Shape.COLUMN_RENAMED, Json.map("old", Json.str(a, "column"), "new", Json.str(a, "newName")), null, false);
                case "db.put" ->
                        new Plan("db.get", pick(a, "table", "id"), Shape.ROW, Json.obj(jsonArg(a, "values")), null, true);
                case "db.delete" -> new Plan("db.get", pick(a, "table", "id"), Shape.ROW, null, null, false);
                case "es.index" ->
                        new Plan("es.get", pick(a, "id"), Shape.DOCUMENT, Json.obj(jsonArg(a, "document")), null, false);
                case "es.delete" -> new Plan("es.get", pick(a, "id"), Shape.DOCUMENT, null, null, false);
                case "es.document_put" ->
                        new Plan("es.document_get", pick(a, "index", "id"), Shape.DOCUMENT, Json.obj(jsonArg(a, "document")), null, false);
                case "es.document_update" ->
                        new Plan("es.document_get", pick(a, "index", "id"), Shape.DOCUMENT, Json.obj(jsonArg(a, "fields")), null, true);
                case "es.document_delete" ->
                        new Plan("es.document_get", pick(a, "index", "id"), Shape.DOCUMENT, null, null, false);
                case "project.create" ->
                        new Plan("project.read", pick(a, "path"), Shape.FILE, Json.str(a, "content"), null, false);
                default -> null;
            });
        } catch (RuntimeException invalid) {
            return Optional.empty();
        }
    }

    public static boolean clean(String text) {
        return text != null && text.length() <= 120000 && SourcePolicy.safe(text) && !text.contains("[REDACTED]") && !text.contains("[WITHHELD") && text.codePoints().noneMatch(cp -> cp >= 0xd800 && cp <= 0xdfff);
    }

    public static boolean unchanged(String raw, String safe) {
        if (!clean(raw) || !clean(safe)) return false;
        if (Objects.equals(raw, safe)) return true;
        try {
            return equal(Json.parse(raw), Json.parse(safe));
        } catch (RuntimeException e) {
            return false;
        }
    }

    public static boolean readSupported(String name) {
        return Set.of("redis.get", "redis.hget", "redis.exists", "db.get", "es.get", "es.document_get", "project.read").contains(name);
    }

    public static Object project(Shape shape, String raw) {
        Object value = Json.parse(raw);
        return switch (shape) {
            case SCALAR -> {
                if (value != null && !(value instanceof String))
                    throw new IllegalArgumentException("Unexpected scalar");
                yield value;
            }
            case EXISTS -> {
                if (!(value instanceof Long n) || n < 0 || n > 1)
                    throw new IllegalArgumentException("Unexpected existence");
                yield value;
            }
            case ROW -> {
                if (!(value instanceof List<?> rows) || rows.size() > 1)
                    throw new IllegalArgumentException("Unexpected exact row result");
                yield rows.isEmpty() ? null : Json.obj(rows.getFirst());
            }
            case DOCUMENT -> {
                var row = Json.obj(value);
                if (Boolean.FALSE.equals(row.get("found"))) yield null;
                if (!Boolean.TRUE.equals(row.get("found")) || !(row.get("_source") instanceof Map<?, ?>))
                    throw new IllegalArgumentException("Unexpected document response");
                yield Json.obj(row.get("_source"));
            }
            case FILE -> Json.str(Json.obj(value), "content");
            case JSON -> value;
            case COLUMN_ABSENT, COLUMN_RENAMED -> Json.obj(value);
        };
    }

    public static Shape shape(String read) {
        return switch (read) {
            case "redis.get", "redis.hget" -> Shape.SCALAR;
            case "redis.exists" -> Shape.EXISTS;
            case "db.get" -> Shape.ROW;
            case "es.get", "es.document_get" -> Shape.DOCUMENT;
            case "project.read" -> Shape.FILE;
            default -> throw new IllegalArgumentException("Unsupported observation");
        };
    }

    public static Object canonical(Object value) {
        if (value instanceof Map<?, ?> m) {
            var out = new TreeMap<String, Object>();
            for (var e : m.entrySet()) out.put(String.valueOf(e.getKey()), canonical(e.getValue()));
            return out;
        }
        if (value instanceof List<?> l) return l.stream().map(WriteReadback::canonical).toList();
        if (value instanceof Number n) return new java.math.BigDecimal(n.toString()).stripTrailingZeros();
        return value;
    }

    public static String digest(Object v) {
        return TranslationService.digest(Json.write(canonical(v)));
    }

    public static boolean equal(Object a, Object b) {
        return Objects.equals(canonical(a), canonical(b));
    }

    public static boolean matches(Plan plan, Object actual) {
        if (plan.shape() == Shape.COLUMN_ABSENT || plan.shape() == Shape.COLUMN_RENAMED) {
            if (!(actual instanceof Map<?, ?> m) || !"text".equals(m.get("tenant_id")) || !"text".equals(m.get("row_id")))
                return false;
            if (plan.shape() == Shape.COLUMN_ABSENT) return !m.containsKey(plan.expected());
            var e = Json.obj(plan.expected());
            return !m.containsKey(e.get("old")) && m.containsKey(e.get("new"));
        }
        if (plan.subset()) {
            if (!(actual instanceof Map<?, ?> m) || !(plan.expected() instanceof Map<?, ?> e)) return false;
            return e.entrySet().stream().allMatch(x -> m.containsKey(x.getKey()) && equal(m.get(x.getKey()), x.getValue()));
        }
        return equal(plan.expected(), actual);
    }

    public static String status(Plan plan, String raw) {
        if (!clean(raw)) return "UNAVAILABLE";
        Object actual = project(plan.shape(), raw);
        if (matches(plan, actual)) return "CURRENT_VALUE_MATCHES_REPLACEMENT";
        if (plan.prior() != null && equal(plan.prior(), actual)) return "CURRENT_VALUE_MATCHES_PRIOR";
        return "CURRENT_VALUE_DIFFERENT_OR_WITHHELD";
    }
}
