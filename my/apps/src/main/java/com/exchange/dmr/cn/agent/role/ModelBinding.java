package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits;

/**
 * A selected worker route is checkpointed before send and never silently replaced on resume.
 */
public record ModelBinding(Model model, int window, int output) {
    public static ModelBinding root(Model model, Limits l) {
        return new ModelBinding(model, l.contextWindow(), l.maxOutput());
    }

    public static ModelBinding resolve(ModelRouteRegistry routes, String configured, String saved, Model root, Limits limits) throws Model.Unavailable {
        if (saved != null && saved.equals(root.identity()) || saved == null && (configured == null || configured.isBlank()))
            return root(root, limits);
        if (routes == null) throw new Model.Unavailable("Role model registry unavailable");
        var selected = routes.all().stream().filter(r -> r.capabilities().contains("text") && (saved != null ? r.pinned().identity().equals(saved) : r.id().equals(configured))).findFirst().orElseThrow(() -> new Model.Unavailable("Bound role route unavailable; no request sent"));
        int window = Math.min(limits.contextWindow(), selected.contextWindow()), output = Math.min(limits.maxOutput(), selected.maxOutput());
        output = Math.min(output, window - 1025);
        return new ModelBinding(selected.pinned(), window, output);
    }
}
