package com.exchange.dmr.cn.agent.runtime.observation;

import com.exchange.dmr.cn.Log;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;

/**
 * Metadata-only diagnostics. Never log model content, credentials, URL paths/query, or exception messages.
 */
public final class AgentTrace {
    private AgentTrace() {
    }

    private record Context(String id, String task, String parent) {
    }

    private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

    public static final class Scope implements AutoCloseable {
        private final Context previous;

        private Scope(Context next) {
            previous = CURRENT.get();
            CURRENT.set(next);
        }

        public void close() {
            if (previous == null) CURRENT.remove();
            else CURRENT.set(previous);
        }
    }

    public static Scope open(String task) {
        Context parent = CURRENT.get();
        return new Scope(new Context(UUID.randomUUID().toString(), taskRef(task), parent == null ? "none" : parent.id()));
    }

    public static <T> Callable<T> propagate(Callable<T> call) {
        Context c = CURRENT.get();
        return () -> {
            if (c == null) return call.call();
            try (var ignored = new Scope(c)) {
                return call.call();
            }
        };
    }

    private static String taskRef(String s) {
        return s != null && s.matches("chat_[0-9a-f]{32}") ? s : hash(s);
    }

    /**
     * Fingerprint arbitrary identifiers; never print the source text.
     */
    public static String hash(String s) {
        if (s == null || s.isEmpty()) return "none";
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)), 0, 12);
        } catch (Exception e) {
            return "unavailable";
        }
    }

    /**
     * For registered, non-secret route/proxy IDs and fixed enum-like fields only.
     */
    public static String label(Object s) {
        return s instanceof String v && v.matches("[A-Za-z0-9_.-]{1,80}") ? v : "none";
    }

    public static String phase(Object s) {
        return s instanceof String v && Set.of("READY", "MODEL_PENDING", "MODEL_RESPONSE", "TOOL_PENDING", "RESULT_ARCHIVING", "REVIEW_PENDING", "SUMMARY_PENDING", "WAITING", "BLOCKED", "COMPLETE", "ACTION_READY", "ACTION_PENDING", "MODEL_RETURNED", "PARALLEL_PENDING", "RESPONSE", "RESPONSE_REJECTED", "WORKFLOW_PENDING", "CANCELLED").contains(v) ? v : hash(String.valueOf(s));
    }

    public static long ms(long started) {
        return Math.max(0, TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }

    public static String error(Throwable error) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        var names = new ArrayList<String>();
        for (Throwable t = error; t != null && seen.add(t) && names.size() < 8; t = t.getCause())
            names.add(label(t.getClass().getSimpleName()));
        return String.join("/", names);
    }

    public static String currentTask() {
        var c = CURRENT.get();
        return c == null ? "none" : c.task();
    }

    private static String prefix(Context c) {
        return "[AGENT] trace=" + (c == null ? "standalone" : c.id()) + " task=" + (c == null ? "none" : c.task()) + " parentTrace=" + (c == null ? "none" : c.parent());
    }

    private static void write(boolean warn, String line) {
        try {
            if (warn) Log.warn(line);
            else Log.info(line);
        } catch (RuntimeException ignored) {/* Logging cannot change execution semantics. */}
    }

    public static void info(String event, String safeFields) {
        write(false, prefix(CURRENT.get()) + " event=" + event + " " + safeFields);
    }

    public static void warn(String event, String safeFields) {
        write(true, prefix(CURRENT.get()) + " event=" + event + " " + safeFields);
    }

    public static void checkpoint(int seq, Map<String, Object> s, long started) {
        Object o = s.get("lastOutcome");
        String status = o instanceof Map<?, ?> m ? label(m.get("status")) : "none";
        info("CHECKPOINT_COMMITTED", "seq=" + seq + " phase=" + phase(s.get("phase")) + " calls=" + number(s.get("calls")) + " tokens=" + number(s.get("tokens")) + " reserved=" + number(s.get("reserved")) + " outcome=" + status + " ms=" + ms(started));
    }

    public static long number(Object value) {
        return value instanceof Number n ? n.longValue() : -1;
    }

    public enum Stage {PREPARE, TCP_CONNECT, PROXY_TCP_CONNECT, PROXY_TLS, PROXY_TUNNEL, TARGET_TLS, REQUEST_WRITE, RESPONSE_HEADERS, RESPONSE_BODY, HTTP_CLIENT_WAIT_HEADERS, COMPLETE}

    /**
     * Captured prefix also correlates a watchdog fired on another thread.
     */
    public static final class Wire {
        private final String prefix, wireId = UUID.randomUUID().toString();
        private final long start = System.nanoTime();
        private volatile long stageStart = start;
        private volatile Stage stage = Stage.PREPARE;
        private volatile long bodyBytes = 0, firstBody = -1, lastBody = -1, lastReport = 0;

        public Wire(URI uri, String route, String method, int requestBytes, int limit, int connectMs, int readMs, int totalMs) {
            prefix = AgentTrace.prefix(CURRENT.get());
            String host = uri.getHost();
            String provider = "host#" + hash(host);
            emit(false, "HTTP_START", "route=" + route + " provider=" + provider + " method=" + label(method) + " requestBytes=" + requestBytes + " responseLimitBytes=" + limit + " connectTimeoutMs=" + connectMs + " readOrHeaderTimeoutMs=" + readMs + " socketDeadlineMs=" + totalMs);
        }

        private void emit(boolean warn, String event, String fields) {
            write(warn, prefix + " wire=" + wireId + " event=" + event + " " + fields);
        }

        public void stage(Stage next) {
            long prior = ms(stageStart);
            Stage old = stage;
            stage = next;
            stageStart = System.nanoTime();
            emit(false, "HTTP_STAGE", "stage=" + next + " previous=" + old + " previousMs=" + prior + " elapsedMs=" + ms(start));
        }

        public void headers(int status) {
            emit(false, "HTTP_HEADERS", "status=" + status + " elapsedMs=" + ms(start));
        }

        /**
         * Counts HTTP body wire bytes including chunk framing, not decoded JSON tokens.
         */
        public InputStream observeBody(InputStream source) {
            return new FilterInputStream(source) {
                private void count(int n) {
                    if (n <= 0) return;
                    long now = ms(start);
                    bodyBytes += n;
                    lastBody = now;
                    if (firstBody < 0) {
                        firstBody = now;
                        emit(false, "HTTP_BODY_FIRST_BYTE", "elapsedMs=" + now);
                    }
                    if (now - lastReport >= 5000) {
                        lastReport = now;
                        emit(false, "HTTP_BODY_PROGRESS", "wireBytes=" + bodyBytes + " elapsedMs=" + now);
                    }
                }

                @Override
                public int read() throws IOException {
                    int n = in.read();
                    count(n < 0 ? 0 : 1);
                    return n;
                }

                @Override
                public int read(byte[] b, int off, int len) throws IOException {
                    int n = in.read(b, off, len);
                    count(n);
                    return n;
                }
            };
        }

        private String bodyStats() {
            return " wireBodyBytes=" + bodyBytes + " firstBodyMs=" + firstBody + " lastBodyMs=" + lastBody + " sinceLastBodyMs=" + (lastBody < 0 ? -1 : ms(start) - lastBody);
        }

        public void done(int status, int bytes) {
            stage(Stage.COMPLETE);
            emit(false, "HTTP_END", "status=" + status + " responseBytes=" + bytes + " elapsedMs=" + ms(start) + bodyStats());
        }

        public void failure(Throwable e) {
            emit(true, "HTTP_FAILURE", "stage=" + stage + " stageMs=" + ms(stageStart) + " elapsedMs=" + ms(start) + " exception=" + error(e) + bodyStats());
        }

        public void watchdog() {
            emit(true, "HTTP_WATCHDOG", "stage=" + stage + " elapsedMs=" + ms(start));
        }
    }
}
