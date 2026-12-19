package com.exchange.dmr.cn.agent.host.owner.http;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.host.owner.OwnerAgentOperations;
import com.exchange.dmr.cn.agent.host.owner.OwnerOrigin;
import com.exchange.dmr.cn.agent.host.owner.OwnerSessionGate;
import com.exchange.dmr.cn.auth.AuthManager;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Uses the existing AuthManager bearer session; requires the one exact HTTP route to be allowed by AuthRoutes.
 */
@RestController
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true", matchIfMissing = true)
public final class OwnerAgentController {
    private final OwnerSessionGate gate;
    private final OwnerAgentOperations operations;

    public OwnerAgentController(AuthManager auth, OwnerAgentOperations operations) {
        this.gate = new OwnerSessionGate((token, ip) -> auth.requireSession(token, ip).status() == 200);
        this.operations = operations;
    }

    private static String header(HttpServletRequest r, String key) {
        var hs = r.getHeaders(key);
        if (hs == null || !hs.hasMoreElements()) return null;
        String v = hs.nextElement();
        if (hs.hasMoreElements() || v.length() > 8200 || v.contains("\r") || v.contains("\n")) return null;
        return v;
    }

    private static String token(HttpServletRequest r) {
        String mode = header(r, "X-PA-Token-Mode"), auth = header(r, "Authorization");
        if (mode != null && !Set.of("cookie", "bearer").contains(mode)) return null;
        if (auth != null || "bearer".equals(mode))
            return auth != null && auth.startsWith("Bearer ") ? auth.substring(7) : null;
        if (!OwnerOrigin.allowsCookie(r.getScheme(), r.getServerName(), r.getServerPort(), header(r, "Origin"), header(r, "Sec-Fetch-Site")))
            return null;
        String value = null, name = (r.isSecure() ? "__Host-" : "") + "pa_access";
        if (r.getCookies() != null) for (var c : r.getCookies())
            if (name.equals(c.getName())) {
                if (value != null) return null;
                value = c.getValue();
            }
        return value;
    }

    private static ResponseEntity<String> result(int code, String body) {
        return ResponseEntity.status(code).contentType(MediaType.APPLICATION_JSON).body(body);
    }

    @PostMapping(path = "/api/agent/operate", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.APPLICATION_JSON_VALUE, headers = "X-PA-Action!=agent-stream")
    public ResponseEntity<String> operate(HttpServletRequest request) {
        try {
            String ip = request.getRemoteAddr().split("%", 2)[0];
            if (!request.isSecure() && !InetAddress.getByName(ip).isLoopbackAddress())
                return result(403, "{\"error\":\"HTTPS required\"}");
            String access = token(request);
            if (access == null || (header(request, "Authorization") == null && !"1".equals(header(request, "X-PA-Request"))))
                return result(401, "{\"error\":\"Authentication required\"}");
            return gate.invoke(access, ip, () -> {
                if (request.getContentLengthLong() > 1_200_000) return result(413, "{\"error\":\"Request too large\"}");
                byte[] bytes = request.getInputStream().readNBytes(1_200_001);
                if (bytes.length > 1_200_000) return result(413, "{\"error\":\"Request too large\"}");
                var body = Json.obj(Json.parse(new String(bytes, StandardCharsets.UTF_8)));
                if (!body.keySet().equals(Set.of("operation", "parameters")))
                    throw new IllegalArgumentException("Operation fields");
                String response = operations.execute(Json.str(body, "operation"), Json.obj(body.get("parameters")));
                Object value;
                try {
                    value = Json.parse(response);
                } catch (IllegalArgumentException e) {
                    value = response;
                }
                return result(200, Json.write(Json.map("result", value)));
            });
        } catch (OwnerSessionGate.Denied e) {
            return result(401, "{\"error\":\"Authentication required\"}");
        } catch (IllegalArgumentException e) {
            return result(400, "{\"error\":\"Invalid agent request\"}");
        } catch (Exception e) {
            return result(503, "{\"error\":\"Agent operation unavailable; inspect task status before retry\"}");
        }
    }

    private static final java.util.concurrent.Semaphore STREAMS = new java.util.concurrent.Semaphore(8, true);

    /**
     * Short resumable SSE subscription over the original authenticated POST; no JWT in query strings.
     */
    @PostMapping(path = "/api/agent/operate", consumes = MediaType.APPLICATION_JSON_VALUE, produces = MediaType.TEXT_EVENT_STREAM_VALUE, headers = "X-PA-Action=agent-stream")
    public ResponseEntity<org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody> stream(HttpServletRequest request) {
        try {
            String ip = request.getRemoteAddr().split("%", 2)[0];
            if (!request.isSecure() && !InetAddress.getByName(ip).isLoopbackAddress())
                return ResponseEntity.status(403).build();
            String access = token(request);
            if (access == null || (header(request, "Authorization") == null && !"1".equals(header(request, "X-PA-Request"))))
                return ResponseEntity.status(401).build();
            return gate.invoke(access, ip, () -> {
                byte[] bytes = request.getInputStream().readNBytes(16385);
                if (bytes.length > 16384) return ResponseEntity.status(413).build();
                var body = Json.obj(Json.parse(new String(bytes, StandardCharsets.UTF_8)));
                if (!body.keySet().equals(Set.of("operation", "parameters")) || !"chat.events".equals(body.get("operation")))
                    throw new IllegalArgumentException("Stream operation");
                var p = Json.obj(body.get("parameters"));
                String task = Json.str(p, "task");
                long after = Json.num(p, "after");
                if (after < 0 || after > Integer.MAX_VALUE) throw new IllegalArgumentException("Cursor");
                org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody stream = out -> {
                    if (!STREAMS.tryAcquire()) {
                        event(out, "retry", Json.map("reason", "STREAM_BUSY"));
                        return;
                    }
                    try {
                        long cursor = after;
                        String lastSignature = null, previousDraft = "";
                        long until = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(12);
                        do {
                            final long start = cursor;
                            Map<String, Object> batch;
                            try {
                                batch = gate.invoke(access, ip, () -> Json.obj(Json.parse(operations.execute("chat.events", Json.map("task", task, "after", start, "limit", 20L)))));
                            } catch (OwnerSessionGate.Denied e) {
                                event(out, "auth", Json.map("state", "REAUTHENTICATE"));
                                return;
                            } catch (Exception e) {
                                event(out, "retry", Json.map("reason", "EVENT_READ_UNAVAILABLE"));
                                return;
                            }
                            cursor = Json.num(batch, "cursor");
                            var turn = Json.obj(batch.get("turn"));
                            var state = String.valueOf(turn.get("state"));
                            String answer = null;
                            if (turn.get("result") instanceof Map<?, ?> raw) {
                                var result = new LinkedHashMap<>(Json.obj(raw));
                                if (result.get("answer") instanceof String a) {
                                    answer = a;
                                    result.remove("answer");
                                }
                                turn.put("result", result);
                            }
                            String signature = cursor + ":" + state + ":" + String.valueOf(turn.get("updated"));
                            if (!signature.equals(lastSignature) || Boolean.TRUE.equals(batch.get("more"))) {
                                event(out, "batch", batch);
                                lastSignature = signature;
                            } else out.flush();
                            boolean presenting = turn.get("result") instanceof Map<?, ?> rr && "PENDING".equals(rr.get("presentationState"));
                            if (presenting || state.equals("INTERACTING")) {
                                String draft = operations.preview(task);
                                if (!draft.isEmpty() && !draft.equals(previousDraft)) {
                                    event(out, "answer.preview", Json.map("task", task, "text", draft));
                                    previousDraft = draft;
                                }
                            }
                            if (!presenting && !Boolean.TRUE.equals(batch.get("more")) && !Set.of("INTERACTING", "QUEUED", "RUNNING", "CANCEL_REQUESTED").contains(state)) {
                                if (answer != null) {
                                    event(out, "answer.start", Json.map("task", task, "length", answer.length()));
                                    for (int i = 0; i < answer.length(); ) {
                                        int end = Math.min(answer.length(), i + 256);
                                        if (end < answer.length() && Character.isHighSurrogate(answer.charAt(end - 1)))
                                            end--;
                                        event(out, "answer.delta", Json.map("task", task, "offset", i, "text", answer.substring(i, end)));
                                        i = end;
                                    }
                                    event(out, "answer.done", Json.map("task", task));
                                }
                                return;
                            }
                            if (!Boolean.TRUE.equals(batch.get("more"))) try {
                                Thread.sleep(presenting || state.equals("INTERACTING") ? 180 : 850);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return;
                            }
                        } while (System.nanoTime() < until);
                    } finally {
                        STREAMS.release();
                    }
                };
                return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM).header("Cache-Control", "no-store").header("X-Accel-Buffering", "no").body(stream);
            });
        } catch (OwnerSessionGate.Denied e) {
            return ResponseEntity.status(401).build();
        } catch (IllegalArgumentException e) {
            return ResponseEntity.status(400).build();
        } catch (Exception e) {
            return ResponseEntity.status(503).build();
        }
    }

    private static void event(java.io.OutputStream out, String type, Map<String, Object> data) throws java.io.IOException {
        out.write(("event: " + type + "\ndata: " + Json.write(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
