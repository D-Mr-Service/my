package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits;
import com.exchange.dmr.cn.agent.runtime.subtask.TaskTree;

import java.util.Map;

/**
 * Existing durable depth-first subtask scheduler shares the root deadline and ledger.
 */
public final class TaskOrchestrator {
    private TaskOrchestrator() {
    }

    public static long[] boundedBudget(Map<String, Object> s, Limits l, long proposedCalls, long proposedTokens) {
        long calls = TaskTree.callCeiling(s, l) - com.exchange.dmr.cn.agent.api.Json.num(s, "calls"), tokens = TaskTree.tokenCeiling(s, l) - com.exchange.dmr.cn.agent.api.Json.num(s, "tokens");
        long keepCalls = Math.min(2, Math.max(1, calls / 3)), keepTokens = Math.min(Math.max(1, tokens / 3), Math.max(2048, l.contextWindow()));
        long c = Math.min(proposedCalls, calls - keepCalls), t = Math.min(proposedTokens, tokens - keepTokens);
        if (c < 1 || t < 1) throw new IllegalArgumentException("No budget for child and parent continuation");
        return new long[]{c, t};
    }

    public static String delegate(Map<String, Object> s, Limits l, String goal, String calls, String tokens) {
        String id = TaskTree.create(s, l, goal, calls, tokens);
        s.put("agentRole", AgentRouter.current(s).name());
        if (ContextIsolation.isolated(s))
            s.put("delegation", com.exchange.dmr.cn.agent.api.Json.map("id", id, "goal", goal, "role", "TASK", "callBudget", Long.parseLong(calls), "tokenBudget", Long.parseLong(tokens)));
        return id;
    }
}
