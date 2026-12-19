package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.*;

/**
 * Owner-supplied protocol capabilities. No model-name or provider-host heuristics.
 */
public final class ModelCapabilities {
    private ModelCapabilities() {
    }

    public static Map<String, Object> textOnly(Map<String, Object> m) {
        var copy = new LinkedHashMap<>(m);
        for (String k : List.of("nativeTools", "nativeMulti", "nativeStream", "nativeHistory", "strictTools", "parallelToolCalls", "toolChoice", "jsonMode"))
            copy.remove(k);
        return copy;
    }

    public static boolean flag(Map<String, Object> m, String key, boolean fallback) {
        if (!m.containsKey(key)) return fallback;
        if (!(m.get(key) instanceof Boolean b)) throw new IllegalArgumentException(key + " must be boolean");
        return b;
    }

    public static String outputField(Map<String, Object> m, String fallback) {
        String f = m.containsKey("outputTokenField") ? Json.str(m, "outputTokenField") : fallback;
        if (!Set.of("max_tokens", "max_completion_tokens").contains(f))
            throw new IllegalArgumentException("Unsupported output token field; use custom protocol mapping");
        return f;
    }

    /**
     * Non-structural knobs only: arbitrary protocol-specific shapes use the existing HTTP template.
     * Do not allow overriding model, system, tools, auth, max output, stream or routing.
     */
    public static void extras(Map<String, Object> options, Map<String, Object> body) {
        if (!options.containsKey("requestOptions")) return;
        var extra = Json.obj(options.get("requestOptions"));
        for (var e : extra.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            switch (k) {
                case "temperature", "top_p", "top_k", "frequency_penalty", "presence_penalty", "seed" -> {
                    if (!(v instanceof Number n) || !Double.isFinite(n.doubleValue()))
                        throw new IllegalArgumentException("Invalid numeric request option");
                }
                case "reasoning_effort", "reasoningEffort", "service_tier" -> {
                    if (!(v instanceof String s) || !s.matches("[A-Za-z0-9_-]{1,40}"))
                        throw new IllegalArgumentException("Invalid request option");
                }
                default ->
                        throw new IllegalArgumentException("Unsupported request option; use custom protocol mapping");
            }
            body.put(k, v);
        }
    }

    public static void validate(Map<String, Object> m) {
        flag(m, "thinking", false);
        if (m.containsKey("outputTokenField")) outputField(m, "max_tokens");
        extras(m, new HashMap<>());
    }
}
