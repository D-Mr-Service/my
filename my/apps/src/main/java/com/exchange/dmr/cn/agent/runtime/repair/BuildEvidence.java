package com.exchange.dmr.cn.agent.runtime.repair;

import com.exchange.dmr.cn.agent.api.Json;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Record actual build/test exits, not model claims; edits invalidate earlier successful exits.
 */
public final class BuildEvidence {
    private BuildEvidence() {
    }

    public static void observe(Map<String, Object> s, String tool, Map<String, Object> args, String raw, long ref) {
        var evidence = s.get("buildEvidence") instanceof Map<?, ?> m ? new LinkedHashMap<>(Json.obj(m)) : new LinkedHashMap<String, Object>();
        if (Set.of("project.replace", "project.apply_repair", "project.undo_repair", "project.create", "project.move", "project.delete", "project.git_restore").contains(tool)) {
            evidence.replaceAll((k, v) -> {
                var row = new LinkedHashMap<>(Json.obj(v));
                if ("EXIT_ZERO".equals(row.get("status"))) row.put("status", "STALE_AFTER_EDIT");
                return row;
            });
            s.put("buildEvidence", evidence);
            return;
        }
        if (!Set.of("project.compile_java", "project.maven").contains(tool)) return;
        try {
            var report = Json.obj(Json.parse(raw));
            String status = Json.str(report, "status");
            if (!Set.of("EXIT_ZERO", "EXIT_NONZERO", "TIMED_OUT").contains(status) || !(report.get("exitCode") instanceof Number n) || status.equals("EXIT_ZERO") != (n.intValue() == 0))
                return;
            String key = tool.equals("project.maven") ? "maven:" + Json.str(args, "goal") : "java";
            if (!Set.of("maven:compile", "maven:test", "maven:verify", "java").contains(key)) return;
            evidence.put(key, Json.map("status", status, "resultRef", ref, "exitCode", n.intValue()));
            s.put("buildEvidence", evidence);
        } catch (RuntimeException invalid) {/* no evidence, no success */}
    }

    public static boolean unresolved(Map<String, Object> s, String goal) {
        String g = goal.toLowerCase(Locale.ROOT);
        boolean repair = (g.contains("修复") || g.contains("通过") || g.contains("fix") || g.contains("repair") || g.contains("make") && g.contains("pass")) && (g.contains("编译") || g.contains("测试") || g.contains("build") || g.contains("compile") || g.contains("test"));
        if (!repair || !(s.get("buildEvidence") instanceof Map<?, ?> m)) return false;
        return m.values().stream().anyMatch(v -> Set.of("EXIT_NONZERO", "TIMED_OUT", "STALE_AFTER_EDIT").contains(Json.obj(v).get("status")));
    }
}
