package com.exchange.dmr.cn.auth;

import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.Properties;

/**
 * Versioned database envelope. No filesystem or environment is used for new state.
 * The embedded root is a deliberate deployment-specific secret; protect the JAR/source.
 * A database AND application-code compromise defeats this protection.
 */
final class MasterKey {
    private MasterKey() {
    }

    private static final String ROOT_V1 = "2Q0RxCZyiAA6amdiVdxOZkPbquzeCKFZ_FYhe8NdgmE";
    private static final byte FORMAT = 2;
    private static final int WRAPPED_SIZE = 1 + 12 + 32 + 16;
    private static final String WRAP_AAD = "pa_auth_secure/master/v1";

    private static Crypto root() {
        byte[] raw = Crypto.un64(ROOT_V1);
        try {
            return new Crypto(raw);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static boolean isEnvelope(byte[] data) {
        return data != null && data.length > 0 && data[0] == FORMAT;
    }

    record Opened(byte[] wrappedKey, Crypto crypto, Properties state) {
    }

    static Opened create(Properties state) throws GeneralSecurityException {
        byte[] raw = Crypto.random(32);
        try {
            return new Opened(root().encrypt(WRAP_AAD, raw), new Crypto(raw), state);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static Opened open(byte[] data) throws Exception {
        if (!isEnvelope(data) || data.length < 1 + WRAPPED_SIZE + 29)
            throw new GeneralSecurityException("Invalid database key envelope");
        byte[] wrapped = Arrays.copyOfRange(data, 1, 1 + WRAPPED_SIZE);
        byte[] raw = root().decrypt(WRAP_AAD, wrapped);
        try {
            if (raw.length != 32) throw new GeneralSecurityException("Invalid database data key");
            Crypto crypto = new Crypto(raw);
            Properties state = AuthState.decode(Arrays.copyOfRange(data, 1 + WRAPPED_SIZE, data.length), crypto);
            return new Opened(wrapped, crypto, state);
        } finally {
            Arrays.fill(raw, (byte) 0);
        }
    }

    static byte[] seal(Opened opened) throws Exception {
        if (opened.wrappedKey().length != WRAPPED_SIZE) throw new GeneralSecurityException("Invalid wrapped key");
        byte[] payload = AuthState.encode(opened.state(), opened.crypto());
        byte[] out = new byte[1 + WRAPPED_SIZE + payload.length];
        out[0] = FORMAT;
        System.arraycopy(opened.wrappedKey(), 0, out, 1, WRAPPED_SIZE);
        System.arraycopy(payload, 0, out, 1 + WRAPPED_SIZE, payload.length);
        return out;
    }
}
