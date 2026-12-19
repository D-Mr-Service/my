package com.exchange.dmr.cn.agent.runtime.checkpoint;

import com.exchange.dmr.cn.agent.api.Json;

import javax.crypto.Cipher;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Authenticated checkpoint envelope. Only SQL scheduling metadata remains clear.
 * Legacy plaintext rows are readable; rotated keys support legacy decryption, but records are not migrated automatically.
 */
public final class CheckpointCipher {
    private static final String FORMAT = "checkpoint-aes-gcm-v1";
    private final List<SecretKeySpec> keys;
    private final SecureRandom random = new SecureRandom();

    public CheckpointCipher(String secret, String scope) throws GeneralSecurityException {
        this(secret, List.of(), scope);
    }

    /** Writes use the new primary key; decrypt can fall back to a protected legacy key during rotation. */
    public CheckpointCipher(String primary, List<String> legacy, String scope) throws GeneralSecurityException {
        if (primary == null || primary.isBlank()) throw new IllegalArgumentException("Checkpoint encryption key missing");
        var derived = new ArrayList<SecretKeySpec>();
        var unique = new LinkedHashSet<String>();
        unique.add(primary);
        for (String candidate : legacy) if (candidate != null && !candidate.isBlank()) unique.add(candidate);
        for (String candidate : unique) {
            var spec = new PBEKeySpec(candidate.toCharArray(), ("dmr-checkpoint-v1:" + scope).getBytes(StandardCharsets.UTF_8), 210000, 256);
            try {
                derived.add(new SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(), "AES"));
            } finally {
                spec.clearPassword();
            }
        }
        keys = List.copyOf(derived);
    }

    private static Map<String, Object> metadata(Map<String, Object> value) {
        var out = new LinkedHashMap<String, Object>();
        for (String k : List.of("phase", "checkpointAt")) if (value.containsKey(k)) out.put(k, value.get(k));
        if (value.get("lastOutcome") instanceof Map<?, ?> m && m.get("status") instanceof String status)
            out.put("lastOutcome", Json.map("status", status));
        return out;
    }

    private static byte[] aad(String scope, String task, int seq) {
        return Json.write(List.of(FORMAT, scope, task, seq)).getBytes(StandardCharsets.UTF_8);
    }

    public String seal(String scope, String task, int seq, Map<String, Object> value) throws GeneralSecurityException {
        byte[] nonce = new byte[12];
        random.nextBytes(nonce);
        var cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, keys.getFirst(), new GCMParameterSpec(128, nonce));
        cipher.updateAAD(aad(scope, task, seq));
        var out = metadata(value);
        out.put("checkpointFormat", FORMAT);
        out.put("nonce", Base64.getEncoder().encodeToString(nonce));
        out.put("ciphertext", Base64.getEncoder().encodeToString(cipher.doFinal(Json.write(value).getBytes(StandardCharsets.UTF_8))));
        return Json.write(out);
    }

    public static Map<String, Object> read(CheckpointCipher cipher, String scope, String task, int seq, String stored) throws GeneralSecurityException {
        var envelope = Json.obj(Json.parse(stored));
        if (!envelope.containsKey("checkpointFormat")) {
            if (envelope.containsKey("ciphertext") || envelope.containsKey("nonce"))
                throw new GeneralSecurityException("Invalid checkpoint envelope");
            return envelope;
        }
        if (cipher == null || !FORMAT.equals(envelope.get("checkpointFormat")))
            throw new GeneralSecurityException("Checkpoint key or format unavailable");
        return cipher.open(scope, task, seq, envelope);
    }

    private Map<String, Object> open(String scope, String task, int seq, Map<String, Object> envelope) throws GeneralSecurityException {
        final byte[] nonce, ciphertext;
        try {
            nonce = Base64.getDecoder().decode(Json.str(envelope, "nonce"));
            ciphertext = Base64.getDecoder().decode(Json.str(envelope, "ciphertext"));
        } catch (IllegalArgumentException invalid) {
            throw new GeneralSecurityException("Invalid checkpoint envelope", invalid);
        }
        if (nonce.length != 12) throw new GeneralSecurityException("Checkpoint nonce");
        GeneralSecurityException last = null;
        for (var key : keys) try {
            var cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, nonce));
            cipher.updateAAD(aad(scope, task, seq));
            var value = Json.obj(Json.parse(new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8)));
            if (!metadata(value).equals(metadata(envelope))) throw new GeneralSecurityException("Checkpoint metadata mismatch");
            return value;
        } catch (GeneralSecurityException | IllegalArgumentException invalid) {
            last = invalid instanceof GeneralSecurityException g ? g : new GeneralSecurityException("Invalid checkpoint plaintext", invalid);
        }
        throw new GeneralSecurityException("Checkpoint decryption failed for configured key versions", last);
    }
}
