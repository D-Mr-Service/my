package com.exchange.dmr.cn.agent.extension;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.*;
import java.util.concurrent.Semaphore;

import static com.exchange.dmr.cn.agent.sdk.ProjectClient.*;

/**
 * Loopback only. Revocation closes the old channel. A lost reply never causes retransmission.
 */
public final class ProjectHub implements AutoCloseable {
    public interface Publish {
        void accept(List<ProjectExtension> peers) throws Exception;
    }

    public interface Storage {
        Map<String, Object> load() throws Exception;

        void save(Map<String, Object> grants) throws Exception;
    }

    public interface Admit {
        void check(String id) throws Exception;
    }

    private final Admit quota;
    private final Storage storage;
    private final Map<String, Object> grants;
    private final Map<String, Peer> peers = new TreeMap<>();
    private final ServerSocket server;
    private final Publish publish;
    private final Semaphore slots = new Semaphore(48);
    private volatile boolean closed;

    public ProjectHub(int port, Storage storage, Publish publish) throws Exception {
        this(port, id -> {
        }, storage, publish);
    }

    public ProjectHub(int port, Admit quota, Storage storage, Publish publish) throws Exception {
        this.quota = quota;
        this.publish = publish;
        this.storage = storage;
        grants = new TreeMap<>(storage.load());
        server = new ServerSocket(port, 16, InetAddress.getByName("127.0.0.1"));
        Thread.startVirtualThread(() -> {
            while (!closed) try {
                Socket s = server.accept();
                if (!slots.tryAcquire()) {
                    s.close();
                    continue;
                }
                Thread.startVirtualThread(() -> {
                    try (s) {
                        accept(s);
                    } catch (Exception e) {
                        if (!closed) System.err.println("Project connection closed: " + e.getClass().getSimpleName());
                    } finally {
                        slots.release();
                    }
                });
            } catch (IOException e) {
                if (!closed) close();
            }
        });
    }

    public int port() {
        return server.getLocalPort();
    }

    private static String id(String id) {
        if (!id.matches("[a-z][a-z0-9-]{0,30}")) throw new IllegalArgumentException("Project id");
        return id;
    }

    public synchronized Map<String, Object> change(String id, String action, boolean writes) throws Exception {
        id(id);
        var next = new TreeMap<>(grants);
        var result = Json.map("id", id, "action", action);
        switch (action) {
            case "pair" -> {
                if (grants.containsKey(id) || grants.size() >= 32)
                    throw new IllegalArgumentException("Already paired or full");
                byte[] b = new byte[32];
                new java.security.SecureRandom().nextBytes(b);
                String token = HexFormat.of().formatHex(b);
                next.put(id, Json.map("key", digest(token), "writes", writes, "enabled", true));
                result.put("token", token);
            }
            case "remove" -> next.remove(id);
            case "enable", "disable" -> {
                var item = new TreeMap<>(Json.obj(next.get(id)));
                item.put("enabled", action.equals("enable"));
                next.put(id, item);
            }
            default -> throw new IllegalArgumentException();
        }
        storage.save(next);
        grants.clear();
        grants.putAll(next);
        Peer old = peers.remove(id);
        if (old != null) {
            old.shutdown();
            refresh();
        }
        return result;
    }

    public synchronized List<Object> list() {
        List<Object> rows = new ArrayList<>();
        grants.forEach((id, g) -> {
            var p = peers.get(id);
            var v = Json.obj(g);
            rows.add(Json.map("id", id, "online", p != null, "version", p == null ? "" : p.version, "enabled", v.get("enabled"), "writes", v.get("writes"),
                    "tools", p == null ? List.of() : p.tools.stream().map(Tool::id).toList(), "skills", p == null ? List.of() : List.copyOf(p.skills.keySet())));
        });
        return rows;
    }

    private void refresh() throws Exception {
        publish.accept(new ArrayList<ProjectExtension>(peers.values()));
    }

    private void accept(Socket s) throws Exception {
        s.setSoTimeout(5000);
        s.setTcpNoDelay(true);
        var hello = read(s);
        String id = id(Json.str(hello, "id"));
        Map<String, Object> g;
        synchronized (this) {
            g = Json.obj(grants.get(id));
            if (!Boolean.TRUE.equals(g.get("enabled")) || peers.containsKey(id)) return;
        }
        String n = UUID.randomUUID().toString(), key = Json.str(g, "key");
        write(s, Json.map("nonce", n, "proof", mac(key, "host/" + Json.str(hello, "nonce") + "/" + n)));
        var auth = read(s);
        String doc = Json.str(auth, "doc");
        if (!equal(mac(key, "app/" + n + "/" + doc), Json.str(auth, "proof"))) return;
        var m = Json.obj(Json.parse(doc));
        if (!id.equals(m.get("id"))) return;
        var p = new Peer(s, id, m, Boolean.TRUE.equals(g.get("writes")));
        synchronized (this) {
            if (closed || g != grants.get(id) || peers.putIfAbsent(id, p) != null) return;
            try {
                refresh();
            } catch (Exception e) {
                peers.remove(id);
                throw e;
            }
        }
        try {
            while (!closed && !s.isClosed()) {
                p.exchange(Json.map("ping", true), 5000);
                Thread.sleep(3000);
            }
        } finally {
            synchronized (this) {
                if (peers.remove(id, p)) refresh();
            }
        }
    }

    public synchronized void close() {
        closed = true;
        try {
            server.close();
        } catch (IOException ignored) {
        }
        peers.values().forEach(Peer::shutdown);
        peers.clear();
    }

    private final class Peer implements ProjectExtension {
        final String id, version;
        final Socket socket;
        final Map<String, String> skills = new TreeMap<>();
        final List<Tool> tools = new ArrayList<>();

        Peer(Socket s, String id, Map<String, Object> m, boolean writes) {
            this.id = id;
            socket = s;
            version = Json.str(m, "version");
            if (version.length() > 60) throw new IllegalArgumentException();
            Json.obj(m.get("skills")).forEach((k, v) -> skills.put("project-" + id + "-" + k, (String) v));
            var entries = (List<?>) m.get("tools");
            if (entries.size() > 80 || skills.size() > 32) throw new IllegalArgumentException();
            for (var entry : entries) {
                var spec = Json.obj(entry);
                String name = Json.str(spec, "name");
                boolean readOnly = Boolean.TRUE.equals(spec.get("read"));
                if (!writes && !readOnly) continue;
                var args = new LinkedHashMap<String, String>();
                for (Object a : (List<?>) spec.get("args")) {
                    String k = (String) a;
                    if (!k.matches("[A-Za-z][A-Za-z0-9_]{0,59}") || args.put(k, k) != null)
                        throw new IllegalArgumentException();
                }
                tools.add(Tools.of("project." + id + "." + name, Json.str(spec, "description"), Map.copyOf(args),
                        readOnly ? Tool.Effect.READ_ONLY : Tool.Effect.WRITE, a -> Json.write(exchange(Json.map("name", name, "args", a), 30000).get("result"))));
            }
        }

        public String id() {
            return id;
        }

        public Collection<Tool> tools() {
            return tools;
        }

        public Map<String, String> skills() {
            return skills;
        }

        void shutdown() {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }

        synchronized Map<String, Object> exchange(Map<String, Object> msg, int timeout) throws Exception {
            if (!msg.containsKey("ping")) quota.check(id);
            String call = UUID.randomUUID().toString();
            msg.put("call", call);
            try {
                socket.setSoTimeout(timeout);
                write(socket, msg);
                var result = read(socket);
                if (!call.equals(result.get("call")) || !Boolean.TRUE.equals(result.get("ok")))
                    throw new IOException("Unconfirmed project response");
                return result;
            } catch (Exception e) {
                shutdown();
                throw e;
            }
        }
    }
}
