package com.exchange.dmr.cn.auth;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Map;

import static com.exchange.dmr.cn.auth.AuthService.Action;

/**
 * Trusted in-process API for future Java modules. This class has NO HTTP mappings.
 */
@Service
public final class AuthManager {
    private final Db db;
    private final AuthService service;

    public AuthManager(DataSource source, Environment env) throws Exception {
        db = new Db(source, env.getProperty("AUTH_MASTER_KEY"));
        service = new AuthService(db);
    }

    AuthService.Result execute(AuthService.Request request) throws Exception {
        return service.handle(request);
    }

    /**
     * Access and refresh credentials are sensitive; do not log this object.
     */
    public record Reply(int status, Map<String, Object> body, String accessToken, String refreshToken,
                        long accessSeconds, long refreshSeconds, boolean clearCookies) {
        @Override
        public String toString() {
            return "Authorization reply status=" + status;
        }
    }

    private Reply authorized(Action action, String access, String clientIp, Map<String, String> form, byte[] file) throws Exception {
        var result = service.handle(new AuthService.Request(action, clientIp, form, file, null, access, null));
        var t = result.tokens();
        return new Reply(result.status(), result.body(), t == null ? null : t.access(), t == null ? null : t.refresh(), t == null ? 0 : t.accessAge(), t == null ? 0 : t.refreshAge(), result.clear());
    }

    // Pass the actual client address, not an untrusted forwarded header or user parameter.
    public Reply requireSession(String accessToken, String clientIp) throws Exception {
        return authorized(Action.REQUIRE_SESSION, accessToken, clientIp, Map.of(), null);
    }

    public Reply settings(String accessToken, String clientIp) throws Exception {
        return authorized(Action.SETTINGS, accessToken, clientIp, Map.of(), null);
    }

    public Reply updateSettings(String accessToken, String clientIp, Map<String, String> settings) throws Exception {
        return authorized(Action.UPDATE_SETTINGS, accessToken, clientIp, settings, null);
    }

    public Reply setTimezone(String accessToken, String clientIp, String timezone) throws Exception {
        return authorized(Action.SET_TIMEZONE, accessToken, clientIp, Map.of("timezone", timezone), null);
    }

    public Reply prepareRotation(String accessToken, String clientIp) throws Exception {
        return authorized(Action.ROTATE_PREPARE, accessToken, clientIp, Map.of(), null);
    }

    public Reply confirmRotation(String accessToken, String clientIp, String ticket, byte[] newPrivateKey) throws Exception {
        return authorized(Action.ROTATE_CONFIRM, accessToken, clientIp, Map.of("ticket", ticket), newPrivateKey);
    }

    public Reply unblock(String accessToken, String clientIp, String targetIp) throws Exception {
        return authorized(Action.UNBLOCK, accessToken, clientIp, Map.of("ip", targetIp), null);
    }

    public Reply revoke(String accessToken, String clientIp, String sid) throws Exception {
        return authorized(Action.REVOKE, accessToken, clientIp, Map.of("sid", sid), null);
    }

    public Reply logout(String accessToken, String clientIp) throws Exception {
        return authorized(Action.LOGOUT, accessToken, clientIp, Map.of(), null);
    }

    /**
     * Trusted application code only: a single source of time-zone truth, read from encrypted DB.
     */
    public ZoneId userZone() throws Exception {
        return db.transaction(p -> ZoneId.of(p.getProperty("timezone")));
    }

    public long nowEpochSeconds() {
        return Instant.now().getEpochSecond();
    }

    public ZonedDateTime toUserTime(long epochSeconds) throws Exception {
        return Instant.ofEpochSecond(epochSeconds).atZone(userZone());
    }
}
