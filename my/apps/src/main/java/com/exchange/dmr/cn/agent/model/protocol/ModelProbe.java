package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.role.AgentRole;
import com.exchange.dmr.cn.agent.role.PromptResolver;
import com.exchange.dmr.cn.agent.runtime.action.AgentAction;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * One explicit, metered, side-effect-free provider probe. Never executes a model action.
 */
public final class ModelProbe {
    private ModelProbe() {
    }

    public static Map<String, Object> run(Model metered, String mode, int output) {
        if (!Set.of("text", "action", "history", "long").contains(mode) || output < 128 || output > 512)
            throw new IllegalArgumentException("Probe mode/output");
        String challenge = mode.equals("long") ? "1234567890".repeat(48) : mode.equals("history") ? UUID.randomUUID().toString() : "AGENT_PROBE_OK";
        boolean action = mode.equals("action");
        long start = System.nanoTime();
        var req = new Model.Request(action ? PromptResolver.system(AgentRole.TASK) : "Return the exact requested marker, no tools.", action ? Json.write(Json.map("goal", "Complete immediately with answer exactly " + challenge + ". No actual tool use is necessary.", "task", "model-probe")) : mode.equals("history") ? Json.write(Json.map("user", "Repeat only the marker from the previous reply.", "history", List.of(Json.map("user", "What is the marker?", "assistant", challenge)))) : "Return exactly " + challenge, output);
        try {
            Model.Reply r = metered.call(req);
            if (r == null) return Json.map("state", "UNKNOWN", "mode", mode, "ms", AgentTrace.ms(start));
            boolean valid = false;
            if ("stop".equals(r.finishReason()) && r.inputTokens() >= 0 && r.outputTokens() >= 0) try {
                if (!action) valid = challenge.equals(r.content().strip());
                else {
                    var a = AgentAction.parse(r.content());
                    valid = a.kind().equals("COMPLETE") && challenge.equals(a.args().get("answer"));
                }
            } catch (RuntimeException ignored) {
            }
            return Json.map("state", valid ? "PASS" : "FAIL", "mode", mode, "ms", AgentTrace.ms(start), "inputTokens", r.inputTokens(), "outputTokens", r.outputTokens(), "estimated", r.estimated(), "finish", r.finishReason(), "toolsExecuted", 0L);
        } catch (Model.NotSent e) {
            return Json.map("state", "NOT_SENT", "mode", mode, "ms", AgentTrace.ms(start), "exception", AgentTrace.error(e));
        } catch (com.exchange.dmr.cn.agent.connector.transport.HttpTransport.StatusException e) {
            return Json.map("state", "PROVIDER_REJECTED", "mode", mode, "ms", AgentTrace.ms(start), "httpStatus", e.status, "category", e.category());
        } catch (Exception e) {
            return Json.map("state", "UNKNOWN", "mode", mode, "ms", AgentTrace.ms(start), "exception", AgentTrace.error(e));
        }
    }
}
