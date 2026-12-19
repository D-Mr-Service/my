package com.exchange.dmr.cn.agent.role;

import java.util.Map;
import java.util.Set;

/**
 * Single-owner memory shared across roles; relevance is evaluated by caller.
 */
public final class MemoryResolver {
    private MemoryResolver() {
    }

    public static boolean allowed(AgentRole role, Map<String, Object> data) {
        return true;
    }

    public static boolean technicalLearning(Map<String, Object> row) {
        return "VERIFIED".equals(row.get("state")) && !"USER".equals(row.get("source")) && Set.of("BUSINESS_FACT", "TECHNICAL_REFERENCE", "PROCEDURE", "ERROR", "RECOVERY", "TOOL_OUTPUT", "TASK_OUTCOME").contains(String.valueOf(row.get("category")));
    }
}
