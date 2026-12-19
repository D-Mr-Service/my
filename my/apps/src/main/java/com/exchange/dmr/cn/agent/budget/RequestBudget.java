package com.exchange.dmr.cn.agent.budget;

import com.exchange.dmr.cn.agent.api.Json;

import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Conservative byte-based admission for supported text adapters; not a provider tokenizer.
 */
public final class RequestBudget {
    private RequestBudget() {
    }

    public static long reserve(com.exchange.dmr.cn.agent.api.Model model, String system, String context, int output) {
        var request = new com.exchange.dmr.cn.agent.api.Model.Request(system, context, output);
        long n = model.inputUpperBound(request);
        if (n < 0) return reserve(system, context, output);
        return Math.addExact(Math.addExact(n, 512L), output);
    }

    public static long reserve(String system, String context, int output) {
        return (long) Json.write(List.of(system, context)).getBytes(StandardCharsets.UTF_8).length + 512 + output;
    }
}
