package com.exchange.dmr.cn.agent.role;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.control.AgentControl;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Role bindings reuse versioned control records, no new schema or secret storage.
 */
public final class AgentRoleRegistry {
    public static final List<AgentRole> ROLES = List.of(AgentRole.INTERACTION, AgentRole.TASK, AgentRole.LEARNING, AgentRole.TRANSLATION, AgentRole.REVIEW);
    private final AgentControl control;

    public AgentRoleRegistry(AgentControl c) {
        control = Objects.requireNonNull(c);
    }

    public static void validateId(String id) {
        if (ROLES.stream().noneMatch(r -> r.id().equals(id))) throw new IllegalArgumentException("Unknown role ID");
    }

    public String route(AgentRole role) throws Exception {
        if (!ROLES.contains(role)) return "";
        var row = control.roleRecord(role.id());
        return Boolean.TRUE.equals(row.get("enabled")) ? String.valueOf(Json.obj(row.get("data")).getOrDefault("route", "")) : "";
    }

    public List<Map<String, Object>> list() throws Exception {
        var rows = new ArrayList<Map<String, Object>>();
        for (var role : ROLES) rows.add(control.get("role", role.id()));
        return rows;
    }
}
