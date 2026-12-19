package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome;
import com.exchange.dmr.cn.agent.runtime.subtask.TaskTree;

import java.util.Map;

/**
 * Return durable child receipt to its parent; success here means worker completion, not independent proof.
 */
public final class ResultAggregator {
    private ResultAggregator() {
    }

    public static String finish(Map<String, Object> s, String status, String answer) {
        String child = String.valueOf(s.get("activeTask"));
        String raw = TaskTree.finish(s, status, answer);
        s.put("agentRole", AgentRouter.current(s).name());
        if (!ContextIsolation.isolated(s)) return raw;
        var receipt = Json.obj(Json.parse(raw));
        receipt.put("role", "TASK");
        receipt.put("code", status.equals("COMPLETE") ? "CHILD_COMPLETED" : "CHILD_BLOCKED");
        s.put("lastOutcome", ExecutionOutcome.of("TASK", child, status.equals("COMPLETE") ? "RETURNED" : "FAILURE", String.valueOf(receipt.get("code")), "Worker returned its outcome; inspect the evidence before claiming business success."));
        return Json.write(receipt);
    }
}
