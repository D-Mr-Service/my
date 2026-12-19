package com.exchange.dmr.cn.agent.language;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;

import java.util.Locale;
import java.util.Map;

/**
 * Locale belongs to the trusted operator scope, not an LLM or a tool result. BCP-47, default English.
 */
public final class LanguageSettings {
    public record Setting(String locale, long revision) {
    }

    private final ManagedRecords records;
    private volatile Setting cached;
    private volatile long validUntil;

    public LanguageSettings(ManagedRecords records) {
        this.records = records;
    }

    public static String normalize(String tag) {
        if (tag != null && tag.startsWith("custom:")) {
            String name = tag.substring(7).strip();
            if (name.isEmpty() || name.codePointCount(0, name.length()) > 80 || !name.matches("[\\p{L}\\p{M}\\p{N} .’'()_-]+"))
                throw new IllegalArgumentException("Invalid custom language");
            return "custom:" + name;
        }
        if (tag == null || tag.length() > 48 || !tag.matches("[A-Za-z]{2,8}(-[A-Za-z0-9]{1,8})*"))
            throw new IllegalArgumentException("Invalid BCP-47 language");
        var l = new Locale.Builder().setLanguageTag(tag).build();
        if (l.getLanguage().isEmpty() || l.getLanguage().equals("und"))
            throw new IllegalArgumentException("Undefined language");
        return l.toLanguageTag();
    }

    private static Setting decode(Map<String, Object> m) {
        return m == null ? new Setting("en", 0) : new Setting(Json.str(m, "locale"), Json.num(m, "revision"));
    }

    public synchronized Setting get() throws Exception {
        if (cached != null && System.currentTimeMillis() < validUntil) return cached;
        cached = decode(records.get(ManagedRecords.Kind.LANGUAGE, "current"));
        validUntil = System.currentTimeMillis() + 3000;
        return cached;
    }

    public synchronized Setting set(String tag) throws Exception {
        String locale = normalize(tag);
        var result = records.locked(ManagedRecords.Kind.LANGUAGE, s -> {
            var old = decode(s.get("current"));
            if (old.locale().equals(locale)) return old;
            var next = new Setting(locale, old.revision() + 1);
            s.put("current", Json.map("locale", next.locale(), "revision", next.revision()));
            return next;
        });
        cached = result;
        validUntil = System.currentTimeMillis() + 3000;
        return result;
    }
}
