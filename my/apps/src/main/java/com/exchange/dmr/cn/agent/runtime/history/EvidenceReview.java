package com.exchange.dmr.cn.agent.runtime.history;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Independent deterministic audit of recorded evidence, not a semantic verdict or invented PASS count.
 */
public final class EvidenceReview {
    private EvidenceReview() {
    }

    public static Map<String, Object> summarize(Map<String, Object> state) {
        long returned = 0, failed = 0, unknown = 0, unclassified = 0, proposals = 0, children = 0, blockedChildren = 0;
        var ids = new HashSet<Long>();
        boolean valid = true;
        long workflowNodes = 0, workflowReturned = 0, workflowUnresolved = 0;
        for (Object value : HistoryIndex.list(state, "results")) {
            var row = Json.obj(value);
            if (!(row.get("id") instanceof Number n) || n.longValue() < 1 || !ids.add(n.longValue())) valid = false;
            if (row.get("workflow") instanceof List<?> nodes) for (Object node : nodes) {
                workflowNodes++;
                if ("RETURNED".equals(Json.obj(node).get("status"))) workflowReturned++;
                else workflowUnresolved++;
            }
            if (row.get("parallel") instanceof List<?> branches) for (Object branch : branches) {
                children++;
                if (!"COMPLETE".equals(Json.obj(branch).get("status"))) blockedChildren++;
            }
            if (!"CALL_TOOL".equals(row.get("kind"))) continue;
            switch (String.valueOf(row.get("status"))) {
                case "RETURNED" -> returned++;
                case "FAILURE" -> failed++;
                case "UNKNOWN" -> unknown++;
                default -> unclassified++;
            }
        }
        for (Object value : HistoryIndex.list(state, "responses")) {
            var row = Json.obj(value);
            if (Boolean.TRUE.equals(row.get("accepted"))) proposals++;
        }
        for (Object value : HistoryIndex.list(state, "tasks")) {
            var row = Json.obj(value);
            children++;
            if (!"COMPLETE".equals(row.get("status"))) blockedChildren++;
        }
        String terminal = String.valueOf(state.getOrDefault("phase", "UNKNOWN"));
        String stop = String.valueOf(state.getOrDefault("stopCode", ""));
        boolean uncertain = unknown > 0 || stop.startsWith("UNKNOWN") || Set.of("MODEL_PENDING", "TOOL_PENDING", "RESULT_ARCHIVING", "RESPONSE_REJECTED").contains(terminal);
        var summary = Json.map("version", 1, "state", !valid ? "INCONSISTENT" : uncertain ? "UNKNOWN_REQUIRES_RECONCILIATION" : failed > 0 || blockedChildren > 0 || unclassified > 0 || workflowUnresolved > 0 ? "HAS_UNRESOLVED_EVIDENCE" : "RECORDED_ONLY", "terminal", terminal, "acceptedProposals", proposals, "toolReturned", returned, "toolFailed", failed, "toolUnknown", unknown, "toolUnclassified", unclassified, "workflowNodes", workflowNodes, "workflowReturned", workflowReturned, "workflowUnresolved", workflowUnresolved, "children", children, "childrenNotComplete", blockedChildren, "uniqueResultIds", valid, "businessVerification", "NOT_ESTABLISHED_BY_RECEIPTS", "coverage", "NOT_ESTABLISHED", "repairEpisodes", com.exchange.dmr.cn.agent.runtime.repair.RepairEvidence.episodes(state));
        if (state.get("preCompletionReview") instanceof Map<?, ?> review) summary.put("preCompletionReview", review);
        if (state.get("verifiedWorkflowEpisodes") instanceof List<?> episodes && !episodes.isEmpty())
            summary.put("verifiedWorkflowEpisodes", episodes);
        if (state.get("buildEvidence") instanceof Map<?, ?> builds) summary.put("buildEvidence", builds);
        if (state.get("reconciliation") instanceof Map<?, ?> rec) summary.put("reconciliation", rec);
        if (state.get("continuationPlan") instanceof Map<?, ?> plan) summary.put("continuationPlan", plan);
        if (state.get("summaryStatus") instanceof String status) summary.put("summaryStatus", status);
        if (Boolean.TRUE.equals(state.get("managedProgress"))) {
            summary.put("recentExecutionProgress", ExecutionProgress.view(state));
            if (com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.exists(state))
                summary.put("objectivePlan", com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.view(state));
            summary.put("replanHistory", HistoryIndex.list(state, "replanHistory"));
            summary.put("noProgressReplans", state.getOrDefault("noProgressReplans", 0L));
        }
        return summary;
    }
}
