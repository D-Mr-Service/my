package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.Stage.*;

/**
 * Synchronous per-call tunnel. No JVM-global proxy/authenticator, no direct fallback, no redirect/replay.
 */
public final class ProxyWire {
    private ProxyWire() {
    }

    public static final class Scope {
        private final ProxySpec proxy;
        private long handshakeMs = -1;

        public Scope(ProxySpec proxy) {
            this.proxy = proxy;
        }

        public ProxySpec proxy() {
            return proxy;
        }

        public long handshakeMs() {
            return handshakeMs;
        }
    }

    private static final ThreadLocal<Scope> CURRENT = new ThreadLocal<>();

    public static Scope current() {
        return CURRENT.get();
    }

    public static <T> T with(ProxySpec proxy, Callable<T> work) throws Exception {
        return with(new Scope(proxy), work);
    }

    public static <T> T with(Scope scope, Callable<T> work) throws Exception {
        Scope previous = CURRENT.get();
        CURRENT.set(scope);
        try {
            return work.call();
        } finally {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    /**
     * Only thrown before any HTTP request bytes are written to the model endpoint.
     */
    public static final class ProxyFailure extends IOException {
        public ProxyFailure() {
            super("Proxy tunnel unavailable before model send");
        }
    }

    public static final class EndpointPreSend extends IOException {
        public EndpointPreSend() {
            super("Endpoint connection/TLS failed before model request");
        }
    }

    private static final ScheduledExecutorService WATCHDOG = Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "agent-proxy-deadline");
        t.setDaemon(true);
        return t;
    });

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static void send(OutputStream o, byte[] b) throws IOException {
        o.write(b);
        o.flush();
    }

    private static int one(InputStream i) throws IOException {
        int b = i.read();
        if (b < 0) throw new EOFException();
        return b;
    }

    private static byte[] exact(InputStream i, int n) throws IOException {
        byte[] b = i.readNBytes(n);
        if (b.length != n) throw new EOFException();
        return b;
    }

    private static String line(InputStream i) throws IOException {
        var b = new ByteArrayOutputStream();
        for (int n = 0; n < 16384; n++) {
            int c = one(i);
            if (c == '\r') {
                if (one(i) != '\n') throw new IOException("HTTP line framing");
                return b.toString(StandardCharsets.ISO_8859_1);
            }
            if (c == '\n' || c == 0) throw new IOException("HTTP line framing");
            b.write(c);
        }
        throw new IOException("HTTP line too long");
    }

    private record Head(int status, Map<String, List<String>> headers) {
    }

    private static Head head(InputStream i) throws IOException {
        String l = line(i);
        if (!l.matches("HTTP/1\\.[01] [0-9]{3}( .*)?")) throw new IOException("Invalid HTTP response");
        int status = Integer.parseInt(l.substring(9, 12));
        var h = new TreeMap<String, List<String>>(String.CASE_INSENSITIVE_ORDER);
        for (int n = 0; n < 128; n++) {
            l = line(i);
            if (l.isEmpty()) return new Head(status, h);
            int c = l.indexOf(':');
            if (c < 1 || !l.substring(0, c).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+"))
                throw new IOException("Invalid HTTP header");
            h.computeIfAbsent(l.substring(0, c), k -> new ArrayList<>()).add(l.substring(c + 1).strip());
        }
        throw new IOException("Too many HTTP headers");
    }

    private static String first(Head h, String k) {
        return h.headers().getOrDefault(k, List.of("")).getFirst();
    }

    private static String rawHost(URI u) {
        String h = u.getHost();
        return h.startsWith("[") ? h.substring(1, h.length() - 1) : h;
    }

    private static String authority(String h, int port) {
        return (h.contains(":") ? "[" + h + "]" : h) + ":" + port;
    }

    private static SSLSocketFactory defaultFactory() throws IOException {
        try {
            return SSLContext.getDefault().getSocketFactory();
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException("TLS unavailable", e);
        }
    }

    private static Socket tls(Socket socket, String host, int port, int timeoutMs) throws IOException {
        var s = (SSLSocket) defaultFactory().createSocket(socket, host, port, true);
        var p = s.getSSLParameters();
        p.setEndpointIdentificationAlgorithm("HTTPS");
        p.setApplicationProtocols(new String[]{"http/1.1"});
        s.setSSLParameters(p);
        s.setSoTimeout(timeoutMs);
        s.startHandshake();
        return s;
    }

    private static void connect(ProxySpec p, Socket s, String host, int port) throws IOException {
        var i = s.getInputStream();
        var o = s.getOutputStream();
        switch (p.type()) {
            case HTTP, HTTPS -> {
                String a = authority(host, port);
                String auth = p.username().isEmpty() ? "" : "Proxy-Authorization: Basic " + Base64.getEncoder().encodeToString(bytes(p.username() + ":" + p.password())) + "\r\n";
                send(o, bytes("CONNECT " + a + " HTTP/1.1\r\nHost: " + a + "\r\n" + auth + "\r\n"));
                if (head(i).status() != 200) throw new IOException("CONNECT rejected");
            }
            case SOCKS4, SOCKS4A -> {
                var b = new ByteArrayOutputStream();
                b.write(4);
                b.write(1);
                b.write(port >> 8);
                b.write(port);
                if (p.type() == ProxySpec.Type.SOCKS4A) b.writeBytes(new byte[]{0, 0, 0, 1});
                else {
                    var addresses = InetAddress.getAllByName(host);
                    var addr = Arrays.stream(addresses).filter(a -> a instanceof Inet4Address).findFirst().orElseThrow(() -> new IOException("SOCKS4 requires IPv4 target"));
                    b.writeBytes(addr.getAddress());
                }
                b.writeBytes(bytes(p.username()));
                b.write(0);
                if (p.type() == ProxySpec.Type.SOCKS4A) {
                    b.writeBytes(bytes(host));
                    b.write(0);
                }
                send(o, b.toByteArray());
                byte[] r = exact(i, 8);
                if (r[0] != 0 || r[1] != 90) throw new IOException("SOCKS4 rejected");
            }
            case SOCKS5, SOCKS5H -> {
                boolean auth = !p.username().isEmpty();
                send(o, new byte[]{5, 1, (byte) (auth ? 2 : 0)});
                if (one(i) != 5 || one(i) != (auth ? 2 : 0))
                    throw new IOException("SOCKS5 authentication method rejected");
                if (auth) {
                    var b = new ByteArrayOutputStream();
                    byte[] u = bytes(p.username()), pw = bytes(p.password());
                    b.write(1);
                    b.write(u.length);
                    b.writeBytes(u);
                    b.write(pw.length);
                    b.writeBytes(pw);
                    send(o, b.toByteArray());
                    if (one(i) != 1 || one(i) != 0) throw new IOException("SOCKS5 auth failed");
                }
                var b = new ByteArrayOutputStream();
                b.writeBytes(new byte[]{5, 1, 0});
                if (p.type() == ProxySpec.Type.SOCKS5H) {
                    byte[] h = bytes(host);
                    if (h.length > 255) throw new IOException("SOCKS hostname length");
                    b.write(3);
                    b.write(h.length);
                    b.writeBytes(h);
                } else {
                    byte[] ip = InetAddress.getByName(host).getAddress();
                    b.write(ip.length == 4 ? 1 : 4);
                    b.writeBytes(ip);
                }
                b.write(port >> 8);
                b.write(port);
                send(o, b.toByteArray());
                if (one(i) != 5 || one(i) != 0 || one(i) != 0) throw new IOException("SOCKS5 connect rejected");
                int n = switch (one(i)) {
                    case 1 -> 4;
                    case 4 -> 16;
                    case 3 -> one(i);
                    default -> throw new IOException("SOCKS5 response address");
                };
                exact(i, n + 2);
            }
        }
    }

    private static byte[] errorBody(InputStream i, Head h, String method) throws IOException {
        try {
            return LiveText.suppress(() -> body(i, h, 8192, method));
        } catch (Exception e) {
            throw new IOException("Error body", e);
        }
    }

    private static byte[] body(InputStream i, Head h, int limit, String method) throws IOException {
        if (method.equals("HEAD") || h.status() == 204 || h.status() == 304) return new byte[0];
        String te = first(h, "Transfer-Encoding"), cl = first(h, "Content-Length");
        if (!te.isEmpty()) {
            if (!te.equalsIgnoreCase("chunked") || !cl.isEmpty() || h.headers().get("Transfer-Encoding").size() != 1)
                throw new IOException("Unsupported HTTP body framing");
            var b = new ByteArrayOutputStream();
            while (true) {
                String size = line(i).split(";", 2)[0].strip();
                long n;
                try {
                    n = Long.parseLong(size, 16);
                } catch (NumberFormatException e) {
                    throw new IOException("Invalid chunk size");
                }
                if (n < 0 || n > limit - b.size()) throw new IOException("Response too large");
                if (n == 0) {
                    for (int t = 0; t < 128; t++) if (line(i).isEmpty()) return b.toByteArray();
                    throw new IOException("Too many trailers");
                }
                LiveText.read(i, b, (int) n, true);
                if (!line(i).isEmpty()) throw new IOException("Invalid chunk ending");
            }
        }
        if (!cl.isEmpty()) {
            if (h.headers().get("Content-Length").size() != 1) throw new IOException("Duplicate content length");
            long n;
            try {
                n = Long.parseLong(cl);
            } catch (NumberFormatException e) {
                throw new IOException("Invalid content length");
            }
            if (n < 0 || n > limit) throw new IOException("Response too large");
            var buf = new ByteArrayOutputStream();
            LiveText.read(i, buf, (int) n, true);
            return buf.toByteArray();
        }
        var all = new ByteArrayOutputStream();
        LiveText.read(i, all, limit + 1, false);
        byte[] b = all.toByteArray();
        if (b.length > limit) throw new IOException("Response too large");
        return b;
    }

    /**
     * Verify the tunnel and, for HTTPS, the actual target certificate. No provider request bytes.
     */
    public static Map<String, Object> probe(ProxySpec p, URI uri) {
        String stage = "PROXY_CONNECT", host = rawHost(uri);
        int port = uri.getPort() == -1 ? ("https".equals(uri.getScheme()) ? 443 : 80) : uri.getPort();
        long start = System.nanoTime();
        try (Socket raw = new Socket(Proxy.NO_PROXY)) {
            var alarm = WATCHDOG.schedule(() -> {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
            }, 20, TimeUnit.SECONDS);
            try {
                raw.connect(new InetSocketAddress(p.host(), p.port()), 7000);
                raw.setSoTimeout(7000);
                stage = "PROXY_TLS";
                Socket socket = p.type() == ProxySpec.Type.HTTPS ? tls(raw, p.host(), p.port(), 7000) : raw;
                stage = "PROXY_TUNNEL";
                connect(p, socket, host, port);
                if (uri.getScheme().equals("https")) {
                    stage = "TARGET_TLS";
                    tls(socket, host, port, 7000);
                }
                return Map.of("state", "PASS", "ms", (System.nanoTime() - start) / 1000000, "stage", stage, "proxy", p.id(), "protocol", p.type().name());
            } finally {
                alarm.cancel(false);
            }
        } catch (Exception e) {
            return Map.of("state", "FAIL", "stage", stage, "reason", e.getClass().getSimpleName(), "ms", (System.nanoTime() - start) / 1000000);
        }
    }

    public static HttpTransport.Response send(ProxySpec p, URI uri, String method, Map<String, String> headers, String content, int limit) throws Exception {
        if (!method.matches("[A-Z]+")) throw new IllegalArgumentException("HTTP method");
        String host = rawHost(uri);
        int port = uri.getPort() != -1 ? uri.getPort() : uri.getScheme().equals("https") ? 443 : 80;
        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";
        if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
        if (path.chars().anyMatch(c -> c <= 32 || c >= 127)) throw new IllegalArgumentException("HTTP request target");
        byte[] payload = content == null ? new byte[0] : bytes(content);
        var request = new StringBuilder(method + " " + path + " HTTP/1.1\r\nHost: " + authority(host, port) + "\r\nConnection: close\r\nAccept-Encoding: identity\r\nContent-Length: " + payload.length + "\r\n");
        for (var h : headers.entrySet()) {
            if (!h.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || Set.of("host", "connection", "content-length", "transfer-encoding", "proxy-authorization", "proxy-connection", "accept-encoding", "upgrade", "expect").contains(h.getKey().toLowerCase(Locale.ROOT)) || h.getValue().chars().anyMatch(c -> c < 32 || c >= 127))
                throw new IllegalArgumentException("Unsafe HTTP header");
            request.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        request.append("\r\n");
        var configured = ModelTimeouts.current();
        var policy = configured == null ? ModelTimeouts.LEGACY : configured;
        var wire = new AgentTrace.Wire(uri, p == null ? "DIRECT" : p.type().name(), method, payload.length, limit, policy.connectMs(), policy.readMs(), policy.totalMs());
        try (Socket raw = new Socket(Proxy.NO_PROXY)) {
            var timeout = WATCHDOG.schedule(() -> {
                try {
                    raw.close();
                } catch (IOException ignored) {
                }
                wire.watchdog();
            }, policy.totalMs(), TimeUnit.MILLISECONDS);
            Socket tunnel = raw;
            try {
                if (p != null) {
                    long started = System.nanoTime();
                    try {
                        wire.stage(PROXY_TCP_CONNECT);
                        raw.connect(new InetSocketAddress(p.host(), p.port()), policy.connectMs());
                        raw.setSoTimeout(policy.connectMs());
                        if (p.type() == ProxySpec.Type.HTTPS) {
                            wire.stage(PROXY_TLS);
                            tunnel = tls(raw, p.host(), p.port(), policy.connectMs());
                        }
                        wire.stage(PROXY_TUNNEL);
                        connect(p, tunnel, host, port);
                        Scope scope = current();
                        if (scope != null)
                            scope.handshakeMs = Math.max(1, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    } catch (IOException e) {
                        wire.failure(e);
                        throw new ProxyFailure();
                    }
                } else try {
                    wire.stage(TCP_CONNECT);
                    raw.connect(new InetSocketAddress(host, port), policy.connectMs());
                    raw.setSoTimeout(policy.connectMs());
                } catch (IOException e) {
                    wire.failure(e);
                    throw new EndpointPreSend();
                }
                // Target TLS errors are not attributed to the proxy. No target HTTP bytes have been sent,
                // but do not change proxy based on endpoint certificate failure.
                if (uri.getScheme().equals("https")) try {
                    wire.stage(TARGET_TLS);
                    tunnel = tls(tunnel, host, port, policy.connectMs());
                } catch (IOException e) {
                    wire.failure(e);
                    throw new EndpointPreSend();
                }
                if (Thread.currentThread().isInterrupted())
                    throw new com.exchange.dmr.cn.agent.api.Model.Unavailable("Cancelled before provider send");
                tunnel.setSoTimeout(policy.readMs());
                wire.stage(REQUEST_WRITE);
                var o = tunnel.getOutputStream();
                send(o, bytes(request.toString()));
                send(o, payload);
                wire.stage(RESPONSE_HEADERS);
                var i = (InputStream) new BufferedInputStream(tunnel.getInputStream());
                Head h = head(i);
                for (int n = 0; h.status() >= 100 && h.status() < 200 && n < 5; n++) h = head(i);
                if (h.status() >= 100 && h.status() < 200) throw new IOException("Unexpected interim response");
                wire.headers(h.status());
                wire.stage(RESPONSE_BODY);
                i = wire.observeBody(i);
                if (h.status() < 200 || h.status() >= 300) {
                    byte[] err;
                    try {
                        err = errorBody(i, h, method);
                    } catch (IOException e) {
                        wire.failure(e);
                        err = new byte[0];
                    }
                    throw HttpTransport.status(h.status(), h.headers(), new String(err, StandardCharsets.UTF_8));
                }
                if (!first(h, "Content-Encoding").isEmpty() && !first(h, "Content-Encoding").equalsIgnoreCase("identity"))
                    throw new IOException("Unexpected content encoding");
                byte[] response = body(i, h, limit, method);
                wire.done(h.status(), response.length);
                return new HttpTransport.Response(h.status(), new String(response, StandardCharsets.UTF_8), h.headers());
            } catch (Exception e) {
                if (!(e instanceof ProxyFailure) && !(e instanceof EndpointPreSend)) wire.failure(e);
                throw e;
            } finally {
                timeout.cancel(false);
                if (tunnel != raw) try {
                    tunnel.close();
                } catch (IOException ignored) {
                }
            }
        }
    }
}
