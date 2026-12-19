package com.exchange.dmr.cn.agent.tool.api;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Explicit wire-to-Java value contract; legacy tools keep their existing string API.
 */
public final class ToolContract {
    public enum Type {STRING, INTEGER, BOOLEAN, OBJECT, ARRAY}

    public record Field(Type type, String description, boolean required, String defaultWire) {
        public Field {
            Objects.requireNonNull(type);
            Objects.requireNonNull(description);
            if (required && defaultWire != null) throw new IllegalArgumentException("Required default");
            if (defaultWire != null) decode(type, defaultWire);
        }
    }

    private final Map<String, Field> fields;

    public ToolContract(Map<String, Field> fields) {
        if (fields.size() > 20 || fields.keySet().stream().anyMatch(k -> !k.matches("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")))
            throw new IllegalArgumentException("Tool schema");
        this.fields = Map.copyOf(fields);
    }

    public static ToolContract legacy(Map<String, String> args) {
        var fields = new LinkedHashMap<String, Field>();
        args.forEach((k, v) -> fields.put(k, required(Type.STRING, v)));
        return new ToolContract(fields);
    }

    public static Field required(Type type, String description) {
        return new Field(type, description, true, null);
    }

    public static Field optional(Type type, String description, String defaultWire) {
        return new Field(type, description, false, defaultWire);
    }

    public Map<String, String> descriptions() {
        var m = new TreeMap<String, String>();
        fields.forEach((k, v) -> m.put(k, v.description()));
        return m;
    }

    public Set<String> requiredNames() {
        var out = new TreeSet<String>();
        fields.forEach((k, v) -> {
            if (v.required()) out.add(k);
        });
        return Set.copyOf(out);
    }

    public boolean accepts(Set<String> keys) {
        return fields.keySet().containsAll(keys) && fields.entrySet().stream().allMatch(e -> !e.getValue().required() || keys.contains(e.getKey()));
    }

    private static Object decode(Type type, String value) {
        if (value.length() > 65536 || value.indexOf(0) >= 0) throw new IllegalArgumentException("Tool argument bounds");
        if (type == Type.STRING) return value;
        Object parsed = Json.parse(value);
        if (!switch (type) {
            case INTEGER -> parsed instanceof Long;
            case BOOLEAN -> parsed instanceof Boolean;
            case OBJECT -> parsed instanceof Map<?, ?>;
            case ARRAY -> parsed instanceof List<?>;
            case STRING -> false;
        }) throw new IllegalArgumentException("Typed tool argument mismatch");
        return parsed;
    }

    public Map<String, Object> bind(Map<String, String> wire) {
        if (!accepts(wire.keySet())) throw new IllegalArgumentException("Typed tool argument names");
        var result = new LinkedHashMap<String, Object>();
        fields.forEach((k, f) -> {
            String v = wire.getOrDefault(k, f.defaultWire());
            if (v != null) result.put(k, decode(f.type(), v));
        });
        return Map.copyOf(result);
    }

    public Map<String, String> normalize(Map<String, Object> args) {
        if (!accepts(args.keySet())) throw new IllegalArgumentException("Typed tool argument names");
        var result = new LinkedHashMap<String, String>();
        for (var e : args.entrySet()) {
            if (e.getValue() == null)
                throw ToolInputException.invalid(e.getKey(), "Null is not an argument; use the declared type.");
            var type = fields.get(e.getKey()).type();
            String wire = e.getValue() instanceof String s ? s : Json.write(e.getValue());
            if (type == Type.STRING && !(e.getValue() instanceof String))
                throw ToolInputException.invalid(e.getKey(), "Expected string");
            try {
                decode(type, wire);
            } catch (IllegalArgumentException invalid) {
                throw ToolInputException.invalid(e.getKey(), "Expected " + type.name() + "; obey argument size bounds.");
            }
            result.put(e.getKey(), wire);
        }
        var bound = bind(result);
        for (var e : bound.entrySet())
            if (!result.containsKey(e.getKey()))
                result.put(e.getKey(), e.getValue() instanceof String s ? s : Json.write(e.getValue()));
        return Map.copyOf(result);
    }

    public Map<String, Object> schema() {
        var properties = new TreeMap<String, Object>();
        var required = new ArrayList<String>();
        for (var e : new TreeMap<>(fields).entrySet()) {
            var f = e.getValue();
            var prop = Json.map("type", f.type().name().toLowerCase(Locale.ROOT), "description", f.description());
            if (f.defaultWire() != null) prop.put("default", decode(f.type(), f.defaultWire()));
            properties.put(e.getKey(), prop);
            if (f.required()) required.add(e.getKey());
        }
        return Json.map("type", "object", "properties", properties, "required", required, "additionalProperties", false);
    }
}
