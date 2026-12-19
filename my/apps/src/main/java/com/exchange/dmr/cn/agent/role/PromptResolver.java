package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.mainagent.MainAgent;

import java.util.Map;

public final class PromptResolver {
    private PromptResolver() {
    }

    private static final Map<AgentRole, String> CORE = build(0), FULL = build(1), COMPLETE = build(2);

    private static Map<AgentRole, String> build(int tier) {
        var prompts = new java.util.EnumMap<AgentRole, String>(AgentRole.class);
        for (AgentRole role : AgentRole.values()) {
            String base = switch (role) {
                case INTERACTION -> MainAgent.SYSTEM + "\n" + InteractionAgent.SYSTEM;
                case TASK -> MainAgent.SYSTEM + "\n" + TaskAgent.SYSTEM;
                default -> MainAgent.SYSTEM;
            };
            prompts.put(role, base + (tier >= 1 ? "\n" + SystemKnowledge.DETAILS : "") + (tier >= 2 ? "\n" + SystemKnowledge.STORAGE_TYPES : ""));
        }
        return Map.copyOf(prompts);
    }

    /**
     * Eagerly construct the immutable prompts during managed service startup.
     */
    public static void initialize() {
        if (CORE.size() != AgentRole.values().length || FULL.size() != CORE.size() || COMPLETE.size() != CORE.size())
            throw new IllegalStateException("Built-in agent reference unavailable");
    }

    public static String system(AgentRole role) {
        return CORE.get(role);
    }

    public static String system(AgentRole role, long available) {
        return available >= 65536 ? COMPLETE.get(role) : available >= 16384 ? FULL.get(role) : CORE.get(role);
    }

    /**
     * Only trusted, locally constructed execution prompts use the action JSON protocol.
     */
    public static boolean isActionSystem(String value) {
        if (value == null) return false;
        return CORE.containsValue(value) || FULL.containsValue(value) || COMPLETE.containsValue(value);
    }

    public static boolean applies(AgentRole role, String chat, Map<String, Object> prompt) {
        String scope = String.valueOf(prompt.get("scope"));
        return scope.equals("global") || role == AgentRole.TASK && scope.equals("task") || !chat.isBlank() && chat.equals(scope);
    }
}
