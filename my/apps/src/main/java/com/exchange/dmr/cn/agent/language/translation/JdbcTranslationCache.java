package com.exchange.dmr.cn.agent.language.translation;

import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.Map;

public final class JdbcTranslationCache implements TranslationService.Cache {
    private final ManagedRecords records;

    public JdbcTranslationCache(ManagedRecords records) {
        this.records = records;
    }

    public Map<String, Object> get(String key) throws Exception {
        var m = records.get(ManagedRecords.Kind.TRANSLATION, key);
        return m != null && "NOT_SENT".equals(m.get("state")) ? null : m;
    }

    public boolean claim(String key, Map<String, Object> pending) throws Exception {
        return records.locked(ManagedRecords.Kind.TRANSLATION, s -> {
            var old = s.get(key);
            if (old != null && !"NOT_SENT".equals(old.get("state"))) return false;
            s.put(key, pending);
            return true;
        });
    }

    public void finish(String key, Map<String, Object> value) throws Exception {
        records.locked(ManagedRecords.Kind.TRANSLATION, s -> {
            var old = s.get(key);
            if (old == null || !"PENDING".equals(old.get("state")))
                throw new IllegalStateException("Translation not pending");
            s.put(key, value);
            return null;
        });
    }
}
