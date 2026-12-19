package com.exchange.dmr.cn.agent.runtime.checkpoint;

import com.exchange.dmr.cn.agent.api.Json;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * PostgreSQL authoritative checkpoint log, session-scoped single writer, tenant/task composite key.
 */
public final class JdbcJournal implements CheckpointJournal {
    private final CheckpointCipher cipher;
    private final Connection c;
    private final String tenant, task, table, lockKey;
    private boolean locked;
    private int seq;
    private Map<String, Object> last;
    private java.util.function.BiConsumer<Integer, Map<String, Object>> committed = (i, m) -> {
    };
    private java.util.function.LongConsumer timing = n -> {
    };

    public JdbcJournal onTiming(java.util.function.LongConsumer listener) {
        timing = Objects.requireNonNull(listener);
        return this;
    }

    public JdbcJournal onCommit(java.util.function.BiConsumer<Integer, Map<String, Object>> listener) {
        committed = Objects.requireNonNull(listener);
        return this;
    }

    public JdbcJournal(Connection c, String tenant, String task) throws Exception {
        this(c, tenant, task, false);
    }

    public JdbcJournal(Connection c, String tenant, String task, boolean managed) throws Exception {
        this(c, tenant, task, managed, null);
    }

    public JdbcJournal(Connection c, String tenant, String task, boolean managed, CheckpointCipher cipher) throws Exception {
        this.cipher = cipher;
        this.c = c;
        this.tenant = tenant;
        this.task = task;
        this.table = managed ? "agent_runtime.checkpoint" : "public.agent_checkpoint_v2";
        this.lockKey = "dmr-agent:" + tenant + ":" + task;
        try {
            c.setAutoCommit(true);
            try (var s = c.prepareStatement("SELECT pg_try_advisory_lock(hashtextextended(?,0))")) {
                s.setQueryTimeout(15);
                s.setString(1, lockKey);
                try (var r = s.executeQuery()) {
                    if (!r.next() || !r.getBoolean(1)) throw new SQLException("Task already running");
                    locked = true;
                }
            }
            try (var s = c.prepareStatement("SELECT seq,payload FROM " + table + " WHERE tenant_id=? AND task_id=? ORDER BY seq DESC LIMIT 1")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, task);
                try (var r = s.executeQuery()) {
                    if (r.next()) {
                        seq = r.getInt(1);
                        last = CheckpointCipher.read(cipher, tenant, task, seq, r.getString(2));
                    }
                }
            }
        } catch (Exception e) {
            try {
                close();
            } catch (Exception x) {
                e.addSuppressed(x);
            }
            throw e;
        }
    }

    public String diagnosticTask() {
        return task;
    }

    public Map<String, Object> last() {
        return last;
    }

    public int nextId() {
        return seq + 1;
    }

    public void save(Map<String, Object> value) throws Exception {
        long started = System.nanoTime();
        try {
            var stored = new LinkedHashMap<>(value);
            stored.put("checkpointAt", System.currentTimeMillis());
            try (var s = c.prepareStatement("INSERT INTO " + table + "(tenant_id,task_id,seq,payload) VALUES (?,?,?,CAST(? AS jsonb))")) {
                s.setQueryTimeout(15);
                s.setString(1, tenant);
                s.setString(2, task);
                s.setInt(3, seq + 1);
                s.setString(4, cipher == null ? Json.write(stored) : cipher.seal(tenant, task, seq + 1, stored));
                if (s.executeUpdate() != 1) throw new SQLException("Checkpoint failed");
            }
            seq++;
            last = new LinkedHashMap<>(value);
            com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.checkpoint(seq, value, started);
            try {
                committed.accept(seq, stored);
            } catch (RuntimeException ignored) {/* Cache failure must not roll back a committed checkpoint. */}
        } catch (Exception e) {
            com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.warn("CHECKPOINT_FAILURE", "seq=" + (seq + 1) + " exception=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.error(e));
            throw e;
        } finally {
            try {
                timing.accept(System.nanoTime() - started);
            } catch (RuntimeException ignored) {
            }
        }
    }

    public Map<String, Object> record(int id) throws Exception {
        if (id < 1 || id > seq) throw new IllegalArgumentException("Unknown record");
        try (var s = c.prepareStatement("SELECT payload FROM " + table + " WHERE tenant_id=? AND task_id=? AND seq=?")) {
            s.setQueryTimeout(15);
            s.setString(1, tenant);
            s.setString(2, task);
            s.setInt(3, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Missing result");
                return CheckpointCipher.read(cipher, tenant, task, id, r.getString(1));
            }
        }
    }

    public String readObservation(String id, String offset, String limit) throws Exception {
        return com.exchange.dmr.cn.agent.runtime.history.ResultArchive.read(this, id, offset, limit);
    }

    public void close() throws Exception {
        try {
            if (locked) {
                try (var s = c.prepareStatement("SELECT pg_advisory_unlock(hashtextextended(?,0))")) {
                    s.setQueryTimeout(15);
                    s.setString(1, lockKey);
                    try (var r = s.executeQuery()) {
                        if (!r.next() || !r.getBoolean(1)) throw new SQLException("Task lock release failed");
                    }
                }
                locked = false;
            }
        } catch (Exception e) {
            try {
                c.abort(Runnable::run);
            } catch (Exception x) {
                e.addSuppressed(x);
            }
            throw e;
        } finally {
            c.close();
        }
    }
}
