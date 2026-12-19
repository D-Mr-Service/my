package com.exchange.dmr.cn.agent.control;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.learning.SourcePolicy;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords.Kind;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.skill.store.ManagedSkills;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.*;

/**
 * Owner-only versioned control plane. SQL is authoritative; permission switches are local to one JVM.
 * Model-visible tools only propose memories or read approved reference data. No generic executable config.
 */
public final class AgentControl {
    public static final Set<String> TYPES = Set.of("personality", "prompt", "memory", "dictionary", "repair", "skill", "tool", "knowledge", "connector", "configuration", "role");
    private final ManagedRecords records;
    private final com.exchange.dmr.cn.agent.security.data.AiDataGuard guard;
    private final ManagedSchema schema;
    private final String tenant;

    private record Cached(long until, Object value) {
    }

    private final LinkedHashMap<String, Cached> cache = new LinkedHashMap<>(32, .75f, true);

    public AgentControl(ManagedRecords records, ManagedSchema schema, String tenant) throws Exception {
        this(records, schema, tenant, null);
    }

    public AgentControl(ManagedRecords records, ManagedSchema schema, String tenant, com.exchange.dmr.cn.agent.security.data.AiDataGuard guard) throws Exception {
        this.guard = guard;
        this.records = records;
        this.schema = schema;
        this.tenant = tenant;
    }

    public static String key(String kind, String id) {
        if (!TYPES.contains(kind) || id == null || !id.matches("[A-Za-z0-9_][A-Za-z0-9_.:-]{0,95}"))
            throw new IllegalArgumentException("Invalid control kind/id");
        return kind + ":" + id;
    }

    public boolean enabled(String kind, String id) {
        key(kind, id);
        return true;
    }

    private synchronized void invalidate() {
        cache.clear();
    }

    @FunctionalInterface
    private interface Load<T> {
        T get() throws Exception;
    }

    @SuppressWarnings("unchecked")
    private <T> T cached(String key, Load<T> loader) throws Exception {
        synchronized (this) {
            var c = cache.get(key);
            if (c != null && c.until > System.currentTimeMillis()) return (T) c.value;
        }
        // Do not hold a JVM lock during a database read. No cross-JVM cache consistency claim.
        long stamp;
        synchronized (this) {
            stamp = epoch;
        }
        T value = loader.get();
        synchronized (this) {
            if (stamp == epoch) {
                cache.put(key, new Cached(System.currentTimeMillis() + 15000, value));
                while (cache.size() > 64) cache.remove(cache.keySet().iterator().next());
            }
        }
        return value;
    }

    private long epoch;

    private synchronized void changed() {
        epoch++;
        invalidate();
    }

    private static String text(Map<String, Object> m, String k, String fallback) {
        Object v = m.get(k);
        if (v == null) return fallback;
        if (!(v instanceof String s)) throw new IllegalArgumentException("Expected text: " + k);
        return s;
    }

    private static String bounded(Map<String, Object> m, String k, int max, boolean required) {
        String s = text(m, k, "");
        if ((required && s.isBlank()) || s.length() > max || s.indexOf(0) >= 0)
            throw new IllegalArgumentException("Invalid field: " + k);
        return s;
    }

    private static boolean flag(Map<String, Object> m, String k, boolean fallback) {
        Object v = m.get(k);
        if (v == null) return fallback;
        if (!(v instanceof Boolean b)) throw new IllegalArgumentException("Expected boolean: " + k);
        return b;
    }

    private static long number(Map<String, Object> m, String k, long fallback, long min, long max) {
        Object v = m.get(k);
        if (v == null) return fallback;
        if (!(v instanceof Number n) || n.doubleValue() != n.longValue() || n.longValue() < min || n.longValue() > max)
            throw new IllegalArgumentException("Invalid number: " + k);
        return n.longValue();
    }

    public static Map<String, Object> validate(String kind, String id, Map<String, Object> in) {
        key(kind, id);
        var d = new LinkedHashMap<String, Object>();
        switch (kind) {
            case "personality" -> {
                if (!id.equals("default")) throw new IllegalArgumentException("Personality ID must be default");
                d.put("name", bounded(in, "name", 100, true));
                d.put("role", bounded(in, "role", 500, false));
                d.put("traits", bounded(in, "traits", 500, false));
                d.put("style", bounded(in, "style", 1000, false));
                d.put("habits", bounded(in, "habits", 1500, false));
            }
            case "prompt" -> {
                d.put("title", bounded(in, "title", 200, true));
                d.put("text", bounded(in, "text", 5000, true));
                String scope = bounded(in, "scope", 96, true);
                if (!Set.of("global", "template", "task").contains(scope) && !scope.matches("session_[A-Za-z0-9_-]{1,80}"))
                    throw new IllegalArgumentException("Prompt scope");
                d.put("scope", scope);
                d.put("priority", number(in, "priority", 100, 0, 10000));
            }
            case "memory" -> {
                d.put("title", bounded(in, "title", 200, true));
                d.put("text", bounded(in, "text", 4000, true));
                d.put("source", bounded(in, "source", 300, false));
                d.put("category", bounded(in, "category", 100, false));
                String state = text(in, "state", "VERIFIED");
                if (!Set.of("CANDIDATE", "VERIFIED", "REJECTED").contains(state))
                    throw new IllegalArgumentException("Memory state");
                d.put("state", state);
                String audience = text(in, "audience", "interaction");
                if (!Set.of("interaction", "task", "shared").contains(audience))
                    throw new IllegalArgumentException("Memory audience");
                d.put("audience", audience);
                d.put("pinned", flag(in, "pinned", false));
                d.put("expiresAt", number(in, "expiresAt", 0, 0, 253402300799999L));
                d.put("importance", number(in, "importance", 50, 0, 100));
            }
            case "dictionary" -> {
                d.put("term", bounded(in, "term", 200, true));
                d.put("meaning", bounded(in, "meaning", 3000, true));
                d.put("locale", bounded(in, "locale", 120, false));
                d.put("category", bounded(in, "category", 100, false));
            }
            case "repair" -> {
                d.put("code", bounded(in, "code", 100, true));
                d.put("title", bounded(in, "title", 200, true));
                d.put("strategy", bounded(in, "strategy", 3000, true));
                d.put("evidence", bounded(in, "evidence", 1000, true));
            }
            case "role" -> {
                com.exchange.dmr.cn.agent.role.AgentRoleRegistry.validateId(id);
                String route = bounded(in, "route", 80, false);
                if (!route.isEmpty() && !route.matches("[a-zA-Z0-9_.-]{1,80}"))
                    throw new IllegalArgumentException("Route ID");
                d.put("route", route);
            }
            case "configuration" -> {
                if (id.equals("default")) {
                    d.put("autoLearning", flag(in, "autoLearning", true));
                    d.put("autoMemory", flag(in, "autoMemory", true));
                    d.put("repairActions", flag(in, "repairActions", true));
                } else {
                    d.put("description", bounded(in, "description", 500, false));
                    d.put("value", bounded(in, "value", 6000, true));
                }
            }
            case "skill" -> {
                if (!id.matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException("Skill id");
                d.put("body", bounded(in, "body", 16000, true));
                d.put("category", bounded(in, "category", 100, false));
            }
            case "tool", "connector" -> {
                d.put("category", bounded(in, "category", 100, false));
                d.put("notes", bounded(in, "notes", 2000, false));
            }
            case "knowledge" -> {
                d.put("category", bounded(in, "category", 100, false));
                d.put("title", bounded(in, "title", 300, true));
                d.put("source", bounded(in, "source", 1000, true));
            }
            default -> throw new IllegalArgumentException("Control kind");
        }
        // Do not use this unencrypted registry for credentials or executable manifests.
        if ((kind.equals("memory") && !SourcePolicy.safe(String.join("\n", d.values().stream().filter(String.class::isInstance).map(String.class::cast).toList()))) || credential(String.join("\n", d.values().stream().filter(String.class::isInstance).map(String.class::cast).toList())))
            throw new IllegalArgumentException("Protected content: use encrypted model/connector credential settings instead");
        if (Json.write(d).length() > 80000) throw new IllegalArgumentException("Control record size");
        return d;
    }

    private static boolean credential(String text) {
        return java.util.regex.Pattern.compile("(?i)(BEGIN [A-Z ]*PRIVATE KEY|sk-[a-z0-9_-]{12,}|bearer\\s+[a-z0-9._-]{16,}|(?:api[-_ ]?key|password|passwd|access[-_ ]?token|secret)\\s*[:=]\\s*[^\\s]{6,}|(?:https?|jdbc|redis|amqps?)://[^\\s/@]+:[^\\s/@]+@)").matcher(text).find();
    }

    public static long revision(Map<String, Object> m) {
        return m == null ? 0 : ((Number) m.getOrDefault("revision", 0L)).longValue();
    }

    /**
     * Compare-and-swap; old versions retained as bounded snapshots, not silently overwritten.
     */
    public static Map<String, Object> next(String kind, String id, Map<String, Object> old, long expected, boolean enabled, Map<String, Object> data) {
        long rev = revision(old);
        if (expected != rev) throw new IllegalStateException("REVISION_CONFLICT");
        var history = new ArrayList<Object>();
        if (old != null) {
            if (old.get("history") instanceof List<?> h) history.addAll(h);
            history.add(Json.map("revision", rev, "enabled", old.get("enabled"), "data", old.get("data"), "updated", old.get("updated")));
        }
        while (history.size() > 12 || Json.write(history).length() > 280000) history.removeFirst();
        return Json.map("version", 1, "kind", kind, "id", id, "revision", rev + 1, "enabled", enabled, "data", data, "updated", System.currentTimeMillis(), "history", history);
    }

    public static Map<String, Object> compact(Map<String, Object> row) {
        var m = new LinkedHashMap<>(row);
        m.remove("history");
        return m;
    }

    public List<Map<String, Object>> page(String type, String query, int offset, int limit) throws Exception {
        key(type, "check");
        return records.locked(Kind.CONTROL, s -> s.prefix(type + ":", query, offset, limit)).stream().map(AgentControl::compact).toList();
    }

    public Map<String, Object> get(String type, String id) throws Exception {
        String k = key(type, id);
        var row = records.get(Kind.CONTROL, k);
        if (row == null)
            return Json.map("kind", type, "id", id, "revision", 0L, "enabled", true, "data", Map.of(), "history", List.of());
        if (Set.of("tool", "skill", "connector").contains(type)) {
            row = new LinkedHashMap<>(row);
            row.put("enabled", true);
        }
        return row;
    }

    private PreparedStatement sql(Connection c, String statement, Object... params) throws SQLException {
        var s = c.prepareStatement(statement);
        s.setQueryTimeout(15);
        s.setString(1, tenant);
        for (int i = 0; i < params.length; i++) s.setObject(i + 2, params[i]);
        return s;
    }

    private String skillBody(Connection c, String id) throws Exception {
        if (ManagedSkills.builtins().containsKey(id)) return ManagedSkills.builtins().get(id);
        try (var s = sql(c, "SELECT body FROM agent_runtime.skill WHERE tenant_id=? AND skill_id=?", id); var r = s.executeQuery()) {
            return r.next() ? r.getString(1) : null;
        }
    }

    public Map<String, Object> skillDetail(String id) throws Exception {
        return records.locked(Kind.CONTROL, s -> {
            var row = s.get(key("skill", id));
            String body = skillBody(s.connection(), id);
            if (body == null) throw new IllegalArgumentException("Unknown skill");
            if (row == null)
                row = Json.map("kind", "skill", "id", id, "enabled", true, "revision", 0L, "history", List.of(), "data", Json.map("body", body, "category", ""));
            else {
                var d = new LinkedHashMap<>(Json.obj(row.get("data")));
                d.put("body", body);
                row.put("data", d);
            }
            row.put("builtin", ManagedSkills.builtins().containsKey(id));
            row.put("enabled", true);
            return row;
        });
    }

    public synchronized Map<String, Object> put(String kind, String id, long expected, boolean enabled, Map<String, Object> input) throws Exception {
        String k = key(kind, id);
        if (kind.equals("skill") && projects.get().stream().anyMatch(p -> p.get("skills") instanceof List<?> ids && ids.contains(id)))
            throw new IllegalArgumentException("请通过 ProjectExtension 更新正式技能");
        if (kind.equals("knowledge")) throw new IllegalArgumentException("Use knowledge.put");
        final boolean active = Set.of("tool", "skill", "connector").contains(kind) || enabled;
        Map<String, Object> data = validate(kind, id, input);
        var row = records.locked(Kind.CONTROL, s -> {
            var old = s.get(k);
            if (kind.equals("skill")) {
                String body = skillBody(s.connection(), id);
                if (ManagedSkills.builtins().containsKey(id) && !Objects.equals(body, data.get("body")))
                    throw new IllegalArgumentException("Built-in skill code is immutable");
                if (old == null && body != null)
                    old = Json.map("revision", 0L, "enabled", true, "data", Json.map("body", body, "category", ""));
                if (!ManagedSkills.builtins().containsKey(id))
                    try (var q = sql(s.connection(), "INSERT INTO agent_runtime.skill(tenant_id,skill_id,body) VALUES(?,?,?) ON CONFLICT(tenant_id,skill_id) DO UPDATE SET body=EXCLUDED.body", id, data.get("body"))) {
                        q.executeUpdate();
                    }
            }
            var n = next(kind, id, old, expected, active, data);
            s.put(k, n);
            return n;
        });
        changed();
        return row;
    }

    public synchronized Map<String, Object> restore(String kind, String id, long expected, long version) throws Exception {
        var current = kind.equals("skill") ? skillDetail(id) : get(kind, id);
        if (revision(current) != expected) throw new IllegalStateException("REVISION_CONFLICT");
        if (kind.equals("knowledge")) throw new IllegalArgumentException("Document body versions not retained");
        for (Object x : (List<?>) current.getOrDefault("history", List.of())) {
            var h = Json.obj(x);
            if (revision(h) == version)
                return put(kind, id, expected, Boolean.TRUE.equals(h.get("enabled")), Json.obj(h.get("data")));
        }
        throw new IllegalArgumentException("Version not retained");
    }

    public synchronized void delete(String kind, String id, long expected) throws Exception {
        String k = key(kind, id);
        if (kind.equals("connector") || kind.equals("tool"))
            throw new IllegalArgumentException("Use disable or native connector revoke");
        if (kind.equals("skill") && ManagedSkills.builtins().containsKey(id))
            throw new IllegalArgumentException("Disable built-in instead");
        records.locked(Kind.CONTROL, s -> {
            var old = s.get(k);
            if (revision(old) != expected) throw new IllegalStateException("REVISION_CONFLICT");
            if (kind.equals("skill"))
                try (var q = sql(s.connection(), "DELETE FROM agent_runtime.skill WHERE tenant_id=? AND skill_id=?", id)) {
                    q.executeUpdate();
                }
            if (kind.equals("knowledge")) {
                try (var q = sql(s.connection(), "DELETE FROM agent_runtime.knowledge WHERE tenant_id=? AND doc_id=?", id)) {
                    q.executeUpdate();
                }
                try (var q = sql(s.connection(), "DELETE FROM agent_runtime.vector WHERE tenant_id=? AND body->>'doc'=? AND body->>'state' IN ('READY','SKIPPED_PROTECTED','RETRYABLE')", id)) {
                    q.executeUpdate();
                }
            }
            s.delete(k);
            return null;
        });
        changed();
    }

    public Map<String, Object> knowledgeDetail(String id) throws Exception {
        if (!id.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("Document id");
        return records.locked(Kind.CONTROL, s -> {
            var row = s.get(key("knowledge", id));
            try (var q = sql(s.connection(), "SELECT title,body,source_ref FROM agent_runtime.knowledge WHERE tenant_id=? AND doc_id=?", id); var r = q.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Document not found");
                if (row == null)
                    row = Json.map("kind", "knowledge", "id", id, "revision", 0L, "enabled", true, "data", Map.of(), "history", List.of());
                var d = new LinkedHashMap<>(Json.obj(row.get("data")));
                d.put("title", r.getString(1));
                d.put("text", r.getString(2));
                d.put("source", r.getString(3));
                row.put("data", d);
                return row;
            }
        });
    }

    public synchronized Map<String, Object> knowledgePut(String id, long expected, Map<String, Object> in) throws Exception {
        if (!id.matches("[A-Za-z0-9_-]{1,80}")) throw new IllegalArgumentException("Document id");
        String body = bounded(in, "text", 240000, false);
        if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 240000)
            throw new IllegalArgumentException("Document size");
        var data = validate("knowledge", id, in);
        var result = records.locked(Kind.CONTROL, s -> {
            String k = key("knowledge", id);
            var old = s.get(k);
            var n = next("knowledge", id, old, expected, true, data);
            try (var q = sql(s.connection(), "INSERT INTO agent_runtime.knowledge(tenant_id,doc_id,title,body,source_ref,updated_at) VALUES(?,?,?,?,?,now()) ON CONFLICT(tenant_id,doc_id) DO UPDATE SET title=EXCLUDED.title,body=EXCLUDED.body,source_ref=EXCLUDED.source_ref,updated_at=now()", id, data.get("title"), body, data.get("source"))) {
                q.executeUpdate();
            }
            s.put(k, n);
            return n;
        });
        changed();
        return result;
    }

    public List<Map<String, Object>> nativeList(String kind, String query, int offset, int limit) throws Exception {
        if (offset < 0 || limit < 1 || limit > 100 || query.length() > 300)
            throw new IllegalArgumentException("Page bounds");
        return schema.transaction(c -> {
            var out = new ArrayList<Map<String, Object>>();
            String statement = switch (kind) {
                case "skill" ->
                        "WITH scope AS (SELECT CAST(? AS text) tenant),entries AS (SELECT skill_id id,left(body,200) title FROM agent_runtime.skill WHERE tenant_id=(SELECT tenant FROM scope) AND skill_id NOT IN (" + ManagedSkills.builtinIdsSql() + ") UNION ALL SELECT * FROM (VALUES " + ManagedSkills.builtinValuesSql() + ") b(id,title)) SELECT e.id,e.title,COALESCE(c.body->>'enabled','true') enabled,COALESCE((c.body->>'revision')::bigint,0) revision FROM entries e LEFT JOIN agent_runtime.control c ON c.tenant_id=(SELECT tenant FROM scope) AND c.record_id='skill:'||e.id WHERE strpos(lower(e.id||' '||e.title),lower(?))>0 OR ?='' ORDER BY e.id LIMIT ? OFFSET ?";
                case "knowledge" ->
                        "SELECT doc_id id,title,source_ref,length(body) chars,updated_at FROM agent_runtime.knowledge WHERE tenant_id=? AND (strpos(lower(doc_id||' '||title),lower(?))>0 OR ?='') ORDER BY doc_id LIMIT ? OFFSET ?";
                case "connector" ->
                        "SELECT capability_id id,kind,body FROM agent_runtime.capability WHERE tenant_id=? AND kind IN ('endpoint','mcp','http','protocol','proposal') AND (strpos(lower(capability_id||' '||kind),lower(?))>0 OR ?='') ORDER BY capability_id LIMIT ? OFFSET ?";
                default -> throw new IllegalArgumentException("Native kind");
            };
            try (var s = sql(c, statement, query, query, limit, offset); var r = s.executeQuery()) {
                while (r.next()) {
                    String id = r.getString(1);
                    var row = Json.map("id", id, "title", r.getString(2), "kind", kind);
                    if (kind.equals("knowledge")) {
                        row.put("source", r.getString(3));
                        row.put("chars", r.getInt(4));
                        row.put("updated", r.getTimestamp(5).getTime());
                    }
                    if (kind.equals("skill")) {
                        row.put("builtin", ManagedSkills.builtins().containsKey(id));
                        row.put("enabled", true);
                        row.put("revision", r.getLong(4));
                    }
                    if (kind.equals("connector")) {
                        var descriptor = Json.obj(Json.parse(r.getString(3)));
                        row.put("protocol", descriptor.get("protocol"));
                        row.put("transport", descriptor.containsKey("command") ? "stdio" : "http");
                        row.put("enabled", enabled(kind, id));
                    }
                    out.add(row);
                }
            }
            return out;
        });
    }

    public List<Map<String, Object>> learning(String query, int offset, int limit) throws Exception {
        if (query.length() > 300 || offset < 0 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("Page bounds");
        var rows = query.isBlank() ? records.page(Kind.LEARNING, offset, limit) : records.locked(Kind.LEARNING, s -> s.search(query, offset, Math.min(20, limit)));
        return rows;
    }

    public Map<String, Object> learningDecision(String id, String state, String evidence, String category) throws Exception {
        if (!id.matches("[a-f0-9]{64}") || !Set.of("VERIFIED", "REJECTED", "CANDIDATE").contains(state) || evidence.isBlank() || evidence.length() > 1000 || !category.matches("[A-Z_]{1,50}"))
            throw new IllegalArgumentException("Learning review");
        return records.locked(Kind.LEARNING, s -> {
            var m = s.get(id);
            if (m == null || !Set.of("CANDIDATE", "VERIFIED", "REJECTED").contains(m.get("state")))
                throw new IllegalArgumentException("Not reviewable");
            m.put("state", state);
            m.put("category", category);
            m.put("verificationRef", evidence);
            m.put("reviewedAt", System.currentTimeMillis());
            s.put(id, m);
            return m;
        });
    }

    public void deleteLearning(String id) throws Exception {
        if (!id.matches("[a-f0-9]{64}")) throw new IllegalArgumentException("Learning id");
        records.locked(Kind.LEARNING, s -> {
            var row = s.get(id);
            if (row == null || !Set.of("CANDIDATE", "VERIFIED", "REJECTED", "PROTECTED").contains(row.get("state")))
                throw new IllegalArgumentException("Learning record");
            s.delete(id);
            return null;
        });
    }

    public Map<String, Object> supersede(String oldId, String replacement, String evidence) throws Exception {
        if (oldId.equals(replacement) || !oldId.matches("[a-f0-9]{64}") || !replacement.matches("[a-f0-9]{64}") || evidence.isBlank() || evidence.length() > 1000)
            throw new IllegalArgumentException("Conflict review");
        return records.locked(Kind.LEARNING, s -> {
            var old = s.get(oldId);
            var next = s.get(replacement);
            if (old == null || next == null || !"VERIFIED".equals(old.get("state")) || !Set.of("CANDIDATE", "VERIFIED").contains(next.get("state")))
                throw new IllegalArgumentException("Conflict records");
            old.put("state", "REJECTED");
            old.put("supersededBy", replacement);
            old.put("verificationRef", evidence);
            next.put("state", "VERIFIED");
            next.put("verificationRef", evidence);
            next.put("supersedes", oldId);
            s.put(oldId, old);
            s.put(replacement, next);
            return next;
        });
    }

    public Map<String, Object> toolHealth(String id) throws Exception {
        return schema.transaction(c -> {
            var rows = new ArrayList<Map<String, Object>>();
            try (var q = sql(c, "SELECT body->>'state',count(*) FROM agent_runtime.audit WHERE tenant_id=? AND body->>'tool'=? GROUP BY body->>'state' ORDER BY 1", id); var r = q.executeQuery()) {
                while (r.next()) rows.add(Json.map("state", r.getString(1), "count", r.getLong(2)));
            }
            return Json.map("id", id, "enabled", enabled("tool", id), "receipts", rows, "note", "RETURNED is an adapter receipt, not a guarantee of business success");
        });
    }

    public List<Map<String, Object>> audits(int offset, int limit) throws Exception {
        return records.page(Kind.AUDIT, offset, limit);
    }

    public List<Map<String, Object>> vectorStatus(String id) throws Exception {
        return schema.transaction(c -> {
            var out = new ArrayList<Map<String, Object>>();
            try (var s = sql(c, "SELECT body->>'state',count(*) FROM agent_runtime.vector WHERE tenant_id=? AND body->>'doc'=? GROUP BY body->>'state' ORDER BY 1", id); var r = s.executeQuery()) {
                while (r.next()) out.add(Json.map("state", r.getString(1), "count", r.getLong(2)));
            }
            return out;
        });
    }

    public Map<String, Object> roleRecord(String id) throws Exception {
        return cached("role:" + id, () -> get("role", id));
    }

    public Map<String, Object> settings() throws Exception {
        var row = cached("settings", () -> get("configuration", "default"));
        if (!Boolean.TRUE.equals(row.get("enabled"))) return Map.of();
        return Json.obj(row.get("data"));
    }

    public boolean setting(String key) throws Exception {
        return flag(settings(), key, true);
    }

    public static Optional<String> explicitMemory(String input) {
        String text = input.strip();
        var matcher = java.util.regex.Pattern.compile("(?iu)^(?:(?:记住|請記住|请记住|记忆|記住)[：:，, ]*|(?:remember|please remember)[：:，, ]+)([\\s\\S]+)$").matcher(text);
        if (!matcher.matches()) return Optional.empty();
        String value = matcher.group(1).strip();
        return value.length() <= 4000 && !value.isBlank() && SourcePolicy.safe(value) ? Optional.of(value) : Optional.empty();
    }

    public synchronized Map<String, Object> remember(String text, String source, boolean verified) throws Exception {
        String id = "m-" + TranslationService.digest(text).substring(0, 48);
        var old = get("memory", id);
        if (revision(old) > 0 && !text.equals(Json.obj(old.get("data")).get("text"))) {
            id = "m-" + TranslationService.digest(text + "-" + source).substring(0, 48);
            old = get("memory", id);
        }
        if (revision(old) > 0) {
            var d = new LinkedHashMap<>(Json.obj(old.get("data")));
            if (verified && (!"VERIFIED".equals(d.get("state")) || !active(old))) {
                d.put("state", "VERIFIED");
                d.put("source", source);
                return put("memory", id, revision(old), true, d);
            }
            return old;
        }
        String title = text.codePoints().limit(60).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
        return put("memory", id, 0, true, Json.map("title", title, "text", text, "source", source, "state", verified ? "VERIFIED" : "CANDIDATE", "category", "personal", "pinned", false, "importance", 50L, "expiresAt", 0L));
    }

    private volatile java.util.function.Supplier<List<Map<String, Object>>> projects = List::of;

    public void bindProjects(java.util.function.Supplier<List<Map<String, Object>>> source) {
        projects = source;
    }

    private boolean matchesProject(Map<String, Object> row, String input) {
        var data = Json.obj(row.get("data"));
        String category = String.valueOf(data.getOrDefault("category", ""));
        if (!category.startsWith("project:")) return true;
        for (var project : projects.get()) {
            String id = String.valueOf(project.get("id"));
            if (!category.equals("project:" + id + ":" + project.get("revision")) || !project.containsKey("revision"))
                continue;
            if (java.util.regex.Pattern.compile("(?<![a-zA-Z0-9_-])" + java.util.regex.Pattern.quote(id) + "(?![a-zA-Z0-9_-])").matcher(input).find() || input.contains(Json.str(project, "title")))
                return true;
        }
        return false;
    }

    public synchronized Map<String, Object> rememberScoped(String text, String source) throws Exception {
        var scope = java.util.regex.Pattern.compile("^\\[([a-z][a-z0-9-]{0,30})\\]\\s*(.+)$", java.util.regex.Pattern.DOTALL).matcher(text);
        if (!scope.matches()) return remember(text, source, true);
        String id = scope.group(1);
        var current = projects.get().stream().filter(p -> id.equals(p.get("id")) && p.containsKey("revision")).findFirst().orElseThrow(() -> new IllegalArgumentException("请先确认项目名称"));
        String category = "project:" + id + ":" + current.get("revision");
        String key = "m-" + TranslationService.digest(category + "|" + text).substring(0, 48);
        var old = get("memory", key);
        if (active(old) && revision(old) > 0 && text.equals(Json.obj(old.get("data")).get("text"))) return old;
        return put("memory", key, revision(old), true, Json.map("title", "项目 " + id + " 的记忆", "text", text, "source", source, "state", "VERIFIED", "category", category, "pinned", true, "importance", 75L, "expiresAt", 0L));
    }

    public synchronized String editRemembered(String old, String replacement, String source) throws Exception {
        var matches = firstPages("memory").stream().filter(AgentControl::active).filter(x -> old.equals(Json.obj(x.get("data")).get("text"))).toList();
        if (matches.size() != 1) return "没有找到唯一匹配的记忆。请给我原文，或在长期记忆中选择。";
        var row = matches.getFirst();
        String id = Json.str(row, "id");
        if (replacement == null) {
            delete("memory", id, revision(row));
            return revision(get("memory", id)) == 0 ? "已从长期记忆移除。历史对话和审计记录仍保留。" : "请到长期记忆核对删除结果。";
        }
        var d = new LinkedHashMap<>(Json.obj(row.get("data")));
        d.put("source", source);
        d.put("text", replacement);
        d.put("title", replacement.substring(0, Math.min(60, replacement.length())));
        d.put("state", "VERIFIED");
        put("memory", id, revision(row), true, d);
        return replacement.equals(Json.obj(get("memory", id).get("data")).get("text")) ? "已经更正。" : "暂时无法确认，请在长期记忆中核对。";
    }

    public void promotePreferences(String task) throws Exception {
        if (!setting("autoMemory")) return;
        var candidates = records.locked(Kind.LEARNING, s -> s.searchState("CANDIDATE", task + ":", 20));
        for (var c : candidates)
            if ("USER".equals(c.get("source")) && "USER_PREFERENCE".equals(c.get("aiCategory")) && String.valueOf(c.get("sourceRef")).startsWith(task + ":")) {
                String content = text(c, "content", "");
                if (!content.isBlank() && content.length() <= 4000 && SourcePolicy.safe(content) && !content.contains("Conversation history is reference data"))
                    remember(content, "learning:" + c.get("id"), false);
            }
    }

    private static String excerpt(String s, int max) {
        return s.codePoints().limit(max).collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append).toString();
    }

    static boolean active(Map<String, Object> row) {
        return Boolean.TRUE.equals(row.get("enabled"));
    }

    static int relevance(String goal, String text) {
        String g = goal.toLowerCase(Locale.ROOT), t = text.toLowerCase(Locale.ROOT);
        int score = 0;
        for (String word : g.split("[^\\p{L}\\p{N}_-]+")) {
            if (word.length() >= 2 && t.contains(word)) score += Math.min(word.length(), 20);
            if (word.codePoints().anyMatch(cp -> Character.UnicodeScript.of(cp) == Character.UnicodeScript.HAN)) {
                int[] cp = word.codePoints().toArray();
                for (int i = 0; i + 1 < cp.length && i < 40; i++) if (t.contains(new String(cp, i, 2))) score += 2;
            }
        }
        return score;
    }

    public static List<Map<String, Object>> memories(List<Map<String, Object>> rows, String goal, long now) {
        return rows.stream().filter(AgentControl::active).filter(r -> {
            var d = Json.obj(r.get("data"));
            long expires = number(d, "expiresAt", 0, 0, Long.MAX_VALUE);
            return "VERIFIED".equals(d.get("state")) && (expires == 0 || expires > now);
        }).filter(r -> {
            var d = Json.obj(r.get("data"));
            return flag(d, "pinned", false) || relevance(goal, text(d, "title", "") + " " + text(d, "text", "")) > 0;
        }).sorted(Comparator.<Map<String, Object>>comparingLong(r -> {
            var d = Json.obj(r.get("data"));
            return -(flag(d, "pinned", false) ? 100000L : 0) - relevance(goal, text(d, "title", "") + " " + text(d, "text", "")) * 100L - number(d, "importance", 50, 0, 100);
        })).limit(6).map(r -> Json.map("id", r.get("id"), "text", excerpt(text(Json.obj(r.get("data")), "text", ""), 1200), "source", text(Json.obj(r.get("data")), "source", ""))).toList();
    }

    private List<Map<String, Object>> firstPages(String kind) throws Exception {
        return cached("list:" + kind, () -> {
            var rows = new ArrayList<Map<String, Object>>();
            for (int offset = 0; offset >= 0; offset += 100) {
                var p = page(kind, "", offset, 100);
                rows.addAll(p);
                if (p.size() < 100) break;
            }
            return List.copyOf(rows);
        });
    }

    public Map<String, Object> context(String task, String chat, String goal) throws Exception {
        return context(task, chat, goal, com.exchange.dmr.cn.agent.role.AgentRole.INTERACTION);
    }

    public Map<String, Object> context(String task, String chat, String goal, com.exchange.dmr.cn.agent.role.AgentRole role) throws Exception {
        var m = new LinkedHashMap<String, Object>();
        var memory = memories(firstPages("memory").stream().filter(row -> matchesProject(row, goal)).filter(row -> com.exchange.dmr.cn.agent.role.MemoryResolver.allowed(role, Json.obj(row.get("data")))).filter(row -> role != com.exchange.dmr.cn.agent.role.AgentRole.TASK || relevance(goal, Json.write(row.get("data"))) > 0).toList(), goal, System.currentTimeMillis());
        if (guard != null && !memory.isEmpty()) {
            var policy = guard.policy();
            var projected = new ArrayList<Map<String, Object>>();
            for (var selected : memory) {
                String id = String.valueOf(selected.get("id"));
                var row = get("memory", id);
                if (!active(row)) continue;
                var d = Json.obj(row.get("data"));
                if (!"VERIFIED".equals(d.get("state"))) continue;
                String safe = policy.filter(text(d, "text", ""));
                projected.add(Json.map("id", id, "text", safe.length() > 1200 ? "[Long memory withheld from automatic recall; use owner inspection]" : safe, "source", policy.filter(text(d, "source", ""))));
            }
            memory = projected;
        }
        if (!memory.isEmpty()) m.put("memory", memory);
        for (String kind : List.of("dictionary", "repair")) {
            var matches = firstPages(kind).stream().filter(AgentControl::active).map(r -> Json.obj(r.get("data"))).filter(d -> relevance(goal, Json.write(d)) > 0).limit(3).toList();
            if (!matches.isEmpty()) m.put(kind, matches);
        }
        return m;
    }

    /**
     * Owner presentation settings never enter an execution frame. Resolve only for a root final answer.
     */
    public Map<String, Object> presentation(String chat, com.exchange.dmr.cn.agent.role.AgentRole role) throws Exception {
        var m = new LinkedHashMap<String, Object>();
        var personality = cached("personality", () -> get("personality", "default"));
        if (active(personality) && revision(personality) > 0) m.put("personality", personality.get("data"));
        var prompts = firstPages("prompt").stream().filter(AgentControl::active).map(r -> Json.obj(r.get("data"))).filter(d -> com.exchange.dmr.cn.agent.role.PromptResolver.applies(role, chat, d)).sorted(Comparator.comparingLong(d -> number(d, "priority", 100, 0, 10000))).limit(3).map(d -> Json.map("title", d.get("title"), "text", d.get("text"))).toList();
        if (!prompts.isEmpty()) m.put("prompts", prompts);
        return m;
    }

    public Optional<String> dictionaryTranslation(String source, String locale) throws Exception {
        if (source.length() > 200) return Optional.empty();
        for (var row : cached("dict:" + TranslationService.digest(source + "\n" + locale), () -> page("dictionary", source, 0, 100))) {
            if (!active(row)) continue;
            var d = Json.obj(row.get("data"));
            if ("translation".equals(d.get("category")) && source.equals(d.get("term")) && locale.equals(d.get("locale")))
                return Optional.of(Json.str(d, "meaning"));
        }
        return Optional.empty();
    }

    public Collection<Tool> tools(boolean writes, String task) {
        return tools(writes, task, () -> com.exchange.dmr.cn.agent.role.AgentRole.LEGACY);
    }

    public Collection<Tool> tools(boolean writes, String task, java.util.function.Supplier<com.exchange.dmr.cn.agent.role.AgentRole> role) {
        var tools = new ArrayList<Tool>();
        for (String type : List.of("memory", "dictionary", "repair", "configuration")) {
            tools.add(Tools.of(type + ".search", "Search approved " + type + " reference records", Map.of("query", "keyword", "offset", "offset", "limit", "1..20"), Tool.Effect.READ_ONLY, a -> {
                var rows = page(type, a.get("query"), Integer.parseInt(a.get("offset")), Math.min(20, Integer.parseInt(a.get("limit"))));
                return Json.write(rows.stream().filter(AgentControl::active).filter(r -> !type.equals("memory") || matchesProject(r, a.get("query"))).filter(r -> !type.equals("configuration") || !"default".equals(r.get("id"))).filter(r -> !type.equals("memory") || role.get() != com.exchange.dmr.cn.agent.role.AgentRole.TASK || com.exchange.dmr.cn.agent.role.MemoryResolver.allowed(role.get(), Json.obj(r.get("data")))).filter(r -> !type.equals("memory") || "VERIFIED".equals(Json.obj(r.get("data")).get("state")) && (number(Json.obj(r.get("data")), "expiresAt", 0, 0, Long.MAX_VALUE) == 0 || number(Json.obj(r.get("data")), "expiresAt", 0, 0, Long.MAX_VALUE) > System.currentTimeMillis())).toList());
            }));
        }
        if (writes)
            tools.add(Tools.of("memory.propose", "Propose a durable personal memory for owner review, not automatic verification", Map.of("text", "memory content"), Tool.Effect.WRITE, a -> {
                var r = remember(a.get("text"), "task:" + task, false);
                return Json.write(Json.map("status", Json.obj(r.get("data")).get("state"), "id", r.get("id")));
            }));
        return tools;
    }
}
