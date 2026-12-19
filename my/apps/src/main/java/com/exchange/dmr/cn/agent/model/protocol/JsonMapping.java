package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JSON-pointer response selection and typed exact-placeholder request substitution; no scripts/eval.
 */
public final class JsonMapping {
    private JsonMapping() {
    }

    public static Object render(Object node, Map<String, Object> variables) {
        if (node instanceof String s && s.startsWith("${") && s.endsWith("}")) {
            String k = s.substring(2, s.length() - 1);
            if (!variables.containsKey(k)) throw new IllegalArgumentException("Unknown template variable");
            return variables.get(k);
        }
        if (node instanceof Map<?, ?>) {
            var result = new LinkedHashMap<String, Object>();
            Json.obj(node).forEach((k, v) -> result.put(k, render(v, variables)));
            return result;
        }
        if (node instanceof List<?> l) return l.stream().map(x -> render(x, variables)).toList();
        return node;
    }

    public static Object pointer(Object node, String path) {
        if (path.isEmpty()) return node;
        if (!path.startsWith("/") || path.length() > 512) throw new IllegalArgumentException("JSON pointer");
        for (String segment : path.substring(1).split("/", -1)) {
            String k = segment.replace("~1", "/").replace("~0", "~");
            if (node instanceof Map<?, ?> m && m.containsKey(k)) node = m.get(k);
            else if (node instanceof List<?> l && k.matches("0|[1-9][0-9]{0,8}")) node = l.get(Integer.parseInt(k));
            else throw new IllegalArgumentException("Response mapping missing field: " + path);
        }
        return node;
    }
}
