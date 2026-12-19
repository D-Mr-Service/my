package com.exchange.dmr.cn.agent.extension;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.util.*;

/**
 * Append-only descriptions, separate from user notes. Code is never loaded from the database.
 */
public final class ProjectBook {
    private static final ManagedRecords.Kind K = ManagedRecords.Kind.CONTROL;

    public static void publish(ManagedRecords store, ProjectExtensions value) throws Exception {
        store.locked(K, s -> {
            var index = new TreeMap<String, Object>();
            for (var row : value.projects()) {
                String id = Json.str(row, "id"), hash = String.valueOf(row.getOrDefault("revision", "ISOLATED"));
                index.put(id, hash);
                if (!hash.equals("ISOLATED") && s.get("project-book:" + id + ":" + hash) == null) {
                    var doc = new LinkedHashMap<>(row);
                    doc.put("capturedAt", System.currentTimeMillis());
                    s.put("project-book:" + id + ":" + hash, doc);
                    for (var sk : (List<?>) row.get("skills"))
                        s.put("project-skill:" + hash + ":" + sk, Json.map("body", value.skills().get(sk), "revision", hash));
                }
            }
            var old = s.get("project-index");
            if (old == null || !index.equals(old.get("projects"))) {
                var change = Json.map("projects", index, "previous", old == null ? Map.of() : old.get("projects"), "at", System.currentTimeMillis());
                s.put("project-index", change);
                s.put("project-log:" + UUID.randomUUID(), change);
            }
            return null;
        });
    }

    public static Map<String, Object> history(ManagedRecords records, String id, int offset) throws Exception {
        if (!id.matches("[a-z][a-z0-9-]{0,30}")) throw new IllegalArgumentException("Project ID");
        return records.locked(K, s -> {
            var versions = s.prefix("project-book:" + id + ":", "", offset, 10);
            var active = s.get("project-index");
            var hashes = active == null ? Map.of() : Json.obj(active.get("projects"));
            return Json.map("current", hashes.get(id), "versions", versions.stream().map(row -> Json.map("id", id, "version", row.get("version"), "revision", row.get("revision"), "capturedAt", row.get("capturedAt"), "active", Objects.equals(hashes.get(id), row.get("revision")))).toList(), "next", offset + versions.size(), "more", versions.size() == 10);
        });
    }

    public static Map<String, Object> page(ProjectExtensions x, String id, int offset) {
        if (offset < 0) throw new IllegalArgumentException("offset");
        Object data = id.isBlank() ? x.context("") : x.projects().stream().filter(r -> id.equals(r.get("id"))).findFirst().orElseThrow();
        String t = Json.write(data);
        int end = Math.min(t.length(), Math.addExact(offset, 3500));
        if (end < t.length() && end > 0 && Character.isHighSurrogate(t.charAt(end - 1))) end--;
        return Json.map("source", "ProjectExtension", "revision", x.stamp(), "text", t.substring(offset, end), "next", end, "more", end < t.length());
    }

    public static Map<String, Object> schema(ManagedSchema db, int offset) throws Exception {
        if (offset < 0) throw new IllegalArgumentException("offset");
        return db.read(c -> {
            var rows = new ArrayList<Object>();
            String sql = """
                     SELECT n.nspname,t.relname,a.attname,format_type(a.atttypid,a.atttypmod),
                      obj_description(t.oid,'pg_class'),col_description(t.oid,a.attnum),
                      (SELECT jsonb_agg(jsonb_build_object('name',k.conname,'type',k.contype,'definition',pg_get_constraintdef(k.oid)))
                       FROM pg_constraint k WHERE k.conrelid=t.oid AND a.attnum=ANY(k.conkey)),
                      count(*) OVER ()
                     FROM pg_attribute a JOIN pg_class t ON a.attrelid=t.oid JOIN pg_namespace n ON t.relnamespace=n.oid
                     WHERE t.relkind IN ('r','p','v','m') AND NOT a.attisdropped AND a.attnum>0
                      AND n.nspname NOT LIKE 'pg_%' AND n.nspname <> 'information_schema'
                      AND has_column_privilege(t.oid,a.attnum,'SELECT')
                     ORDER BY n.nspname,t.relname,a.attnum LIMIT 50 OFFSET ?
                    """;
            long total = 0;
            try (var q = c.prepareStatement(sql)) {
                q.setInt(1, offset);
                q.setQueryTimeout(10);
                try (var r = q.executeQuery()) {
                    while (r.next()) {
                        total = r.getLong(8);
                        rows.add(Json.map("schema", r.getString(1), "table", r.getString(2), "field", r.getString(3), "type", r.getString(4), "tableComment", r.getString(5), "comment", r.getString(6), "physicalConstraints", r.getString(7) == null ? List.of() : Json.parse(r.getString(7))));
                    }
                }
            }
            return Json.map("source", "PostgreSQL 当前连接可见字段", "at", System.currentTimeMillis(), "totalColumns", total, "columns", rows, "next", offset + rows.size(), "more", offset + rows.size() < total);
        });
    }

    public static Map<String, Object> resources() {
        Runtime r = Runtime.getRuntime();
        var f = new java.io.File(".");
        long free = f.getUsableSpace();
        return Json.map("version", "36", "heapMax", r.maxMemory(), "heapUsed", r.totalMemory() - r.freeMemory(), "threads", java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount(), "diskFreeBytes", free, "diskWarning", free < 1073741824L);
    }
}
