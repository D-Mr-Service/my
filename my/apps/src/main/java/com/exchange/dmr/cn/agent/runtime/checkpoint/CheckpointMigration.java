package com.exchange.dmr.cn.agent.runtime.checkpoint;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;

import java.util.ArrayList;
import java.util.Objects;

/**
 * Bounded migration of legacy managed journal rows; no plaintext exported.
 */
public final class CheckpointMigration {
    private CheckpointMigration() {
    }

    public static String encryptLegacy(CheckpointCipher cipher, String scope, String task, int seq, String payload) throws Exception {
        Objects.requireNonNull(cipher);
        var value = Json.obj(Json.parse(payload));
        if (value.containsKey("checkpointFormat")) {
            CheckpointCipher.read(cipher, scope, task, seq, payload);
            return payload;
        }
        return cipher.seal(scope, task, seq, CheckpointCipher.read(cipher, scope, task, seq, payload));
    }

    public static int batch(ManagedSchema schema, CheckpointCipher cipher, String scope, int limit) throws Exception {
        Objects.requireNonNull(cipher);
        if (limit < 1 || limit > 20) throw new IllegalArgumentException("Migration batch bounds");
        return schema.transaction(c -> {
            record Row(String task, int seq, String payload) {
            }
            var rows = new ArrayList<Row>();
            try (var q = c.prepareStatement("SELECT task_id,seq,payload FROM agent_runtime.checkpoint WHERE tenant_id=? AND NOT jsonb_exists(payload,'checkpointFormat') ORDER BY task_id,seq LIMIT ? FOR UPDATE SKIP LOCKED")) {
                q.setString(1, scope);
                q.setInt(2, limit);
                try (var rs = q.executeQuery()) {
                    while (rs.next()) rows.add(new Row(rs.getString(1), rs.getInt(2), rs.getString(3)));
                }
            }
            try (var q = c.prepareStatement("UPDATE agent_runtime.checkpoint SET payload=CAST(? AS jsonb) WHERE tenant_id=? AND task_id=? AND seq=?")) {
                for (Row row : rows) {
                    q.setString(1, encryptLegacy(cipher, scope, row.task(), row.seq(), row.payload()));
                    q.setString(2, scope);
                    q.setString(3, row.task());
                    q.setInt(4, row.seq());
                    if (q.executeUpdate() != 1) throw new IllegalStateException("Checkpoint migration row missing");
                }
            }
            return rows.size();
        });
    }
}
