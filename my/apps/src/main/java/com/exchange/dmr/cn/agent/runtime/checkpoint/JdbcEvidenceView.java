package com.exchange.dmr.cn.agent.runtime.checkpoint;

import java.sql.Connection;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable, scoped historical checkpoint reader. Cannot write or acquire a task execution lock.
 */
public final class JdbcEvidenceView implements CheckpointJournal {
    private final Connection c;
    private final String scope, task;
    private final int through;
    private final CheckpointCipher cipher;

    public JdbcEvidenceView(Connection c, String scope, String task, int through, CheckpointCipher cipher) throws Exception {
        this.c = Objects.requireNonNull(c);
        try {
            if (!scope.matches("[a-z][a-z0-9_-]{0,39}") || !task.matches("[A-Za-z0-9_-]{1,80}") || through < 1 || through == Integer.MAX_VALUE)
                throw new IllegalArgumentException("Evidence locator");
            this.scope = scope;
            this.task = task;
            this.through = through;
            this.cipher = cipher;
            c.setReadOnly(true);
        } catch (Exception e) {
            c.close();
            throw e;
        }
    }

    public int nextId() {
        return through + 1;
    }

    public Map<String, Object> last() {
        throw new UnsupportedOperationException("Read exact immutable sequence");
    }

    public void save(Map<String, Object> value) {
        throw new UnsupportedOperationException("Read-only evidence");
    }

    public Map<String, Object> record(int id) throws Exception {
        if (id < 1 || id > through) throw new IllegalArgumentException("Evidence sequence");
        try (var s = c.prepareStatement("SELECT payload FROM agent_runtime.checkpoint WHERE tenant_id=? AND task_id=? AND seq=?")) {
            s.setQueryTimeout(15);
            s.setString(1, scope);
            s.setString(2, task);
            s.setInt(3, id);
            try (var r = s.executeQuery()) {
                if (!r.next()) throw new IllegalArgumentException("Missing evidence");
                return CheckpointCipher.read(cipher, scope, task, id, r.getString(1));
            }
        }
    }

    public String readObservation(String id, String offset, String limit) {
        throw new UnsupportedOperationException("Use guarded readProtected");
    }

    public void close() throws Exception {
        c.close();
    }
}
