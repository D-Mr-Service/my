package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;
import com.exchange.dmr.cn.agent.runtime.action.AgentAction;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;
import com.exchange.dmr.cn.agent.runtime.history.ResultArchive;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Public projection of durable runtime records; never exposes raw model response or hidden reasoning.
 */
public final class ChatTrace {
    private ChatTrace() {
    }

    public static Object publicValue(Object value) {
        return safe(value);
    }

    static Object safe(Object value) {
        if (value == null) return null;
        if (value instanceof String s) return SourcePolicy.safe(s) ? s : "[protected content]";
        if (value instanceof Map<?, ?> m) {
            var result = new LinkedHashMap<String, Object>();
            for (var e : m.entrySet()) {
                String k = String.valueOf(e.getKey());
                result.put(k, SourcePolicy.safe(k) ? safe(e.getValue()) : "[protected content]");
            }
            return result;
        }
        if (value instanceof List<?> l) return l.stream().map(ChatTrace::safe).toList();
        return value;
    }

    static boolean sameSeq(Object v, int seq) {
        return v instanceof Number n && n.intValue() == seq;
    }

    public static Map<String, Object> project(int seq, Map<String, Object> p) {
        String phase = String.valueOf(p.get("phase"));
        if (phase.equals("RESULT_ARCHIVING")) return null;
        var out = Json.map("seq", seq, "at", p.get("checkpointAt"), "phase", phase, "activeTask", p.get("activeTask"), "calls", p.get("calls"), "tokens", p.get("tokens"), "reserved", p.getOrDefault("reserved", 0L), "locale", p.get("locale"), "stopCode", p.get("stopCode"));
        if (com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.exists(p)) {
            var plan = com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.view(p);
            out.put("objectiveProgress", safe(Json.map("activeObjective", p.getOrDefault("activeObjective", ""), "counts", plan.get("counts"), "verification", plan.get("verification"))));
        }
        if (p.get("workflowProgress") instanceof List<?> progress) out.put("workflowProgress", safe(progress));
        if (p.get("parallelProgress") instanceof List<?> branches) out.put("parallelProgress", safe(branches));
        if (p.get("preCompletionReview") instanceof Map<?, ?> review) out.put("preCompletionReview", safe(review));
        if (p.get("lastOutcome") instanceof Map<?, ?> outcome) out.put("outcome", safe(outcome));
        if (p.get("failureDetail") != null) out.put("failureDetail", safe(p.get("failureDetail")));

        if (p.get("agentRole") != null) out.put("agentRole", p.get("agentRole"));
        if (phase.equals("MODEL_PENDING")) {
            out.put("kind", "MODEL_REQUEST");
            out.put("model", p.getOrDefault("requestModelIdentity", p.get("modelIdentity")));
        } else if (phase.equals("RESPONSE")) {
            out.put("kind", "MODEL_RESPONSE");
            out.put("inputTokens", p.get("inputTokens"));
            out.put("outputTokens", p.get("outputTokens"));
            out.put("route", p.get("actualRoute"));
            out.put("proxy", p.get("actualProxy"));
            out.put("finishReason", p.get("finishReason"));
            try {
                var a = AgentAction.parse(Json.str(p, "response"));
                out.put("outcome", com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.of("MODEL", String.valueOf(p.getOrDefault("actualRoute", "")), "SUCCESS", "VALID_ACTION", "Provider response passed action validation; execution is a separate step."));
                out.put("action", safe(Json.map("kind", a.kind(), "name", a.name(), "summary", a.note(), "explanation", a.explanation(), "explainsResultId", p.get("lastResultId"), "args", a.kind().equals("COMPLETE") || a.kind().equals("WAIT") || a.kind().equals("BLOCKED") ? Map.of() : a.args())));
            } catch (Exception e) {
                out.put("kind", "INVALID_ACTION");
                out.put("outcome", com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.of("MODEL", "", "FAILURE", "INVALID_ACTION", "Public model content did not match the action format; no action executed."));
                var diagnostic = AgentAction.diagnostic(String.valueOf(p.getOrDefault("response", "")), e);
                out.put("diagnostic", safe(diagnostic));
            }
        } else if (phase.equals("TOOL_PENDING")) {
            out.put("kind", "ACTION_START");
            if (p.get("publicAction") instanceof Map<?, ?> a)
                out.put("action", safe(Json.map("kind", a.get("kind"), "name", a.get("name"))));
        } else if (phase.equals("READY") && sameSeq(p.get("lastResultId"), seq)) {
            out.put("kind", "ACTION_RESULT");
            out.put("actionKind", p.get("lastKind"));
            out.put("name", p.get("lastName"));
            out.put("resultId", seq);
            out.put("result", Set.of("RUN_READ_WORKFLOW", "RUN_WORKFLOW").contains(p.get("lastKind")) ? "Workflow evidence archived; use explicit owner result inspection." : safe(p.get("observation")));
            if (!out.containsKey("outcome")) {
                String raw = String.valueOf(p.get("observation"));
                boolean failure = raw.startsWith("TOOL_REJECTED_BEFORE_EXECUTION:") || raw.startsWith("ACTION_REJECTED:") || raw.startsWith("SAFE_REPAIR_REQUIRED:");
                out.put("outcome", com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.of(String.valueOf(p.get("lastKind")), String.valueOf(p.get("lastName")), failure ? "FAILURE" : "RETURNED", failure ? "LEGACY_FAILURE" : "LEGACY_RESULT", "Historical receipt; inspect result for business meaning."));
            }
            out.put("paged", p.containsKey("archive"));
            if (p.get("archive") instanceof Map<?, ?> a) out.put("totalChars", a.get("chars"));
        } else {
            out.put("kind", phase);
            if (phase.equals("READY") && p.get("delegation") instanceof Map<?, ?> d) {
                out.put("kind", "TASK_DELEGATED");
                out.put("delegation", safe(d));
                out.put("message", safe(d.get("goal")));
            }
            if (phase.equals("READY") && p.get("actionError") != null) {
                out.put("kind", "ACTION_REPAIR");
                out.put("diagnostic", safe(p.get("actionError")));
            }
            if (phase.equals("COMPLETE") && Boolean.TRUE.equals(p.get("plainFinal")))
                out.put("formatRecovery", "PLAIN_FINAL_NO_TOOL");
            if (phase.equals("RESPONSE_REJECTED"))
                out.put("diagnostic", Json.map("finishReason", p.get("finishReason"), "inputTokens", p.get("inputTokens"), "outputTokens", p.get("outputTokens")));
            if (p.get("publicAction") instanceof Map<?, ?> a) {
                out.put("action", safe(Json.map("kind", a.get("kind"), "name", a.get("name"), "summary", a.get("summary"))));
            }
            if (phase.equals("BLOCKED") || phase.equals("WAITING") || phase.equals("CANCELLED"))
                out.put("message", safe(p.get("answer")));
            if (phase.equals("BLOCKED") && !out.containsKey("outcome")) {
                String code = String.valueOf(p.getOrDefault("stopCode", "BLOCKED"));
                out.put("outcome", com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.of("TASK", "", code.startsWith("UNKNOWN") ? "UNKNOWN" : "FAILURE", code, "Historical task stopped; inspect details."));
            }
        }
        return out;
    }

    public static String result(CheckpointJournal j, int seq, int offset, int limit) throws Exception {
        var r = j.record(seq);
        if (!"READY".equals(r.get("phase")) || !sameSeq(r.get("lastResultId"), seq))
            throw new IllegalArgumentException("Not a tool result");
        // For long output, scan full stored result before releasing any page to avoid split secret markers.
        if (r.get("archive") instanceof Map<?, ?> a) {
            int total = ((Number) a.get("chars")).intValue();
            if (total > 2_000_000)
                return Json.write(Json.map("resultId", seq, "offset", offset, "nextOffset", total, "totalChars", total, "text", "[large protected result; use existing trusted tool to inspect]"));
            var all = new StringBuilder();
            for (int pos = 0; pos < total; ) {
                var page = Json.obj(Json.parse(ResultArchive.read(j, "" + seq, "" + pos, "2000")));
                if (!(page.get("text") instanceof String t))
                    return Json.write(Json.map("resultId", seq, "offset", offset, "nextOffset", total, "totalChars", total, "text", "[non-text or protected result]"));
                all.append(t);
                pos = ((Number) page.get("nextOffset")).intValue();
            }
            if (!SourcePolicy.safe(all.toString()))
                return Json.write(Json.map("resultId", seq, "offset", offset, "nextOffset", total, "totalChars", total, "text", "[protected content]"));
        } else if (!SourcePolicy.safe(String.valueOf(r.get("observation"))))
            return Json.write(Json.map("resultId", seq, "offset", offset, "nextOffset", offset, "totalChars", offset, "text", "[protected content]"));
        return ResultArchive.read(j, "" + seq, "" + offset, "" + limit);
    }
}
