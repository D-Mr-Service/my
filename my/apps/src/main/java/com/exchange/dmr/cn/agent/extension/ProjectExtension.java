package com.exchange.dmr.cn.agent.extension;

import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * A trusted project module registered by Spring Bean or ServiceLoader. A task entry is a Tool with its exact contract.
 */
public interface ProjectExtension {
    String id();

    default String title() {
        return id();
    }

    default String version() {
        return "legacy";
    }

    default String purpose() {
        return "";
    }

    default List<String> aliases() {
        return List.of();
    }

    /**
     * First skill per tool is primary. Names use complete project namespaces.
     */
    default Map<String, List<String>> bindings() {
        return Map.of();
    }

    /**
     * Public descriptions only. Use data-source references, never passwords.
     */
    default Map<String, Object> knowledge() {
        return Map.of();
    }

    /**
     * Per-skill ordered steps with argument sources, conditions and failure instructions.
     */
    default Map<String, List<Map<String, Object>>> flows() {
        return Map.of();
    }

    /**
     * Per-write stable identity, deduplication and verification method.
     */
    default Map<String, Map<String, String>> writes() {
        return Map.of();
    }

    default Map<String, Check> checks() {
        return Map.of();
    }

    interface Check {
        /**
         * Repeat these dependent tests after a known failure here. Never retry an ambiguous effect.
         */
        default List<String> affected() {
            return List.of();
        }

        boolean verify(String resource) throws Exception;

        default void cleanup(String resource) throws Exception {
        }
    }

    default Collection<Tool> tools() {
        return List.of();
    }

    default Map<String, String> skills() {
        return Map.of();
    }
}
