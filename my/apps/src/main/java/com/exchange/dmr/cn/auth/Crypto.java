package com.exchange.dmr.cn.auth;

import org.bouncycastle.jcajce.interfaces.MLDSAPrivateKey;
import org.bouncycastle.jcajce.interfaces.MLDSAPublicKey;
import org.bouncycastle.jcajce.spec.MLDSAParameterSpec;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Crypto {
    static final SecureRandom RNG = new SecureRandom();

    static {
        Security.addProvider(new BouncyCastleProvider());
    }

    static final String ALG = "ML-DSA-87";
    static final String HEADER = b64(bytes("{\"alg\":\"HS512\",\"typ\":\"JWT\"}"));
    private static final Pattern CLAIMS = Pattern.compile("\\{\"iss\":\"personal-auth\",\"aud\":\"personal-api\",\"sub\":\"owner\",\"typ\":\"access\",\"sid\":\"([0-9a-f-]{36})\",(?:\"jti\":\"[0-9a-f-]{36}\",)?\"iat\":([0-9]{1,19}),\"exp\":([0-9]{1,19})}");
    private final byte[] master;

    public Crypto(byte[] master) {
        if (master.length != 32) throw new IllegalArgumentException("Master key must be 32 bytes");
        this.master = master.clone();
    }

    static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RNG.nextBytes(b);
        return b;
    }

    static String b64(byte[] b) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    static byte[] un64(String s) {
        return Base64.getUrlDecoder().decode(s);
    }

    static boolean eq(byte[] a, byte[] b) {
        return MessageDigest.isEqual(a, b);
    }

    static byte[] mac(byte[] key, byte[] value) throws GeneralSecurityException {
        Mac m = Mac.getInstance("HmacSHA512");
        m.init(new SecretKeySpec(key, "HmacSHA512"));
        return m.doFinal(value);
    }

    public byte[] encrypt(String label, byte[] value) throws GeneralSecurityException {
        byte[] nonce = random(12);
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(master, "AES"), new GCMParameterSpec(128, nonce));
        c.updateAAD(bytes(label));
        byte[] enc = c.doFinal(value);
        byte[] out = new byte[1 + 12 + enc.length];
        out[0] = 1;
        System.arraycopy(nonce, 0, out, 1, 12);
        System.arraycopy(enc, 0, out, 13, enc.length);
        return out;
    }

    public byte[] decrypt(String label, byte[] value) throws GeneralSecurityException {
        if (value.length < 29 || value[0] != 1) throw new GeneralSecurityException("Invalid encrypted value");
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(master, "AES"), new GCMParameterSpec(128, Arrays.copyOfRange(value, 1, 13)));
        c.updateAAD(bytes(label));
        return c.doFinal(value, 13, value.length - 13);
    }

    static byte[] jwtKey(byte[] seed, byte[] salt) throws GeneralSecurityException { // HKDF extract + expand, SHA-512
        byte[] prk = mac(salt, seed);
        try {
            return mac(prk, bytes("personal-auth/jwt/HS512\u0001"));
        } finally {
            Arrays.fill(prk, (byte) 0);
        }
    }

    static KeyPair generate() throws GeneralSecurityException {
        KeyPairGenerator g = KeyPairGenerator.getInstance(ALG, "BC");
        g.initialize(MLDSAParameterSpec.ml_dsa_87, RNG);
        return g.generateKeyPair();
    }

    static PublicKey validatePublic(byte[] pub) throws GeneralSecurityException {
        PublicKey key = KeyFactory.getInstance(ALG, "BC").generatePublic(new X509EncodedKeySpec(pub));
        if (!(key instanceof MLDSAPublicKey k) || !ALG.equalsIgnoreCase(k.getParameterSpec().getName()))
            throw new GeneralSecurityException("Invalid owner public key");
        return key;
    }

    static boolean verifyFile(byte[] file, byte[] pub) throws GeneralSecurityException {
        // Only the stored public key determines the valid owner. The initial private key is removed from the current database state after its one-time issuance.
        KeyFactory f = KeyFactory.getInstance(ALG, "BC");
        PublicKey p = validatePublic(pub);
        try {
            PrivateKey k = f.generatePrivate(new PKCS8EncodedKeySpec(file));
            if (!(k instanceof MLDSAPrivateKey priv) || !ALG.equalsIgnoreCase(priv.getParameterSpec().getName()))
                return false;
            byte[] nonce = random(64);
            Signature s = Signature.getInstance(ALG, "BC");
            s.initSign(k, RNG);
            s.update(bytes("personal-auth/file/v1"));
            s.update(nonce);
            byte[] signature = s.sign();
            s.initVerify(p);
            s.update(bytes("personal-auth/file/v1"));
            s.update(nonce);
            return s.verify(signature);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    static String issue(byte[] key, UUID sid, long iat, long exp) throws GeneralSecurityException {
        if (iat < 0 || exp <= iat) throw new GeneralSecurityException("Invalid JWT timestamps");
        String payload = "{\"iss\":\"personal-auth\",\"aud\":\"personal-api\",\"sub\":\"owner\",\"typ\":\"access\",\"sid\":\"" + sid + "\",\"jti\":\"" + UUID.randomUUID() + "\",\"iat\":" + iat + ",\"exp\":" + exp + "}";
        String body = HEADER + "." + b64(bytes(payload));
        return body + "." + b64(mac(key, bytes(body)));
    }

    static UUID verify(byte[] key, String token, long now) throws GeneralSecurityException {
        try {
            if (token == null || token.length() > 2048) return null;
            String[] p = token.split("\\.", -1);
            if (p.length != 3 || !p[0].equals(HEADER) || !eq(mac(key, bytes(p[0] + "." + p[1])), un64(p[2])))
                return null;
            byte[] claimBytes = un64(p[1]);
            if (!b64(claimBytes).equals(p[1]) || !b64(un64(p[2])).equals(p[2])) return null;
            Matcher m = CLAIMS.matcher(new String(claimBytes, StandardCharsets.UTF_8));
            if (!m.matches()) return null;
            long iat = Long.parseLong(m.group(2)), exp = Long.parseLong(m.group(3));
            if (now < 0 || iat < 0 || (iat > now && iat - now > 5) || exp <= now || exp <= iat) return null;
            return UUID.fromString(m.group(1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
