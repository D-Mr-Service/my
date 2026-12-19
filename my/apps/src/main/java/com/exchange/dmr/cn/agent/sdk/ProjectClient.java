package com.exchange.dmr.cn.agent.sdk;

import com.exchange.dmr.cn.agent.api.Json;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/**
 * JDK 21. One client per trusted process. All commands come from the paired local service.
 */
public final class ProjectClient implements AutoCloseable {
    @Retention(RetentionPolicy.RUNTIME)
    @Target(ElementType.METHOD)
    public @interface AgentTool {
        String name();

        String description();

        String[] args() default {};

        boolean readOnly() default false;
    }

    private record Binding(Object target, Method method, List<String> names) {
    }

    private final Map<String, Binding> methods = new TreeMap<>();
    private final Map<String, Object> manifest;
    private final String token;
    private final int port;
    private volatile Socket socket;
    private volatile boolean closed;
    private final Thread worker;

    public ProjectClient(int port, String id, String version, String token, Map<String, String> skills, Object... beans) {
        this.port = port;
        this.token = Objects.requireNonNull(token);
        var tools = new ArrayList<Object>();
        for (Object bean : beans)
            for (Method m : bean.getClass().getMethods()) {
                AgentTool a = m.getAnnotation(AgentTool.class);
                if (a == null) continue;
                var args = List.of(a.args());
                if (m.getParameterCount() != args.size() || new HashSet<>(args).size() != args.size()
                        || Arrays.stream(m.getParameterTypes()).anyMatch(t -> t != String.class)
                        || methods.putIfAbsent(a.name(), new Binding(bean, m, args)) != null)
                    throw new IllegalArgumentException("Duplicate tool or wrong string arguments");
                tools.add(Json.map("name", a.name(), "description", a.description(), "args", args, "read", a.readOnly()));
            }
        manifest = Json.map("id", id, "version", version, "skills", Map.copyOf(skills), "tools", tools);
        worker = Thread.ofPlatform().daemon(true).name("agent-project-" + id).start(this::run);
    }

    public static String digest(String token) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
    }

    public static String mac(String key, String data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(HexFormat.of().parseHex(key), "HmacSHA256"));
        return HexFormat.of().formatHex(m.doFinal(data.getBytes(StandardCharsets.UTF_8)));
    }

    public static boolean equal(String a, String b) {
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    public static void write(Socket s, Map<String, Object> data) throws IOException {
        byte[] bytes = Json.write(data).getBytes(StandardCharsets.UTF_8);
        if (bytes.length > 262144) throw new IOException("Project frame too large");
        var out = new DataOutputStream(s.getOutputStream());
        out.writeInt(bytes.length);
        out.write(bytes);
        out.flush();
    }

    public static Map<String, Object> read(Socket s) throws IOException {
        var in = new DataInputStream(s.getInputStream());
        int n = in.readInt();
        if (n < 2 || n > 262144) throw new IOException("Project frame bounds");
        byte[] bytes = new byte[n];
        in.readFully(bytes);
        return Json.obj(Json.parse(new String(bytes, StandardCharsets.UTF_8)));
    }

    private void run() {
        while (!closed) {
            try (Socket s = new Socket(Proxy.NO_PROXY)) {
                socket = s;
                if (closed) return;
                s.connect(new InetSocketAddress("127.0.0.1", port), 3000);
                s.setSoTimeout(15000);
                String c = UUID.randomUUID().toString(), key = digest(token);
                write(s, Json.map("id", manifest.get("id"), "nonce", c));
                var reply = read(s);
                String n = Json.str(reply, "nonce");
                if (!equal(mac(key, "host/" + c + "/" + n), Json.str(reply, "proof")))
                    throw new IOException("Pairing failed");
                String doc = Json.write(manifest);
                write(s, Json.map("doc", doc, "proof", mac(key, "app/" + n + "/" + doc)));
                while (!closed) {
                    var msg = read(s);
                    String call = Json.str(msg, "call");
                    if (msg.containsKey("ping")) {
                        write(s, Json.map("call", call, "ok", true));
                        continue;
                    }
                    Object output;
                    try {
                        var b = Objects.requireNonNull(methods.get(Json.str(msg, "name")));
                        var args = Json.obj(msg.get("args"));
                        if (!args.keySet().equals(new HashSet<>(b.names()))) throw new IllegalArgumentException();
                        output = b.method().invoke(b.target(), b.names().stream().map(k -> Json.str(args, k)).toArray());
                    } catch (Exception e) {
                        write(s, Json.map("call", call, "ok", false));
                        continue;
                    }
                    write(s, Json.map("call", call, "ok", true, "result", output));
                }
            } catch (Exception error) {
                if (!closed) try {
                    Thread.sleep(3000);
                } catch (InterruptedException e) {
                    return;
                }
            }
        }
    }

    public void close() {
        closed = true;
        worker.interrupt();
        try {
            if (socket != null) socket.close();
        } catch (IOException ignored) {
        }
    }
}
