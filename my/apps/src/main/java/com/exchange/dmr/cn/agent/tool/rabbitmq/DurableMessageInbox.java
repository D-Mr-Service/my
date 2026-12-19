package com.exchange.dmr.cn.agent.tool.rabbitmq;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointCipher;

import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Commit encrypted message before acknowledging broker delivery. Dedup uses queue/message ID.
 * Same ID with different bytes is a conflict, not a duplicate to acknowledge.
 */
public final class DurableMessageInbox {
    private final ManagedRecords records;
    private final CheckpointCipher cipher;
    private final String scope;
    private static final ManagedRecords.Kind KIND = ManagedRecords.Kind.MESSAGE_RECEIPT;

    public record Receipt(String id, boolean duplicate) {
    }

    public DurableMessageInbox(ManagedRecords records, CheckpointCipher cipher, String scope) {
        this.records = Objects.requireNonNull(records);
        this.cipher = Objects.requireNonNull(cipher);
        this.scope = scope + ":amqp-inbox";
    }

    public Receipt accept(String queue, String messageId, byte[] body) throws Exception {
        if (queue == null || queue.isBlank() || queue.length() > 250 || messageId == null || messageId.isBlank() || messageId.length() > 250 || body == null || body.length > 16000)
            throw new IllegalArgumentException("Durable message requires bounded body and stable message ID");
        String key = TranslationService.digest(Json.write(List.of(queue, messageId)));
        String encoded = Base64.getEncoder().encodeToString(body);
        return records.locked(KIND, s -> {
            var old = s.get(key);
            if (old != null) {
                var previous = decode(key, old);
                if (!queue.equals(previous.get("queue")) || !messageId.equals(previous.get("messageId")) || !encoded.equals(previous.get("bodyBase64")))
                    throw new IllegalStateException("Message identity conflict");
                return new Receipt(key, true);
            }
            var privateData = Json.map("queue", queue, "messageId", messageId, "bodyBase64", encoded);
            String envelope = cipher.seal(scope, key, 1, privateData);
            s.put(key, Json.map("id", key, "createdAt", System.currentTimeMillis(), "envelope", envelope));
            return new Receipt(key, false);
        });
    }

    private Map<String, Object> decode(String key, Map<String, Object> stored) throws Exception {
        String envelope = Json.str(stored, "envelope");
        if (!Json.obj(Json.parse(envelope)).containsKey("checkpointFormat"))
            throw new IllegalStateException("Encrypted message required");
        return CheckpointCipher.read(cipher, scope, key, 1, envelope);
    }

    public String read(String id) throws Exception {
        if (!id.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Message receipt ID");
        var row = records.get(KIND, id);
        if (row == null) throw new IllegalArgumentException("Message receipt missing");
        return Json.write(decode(id, row));
    }

    public String list(int offset, int limit) throws Exception {
        var rows = records.page(KIND, offset, limit);
        return Json.write(rows.stream().map(r -> Json.map("id", r.get("id"), "createdAt", r.get("createdAt"))).toList());
    }
}
