package com.exchange.dmr.cn.agent.tool.api;

import java.util.Map;

public interface Tool {
    enum Effect {READ_ONLY, WRITE, UNKNOWN}

    default Effect effect() {
        return Effect.UNKNOWN;
    }

    String id();

    String description();

    /**
     * Exact argument names, all required string values.
     */
    Map<String, String> arguments();

    /**
     * Optional typed contract; null preserves the legacy exact string contract.
     */
    default ToolContract contract() {
        return null;
    }

    /**
     * Pure local validation only: no I/O or mutations. Called before durable execution intent.
     */
    default void validateInput(Map<String, String> arguments) {
    }

    /**
     * Only adapter-certified atomic compare-and-set operations may opt into automatic compensation.
     * The inverse is derived from actual forward arguments, not a free-form model command.
     */
    default boolean reversible() {
        return false;
    }

    /**
     * Optional trusted postcondition contract; never generated from model text or connector output.
     */
    default java.util.Optional<com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.Plan> readback(Map<String, Object> arguments) {
        return java.util.Optional.empty();
    }

    default Map<String, Object> inverse(Map<String, Object> arguments) {
        throw new UnsupportedOperationException("No safe inverse");
    }

    String execute(Map<String, String> arguments) throws Exception;
}
