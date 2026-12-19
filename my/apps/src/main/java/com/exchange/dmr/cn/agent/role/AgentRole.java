package com.exchange.dmr.cn.agent.role;

/**
 * Execution roles are trusted Java metadata, never inferred from a model response.
 */
public enum AgentRole {
    LEGACY, INTERACTION, TASK, LEARNING, TRANSLATION, REVIEW;

    public boolean isolated() {
        return this == INTERACTION || this == TASK;
    }

    public String id() {
        return name().toLowerCase(java.util.Locale.ROOT);
    }

    public static AgentRole parse(String id) {
        return valueOf(id.toUpperCase(java.util.Locale.ROOT));
    }
}
