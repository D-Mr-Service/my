package com.exchange.dmr.cn.auth;

import com.exchange.dmr.cn.Log;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.util.*;

import static com.exchange.dmr.cn.auth.AuthService.Action;

/**
 * Exactly three POST routes. All public outputs are English and contain only operation results.
 */
@RestController
public final class AuthController {
    private final AuthManager manager;
    private final ObjectMapper json;

    public AuthController(AuthManager manager, ObjectMapper json) {
        this.manager = manager;
        this.json = json;
        Log.info("Three-route authorization API initialized");
    }

    @PostMapping(AuthRoutes.REGISTER)
    public ResponseEntity<?> register(HttpServletRequest request, HttpServletResponse response) {
        return execute(request, response, AuthRoutes.REGISTER);
    }

    @PostMapping(AuthRoutes.LOGIN)
    public ResponseEntity<?> login(HttpServletRequest request, HttpServletResponse response) {
        return execute(request, response, AuthRoutes.LOGIN);
    }

    @PostMapping(AuthRoutes.SCAN)
    public ResponseEntity<?> scan(HttpServletRequest request, HttpServletResponse response) {
        return execute(request, response, AuthRoutes.SCAN);
    }

    private static String ip(HttpServletRequest r) {
        return IpRules.canonical(r.getRemoteAddr().split("%", 2)[0]);
    }

    private static String header(HttpServletRequest r, String name, int max) {
        var values = r.getHeaders(name);
        if (values == null || !values.hasMoreElements()) return null;
        String v = values.nextElement();
        if (values.hasMoreElements() || v.length() > max || v.indexOf('\r') >= 0 || v.indexOf('\n') >= 0)
            throw AuthService.fail(400, "Invalid request");
        return v;
    }

    private static String origin(HttpServletRequest r) {
        return OriginRules.origin(r.getScheme(), r.getServerName(), r.getServerPort());
    }

    private static void checkTransport(HttpServletRequest r, String ip) throws Exception {
        if (!r.isSecure() && !InetAddress.getByAddress(IpRules.parse(ip)).isLoopbackAddress())
            throw AuthService.fail(403, "HTTPS required");
        if (!"1".equals(header(r, "X-PA-Request", 8))) throw AuthService.fail(403, "Access denied");
    }

    /**
     * Explicit tokens for independent web origins; cookies are never read or issued there.
     */
    private static boolean bearerMode(HttpServletRequest r) {
        String mode = header(r, "X-PA-Token-Mode", 16);
        if (mode != null && !"bearer".equals(mode) && !"cookie".equals(mode))
            throw AuthService.fail(400, "Invalid request");
        boolean cookieAllowed = OriginRules.cookieAllowed(origin(r), header(r, "Origin", 1024), header(r, "Sec-Fetch-Site", 64));
        if (!cookieAllowed && "cookie".equals(mode)) throw AuthService.fail(403, "Access denied");
        return !cookieAllowed || "bearer".equals(mode);
    }

    private static String explicitToken(HttpServletRequest r, int max) {
        String authorization = header(r, "Authorization", max + 7);
        if (authorization == null || !authorization.startsWith("Bearer ")) throw AuthService.fail(401, "Unauthorized");
        String token = authorization.substring(7);
        if (token.isEmpty()) throw AuthService.fail(401, "Unauthorized");
        return token;
    }

    private static byte[] binary(HttpServletRequest r) throws IOException {
        if (!MediaType.APPLICATION_OCTET_STREAM_VALUE.equalsIgnoreCase(r.getContentType()))
            throw AuthService.fail(415, "Unsupported content type");
        if (r.getContentLengthLong() > 32768) throw AuthService.fail(413, "Request too large");
        try (var in = r.getInputStream()) {
            byte[] data = in.readNBytes(32769);
            if (data.length > 32768) {
                Arrays.fill(data, (byte) 0);
                throw AuthService.fail(413, "Request too large");
            }
            if (data.length == 0) throw AuthService.fail(400, "Invalid request");
            return data;
        }
    }

    private Map<String, String> jsonForm(HttpServletRequest r, Set<String> allowed) throws IOException {
        String type = r.getContentType();
        if (type == null || !"application/json".equalsIgnoreCase(type.split(";", 2)[0].strip()))
            throw AuthService.fail(415, "Unsupported content type");
        int limit = 320000; // Covers the existing 200 KB avatar plus Base64 and settings.
        if (r.getContentLengthLong() > limit) throw AuthService.fail(413, "Request too large");
        byte[] raw = r.getInputStream().readNBytes(limit + 1);
        try {
            if (raw.length > limit) throw AuthService.fail(413, "Request too large");
            JsonNode node;
            try {
                node = json.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY).readValue(raw);
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw AuthService.fail(400, "Invalid request");
            }
            if (node == null || !node.isObject()) throw AuthService.fail(400, "Invalid request");
            Map<String, String> result = new HashMap<>();
            var fields = node.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (!allowed.contains(field.getKey()) || !field.getValue().isTextual())
                    throw AuthService.fail(400, "Invalid request");
                result.put(field.getKey(), field.getValue().textValue());
            }
            return result;
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    private static final Set<String> SETTINGS_FIELDS = Set.of("display_name", "avatar", "timezone", "allowed_ips",
            "access_seconds", "refresh_seconds", "max_online", "max_fail");

    private static Action management(String action) {
        return switch (action) {
            case "settings" -> Action.SETTINGS;
            case "heartbeat" -> Action.HEARTBEAT;
            case "update-settings" -> Action.UPDATE_SETTINGS;
            case "set-timezone" -> Action.SET_TIMEZONE;
            case "unblock" -> Action.UNBLOCK;
            case "revoke" -> Action.REVOKE;
            case "rotate-prepare" -> Action.ROTATE_PREPARE;
            case "rotate-confirm" -> Action.ROTATE_CONFIRM;
            case "logout" -> Action.LOGOUT;
            default -> throw AuthService.fail(400, "Invalid request");
        };
    }

    private static void empty(HttpServletRequest r) throws IOException {
        if (r.getContentLengthLong() > 0) throw AuthService.fail(400, "Invalid request");
        try (var in = r.getInputStream()) {
            if (in.read() != -1) throw AuthService.fail(400, "Invalid request");
        }
    }

    private static String cookieName(HttpServletRequest r, String name) {
        return (r.isSecure() ? "__Host-" : "") + "pa_" + name;
    }

    private static String cookie(HttpServletRequest r, String name) {
        var cookies = r.getCookies();
        String value = null;
        if (cookies != null) for (var c : cookies)
            if (cookieName(r, name).equals(c.getName())) {
                if (value != null) throw AuthService.fail(400, "Invalid request");
                value = c.getValue();
            }
        return value;
    }

    private static void cookie(HttpServletRequest req, HttpServletResponse r, String name, String value, long age) {
        r.addHeader("Set-Cookie", cookieName(req, name) + "=" + value + "; Path=/; HttpOnly; SameSite=Strict; Max-Age=" + Math.max(0, age) + (req.isSecure() ? "; Secure" : ""));
    }

    private static ResponseEntity<?> error(int status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", message));
    }

    private ResponseEntity<?> execute(HttpServletRequest request, HttpServletResponse response, String path) {
        byte[] file = null;
        try {
            String clientIp = ip(request);
            checkTransport(request, clientIp);
            boolean bearer = bearerMode(request);
            String action = header(request, "X-PA-Action", 32), pair = null, refresh = null, access = null;
            Map<String, String> form = new HashMap<>();
            Action operation;
            if (path.equals(AuthRoutes.REGISTER)) {
                if (action != null) throw AuthService.fail(400, "Invalid request");
                empty(request);
                operation = Action.REGISTER;
            } else if (path.equals(AuthRoutes.LOGIN)) {
                if (action == null || action.equals("upload")) {
                    operation = Action.LOGIN;
                    file = binary(request);
                } else if (action.equals("refresh")) {
                    operation = Action.REFRESH;
                    empty(request);
                    refresh = bearer ? explicitToken(request, 256) : cookie(request, "refresh");
                } else {
                    operation = management(action);
                    access = bearer ? explicitToken(request, 2048) : cookie(request, "access");
                    if (access == null || access.isBlank()) throw AuthService.fail(401, "Unauthorized");
                    // Service revalidates JWT, live session and IP in the same transaction as each operation.
                    switch (operation) {
                        case SETTINGS, ROTATE_PREPARE, LOGOUT, HEARTBEAT -> empty(request);
                        case UPDATE_SETTINGS -> form.putAll(jsonForm(request, SETTINGS_FIELDS));
                        case SET_TIMEZONE -> form.putAll(jsonForm(request, Set.of("timezone")));
                        case UNBLOCK -> form.putAll(jsonForm(request, Set.of("ip")));
                        case REVOKE -> form.putAll(jsonForm(request, Set.of("sid")));
                        case ROTATE_CONFIRM -> {
                            String ticket = header(request, "X-PA-Rotation-Ticket", 128);
                            if (ticket == null || ticket.isBlank()) throw AuthService.fail(400, "Invalid request");
                            form.put("ticket", ticket);
                            file = binary(request);
                        }
                        default -> throw AuthService.fail(400, "Invalid request");
                    }
                }
            } else {
                if ("start".equals(action)) {
                    operation = Action.SCAN_START;
                    empty(request);
                } else if ("upload".equals(action)) {
                    operation = Action.SCAN_UPLOAD;
                    pair = header(request, "X-Pair-Id", 64);
                    if (pair == null) throw AuthService.fail(400, "Invalid request");
                    file = binary(request);
                } else if ("claim".equals(action)) {
                    operation = Action.SCAN_CLAIM;
                    empty(request);
                    String id = header(request, "X-Pair-Id", 64), secret = header(request, "X-Pair-Secret", 128);
                    if (id == null || secret == null) throw AuthService.fail(400, "Invalid request");
                    form.put("id", id);
                    form.put("secret", secret);
                } else throw AuthService.fail(400, "Invalid request");
            }
            String timezone = header(request, "X-PA-Timezone", 128);
            if (timezone != null) {
                if (operation != Action.LOGIN && operation != Action.SCAN_UPLOAD)
                    throw AuthService.fail(400, "Invalid request");
                form.put("timezone", timezone);
            }
            // Management dispatch authenticates before reading or modifying any private data.
            var result = manager.execute(new AuthService.Request(operation, clientIp, form, file, pair, access, refresh));
            if (result.status() >= 400) {
                // Only reached after valid owner proof / approved pairing. Do not expose anonymous session counts.
                if (result.status() == 409 && "SESSION_LIMIT".equals(result.body().get("error")))
                    return ResponseEntity.status(409).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", "Request rejected", "code", "SESSION_LIMIT", "lease_seconds", AuthService.LEASE_SECONDS));
                return error(result.status(), "Request rejected");
            }
            if (operation == Action.REGISTER) {
                // DB transaction has committed. No repeat issuance even if network/write fails.
                byte[] key = Crypto.un64((String) result.body().get("key_file"));
                return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
                        .header("Content-Disposition", "attachment; filename=\"owner.key\"").body(key);
            }
            Map<String, Object> out = new LinkedHashMap<>(result.body());
            if (operation == Action.SCAN_START) {
                String endpoint = origin(request) + request.getContextPath() + AuthRoutes.SCAN;
                // Portable structured QR content, not executable HTML, no polling secret.
                String payload = json.writeValueAsString(Map.of("version", 1, "endpoint", endpoint, "pair_id", out.get("id")));
                out.put("qr_payload", payload);
                out.put("qr", qr(payload));
                Log.info("Structured QR generated");
            }
            if (result.tokens() != null) {
                var t = result.tokens();
                if (bearer) out.put("refresh_token", t.refresh());
                else {
                    cookie(request, response, "access", t.access(), t.accessAge());
                    cookie(request, response, "refresh", t.refresh(), t.refreshAge());
                }
            }
            if (result.clear()) {
                out.put("session_ended", true);
                if (!bearer) {
                    cookie(request, response, "access", "", 0);
                    cookie(request, response, "refresh", "", 0);
                }
            }
            return ResponseEntity.status(result.status()).contentType(MediaType.APPLICATION_JSON).body(out);
        } catch (AuthService.Failure e) {
            Log.warn("Authorization request rejected status=" + e.status);
            return error(e.status, "Request rejected");
        } catch (IllegalArgumentException e) {
            Log.warn("Invalid authorization request");
            return error(400, "Invalid request");
        } catch (Exception e) {
            Log.error("Authorization request failed", e);
            return error(500, "Request failed");
        } finally {
            if (file != null) Arrays.fill(file, (byte) 0);
        }
    }

    private static String qr(String payload) throws Exception {
        var matrix = new QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 480, 480, Map.of(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M, EncodeHintType.CHARACTER_SET, "UTF-8"));
        var image = new BufferedImage(matrix.getWidth(), matrix.getHeight(), BufferedImage.TYPE_BYTE_BINARY);
        for (int y = 0; y < matrix.getHeight(); y++)
            for (int x = 0; x < matrix.getWidth(); x++) image.setRGB(x, y, matrix.get(x, y) ? 0xff000000 : 0xffffffff);
        var out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, "png", out)) throw new IOException("PNG encoder unavailable");
        return "data:image/png;base64," + Base64.getEncoder().encodeToString(out.toByteArray());
    }
}
