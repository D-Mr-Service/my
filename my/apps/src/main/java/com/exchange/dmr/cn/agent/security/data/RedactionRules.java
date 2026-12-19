package com.exchange.dmr.cn.agent.security.data;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.*;

/**
 * Owner-only, tenant-scoped, versioned field-name policy. No actual credentials in this table.
 */
public final class RedactionRules {
    public static final List<String> BUILT_INS = List.of("password", "passwd", "pwd", "secret", "client_secret", "api_key", "access_token", "refresh_token", "private_key", "authorization", "credential", "credentials", "secret_key", "database_password", "session_token", "bearer_token", "cookie", "set_cookie");
    private static final ManagedRecords.Kind KIND = ManagedRecords.Kind.REDACTION_RULE;
    private final ManagedRecords records;

    public record Snapshot(long revision, List<String> keys) {
        public Snapshot {
            keys = List.copyOf(keys);
        }
    }

    public RedactionRules(ManagedRecords records) {
        this.records = Objects.requireNonNull(records);
    }

    public static List<String> validate(Object raw) {
        if (!(raw instanceof List<?> list) || list.size() > 128)
            throw new IllegalArgumentException("Expected at most 128 field names");
        var result = new LinkedHashMap<String, String>();
        for (Object o : list) {
            if (!(o instanceof String s) || !s.matches("[\\p{L}\\p{N}_ .:/-]{1,80}") || normalize(s).isEmpty())
                throw new IllegalArgumentException("Invalid field name (not a secret value or regex)");
            String key = s.trim();
            result.putIfAbsent(normalize(key), key);
        }
        return List.copyOf(result.values());
    }

    static String normalize(String key) {
        return java.text.Normalizer.normalize(key, java.text.Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    private static Snapshot read(Map<String, Object> record) {
        if (record == null) return new Snapshot(0, List.of());
        long rev = Json.num(record, "revision");
        if (rev < 1) throw new IllegalStateException("Invalid redaction revision");
        return new Snapshot(rev, validate(record.get("keys")));
    }

    public Snapshot snapshot() throws Exception {
        return read(records.get(KIND, "owner-policy"));
    }

    public Map<String, Object> view() throws Exception {
        return view(snapshot());
    }

    private static Map<String, Object> view(Snapshot s) {
        return Json.map("revision", s.revision(), "keys", s.keys(), "builtIns", BUILT_INS, "mode", "MASK_OR_WITHHOLD");
    }

    public Map<String, Object> replace(long expected, Object keys) throws Exception {
        var validated = validate(keys);
        return records.locked(KIND, s -> {
            var old = read(s.get("owner-policy"));
            if (old.revision() != expected) throw new IllegalArgumentException("REVISION_CONFLICT");
            var next = new Snapshot(Math.addExact(expected, 1), validated);
            s.put("owner-policy", Json.map("revision", next.revision(), "keys", next.keys(), "updatedAt", System.currentTimeMillis()));
            return view(next);
        });
    }
}
