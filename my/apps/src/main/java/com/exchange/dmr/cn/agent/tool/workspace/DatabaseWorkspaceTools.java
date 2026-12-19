package com.exchange.dmr.cn.agent.tool.workspace;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Logical task files are stored in PostgreSQL, not arbitrary host directories.
 */
public final class DatabaseWorkspaceTools {
    private final ManagedSchema schema;
    private final String tenant, task;

    public DatabaseWorkspaceTools(ManagedSchema schema, String tenant, String task) {
        this.schema = schema;
        this.tenant = tenant;
        this.task = task;
    }

    public Collection<Tool> tools() {
        return List.of(
                Tools.of("file.list", "List logical task workspace files", Map.of("path", "relative directory, . for root"), a -> schema.transaction(c -> {
                    String p = a.get("path").equals(".") ? "" : path(a.get("path")) + "/";
                    var rows = new ArrayList<String>();
                    try (var s = c.prepareStatement("SELECT path FROM agent_runtime.workspace WHERE tenant_id=? AND task_id=? AND left(path,length(?))=? ORDER BY path LIMIT 100")) {
                        s.setString(1, tenant);
                        s.setString(2, task);
                        s.setString(3, p);
                        s.setString(4, p);
                        try (var r = s.executeQuery()) {
                            while (r.next()) rows.add(r.getString(1));
                        }
                    }
                    return Json.write(rows);
                })),
                Tools.of("file.read", "Read a logical task file", Map.of("path", "relative file"), a -> schema.transaction(c -> {
                    try (var s = c.prepareStatement("SELECT body FROM agent_runtime.workspace WHERE tenant_id=? AND task_id=? AND path=?")) {
                        s.setString(1, tenant);
                        s.setString(2, task);
                        s.setString(3, path(a.get("path")));
                        try (var r = s.executeQuery()) {
                            if (!r.next()) throw new IllegalArgumentException("File not found");
                            return r.getString(1);
                        }
                    }
                })),
                Tools.of("file.create", "Create logical UTF-8 file without overwriting", Map.of("path", "relative file", "content", "content"), Tool.Effect.WRITE, a -> write(a, false)),
                Tools.of("file.update", "Update existing logical file", Map.of("path", "relative file", "content", "content"), Tool.Effect.WRITE, a -> write(a, true)),
                Tools.of("file.stat", "Return logical file revision digest and size, without file contents", Map.of("path", "relative file"), Tool.Effect.READ_ONLY, a -> schema.read(c -> stat(path(a.get("path")), read(c, path(a.get("path")), false)))),
                Tools.of("file.replace", "Replace exactly one literal block in a logical code file using its current SHA-256 from file.stat; atomic compare-and-edit", Map.of("path", "relative file", "expectedSha256", "current SHA-256", "oldText", "exact unique text", "newText", "replacement"), Tool.Effect.WRITE, this::replace),
                Tools.of("file.search", "Find logical file paths containing literal text; returns paths only, not potentially sensitive snippets", Map.of("query", "nonempty literal text", "offset", "zero-based offset", "limit", "1..100"), Tool.Effect.READ_ONLY, this::search),
                Tools.of("file.delete", "Delete a logical workspace file only if its revision matches file.stat", Map.of("path", "relative file", "expectedSha256", "current SHA-256"), Tool.Effect.WRITE, this::delete),
                Tools.of("file.move", "Rename a logical workspace file without overwriting another file, using its revision", Map.of("path", "relative source", "to", "relative destination", "expectedSha256", "current SHA-256"), Tool.Effect.WRITE, this::move));
    }

    private static final int MAX_BYTES = 65536;

    private static com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect noEffect(String code) {
        return new com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect(code);
    }

    public static String digest(String content) {
        return com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(content);
    }

    private static String stat(String path, String content) {
        return Json.write(Json.map("path", path, "sha256", digest(content), "bytes", content.getBytes(StandardCharsets.UTF_8).length));
    }

    private String read(java.sql.Connection c, String path, boolean lock) throws Exception {
        try (var s = c.prepareStatement("SELECT body FROM agent_runtime.workspace WHERE tenant_id=? AND task_id=? AND path=?" + (lock ? " FOR UPDATE" : ""))) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setString(2, task);
            s.setString(3, path);
            try (var rows = s.executeQuery()) {
                if (!rows.next()) throw noEffect("FILE_NOT_FOUND");
                return rows.getString(1);
            }
        }
    }

    private static void revision(String content, String expected) throws Exception {
        if (!digest(content).equals(expected)) throw noEffect("FILE_REVISION_CONFLICT");
    }

    /**
     * Pure helper also used by deterministic tests. No fuzzy replacements or silent multi-match.
     */
    public static String replaceExact(String content, String expected, String oldText, String newText) throws Exception {
        revision(content, expected);
        if (oldText.isEmpty()) throw noEffect("FILE_EMPTY_MATCH");
        int start = content.indexOf(oldText);
        if (start < 0 || content.indexOf(oldText, start + 1) >= 0) throw noEffect("FILE_MATCH_NOT_UNIQUE");
        String value = content.substring(0, start) + newText + content.substring(start + oldText.length());
        if (value.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES || value.indexOf(0) >= 0)
            throw noEffect("FILE_CONTENT_INVALID");
        return value;
    }

    private String replace(Map<String, String> a) throws Exception {
        String path = path(a.get("path"));
        return schema.transaction(c -> {
            String before = read(c, path, true), after = replaceExact(before, a.get("expectedSha256"), a.get("oldText"), a.get("newText"));
            try (var s = c.prepareStatement("UPDATE agent_runtime.workspace SET body=? WHERE tenant_id=? AND task_id=? AND path=?")) {
                s.setString(1, after);
                s.setString(2, tenant);
                s.setString(3, task);
                s.setString(4, path);
                if (s.executeUpdate() != 1) throw new java.sql.SQLException("File update not confirmed");
            }
            if (!after.equals(read(c, path, false))) throw new java.sql.SQLException("File readback mismatch");
            return stat(path, after);
        });
    }

    private String search(Map<String, String> a) throws Exception {
        String query = a.get("query");
        int offset = Integer.parseInt(a.get("offset")), limit = Integer.parseInt(a.get("limit"));
        if (query.isBlank() || query.length() > 300 || offset < 0 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("Search bounds");
        return schema.read(c -> {
            var paths = new ArrayList<String>();
            try (var s = c.prepareStatement("SELECT path FROM agent_runtime.workspace WHERE tenant_id=? AND task_id=? AND strpos(body,?)>0 ORDER BY path LIMIT ? OFFSET ?")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, task);
                s.setString(3, query);
                s.setInt(4, limit);
                s.setInt(5, offset);
                try (var rows = s.executeQuery()) {
                    while (rows.next()) paths.add(rows.getString(1));
                }
            }
            return Json.write(Json.map("paths", paths, "nextOffset", (long) offset + paths.size()));
        });
    }

    private String delete(Map<String, String> a) throws Exception {
        String path = path(a.get("path"));
        return schema.transaction(c -> {
            revision(read(c, path, true), a.get("expectedSha256"));
            try (var s = c.prepareStatement("DELETE FROM agent_runtime.workspace WHERE tenant_id=? AND task_id=? AND path=?")) {
                s.setString(1, tenant);
                s.setString(2, task);
                s.setString(3, path);
                if (s.executeUpdate() != 1) throw new java.sql.SQLException("File delete not confirmed");
            }
            return Json.write(Json.map("state", "DELETED", "path", path));
        });
    }

    private String move(Map<String, String> a) throws Exception {
        String from = path(a.get("path")), to = path(a.get("to"));
        if (from.equals(to)) throw noEffect("FILE_SAME_PATH");
        return schema.transaction(c -> {
            String content = read(c, from, true);
            revision(content, a.get("expectedSha256"));
            try (var s = c.prepareStatement("UPDATE agent_runtime.workspace SET path=? WHERE tenant_id=? AND task_id=? AND path=?")) {
                s.setString(1, to);
                s.setString(2, tenant);
                s.setString(3, task);
                s.setString(4, from);
                if (s.executeUpdate() != 1) throw new java.sql.SQLException("File move not confirmed");
            }
            return stat(to, content);
        });
    }

    private String write(Map<String, String> a, boolean update) throws Exception {
        String p = path(a.get("path")), v = a.get("content");
        if (v.getBytes(StandardCharsets.UTF_8).length > 16000) throw new IllegalArgumentException("File too large");
        return schema.transaction(c -> {
            String sql = update ? "UPDATE agent_runtime.workspace SET body=? WHERE tenant_id=? AND task_id=? AND path=?" : "INSERT INTO agent_runtime.workspace(body,tenant_id,task_id,path) VALUES(?,?,?,?)";
            try (var s = c.prepareStatement(sql)) {
                s.setString(1, v);
                s.setString(2, tenant);
                s.setString(3, task);
                s.setString(4, p);
                if (s.executeUpdate() != 1) throw new IllegalArgumentException("File not found");
                return (update ? "Updated " : "Created ") + p;
            }
        });
    }

    public static String path(String p) {
        if (p == null || p.isBlank() || p.length() > 240 || p.startsWith("/") || p.contains("\\") || p.indexOf(':') >= 0)
            throw new IllegalArgumentException("Invalid logical path");
        for (String part : p.split("/", -1))
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.chars().anyMatch(x -> x < 32))
                throw new IllegalArgumentException("Invalid logical path");
        return p;
    }
}
