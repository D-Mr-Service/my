package com.exchange.dmr.cn.agent.role;

import java.util.Map;

/**
 * AUTO delegates classification to the interaction model itself, avoiding a separate classifier call.
 */
public final class AgentRouter {
    private AgentRouter() {
    }

    public static String mode(String value) {
        if (!java.util.Set.of("AUTO", "TASK").contains(value))
            throw new IllegalArgumentException("Agent mode must be AUTO or TASK");
        return value;
    }

    public static AgentRole root(boolean chat, String mode) {
        return chat && !"TASK".equals(mode(mode)) ? AgentRole.INTERACTION : AgentRole.TASK;
    }

    public static AgentRole current(Map<String, Object> state) {
        var root = AgentRole.parse(String.valueOf(state.getOrDefault("rootRole", "LEGACY")));
        return root.isolated() && !"root".equals(state.getOrDefault("activeTask", "root")) ? AgentRole.TASK : root;
    }
}
