package com.exchange.dmr.cn.auth;

import com.exchange.dmr.cn.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * All persisted authorization values are encrypted together, including metadata.
 */
final class AuthState {
    static final String AAD = "pa_auth_secure/state/v1";
    static final Map<String, String> DEFAULTS = Map.of(
            "display_name", "Owner", "avatar", "", "timezone", "Asia/Shanghai", "allowed_ips", "",
            "access_seconds", "900", "refresh_seconds", "604800", "max_online", "3", "max_fail", "5", "last_login", "0");

    static byte[] encode(Properties p, Crypto crypto) throws Exception {
        var out = new ByteArrayOutputStream();
        p.store(out, null);
        byte[] raw = out.toByteArray();
        try {
            return crypto.encrypt(AAD, raw);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static Properties decode(byte[] data, Crypto crypto) throws Exception {
        byte[] raw = crypto.decrypt(AAD, data);
        try {
            var p = new Properties();
            p.load(new ByteArrayInputStream(raw));
            return p;
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static boolean initialize(Properties p, boolean existing) throws Exception {
        boolean changed = false, reset = false;
        for (var e : DEFAULTS.entrySet())
            if (!p.containsKey(e.getKey())) {
                p.setProperty(e.getKey(), e.getValue());
                changed = true;
            }
        if (!p.containsKey("created_at")) {
            p.setProperty("created_at", Long.toString(java.time.Instant.now().getEpochSecond()));
            changed = true;
        }
        for (String k : List.of("jwt_seed", "jwt_salt", "pepper")) {
            if (!p.containsKey(k)) {
                if (existing)
                    throw new GeneralSecurityException("Existing signing material missing: " + k + "; restore backup");
                p.setProperty(k, Crypto.b64(Crypto.random(64)));
                changed = true;
                reset = true;
                Log.info("Random authorization material initialized: " + k);
            } else if (Crypto.un64(p.getProperty(k)).length != 64)
                throw new GeneralSecurityException("Invalid stored " + k);
        }
        if (!p.containsKey("registered")) {
            if (p.containsKey("public_key")) p.setProperty("registered", "true");
            else if (existing) throw new GeneralSecurityException("Existing state has no owner marker; restore backup");
            else p.setProperty("registered", "false");
            changed = true;
        }
        String marker = p.getProperty("registered");
        if ("false".equals(marker)) {
            if (p.containsKey("public_key")) throw new GeneralSecurityException("Invalid unregistered state");
            String pub = p.getProperty("initial_public"), priv = p.getProperty("initial_private");
            // An outstanding legacy registration preparation means the key MAY already
            // have been sent. Close registration rather than disclose it a second time.
            boolean pending = p.stringPropertyNames().stream().anyMatch(k -> k.startsWith("reg."));
            if (pending) {
                String oldPub = p.getProperty("reg.public"), oldPriv = p.getProperty("reg.private");
                validatePair(oldPub, oldPriv);
                if (pub != null && !pub.equals(oldPub))
                    throw new GeneralSecurityException("Conflicting legacy owner keys");
                p.setProperty("public_key", oldPub);
                p.setProperty("registered", "true");
                changed = true;
                Log.warn("Legacy prepared registration treated as already issued; download closed");
            } else if (pub == null && priv == null) {
                if (existing && !p.containsKey("registration_hash"))
                    throw new GeneralSecurityException("Existing unissued key pair missing; restore backup");
                KeyPair key = Crypto.generate();
                pub = Crypto.b64(key.getPublic().getEncoded());
                byte[] raw = key.getPrivate().getEncoded();
                try {
                    priv = Crypto.b64(raw);
                } finally {
                    Arrays.fill(raw, (byte) 0);
                }
                validatePair(pub, priv);
                p.setProperty("initial_public", pub);
                p.setProperty("initial_private", priv);
                changed = true;
                Log.info("Initial ML-DSA-87 key pair generated for one-time download");
            } else validatePair(pub, priv);
        } else if (!"true".equals(marker)) throw new GeneralSecurityException("Invalid registration marker");
        // No setup code. After issuance, never retain a recoverable private key
        // in the CURRENT authorization state (older backups may still contain it).
        for (String k : List.of("registration_code", "registration_hash"))
            if (p.remove(k) != null) changed = true;
        if ("true".equals(p.getProperty("registered"))) {
            if (!p.containsKey("public_key"))
                throw new GeneralSecurityException("Registered owner public key missing; restore backup");
            Crypto.validatePublic(Crypto.un64(p.getProperty("public_key")));
            for (String k : List.of("owner_private", "initial_public", "initial_private", "rot.private"))
                if (p.remove(k) != null) changed = true;
            if (p.keySet().removeIf(k -> k.toString().startsWith("reg."))) changed = true;
        }
        if (reset) {
            Log.warn("Missing signing material initialized; clearing incompatible authorization records");
            p.keySet().removeIf(k -> k.toString().startsWith("s.") || k.toString().startsWith("q.") || k.toString().startsWith("reg.") || k.toString().startsWith("rot."));
        }
        java.time.ZoneId.of(p.getProperty("timezone"));
        IpRules.rules(p.getProperty("allowed_ips"));
        Log.info(changed ? "Authorization defaults initialized" : "Authorization state validated; no changes");
        return changed;
    }

    private static void validatePair(String pub, String priv) throws GeneralSecurityException {
        if (pub == null || priv == null) throw new GeneralSecurityException("Incomplete stored key pair");
        byte[] raw = Crypto.un64(priv);
        try {
            if (!Crypto.verifyFile(raw, Crypto.un64(pub)))
                throw new GeneralSecurityException("Stored key pair mismatch");
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static Crypto master(String supplied) throws GeneralSecurityException {
        if (supplied == null || supplied.isBlank())
            throw new GeneralSecurityException("AUTH_MASTER_KEY is required (Base64URL, 32 random bytes)");
        byte[] raw;
        try {
            raw = Crypto.un64(supplied.strip());
        } catch (IllegalArgumentException e) {
            throw new GeneralSecurityException("Invalid AUTH_MASTER_KEY encoding");
        }
        try {
            if (raw.length != 32) throw new GeneralSecurityException("AUTH_MASTER_KEY must contain 32 bytes");
            return new Crypto(raw);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }
}
