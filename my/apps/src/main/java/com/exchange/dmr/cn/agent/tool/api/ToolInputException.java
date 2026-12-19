package com.exchange.dmr.cn.agent.tool.api;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Safe structural diagnostics: no user-supplied values or exception messages. Only emitted before invocation.
 */
public final class ToolInputException extends IllegalArgumentException {
    private final Map<String, Object> detail;

    public ToolInputException(String code, String parameter, String guidance) {
        this(Json.map("code", code, "parameter", parameter, "guidance", guidance, "sideEffect", "NONE"));
    }

    private ToolInputException(Map<String, Object> detail) {
        super("Tool input rejected");
        this.detail = Map.copyOf(detail);
    }

    public Map<String, Object> detail() {
        return detail;
    }

    public static ToolInputException names(Tool t, Set<String> supplied) {
        var schema = t.contract() == null ? ToolContract.legacy(t.arguments()) : t.contract();
        var missing = new TreeSet<>(schema.requiredNames());
        missing.removeAll(supplied);
        var extra = new HashSet<>(supplied);
        extra.removeAll(t.arguments().keySet());
        return new ToolInputException(Json.map("code", !missing.isEmpty() ? "MISSING_PARAMETER" : "UNKNOWN_PARAMETER", "missing", missing.stream().toList(), "unexpectedCount", extra.size(), "expectedSchema", schema.schema(), "sideEffect", "NONE", "guidance", "Use exact registered argument names; omit unsupported keys."));
    }

    public static ToolInputException forTool(Tool t, ToolInputException error) {
        var m = new LinkedHashMap<>(error.detail());
        m.put("tool", t.id());
        m.putIfAbsent("expectedSchema", (t.contract() == null ? ToolContract.legacy(t.arguments()) : t.contract()).schema());
        return new ToolInputException(m);
    }

    public ToolInputException atNode(String node, String tool) {
        var m = new LinkedHashMap<>(detail);
        m.put("node", node);
        m.put("tool", tool);
        return new ToolInputException(m);
    }

    public ToolInputException withNodeErrors(List<Map<String, Object>> errors) {
        var m = new LinkedHashMap<>(detail);
        m.put("nodeErrors", List.copyOf(errors));
        return new ToolInputException(m);
    }

    public static ToolInputException invalid(String parameter, String guidance) {
        return new ToolInputException("INVALID_ARGUMENT", parameter, guidance);
    }
}
