package com.exchange.dmr.cn.agent.security.data;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy;
import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.*;

/**
 * Java-only transfer of one protected string between configured data stores. No raw values
 * in model arguments or receipts; no arbitrary HTTP/MCP destination or message publishing.
 */
public final class ProtectedTransfer {
    private final AiDataGuard guard;

    public ProtectedTransfer(AiDataGuard guard) {
        this.guard = Objects.requireNonNull(guard);
    }

    private record Endpoint(String kind, String resource, String id, String field, String ttl) {
        String selector() {
            return switch (kind) {
                case "REDIS_STRING" -> resource;
                case "REDIS_HASH", "POSTGRES_TEXT", "ES_FIELD", "MQ_RECEIPT" -> field;
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        String readTool() {
            return switch (kind) {
                case "REDIS_STRING" -> "redis.get";
                case "REDIS_HASH" -> "redis.hget";
                case "POSTGRES_TEXT" -> "db.get";
                case "MQ_RECEIPT" -> "amqp.inbox_read";
                case "ES_FIELD" -> "es.document_get";
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        Map<String, Object> readArgs() {
            return switch (kind) {
                case "REDIS_STRING" -> Json.map("key", resource);
                case "REDIS_HASH" -> Json.map("key", resource, "field", field);
                case "POSTGRES_TEXT" -> Json.map("table", resource, "id", id);
                case "MQ_RECEIPT" -> Json.map("id", id);
                case "ES_FIELD" -> Json.map("index", resource, "id", id);
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        String writeTool() {
            return switch (kind) {
                case "REDIS_STRING" -> "redis.set";
                case "REDIS_HASH" -> "redis.hset";
                case "POSTGRES_TEXT" -> "db.put";
                case "ES_FIELD" -> "es.document_update";
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        Map<String, Object> writeArgs(String value) {
            return switch (kind) {
                case "REDIS_STRING" -> Json.map("key", resource, "ttl", ttl, "value", value);
                case "REDIS_HASH" -> Json.map("key", resource, "field", field, "value", value);
                case "POSTGRES_TEXT" ->
                        Json.map("table", resource, "id", id, "values", Json.write(Json.map(field, value)), "types", Json.write(Json.map(field, "TEXT")));
                case "ES_FIELD" -> Json.map("index", resource, "id", id, "fields", Json.write(Json.map(field, value)));
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        Object extract(String raw) {
            Object parsed = Json.parse(raw);
            return switch (kind) {
                case "REDIS_STRING", "REDIS_HASH" -> parsed;
                case "POSTGRES_TEXT" -> {
                    if (!(parsed instanceof List<?> rows) || rows.size() != 1)
                        throw new IllegalArgumentException("Source row not unique");
                    yield Json.obj(rows.getFirst()).get(field);
                }
                case "MQ_RECEIPT" -> {
                    byte[] bytes = Base64.getDecoder().decode(Json.str(Json.obj(parsed), "bodyBase64"));
                    if (bytes.length > 16000) throw new IllegalArgumentException("Message body bounds");
                    try {
                        String body = java.nio.charset.StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
                        yield Json.obj(Json.parse(body)).get(field);
                    } catch (java.nio.charset.CharacterCodingException invalid) {
                        throw new IllegalArgumentException("Invalid message encoding");
                    }
                }
                case "ES_FIELD" -> Json.obj(Json.obj(parsed).get("_source")).get(field);
                default -> throw new IllegalArgumentException("Endpoint");
            };
        }

        boolean same(Endpoint other) {
            return kind.equals(other.kind) && resource.equals(other.resource) && id.equals(other.id) && field.equals(other.field);
        }
    }

    private static String bounded(String v) {
        if (v == null || v.isBlank() || v.length() > 200 || v.chars().anyMatch(c -> c < 32) || v.contains(AiDataGuard.MASK) || v.contains(AiDataGuard.WITHHELD))
            throw new IllegalArgumentException("Endpoint selector");
        return v;
    }

    private static Endpoint endpoint(String json, boolean destination) {
        if (json.length() > 2000) throw new IllegalArgumentException("Endpoint bounds");
        var doc = Json.obj(Json.parse(json));
        String kind = Json.str(doc, "kind");
        return switch (kind) {
            case "MQ_RECEIPT" -> {
                if (destination || !doc.keySet().equals(Set.of("kind", "id", "field")))
                    throw new IllegalArgumentException("Read-only message endpoint");
                String id = Json.str(doc, "id"), field = Json.str(doc, "field");
                if (!id.matches("[a-f0-9]{64}") || !field.matches("[a-zA-Z][a-zA-Z0-9_-]{0,79}"))
                    throw new IllegalArgumentException("Message selector");
                yield new Endpoint(kind, "", id, field, "");
            }
            case "REDIS_STRING" -> {
                if (!doc.keySet().equals(destination ? Set.of("kind", "key", "ttl") : Set.of("kind", "key")))
                    throw new IllegalArgumentException("Endpoint shape");
                String ttl = destination ? String.valueOf(Json.num(doc, "ttl")) : "";
                if (destination && (Integer.parseInt(ttl) < 1 || Integer.parseInt(ttl) > 3600))
                    throw new IllegalArgumentException("TTL");
                yield new Endpoint(kind, bounded(Json.str(doc, "key")), "", "", ttl);
            }
            case "REDIS_HASH" -> {
                if (!doc.keySet().equals(Set.of("kind", "key", "field")))
                    throw new IllegalArgumentException("Endpoint shape");
                yield new Endpoint(kind, bounded(Json.str(doc, "key")), "", bounded(Json.str(doc, "field")), "");
            }
            case "POSTGRES_TEXT", "ES_FIELD" -> {
                String resource = kind.equals("POSTGRES_TEXT") ? "table" : "index";
                if (!doc.keySet().equals(Set.of("kind", resource, "id", "field")))
                    throw new IllegalArgumentException("Endpoint shape");
                String field = Json.str(doc, "field");
                if (!field.matches("[a-zA-Z][a-zA-Z0-9_-]{0,79}") || Set.of("row_id", "tenant_id").contains(field))
                    throw new IllegalArgumentException("Endpoint field");
                yield new Endpoint(kind, com.exchange.dmr.cn.agent.tool.api.ResourceArguments.name(Json.str(doc, resource)), bounded(Json.str(doc, "id")), field, "");
            }
            default -> throw new IllegalArgumentException("Unsupported protected endpoint");
        };
    }

    public String copy(String task, String source, String target, CapabilityRegistry registry) throws Exception {
        Endpoint from, to;
        String secret;
        CapabilityRegistry.Invocation put;
        try {
            if (!task.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("Task");
            from = endpoint(source, false);
            to = endpoint(target, true);
            var policy = guard.policy();
            if (from.same(to) || !policy.matches(from.selector()) || !policy.matches(to.selector()))
                throw new IllegalArgumentException("Protected selectors required");
            if (registry.staticContract(from.readTool(), from.readArgs().keySet()) != Tool.Effect.READ_ONLY || registry.staticContract(to.readTool(), to.readArgs().keySet()) != Tool.Effect.READ_ONLY || registry.staticContract(to.writeTool(), to.writeArgs("contract-check").keySet()) != Tool.Effect.WRITE)
                throw new IllegalArgumentException("Protected adapter contract");
            registry.prepareProtected(to.writeTool(), to.writeArgs("contract-check"));
            Object value = from.extract(registry.prepareProtected(from.readTool(), from.readArgs()).execute());
            if (!(value instanceof String s) || s.isEmpty() || s.length() > 16000 || s.indexOf(0) >= 0 || s.equals(AiDataGuard.MASK) || s.equals(AiDataGuard.WITHHELD) || s.codePoints().anyMatch(c -> c >= 0xd800 && c <= 0xdfff))
                throw new IllegalArgumentException("Protected source unavailable");
            secret = s;
            if (AiDataGuard.WITHHELD.equals(policy.filter(Json.write(Json.map(from.selector(), secret)))))
                throw new IllegalStateException("Sensitive registry unavailable");
            if (guard.policy().revision() != policy.revision()) throw new IllegalStateException("Redaction changed");
            put = registry.prepareProtected(to.writeTool(), to.writeArgs(secret));
        } catch (Exception failure) {
            throw new RepairPolicy.NoEffect("PROTECTED_TRANSFER_NOT_EXECUTED");
        }
        try {
            put.execute();
        } catch (Exception failure) {
            throw new IllegalStateException("PROTECTED_TRANSFER_WRITE_UNKNOWN");
        }
        try {
            if (!secret.equals(to.extract(registry.prepareProtected(to.readTool(), to.readArgs()).execute())))
                throw new IllegalStateException("Protected comparison mismatch");
        } catch (Exception failure) {
            throw new IllegalStateException("PROTECTED_TRANSFER_VERIFY_UNKNOWN");
        }
        return Json.write(Json.map("state", "RETURNED", "verification", "PROTECTED_VALUE_MATCHED_BY_READBACK", "sourceKind", from.kind(), "targetKind", to.kind()));
    }
}
