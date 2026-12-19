package com.exchange.dmr.cn.agent.host.owner;

import java.util.Objects;

/**
 * Single owner authorization. Revalidate original Auth session on every request; no extra roles or ACLs.
 */
public final class OwnerSessionGate {
    @FunctionalInterface
    public interface Verify {
        boolean valid(String token, String actualIp) throws Exception;
    }

    @FunctionalInterface
    public interface Operation<T> {
        T run() throws Exception;
    }

    public static final class Denied extends Exception {
        public Denied() {
            super("Authentication required");
        }
    }

    private final Verify verifier;

    public OwnerSessionGate(Verify verifier) {
        this.verifier = Objects.requireNonNull(verifier);
    }

    public <T> T invoke(String token, String actualIp, Operation<T> operation) throws Exception {
        if (token == null || token.isBlank() || token.length() > 8192 || actualIp == null || actualIp.isBlank())
            throw new Denied();
        boolean valid;
        try {
            valid = verifier.valid(token, actualIp);
        } catch (Exception e) {
            throw new Denied();
        }
        if (!valid) throw new Denied();
        return operation.run();
    }
}
