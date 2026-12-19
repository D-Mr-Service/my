package com.exchange.dmr.cn.agent.model.configuration;

import com.exchange.dmr.cn.agent.api.Json;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

/**
 * Encrypts entire owner-supplied configuration, including custom header/query/body secrets.
 */
public final class ManifestCipher {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final char[] password;

    public ManifestCipher(String secret) {
        if (secret == null || secret.isBlank())
            throw new IllegalArgumentException("Model config encryption key missing");
        password = secret.toCharArray();
    }

    private SecretKeySpec key(byte[] salt) throws GeneralSecurityException {
        var spec = new PBEKeySpec(password, salt, 120000, 256);
        try {
            return new SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES");
        } finally {
            spec.clearPassword();
        }
    }

    private static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String enc(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static byte[] dec(Map<String, Object> m, String k) {
        return Base64.getDecoder().decode(Json.str(m, k));
    }

    public Map<String, Object> seal(String scope, String id, Map<String, Object> manifest) throws GeneralSecurityException {
        byte[] salt = random(16), iv = random(12);
        var c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, key(salt), new GCMParameterSpec(128, iv));
        c.updateAAD((scope + "\n" + id + "\nmodel-manifest-v1").getBytes(StandardCharsets.UTF_8));
        return Json.map("format", "aes-gcm-v1", "id", id, "salt", enc(salt), "nonce", enc(iv), "payload", enc(c.doFinal(Json.write(manifest).getBytes(StandardCharsets.UTF_8))));
    }

    public Map<String, Object> open(String scope, Map<String, Object> envelope) throws GeneralSecurityException {
        if (!"aes-gcm-v1".equals(envelope.get("format"))) throw new IllegalArgumentException("Model config envelope");
        String id = Json.str(envelope, "id");
        var c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, key(dec(envelope, "salt")), new GCMParameterSpec(128, dec(envelope, "nonce")));
        c.updateAAD((scope + "\n" + id + "\nmodel-manifest-v1").getBytes(StandardCharsets.UTF_8));
        var m = Json.obj(Json.parse(new String(c.doFinal(dec(envelope, "payload")), StandardCharsets.UTF_8)));
        if (!id.equals(m.get("id"))) throw new GeneralSecurityException("Config identity mismatch");
        return m;
    }
}
