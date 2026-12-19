package com.exchange.dmr.cn.agent.model.routing;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * Non-secret stable identity; credentials are never persisted in task state.
 */
public final class ModelIdentity {
    private ModelIdentity() {
    }

    public static String of(String protocol, URI endpoint, String model) {
        try {
            return protocol + ":" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest((endpoint.toASCIIString() + "\n" + model).getBytes(StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
