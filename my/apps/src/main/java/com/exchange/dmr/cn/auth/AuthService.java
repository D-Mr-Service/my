package com.exchange.dmr.cn.auth;

import com.exchange.dmr.cn.Log;

import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.function.LongSupplier;

import static com.exchange.dmr.cn.auth.Crypto.*;

/**
 * Authorization policy. No HTTP mappings, HTML, or anonymous state inspection.
 */
final class AuthService {
    enum Action {
        REGISTER, LOGIN, REFRESH, SCAN_START, SCAN_UPLOAD, SCAN_CLAIM,
        REQUIRE_SESSION, HEARTBEAT, SETTINGS, UPDATE_SETTINGS, SET_TIMEZONE, ROTATE_PREPARE,
        ROTATE_CONFIRM, UNBLOCK, REVOKE, LOGOUT
    }

    interface Work<T> {
        T apply(Properties p) throws Exception;
    }

    interface Store {
        <T> T transaction(Work<T> work) throws Exception;
    }

    record Request(Action action, String ip, Map<String, String> form, byte[] file,
                   String pair, String access, String refresh) {
    }

    record Tokens(String access, String refresh, long accessAge, long refreshAge) {
    }

    record Result(int status, Map<String, Object> body, Tokens tokens, boolean clear) {
    }

    static final class Failure extends RuntimeException {
        final int status;

        Failure(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // Browser liveness is independent of JWT/refresh expiry and ordinary API calls.
    static final long LEASE_SECONDS = 90, HEARTBEAT_SECONDS = 15;
    private final Store store;
    private final LongSupplier clock;

    AuthService(Store store) {
        this(store, () -> Instant.now().getEpochSecond());
    }

    AuthService(Store store, LongSupplier clock) {
        this.store = store;
        this.clock = clock;
    }

    static Failure fail(int status, String message) {
        return new Failure(status, message);
    }

    static Result ok(Map<String, Object> body) {
        return new Result(200, body, null, false);
    }

    static String get(Properties p, String k) {
        return p.getProperty(k, "");
    }

    static long n(Properties p, String k) {
        return Long.parseLong(p.getProperty(k, "0"));
    }

    static void set(Properties p, String k, Object v) {
        p.setProperty(k, String.valueOf(v));
    }

    static Set<String> records(Properties p, String prefix) {
        var out = new TreeSet<String>();
        for (String k : p.stringPropertyNames())
            if (k.startsWith(prefix)) {
                int end = k.indexOf('.', prefix.length());
                if (end > 0) out.add(k.substring(0, end + 1));
            }
        return out;
    }

    static void remove(Properties p, String prefix) {
        p.keySet().removeIf(k -> k.toString().startsWith(prefix));
    }

    static long end(long now, long duration) {
        return Math.addExact(now, duration);
    }

    static String uuid(String s) {
        try {
            String id = UUID.fromString(s).toString();
            if (!id.equals(s)) throw new IllegalArgumentException();
            return id;
        } catch (Exception e) {
            throw fail(400, "Invalid request");
        }
    }

    static int input(Map<String, String> f, String k, int lo, int hi) {
        try {
            int v = Integer.parseInt(f.get(k));
            if (v < lo || v > hi) throw new IllegalArgumentException();
            return v;
        } catch (Exception e) {
            throw fail(400, "Invalid setting: " + k);
        }
    }

    static String ipKey(String ip) {
        return "f." + b64(bytes(ip)) + ".";
    }

    static void checkIp(Properties p, String ip) {
        if (!IpRules.allowed(get(p, "allowed_ips"), ip)) {
            Log.warn("IP allowlist denied request");
            throw fail(403, "Access denied");
        }
    }

    static void checkBlocked(Properties p, String ip) {
        checkIp(p, ip);
        if (Boolean.parseBoolean(get(p, ipKey(ip) + "blocked"))) {
            Log.warn("Blocked IP denied request");
            throw fail(403, "Access denied");
        }
    }

    static void failure(Properties p, String ip, long now) {
        String f = ipKey(ip);
        if (!p.containsKey(f + "ip") && records(p, "f.").size() >= 10000) throw fail(429, "Request rejected");
        long count = Math.addExact(n(p, f + "count"), 1);
        set(p, f + "ip", ip);
        set(p, f + "count", count);
        set(p, f + "blocked", count >= n(p, "max_fail"));
        set(p, f + "updated", now);
        Log.warn("Credential failure count=" + count + " locked=" + (count >= n(p, "max_fail")));
    }

    static byte[] jwt(Properties p) throws Exception {
        byte[] seed = un64(get(p, "jwt_seed")), salt = un64(get(p, "jwt_salt"));
        try {
            return jwtKey(seed, salt);
        } finally {
            Arrays.fill(seed, (byte) 0);
            Arrays.fill(salt, (byte) 0);
        }
    }

    static String digest(Properties p, String purpose, String id, String secret) throws Exception {
        byte[] pepper = un64(get(p, "pepper"));
        try {
            return b64(mac(pepper, bytes(purpose + ":" + id + ":" + secret)));
        } finally {
            Arrays.fill(pepper, (byte) 0);
        }
    }

    static boolean check(Properties p, String purpose, String id, String secret, String stored) throws Exception {
        return secret != null && secret.length() <= 256 && !stored.isEmpty() && eq(bytes(digest(p, purpose, id, secret)), bytes(stored));
    }

    static boolean invalidateOnStartup(Properties p) {
        return p.keySet().removeIf(k -> k.toString().startsWith("s."));
    }

    static void cleanup(Properties p, long now) {
        for (String k : records(p, "s.")) if (n(p, k + "exp") <= now || n(p, k + "lease") <= now) remove(p, k);
        for (String k : records(p, "q.")) if (n(p, k + "exp") <= now) remove(p, k);
        for (String k : List.of("reg.", "rot.")) if (p.containsKey(k + "exp") && n(p, k + "exp") <= now) remove(p, k);
    }

    Result handle(Request request) throws Exception {
        Objects.requireNonNull(request.action());
        Request r = new Request(request.action(), IpRules.canonical(request.ip()), Map.copyOf(request.form()),
                request.file(), request.pair(), request.access(), request.refresh());
        Log.info("Authorization start action=" + r.action());
        try {
            Result result = store.transaction(p -> {
                long now = clock.getAsLong();
                cleanup(p, now);
                // Expected denials commit failed-attempt counters; unexpected exceptions roll back.
                try {
                    return dispatch(p, r, now);
                } catch (Failure e) {
                    return new Result(e.status, Map.of("error", e.getMessage()), null, false);
                }
            });
            String line = "Authorization end action=" + r.action() + " status=" + result.status();
            if (result.status() >= 400) Log.warn(line);
            else Log.info(line);
            return result;
        } catch (Exception e) {
            Log.error("Authorization operation failed action=" + r.action(), e);
            throw e;
        }
    }

    private static Result tokens(Properties p, String sid, String refresh, long now) throws Exception {
        long expiry = n(p, "s." + sid + ".exp"), exp = Math.min(expiry, end(now, n(p, "access_seconds")));
        if (exp <= now) throw fail(401, "Unauthorized");
        byte[] key = jwt(p);
        String access;
        try {
            access = issue(key, UUID.fromString(sid), now, exp);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        return new Result(200, Map.of("token_type", "Bearer", "access_token", access, "expires_in", exp - now,
                "refresh_expires_in", expiry - now, "expires_at", exp, "refresh_expires_at", expiry,
                "lease_seconds", LEASE_SECONDS, "heartbeat_seconds", HEARTBEAT_SECONDS),
                new Tokens(access, sid + "." + refresh, exp - now, expiry - now), false);
    }

    private static Result newSession(Properties p, String ip, long now) throws Exception {
        if (records(p, "s.").size() >= n(p, "max_online")) {
            Log.warn("Login denied: active session limit reached");
            throw fail(409, "SESSION_LIMIT");
        }
        String sid = UUID.randomUUID().toString(), k = "s." + sid + ".", secret = b64(random(64));
        set(p, k + "ip", ip);
        set(p, k + "created", now);
        set(p, k + "seen", now);
        set(p, k + "lease", end(now, LEASE_SECONDS));
        set(p, k + "exp", end(now, n(p, "refresh_seconds")));
        set(p, k + "hash", digest(p, "refresh", sid, secret));
        set(p, "last_login", now);
        Log.info("Authorization session created");
        return tokens(p, sid, secret, now);
    }

    private static String authenticate(Properties p, Request r, long now) throws Exception {
        checkBlocked(p, r.ip());
        byte[] key = jwt(p);
        UUID id;
        try {
            id = verify(key, r.access(), now);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
        if (id == null) throw fail(401, "Unauthorized");
        String sid = id.toString(), k = "s." + sid + ".";
        if (!p.containsKey(k + "hash") || n(p, k + "exp") <= now) throw fail(401, "Unauthorized");
        // Coalesce last-seen writes; do not renew the browser lease from SSE or ordinary API requests.
        if (now - n(p, k + "seen") >= 10 || !get(p, k + "ip").equals(r.ip())) {
            set(p, k + "seen", now);
            set(p, k + "ip", r.ip());
        }
        return sid;
    }

    private static boolean registered(Properties p) {
        return "true".equals(get(p, "registered"));
    }

    private static String zone(String value) {
        if (value == null || value.length() > 128 || !ZoneId.getAvailableZoneIds().contains(value))
            throw fail(400, "Invalid time zone");
        return value;
    }

    private static String requestedZone(Map<String, String> f) {
        return f.containsKey("timezone") ? zone(f.get("timezone")) : null;
    }

    /**
     * Exactly one committed issuance. No retry or recovery even if the response is lost.
     */
    private static Result claimInitialKey(Properties p, long now) throws Exception {
        if (registered(p)) throw fail(409, "Request rejected");
        String pub = get(p, "initial_public"), priv = get(p, "initial_private");
        if (pub.isEmpty() || priv.isEmpty())
            throw new java.security.GeneralSecurityException("Initial key pair missing");
        set(p, "public_key", pub);
        set(p, "registered", true);
        set(p, "key_changed_at", now);
        for (String k : List.of("registration_code", "registration_hash", "initial_public", "initial_private", "owner_private"))
            p.remove(k);
        remove(p, "reg.");
        Log.info("Initial key issued once; registration closed");
        return ok(Map.of("key_file", priv, "filename", "owner.key"));
    }

    private static Result prepareKey(Properties p, String binding, long now) throws Exception {
        var pair = generate();
        String publicKey = b64(pair.getPublic().getEncoded());
        byte[] raw = pair.getPrivate().getEncoded();
        String privateKey;
        try {
            privateKey = b64(raw);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
        String ticket = b64(random(32));
        remove(p, "rot.");
        set(p, "rot.public", publicKey);
        set(p, "rot.ticket", digest(p, "enrollment", "rot.", ticket));
        set(p, "rot.binding", binding);
        set(p, "rot.exp", end(now, 600));
        Log.info("New key candidate issued once");
        return ok(Map.of("key_file", privateKey, "ticket", ticket, "filename", "owner-" + UUID.randomUUID() + ".key", "expires_in", 600L));
    }

    private static String confirmKey(Properties p, String binding, Request r) throws Exception {
        if (!binding.equals(get(p, "rot.binding")) || !check(p, "enrollment", "rot.", r.form().get("ticket"), get(p, "rot.ticket")))
            throw fail(410, "Request expired");
        if (r.file() == null || r.file().length == 0 || r.file().length > 32768 || !verifyFile(r.file(), un64(get(p, "rot.public"))))
            throw fail(400, "Invalid key file");
        return get(p, "rot.public");
    }

    private static Result installKey(Properties p, String pub, String ip, long now) throws Exception {
        // Prepare the entire replacement off to the side. Expected denials are
        // committed by handle(), so never mutate live key state before success.
        Properties next = new Properties();
        next.putAll(p);
        set(next, "public_key", pub);
        next.remove("owner_private");
        set(next, "registered", true);
        set(next, "key_changed_at", now);
        for (String k : List.of("registration_hash", "registration_code", "initial_public", "initial_private"))
            next.remove(k);
        for (String prefix : List.of("reg.", "rot.", "s.", "q.")) remove(next, prefix);
        set(next, "jwt_seed", b64(random(64)));
        set(next, "jwt_salt", b64(random(64)));
        set(next, "pepper", b64(random(64)));
        Result result = newSession(next, ip, now);
        Map<String, Object> body = new LinkedHashMap<>(result.body());
        body.put("key_rotated", true);
        body.put("key_changed_at", now);
        p.clear();
        p.putAll(next);
        Log.info("Owner key rotated; all previous tokens and pairings revoked");
        return new Result(result.status(), body, result.tokens(), result.clear());
    }

    private Result dispatch(Properties p, Request r, long now) throws Exception {
        checkBlocked(p, r.ip());
        Map<String, String> f = r.form();
        if (r.action() == Action.REGISTER) return claimInitialKey(p, now);
        // Never reveal registration state through other anonymous operations.
        if (!registered(p)) throw fail(401, "Unauthorized");
        switch (r.action()) {
            case LOGIN, SCAN_UPLOAD: {
                if (r.file() == null || r.file().length == 0 || r.file().length > 32768 || !verifyFile(r.file(), un64(get(p, "public_key")))) {
                    failure(p, r.ip(), now);
                    throw fail(401, "Unauthorized");
                }
                String pair = null;
                if (r.action() == Action.SCAN_UPLOAD) {
                    pair = "q." + uuid(r.pair()) + ".";
                    if (!p.containsKey(pair + "hash") || !get(p, pair + "mobile").isEmpty())
                        throw fail(410, "Request expired");
                    checkBlocked(p, get(p, pair + "ip"));
                }
                String selected = requestedZone(f); // only after proof of possession
                remove(p, ipKey(r.ip()));
                Log.info("ML-DSA-87 credential verified");
                if (pair != null) {
                    set(p, pair + "mobile", r.ip());
                    if (selected != null) set(p, pair + "timezone", selected);
                    Log.info("Phone approved desktop pairing");
                    return ok(Map.of("approved", true));
                }
                Result result = newSession(p, r.ip(), now);
                if (selected != null) set(p, "timezone", selected);
                return result;
            }
            case REFRESH: {
                String v = r.refresh();
                if (v == null || v.length() > 256) throw fail(401, "Unauthorized");
                String[] parts = v.split("\\.", -1);
                if (parts.length != 2) throw fail(401, "Unauthorized");
                String sid;
                try {
                    sid = uuid(parts[0]);
                } catch (Failure e) {
                    throw fail(401, "Unauthorized");
                }
                String k = "s." + sid + ".";
                if (n(p, k + "exp") <= now || !check(p, "refresh", sid, parts[1], get(p, k + "hash")))
                    throw fail(401, "Unauthorized");
                String next = b64(random(64));
                set(p, k + "hash", digest(p, "refresh", sid, next));
                set(p, k + "seen", now);
                set(p, k + "ip", r.ip());
                Log.info("Refresh credential rotated");
                return tokens(p, sid, next, now);
            }
            case SCAN_START: {
                Set<String> pairs = records(p, "q.");
                if (pairs.size() >= 100 || pairs.stream().filter(k -> get(p, k + "ip").equals(r.ip())).count() >= 5)
                    throw fail(429, "Request rejected");
                String id = UUID.randomUUID().toString(), k = "q." + id + ".", secret = b64(random(32));
                set(p, k + "ip", r.ip());
                set(p, k + "exp", end(now, 120));
                set(p, k + "hash", digest(p, "pair", id, secret));
                set(p, k + "mobile", "");
                Log.info("One-time desktop pairing created");
                return ok(Map.of("id", id, "poll_secret", secret, "expires_in", 120L, "expires_at", end(now, 120)));
            }
            case SCAN_CLAIM: {
                String id = uuid(f.get("id")), k = "q." + id + ".";
                if (!p.containsKey(k + "hash") || !r.ip().equals(get(p, k + "ip")) || !check(p, "pair", id, f.get("secret"), get(p, k + "hash")))
                    throw fail(403, "Access denied");
                String mobile = get(p, k + "mobile");
                if (mobile.isEmpty()) return new Result(202, Map.of("pending", true), null, false);
                checkBlocked(p, mobile);
                Result result = newSession(p, r.ip(), now);
                if (p.containsKey(k + "timezone")) set(p, "timezone", zone(get(p, k + "timezone")));
                remove(p, k);
                Log.info("Desktop pairing consumed");
                return result;
            }
            default:
                break;
        }
        // All remaining operations require a valid access token, active session and allowed IP.
        String sid = authenticate(p, r, now), current = "s." + sid + ".";
        return switch (r.action()) {
            case REQUIRE_SESSION -> ok(Map.of("sid", sid, "timezone", get(p, "timezone")));
            case HEARTBEAT -> {
                set(p, current + "lease", end(now, LEASE_SECONDS));
                set(p, current + "seen", now);
                yield ok(Map.of("lease_seconds", LEASE_SECONDS, "heartbeat_seconds", HEARTBEAT_SECONDS));
            }
            case SETTINGS -> ok(settings(p, sid, r.ip()));
            case SET_TIMEZONE -> {
                set(p, "timezone", zone(f.get("timezone")));
                Log.info("User time zone updated");
                yield ok(Map.of("ok", true));
            }
            case LOGOUT -> {
                remove(p, current);
                Log.info("Session revoked by logout");
                yield new Result(200, Map.of("ok", true), null, true);
            }
            case ROTATE_PREPARE -> prepareKey(p, sid, now);
            case ROTATE_CONFIRM -> installKey(p, confirmKey(p, sid, r), r.ip(), now);
            case UNBLOCK -> {
                String ip;
                try {
                    ip = IpRules.canonical(f.getOrDefault("ip", ""));
                } catch (Exception e) {
                    throw fail(400, "Invalid IP address");
                }
                remove(p, ipKey(ip));
                Log.info("Administrator cleared IP failure record");
                yield ok(Map.of("ok", true));
            }
            case REVOKE -> {
                String target = uuid(f.get("sid"));
                remove(p, "s." + target + ".");
                Log.info("Administrator revoked session");
                yield new Result(200, Map.of("ok", true), null, target.equals(sid));
            }
            case UPDATE_SETTINGS -> updateSettings(p, r, sid, now);
            default -> throw fail(404, "Not found");
        };
    }

    private static Result updateSettings(Properties p, Request r, String sid, long now) throws Exception {
        Map<String, String> f = r.form();
        String current = "s." + sid + ".";
        String name = f.getOrDefault("display_name", get(p, "display_name")).strip();
        String selected = zone(f.getOrDefault("timezone", get(p, "timezone")));
        String ips = f.getOrDefault("allowed_ips", get(p, "allowed_ips")).strip();
        if (name.isEmpty() || name.length() > 80 || ips.length() > 12000) throw fail(400, "Invalid settings");
        try {
            if (!IpRules.allowed(ips, r.ip())) throw fail(400, "Current IP must remain allowed");
        } catch (IllegalArgumentException e) {
            throw fail(400, "Invalid IP rules");
        }
        Map<String, String> values = new HashMap<>();
        for (String key : List.of("access_seconds", "refresh_seconds", "max_online", "max_fail"))
            values.put(key, f.getOrDefault(key, get(p, key)));
        int access = input(values, "access_seconds", 60, 86400), refresh = input(values, "refresh_seconds", 300, 7776000), max = input(values, "max_online", 1, 100), fails = input(values, "max_fail", 1, 100);
        if (refresh <= access) throw fail(400, "Refresh duration must exceed access duration");
        String avatar = f.containsKey("avatar") ? Avatar.normalize(f.get("avatar")) : get(p, "avatar");
        set(p, "display_name", name);
        set(p, "timezone", selected);
        set(p, "allowed_ips", ips);
        set(p, "avatar", avatar);
        set(p, "access_seconds", access);
        set(p, "refresh_seconds", refresh);
        set(p, "max_online", max);
        set(p, "max_fail", fails);
        for (String k : records(p, "f.")) if (n(p, k + "count") >= fails) set(p, k + "blocked", true);
        var sessions = new ArrayList<>(records(p, "s."));
        sessions.sort(Comparator.<String, Boolean>comparing(k -> !k.equals(current)).thenComparing(Comparator.comparingLong((String k) -> n(p, k + "seen")).reversed()));
        int kept = 0;
        for (String k : sessions) {
            long expiry = Math.min(n(p, k + "exp"), end(n(p, k + "created"), refresh));
            if (expiry <= now || !IpRules.allowed(ips, get(p, k + "ip")) || Boolean.parseBoolean(get(p, ipKey(get(p, k + "ip")) + "blocked")) || kept >= max)
                remove(p, k);
            else {
                set(p, k + "exp", expiry);
                kept++;
            }
        }
        Log.info("Authorization settings saved and session policy reapplied");
        return new Result(200, Map.of("ok", true), null, !p.containsKey(current + "hash"));
    }

    static Map<String, Object> settings(Properties p, String sid, String ip) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("display_name", "avatar", "timezone", "allowed_ips")) out.put(key, get(p, key));
        for (String key : List.of("access_seconds", "refresh_seconds", "max_online", "max_fail", "created_at", "last_login", "key_changed_at"))
            out.put(key, n(p, key));
        out.put("lease_seconds", LEASE_SECONDS);
        out.put("heartbeat_seconds", HEARTBEAT_SECONDS);
        out.put("current_ip", ip);
        List<Map<String, Object>> sessions = new ArrayList<>(), fails = new ArrayList<>();
        for (String k : records(p, "s.")) {
            String id = k.substring(2, k.length() - 1);
            sessions.add(Map.of("sid", id, "ip", get(p, k + "ip"), "created_at", n(p, k + "created"), "last_seen", n(p, k + "seen"), "expires_at", Math.min(n(p, k + "exp"), n(p, k + "lease")), "current", sid.equals(id)));
        }
        for (String k : records(p, "f."))
            fails.add(Map.of("ip", get(p, k + "ip"), "failures", n(p, k + "count"), "blocked", Boolean.parseBoolean(get(p, k + "blocked")), "updated_at", n(p, k + "updated")));
        out.put("online", sessions);
        out.put("online_count", sessions.size());
        out.put("failures", fails);
        return out;
    }
}
