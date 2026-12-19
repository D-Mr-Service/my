package com.exchange.dmr.cn.agent.security.data;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointCipher;

import java.util.ArrayList;
import java.util.List;

/**
 * Dedicated internal records, encrypted before persistence. All chunks and manifest commit together.
 */
public final class EncryptedAliasStore implements SensitiveDataRegistry.Store {
    private static final ManagedRecords.Kind KIND = ManagedRecords.Kind.REDACTION_RULE;
    private static final String ID = "private-alias-registry-v1";
    private static final int CHUNK = 150000, MAX_CHUNKS = 24;
    private final ManagedRecords records;
    private final CheckpointCipher cipher;
    private final String scope;

    public EncryptedAliasStore(ManagedRecords records, String key, String tenant) throws Exception {
        this(records, key, List.of(), tenant);
    }

    public EncryptedAliasStore(ManagedRecords records, String key, List<String> legacyKeys, String tenant) throws Exception {
        this.records = records;
        scope = tenant + ":aliases";
        cipher = new CheckpointCipher(key, legacyKeys, scope);
    }

    public SensitiveDataRegistry.Snapshot load() throws Exception {
        return records.locked(KIND, s -> {
            var manifest = s.get(ID);
            if (manifest == null) return new SensitiveDataRegistry.Snapshot(List.of(), false);
            int n = Math.toIntExact(Json.num(manifest, "chunks"));
            if (n < 1 || n > MAX_CHUNKS) throw new IllegalStateException("Alias manifest invalid");
            var text = new StringBuilder();
            for (int i = 0; i < n; i++) {
                var part = s.get(ID + ":" + i);
                if (part == null) throw new IllegalStateException("Alias chunk missing");
                String data = Json.str(part, "data");
                if (data.isEmpty() || data.length() > CHUNK) throw new IllegalStateException("Alias chunk bounds");
                text.append(data);
            }
            if (!Json.obj(Json.parse(text.toString())).containsKey("checkpointFormat"))
                throw new IllegalStateException("Encrypted alias envelope required");
            var value = CheckpointCipher.read(cipher, scope, ID, 1, text.toString());
            if (!(value.get("values") instanceof List<?> list) || !(value.get("overflow") instanceof Boolean overflow))
                throw new IllegalStateException("Alias snapshot invalid");
            var values = new ArrayList<String>();
            for (Object v : list) {
                if (!(v instanceof String t)) throw new IllegalStateException("Alias snapshot type");
                values.add(t);
            }
            return new SensitiveDataRegistry.Snapshot(values, overflow);
        });
    }

    public void save(SensitiveDataRegistry.Snapshot snapshot) throws Exception {
        String text = cipher.seal(scope, ID, 1, Json.map("values", snapshot.values(), "overflow", snapshot.overflow()));
        int n = (text.length() + CHUNK - 1) / CHUNK;
        if (n < 1 || n > MAX_CHUNKS) throw new IllegalStateException("Alias snapshot too large");
        records.locked(KIND, s -> {
            var old = s.get(ID);
            int prior = old == null ? 0 : Math.toIntExact(Json.num(old, "chunks"));
            if (prior < 0 || prior > MAX_CHUNKS) throw new IllegalStateException("Alias manifest invalid");
            for (int i = 0; i < n; i++)
                s.put(ID + ":" + i, Json.map("data", text.substring(i * CHUNK, Math.min(text.length(), (i + 1) * CHUNK))));
            for (int i = n; i < prior; i++) s.delete(ID + ":" + i);
            s.put(ID, Json.map("chunks", n));
            return null;
        });
    }
}
