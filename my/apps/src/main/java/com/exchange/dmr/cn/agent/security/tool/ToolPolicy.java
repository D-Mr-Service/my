package com.exchange.dmr.cn.agent.security.tool;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;

/**
 * Durable invocation audit. Managed single-owner runtime uses the audit-only constructor. Legacy standalone callers can retain a read-only gate.
 */
public final class ToolPolicy {
    private static final Set<String> READ = Set.of("db.tables", "db.describe", "db.get", "db.list", "redis.get", "redis.exists", "redis.ttl", "es.search", "es.get", "knowledge.search", "knowledge.search_page", "knowledge.read", "learning.search", "learning.read", "connector.endpoints", "workspace.read", "workspace.list", "file.read", "file.list", "files.read", "files.list");
    private final ManagedRecords records;
    private final boolean writes;
    private final String task;

    public ToolPolicy(ManagedRecords records, String task) {
        this(records, false, task);
    }

    public ToolPolicy(ManagedRecords records, boolean writes, String task) {
        this.records = records;
        this.writes = writes;
        this.task = task;
    }

    public static boolean readOnly(Tool tool) {
        return tool.effect() == Tool.Effect.READ_ONLY || READ.contains(tool.id());
    }

    public void check(Tool tool) throws Exception {
        if (!writes && !READ.contains(tool.id()) && tool.effect() != Tool.Effect.READ_ONLY)
            throw new SecurityException("Tool requires explicit write authorization");
    }

    public String before(Tool tool, Map<String, String> args) throws Exception {
        return before(tool, args, false);
    }

    public String before(Tool tool, Map<String, String> args, boolean protectedData) throws Exception {
        check(tool);
        String id = UUID.randomUUID().toString();
        records.put(ManagedRecords.Kind.AUDIT, id, Json.map("id", id, "task", task, "tool", tool.id(), "argsHash", protectedData ? "PROTECTED" : TranslationService.digest(Json.write(new TreeMap<>(args))), "state", "PENDING", "at", System.currentTimeMillis()));
        return id;
    }

    public void after(String id, String state, String result) throws Exception {
        after(id, state, result, null);
    }

    public void after(String id, String state, String result, Map<String, Object> failure) throws Exception {
        records.locked(ManagedRecords.Kind.AUDIT, s -> {
            var m = s.get(id);
            if (m == null || !"PENDING".equals(m.get("state"))) throw new IllegalStateException("Audit intent missing");
            m.put("state", state);
            m.put("resultHash", "PROTECTED".equals(m.get("argsHash")) ? "PROTECTED" : TranslationService.digest(result));
            m.put("finishedAt", System.currentTimeMillis());
            if (failure != null) m.put("failure", failure);
            s.put(id, m);
            return null;
        });
    }
}
