package com.exchange.dmr.cn.agent.tool.api;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Common typed arguments for managed middleware resources. No wildcards in resource names.
 */
public final class ResourceArguments {
    private ResourceArguments() {
    }

    public static String name(String v) {
        if (v == null || !v.matches("[a-z][a-z0-9_-]{0,79}"))
            throw new IllegalArgumentException("Invalid resource name");
        return v;
    }

    public static int integer(String v, int min, int max) {
        int n = Integer.parseInt(v);
        if (n < min || n > max) throw new IllegalArgumentException("Integer out of range");
        return n;
    }

    public static void target(String actual, String confirmed) {
        if (!Objects.equals(actual, confirmed))
            throw new IllegalArgumentException("Confirmation must exactly match the resource name");
    }

    public static Map<String, Object> object(String value) {
        return Json.obj(Json.parse(value));
    }

    public static List<String> strings(String value) {
        if (!(Json.parse(value) instanceof List<?> l) || l.isEmpty() || l.size() > 100)
            throw new IllegalArgumentException("Expected nonempty JSON string array (max 100)");
        return l.stream().map(x -> {
            if (!(x instanceof String s)) throw new IllegalArgumentException("Expected string");
            return s;
        }).toList();
    }

    public static Tool read(String id, String desc, Map<String, String> args, Tools.Action a) {
        return Tools.of(id, desc, args, Tool.Effect.READ_ONLY, a);
    }

    public static Tool write(String id, String desc, Map<String, String> args, Tools.Action a) {
        return Tools.of(id, desc, args, Tool.Effect.WRITE, a);
    }
}
