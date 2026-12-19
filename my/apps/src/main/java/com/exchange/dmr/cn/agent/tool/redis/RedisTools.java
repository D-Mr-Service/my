package com.exchange.dmr.cn.agent.tool.redis;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.*;

import static com.exchange.dmr.cn.agent.tool.api.ResourceArguments.*;

/**
 * Bounded RESP2 commands, tenant key prefix and operator-configured connection.
 */
public final class RedisTools {
    private final String host, user, password, prefix;
    private final int port, db;
    private final boolean tls;

    public RedisTools(String host, int port, String user, String password, int db, String prefix, boolean tls) {
        if (prefix.isBlank() || prefix.length() > 100 || port < 1 || port > 65535 || db < 0)
            throw new IllegalArgumentException("Redis config");
        this.host = host;
        this.port = port;
        this.user = user;
        this.password = password;
        this.db = db;
        this.prefix = prefix;
        this.tls = tls;
    }

    private String key(String s) {
        if (s.isBlank() || s.length() > 200 || s.chars().anyMatch(c -> c < 32))
            throw new IllegalArgumentException("Invalid key");
        return prefix + s;
    }

    private Object run(String... args) throws Exception {
        try (Socket raw = new Socket()) {
            raw.connect(new InetSocketAddress(host, port), 5000);
            raw.setSoTimeout(5000);
            Socket s = raw;
            if (tls) {
                var ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(raw, host, port, true);
                var params = ssl.getSSLParameters();
                params.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(params);
                ssl.startHandshake();
                s = ssl;
            }
            try (var in = new BufferedInputStream(s.getInputStream()); var out = s.getOutputStream()) {
                if (!password.isEmpty()) {
                    if (user.isEmpty()) command(in, out, "AUTH", password);
                    else command(in, out, "AUTH", user, password);
                }
                if (db != 0) command(in, out, "SELECT", Integer.toString(db));
                return command(in, out, args);
            }
        }
    }

    private static Object command(InputStream in, OutputStream out, String... args) throws IOException {
        out.write(("*" + args.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String a : args) {
            byte[] b = a.getBytes(StandardCharsets.UTF_8);
            out.write(("$" + b.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            out.write(b);
            out.write(new byte[]{13, 10});
        }
        out.flush();
        return parse(in, 0, new int[]{250000});
    }

    private static String line(InputStream in, int[] remaining) throws IOException {
        var b = new ByteArrayOutputStream();
        while (true) {
            int c = in.read();
            if (c < 0 || --remaining[0] < 0) throw new IOException("RESP response truncated/too large");
            if (c == 13) {
                if (in.read() != 10) throw new IOException("RESP newline");
                return b.toString(StandardCharsets.UTF_8);
            }
            b.write(c);
        }
    }

    public static final class Rejected extends IOException {
        private final String code;

        Rejected(String response) {
            super("Redis rejected command");
            String c = response.split(" ", 2)[0];
            code = Set.of("ERR", "WRONGTYPE", "NOAUTH", "WRONGPASS", "NOPERM", "OOM", "BUSY", "READONLY", "LOADING", "MOVED", "ASK").contains(c) ? c : "ERR";
        }

        public String code() {
            return code;
        }
    }

    private static Object parse(InputStream in, int d, int[] budget) throws IOException {
        if (d > 5) throw new IOException("RESP nesting");
        int c = in.read();
        String line = line(in, budget);
        return switch (c) {
            case '+' -> line;
            case '-' -> throw new Rejected(line);
            case ':' -> Long.parseLong(line);
            case '$' -> {
                int n = Integer.parseInt(line);
                if (n == -1) yield null;
                if (n < 0 || n > budget[0]) throw new IOException("RESP bulk limit");
                budget[0] -= n;
                byte[] b = in.readNBytes(n);
                if (b.length != n || in.read() != 13 || in.read() != 10) throw new IOException("RESP truncated");
                yield new String(b, StandardCharsets.UTF_8);
            }
            case '*' -> {
                int n = Integer.parseInt(line);
                if (n == -1) yield null;
                if (n < 0 || n > 1000) throw new IOException("RESP array limit");
                var a = new ArrayList<>();
                for (int i = 0; i < n; i++) a.add(parse(in, d + 1, budget));
                yield a;
            }
            default -> throw new IOException("RESP type");
        };
    }

    public Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(Tools.of("redis.get", "Read tenant Redis key", Map.of("key", "relative key"), Tool.Effect.READ_ONLY, a -> Json.write(run("GET", key(a.get("key"))))));
        t.add(Tools.of("redis.ttl", "Get tenant Redis key TTL", Map.of("key", "relative key"), Tool.Effect.READ_ONLY, a -> Json.write(run("TTL", key(a.get("key"))))));
        t.add(Tools.of("redis.exists", "Check Redis key", Map.of("key", "relative key"), Tool.Effect.READ_ONLY, a -> Json.write(run("EXISTS", key(a.get("key"))))));
        if (writes) {
            t.add(Tools.of("redis.set", "Write tenant Redis key with expiration", Map.of("key", "relative key", "value", "value", "ttl", "seconds 1..86400"), Tool.Effect.WRITE, a -> {
                int ttl = Integer.parseInt(a.get("ttl"));
                if (ttl < 1 || ttl > 86400) throw new IllegalArgumentException("TTL range");
                return Json.write(run("SET", key(a.get("key")), a.get("value"), "EX", Integer.toString(ttl)));
            }));
            t.add(Tools.of("redis.delete", "Delete exact tenant Redis key", Map.of("key", "relative key"), Tool.Effect.WRITE, a -> Json.write(run("DEL", key(a.get("key"))))));
        }
        t.add(read("redis.health", "Redis PING", Map.of(), a -> Json.write(run("PING"))));
        t.add(read("redis.info", "Redis server memory, stats or clients information", Map.of("section", "memory/stats/clients/server/replication"), a -> {
            String section = a.get("section");
            if (!Set.of("memory", "stats", "clients", "server", "replication").contains(section))
                throw new IllegalArgumentException("Info section");
            return Json.write(run("INFO", section));
        }));
        t.add(read("redis.scan", "Scan tenant keys only; continue returned cursor until zero", Map.of("cursor", "decimal cursor, start 0", "count", "1..100"), a -> {
            String cursor = a.get("cursor");
            if (!cursor.matches("[0-9]{1,20}")) throw new IllegalArgumentException("Cursor");
            var result = (List<?>) run("SCAN", cursor, "MATCH", prefix + "*", "COUNT", Integer.toString(integer(a.get("count"), 1, 100)));
            var keys = ((List<?>) result.get(1)).stream().map(String::valueOf).filter(k -> k.startsWith(prefix)).map(k -> k.substring(prefix.length())).toList();
            return Json.write(Json.map("cursor", result.get(0), "keys", keys));
        }));
        t.add(read("redis.type", "Inspect exact tenant key type", Map.of("key", "relative key"), a -> Json.write(run("TYPE", key(a.get("key"))))));
        t.add(read("redis.hget", "Read hash field", Map.of("key", "relative key", "field", "field"), a -> Json.write(run("HGET", key(a.get("key")), a.get("field")))));
        t.add(read("redis.hscan", "Page hash fields", Map.of("key", "relative key", "cursor", "decimal cursor"), a -> Json.write(run("HSCAN", key(a.get("key")), cursor(a.get("cursor")), "COUNT", "50"))));
        t.add(read("redis.lrange", "Read bounded list range", Map.of("key", "relative key", "start", "offset 0..1000000", "count", "1..100"), a -> {
            int start = integer(a.get("start"), 0, 1000000);
            return Json.write(run("LRANGE", key(a.get("key")), Integer.toString(start), Integer.toString(start + integer(a.get("count"), 1, 100) - 1)));
        }));
        t.add(read("redis.sscan", "Page set members", Map.of("key", "relative key", "cursor", "decimal cursor"), a -> Json.write(run("SSCAN", key(a.get("key")), cursor(a.get("cursor")), "COUNT", "50"))));
        t.add(read("redis.zrange", "Read bounded sorted-set range with scores", Map.of("key", "relative key", "start", "offset", "count", "1..100"), a -> {
            int start = integer(a.get("start"), 0, 1000000);
            return Json.write(run("ZRANGE", key(a.get("key")), Integer.toString(start), Integer.toString(start + integer(a.get("count"), 1, 100) - 1), "WITHSCORES"));
        }));
        if (writes) {
            var casContract = new ToolContract(Map.of("key", ToolContract.required(ToolContract.Type.STRING, "relative existing hash key"), "field", ToolContract.required(ToolContract.Type.STRING, "existing hash field"), "expected", ToolContract.required(ToolContract.Type.STRING, "exact current non-sensitive value"), "replacement", ToolContract.required(ToolContract.Type.STRING, "new non-sensitive value")));
            t.add(Tools.reversible("redis.compare_hash", "Atomically replace existing hash field only when exact old value matches; preserve TTL. Supports checked inverse in workflow.", casContract, a -> {
                String field = (String) a.get("field"), expected = (String) a.get("expected"), replacement = (String) a.get("replacement");
                if (field.isBlank() || field.length() > 200 || expected.equals(replacement))
                    throw new com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect("CAS_INPUT_INVALID");
                Object result = run("EVAL", "if redis.call('HGET',KEYS[1],ARGV[1]) ~= ARGV[2] then return 0 end redis.call('HSET',KEYS[1],ARGV[1],ARGV[3]); return 1", "1", key((String) a.get("key")), field, expected, replacement);
                if (Long.valueOf(0).equals(result))
                    throw new com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect("CAS_CONFLICT");
                if (!Long.valueOf(1).equals(result)) throw new IllegalStateException("CAS outcome unknown");
                return Json.write(Json.map("status", "ATOMIC_COMPARE_REPLACED", "verified", true));
            }, a -> Json.map("key", a.get("key"), "field", a.get("field"), "expected", a.get("replacement"), "replacement", a.get("expected"))));
            t.add(write("redis.set_value", "Set string, ttl 0 means persistent", Map.of("key", "relative key", "value", "string", "ttl", "0..2147483647 seconds"), a -> {
                int ttl = integer(a.get("ttl"), 0, Integer.MAX_VALUE);
                return Json.write(ttl == 0 ? run("SET", key(a.get("key")), a.get("value")) : run("SET", key(a.get("key")), a.get("value"), "EX", Integer.toString(ttl)));
            }));
            t.add(write("redis.expire", "Set key expiration", Map.of("key", "relative key", "ttl", "positive seconds"), a -> Json.write(run("EXPIRE", key(a.get("key")), Integer.toString(integer(a.get("ttl"), 1, Integer.MAX_VALUE))))));
            t.add(write("redis.persist", "Remove expiration", Map.of("key", "relative key"), a -> Json.write(run("PERSIST", key(a.get("key"))))));
            t.add(write("redis.rename", "Rename without overwriting destination", Map.of("key", "relative key", "newKey", "relative destination"), a -> Json.write(run("RENAMENX", key(a.get("key")), key(a.get("newKey"))))));
            t.add(write("redis.hset", "Create or update hash field", Map.of("key", "relative key", "field", "field", "value", "value"), a -> Json.write(run("HSET", key(a.get("key")), a.get("field"), a.get("value")))));
            t.add(write("redis.hdel", "Delete hash field", Map.of("key", "relative key", "field", "field"), a -> Json.write(run("HDEL", key(a.get("key")), a.get("field")))));
            t.add(write("redis.rpush", "Append list value", Map.of("key", "relative key", "value", "value"), a -> Json.write(run("RPUSH", key(a.get("key")), a.get("value")))));
            t.add(write("redis.lpop", "Remove and return first list value", Map.of("key", "relative key"), a -> Json.write(run("LPOP", key(a.get("key"))))));
            t.add(write("redis.lset", "Update existing list position", Map.of("key", "relative key", "index", "list index", "value", "value"), a -> Json.write(run("LSET", key(a.get("key")), Integer.toString(integer(a.get("index"), 0, 1000000)), a.get("value")))));
            t.add(write("redis.sadd", "Add set member", Map.of("key", "relative key", "value", "member"), a -> Json.write(run("SADD", key(a.get("key")), a.get("value")))));
            t.add(write("redis.srem", "Remove set member", Map.of("key", "relative key", "value", "member"), a -> Json.write(run("SREM", key(a.get("key")), a.get("value")))));
            t.add(write("redis.zadd", "Add or update sorted set member", Map.of("key", "relative key", "score", "finite number", "value", "member"), a -> {
                double score = Double.parseDouble(a.get("score"));
                if (!Double.isFinite(score)) throw new IllegalArgumentException("Score");
                return Json.write(run("ZADD", key(a.get("key")), Double.toString(score), a.get("value")));
            }));
            t.add(write("redis.zrem", "Remove sorted set member", Map.of("key", "relative key", "value", "member"), a -> Json.write(run("ZREM", key(a.get("key")), a.get("value")))));
        }
        return t.stream().map(this::checked).toList();
    }

    private Tool checked(Tool t) {
        var types = new LinkedHashMap<String, ToolContract.Type>();
        for (String k : List.of("ttl", "count", "start", "index"))
            if (t.arguments().containsKey(k)) types.put(k, ToolContract.Type.INTEGER);
        return Tools.checked(Tools.typedFields(t, types), a -> {
            for (String k : List.of("key", "newKey"))
                if (a.containsKey(k)) try {
                    key(a.get(k));
                } catch (IllegalArgumentException e) {
                    throw ToolInputException.invalid(k, "Nonblank relative key, at most 200 characters, no control characters.");
                }
            if (a.containsKey("ttl"))
                number(a, "ttl", t.id().equals("redis.set_value") ? 0 : 1, t.id().equals("redis.set") ? 86400 : Integer.MAX_VALUE);
            if (a.containsKey("index")) number(a, "index", 0, 1000000);
            if (a.containsKey("start")) number(a, "start", 0, 1000000);
            if (a.containsKey("count")) number(a, "count", 1, 100);
            if (a.containsKey("cursor")) try {
                cursor(a.get("cursor"));
            } catch (IllegalArgumentException e) {
                throw ToolInputException.invalid("cursor", "Decimal cursor, initially 0, at most 20 digits.");
            }
            if (a.containsKey("score")) try {
                if (!Double.isFinite(Double.parseDouble(a.get("score")))) throw new IllegalArgumentException();
            } catch (IllegalArgumentException e) {
                throw ToolInputException.invalid("score", "Finite decimal number.");
            }
            if (t.id().equals("redis.info") && !Set.of("memory", "stats", "clients", "server", "replication").contains(a.get("section")))
                throw ToolInputException.invalid("section", "One of memory, stats, clients, server, replication.");
            if (t.id().equals("redis.compare_hash") && (a.get("field").isBlank() || a.get("field").length() > 200 || a.get("expected").equals(a.get("replacement"))))
                throw ToolInputException.invalid("arguments", "Nonempty field up to 200 characters; expected and replacement must differ.");
        });
    }

    private static void number(Map<String, String> a, String k, int min, int max) {
        try {
            integer(a.get(k), min, max);
        } catch (IllegalArgumentException e) {
            throw ToolInputException.invalid(k, "Integer " + min + ".." + max);
        }
    }

    private static String cursor(String value) {
        if (!value.matches("[0-9]{1,20}")) throw new IllegalArgumentException("Cursor");
        return value;
    }
}
