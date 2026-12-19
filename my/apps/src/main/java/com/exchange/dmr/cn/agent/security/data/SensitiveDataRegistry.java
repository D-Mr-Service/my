package com.exchange.dmr.cn.agent.security.data;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Single-owner alias registry. Optional authenticated durable storage; no silent eviction.
 */
public final class SensitiveDataRegistry {
    private static final int MAX_VALUES = 512, MAX_CHARS = 262144;

    public record Snapshot(List<String> values, boolean overflow) {
        public Snapshot {
            values = List.copyOf(values);
        }
    }

    public interface Store {
        Snapshot load() throws Exception;

        void save(Snapshot snapshot) throws Exception;
    }

    private final Set<String> values = new LinkedHashSet<>();
    private int chars;
    private boolean overflow;
    private Store store;

    /**
     * Startup only, before any model calls.
     */
    public synchronized void attach(Store store) throws Exception {
        if (this.store != null || !values.isEmpty() || overflow)
            throw new IllegalStateException("Alias store already active");
        Snapshot snapshot = Objects.requireNonNull(store.load());
        for (String value : snapshot.values()) {
            if (value == null || value.isEmpty() || values.size() >= MAX_VALUES || value.length() > MAX_CHARS - chars || !values.add(value))
                throw new IllegalStateException("Invalid durable alias registry");
            chars += value.length();
        }
        overflow = snapshot.overflow();
        this.store = store;
    }

    private void persist() {
        if (store != null) try {
            store.save(new Snapshot(List.copyOf(values), overflow));
        } catch (Exception unavailable) {
            overflow = true;
        }
    }

    public synchronized void remember(String value) {
        if (value == null || value.isEmpty() || value.equals(AiDataGuard.MASK) || value.equals(AiDataGuard.WITHHELD) || values.contains(value) || overflow)
            return;
        if (values.size() >= MAX_VALUES || value.length() > MAX_CHARS - chars) {
            overflow = true;
            persist();
            return;
        }
        values.add(value);
        chars += value.length();
        persist();
    }

    public synchronized boolean matches(String text) {
        if (overflow) return true;
        for (String value : values) if (text.equals(value) || value.length() >= 4 && text.contains(value)) return true;
        return false;
    }

    public synchronized boolean overflowed() {
        return overflow;
    }

    public synchronized void clear() {
        if (store != null) throw new IllegalStateException("Durable aliases must not be silently cleared");
        values.clear();
        chars = 0;
        overflow = false;
    }
}
