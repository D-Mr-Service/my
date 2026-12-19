package com.exchange.dmr.cn.agent.runtime.observation;

/**
 * Integration hook invoked only after a durable checkpoint. No control authority.
 */
public interface RuntimeObserver {
    default java.util.Map<String, Object> configuration(String goal) throws Exception {
        return java.util.Map.of();
    }

    default com.exchange.dmr.cn.agent.role.AgentRole rootRole() {
        return com.exchange.dmr.cn.agent.role.AgentRole.LEGACY;
    }

    default java.util.Map<String, Object> configuration(com.exchange.dmr.cn.agent.role.AgentRole role, String goal) throws Exception {
        return configuration(goal);
    }

    default java.util.List<java.util.Map<String, Object>> recall(com.exchange.dmr.cn.agent.role.AgentRole role, String goal) throws Exception {
        return recall(goal);
    }

    default com.exchange.dmr.cn.agent.role.ModelBinding binding(com.exchange.dmr.cn.agent.role.AgentRole role, String saved, com.exchange.dmr.cn.agent.api.Model root, com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits limits) throws Exception {
        return com.exchange.dmr.cn.agent.role.ModelBinding.root(root, limits);
    }

    /**
     * Managed model-visible data projection; legacy isolated fixture callers keep existing behavior.
     */
    default com.exchange.dmr.cn.agent.security.data.AiDataGuard.Policy dataPolicy() throws Exception {
        return null;
    }

    default void timing(String stage, long nanos) {
    }

    default void activeRole(com.exchange.dmr.cn.agent.role.AgentRole role) {
    }

    default com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow.Permit workflowPermit() {
        return null;
    }

    default com.exchange.dmr.cn.agent.role.ModelBinding reviewBinding(com.exchange.dmr.cn.agent.api.Model root, com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits limits) throws Exception {
        return null;
    }

    default boolean parallelEnabled() {
        return false;
    }

    default String parallelJournal(String key) {
        return key;
    }

    default com.exchange.dmr.cn.agent.runtime.AgentRuntime.Result parallelBranch(com.exchange.dmr.cn.agent.runtime.subtask.ParallelTasks.Branch branch, String journal, com.exchange.dmr.cn.agent.api.Model root, com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits limits, com.exchange.dmr.cn.agent.registry.CapabilityRegistry registry, java.util.function.BooleanSupplier cancelled) throws Exception {
        throw new UnsupportedOperationException("Parallel branch runner unavailable");
    }

    default boolean progressMemory() {
        return false;
    }

    /**
     * Fixed reference metadata, enabled for managed execution and its branches.
     */
    default boolean builtinKnowledge() {
        return false;
    }

    /**
     * Configured trusted embedding route; null selects local lexical vectors only.
     */
    default com.exchange.dmr.cn.agent.role.ModelBinding historyEmbedding() {
        return null;
    }

    default com.exchange.dmr.cn.agent.role.ModelBinding recoveryBinding(String previous, int minimumWindow, boolean larger, com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits limits) throws Exception {
        return null;
    }

    default boolean repairActions() {
        return false;
    }

    default String locale() throws Exception {
        return "en";
    }

    default java.util.List<java.util.Map<String, Object>> recall(String goal) throws Exception {
        return java.util.List.of();
    }

    default void verifiedObservation(String tool, java.util.Map<String, Object> args, String safeResult, long resultId) throws Exception {
    }

    default void capture(String source, String name, String ref, String locale, String content) throws Exception {
    }

    RuntimeObserver NONE = new RuntimeObserver() {
    };
}
