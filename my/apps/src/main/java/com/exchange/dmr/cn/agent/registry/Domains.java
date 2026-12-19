package com.exchange.dmr.cn.agent.registry;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Resolve public calls before any authorization, checkpoint, workflow or observation.
 */
public final class Domains {
    private static final Map<String, String> prefixes = Map.ofEntries(Map.entry("database", "db"), Map.entry("redis", "redis"), Map.entry("elasticsearch", "es"), Map.entry("rabbitmq", "amqp"), Map.entry("system", "system"), Map.entry("knowledge", "knowledge"), Map.entry("learning", "learning"), Map.entry("memory", "memory"), Map.entry("task", "task"), Map.entry("workspace", "workspace"), Map.entry("files", "file"), Map.entry("connector", "connector"));

    public static String group(String id) {
        int i = id.indexOf('.');
        if (i > 0) for (var e : prefixes.entrySet()) if (e.getValue().equals(id.substring(0, i))) return e.getKey();
        return id;
    }

    public static boolean domain(String id) {
        return prefixes.containsKey(id);
    }

    public record Call(String tool, Map<String, Object> args) {
    }

    public static Call resolve(String id, Map<String, Object> args) {
        if (!domain(id)) return new Call(id, args);
        var rest = new LinkedHashMap<>(args);
        Object op = rest.remove("operation");
        if (!(op instanceof String key) || !key.matches("[a-z][a-z0-9_.-]{0,56}"))
            throw com.exchange.dmr.cn.agent.tool.api.ToolInputException.invalid("operation", "Expected an exact registered operation name");
        if (rest.containsKey("parameters")) {
            if (rest.size() != 1)
                throw new IllegalArgumentException("args.parameters must contain all operation fields");
            Object p = rest.get("parameters");
            rest = new LinkedHashMap<>(Json.obj(p instanceof String s ? Json.parse(s) : p));
        }
        return new Call(prefixes.get(id) + "." + key, rest);
    }

    public static String primary(String tool) {
        return switch (group(tool)) {
            case "database" -> "database";
            case "redis" -> "redis-cache";
            case "rabbitmq" -> "rabbitmq-message";
            case "elasticsearch" -> "es-search";
            case "calculator", "knowledge", "connector", "system" -> group(tool);
            default -> "operation-guide";
        };
    }

    public static String normalize(String q) {
        return switch (q.toLowerCase(Locale.ROOT).strip()) {
            case "所有技能", "技能列表", "全部技能", "所有工具", "全部工具", "列出全部", "all skills", "list skills",
                 "available skills" -> "";
            case "数据库", "postgresql" -> "database";
            case "计算", "计算器", "数学" -> "calculator";
            case "缓存" -> "redis";
            case "消息队列" -> "rabbitmq";
            case "搜索引擎" -> "elasticsearch";
            default -> q.toLowerCase(Locale.ROOT).strip();
        };
    }
}
