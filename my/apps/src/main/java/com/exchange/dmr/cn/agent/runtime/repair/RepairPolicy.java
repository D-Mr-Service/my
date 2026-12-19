package com.exchange.dmr.cn.agent.runtime.repair;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Only explicit no-effect outcomes may be retried. Unknown external writes remain frozen.
 */
public final class RepairPolicy {
    public static final class NoEffect extends Exception {
        private final String code;

        public NoEffect(String code) {
            super(code);
            if (!code.matches("[A-Z_]{1,60}")) throw new IllegalArgumentException("Code");
            this.code = code;
        }

        public String code() {
            return code;
        }
    }

    public static boolean allow(Map<String, Object> state, String fingerprint, String code) {
        String key = fingerprint + ":" + code;
        var counts = state.get("repairCounts") instanceof Map<?, ?> m ? new LinkedHashMap<>(Json.obj(m)) : new LinkedHashMap<String, Object>();
        long n = ((Number) counts.getOrDefault(key, 0L)).longValue() + 1;
        if (counts.size() >= 100 && !counts.containsKey(key)) return false;
        counts.put(key, n);
        state.put("repairCounts", counts);
        return n <= 2;
    }

    public static Map<String, Object> strategy(String tool, Map<String, Object> failure) {
        String code = String.valueOf(failure.getOrDefault("code", "UNCLASSIFIED"));
        String family = tool.contains(".") ? tool.substring(0, tool.indexOf('.')) : "";
        String health = switch (family) {
            case "db" -> "db.health";
            case "redis" -> "redis.health";
            case "es" -> "es.health";
            case "amqp", "mq" -> "amqp.health";
            default -> "";
        };
        String hint = switch (code) {
            case "INVALID_ARGUMENT", "MISSING_PARAMETER", "UNKNOWN_PARAMETER", "TOOL_REJECTED_BEFORE_EXECUTION" ->
                    "Rediscover exact tool schema and correct only invalid parameters.";
            case "AUTHENTICATION", "FORBIDDEN", "PERMISSION_DENIED", "TLS_FAILURE" ->
                    "Diagnose connection configuration; do not bypass authentication or disclose credentials.";
            case "TIMEOUT", "CONNECTION_FAILURE", "CONNECTION_EOF", "CONNECT_FAILURE", "PROVIDER_ERROR" ->
                    "Check dependency health; choose an independent diagnostic instead of blindly replaying.";
            case "SQL_ERROR" ->
                    "Inspect SQLState and schema or lock metadata; do not infer that an unknown transaction rolled back.";
            case "REDIS_WRONGTYPE" -> "Inspect key type and use the correct read adapter.";
            case "RATE_LIMIT", "QUOTA_EXHAUSTED" -> "Respect backoff or choose an already configured compatible route.";
            default -> "Inspect the committed receipt and use an independent verification step before changing state.";
        };
        return Json.map("code", code, "diagnosticTool", health, "guidance", hint, "unknownWriteReplay", false);
    }

    private RepairPolicy() {
    }
}
