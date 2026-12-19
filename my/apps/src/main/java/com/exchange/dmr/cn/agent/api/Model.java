package com.exchange.dmr.cn.agent.api;

public interface Model {
    record Request(String system, String context, int maxOutputTokens, long redactionRevision) {
        public Request(String system, String context, int maxOutputTokens) {
            this(system, context, maxOutputTokens, -1L);
        }
    }

    record Reply(String content, long inputTokens, long outputTokens, String finishReason, String providerId,
                 boolean estimated, String routeId, String proxyId) {
        public Reply(String content, long inputTokens, long outputTokens, String finishReason, String providerId) {
            this(content, inputTokens, outputTokens, finishReason, providerId, false, "", "");
        }

        public Reply(String content, long inputTokens, long outputTokens, String finishReason, String providerId, boolean estimated) {
            this(content, inputTokens, outputTokens, finishReason, providerId, estimated, "", "");
        }

        public Reply routed(String route, String proxy) {
            return new Reply(content, inputTokens, outputTokens, finishReason, providerId, estimated, route, proxy);
        }
    }

    /**
     * Stable non-secret route identity; empty for isolated test/custom models without identity.
     */
    default String identity() {
        return "";
    }

    /**
     * Trusted local tokenizer upper bound including request framing, or -1 for unknown.
     */
    default long inputUpperBound(Request request) {
        return -1;
    }

    /**
     * Only use when trusted code can prove no provider request was sent.
     */
    class NotSent extends Exception {
        public NotSent(String message) {
            super(message);
        }
    }

    /**
     * Route unavailable without sending provider HTTP bytes. Safe to preserve/resume checkpoint.
     */
    final class Unavailable extends NotSent {
        public Unavailable(String message) {
            super(message);
        }
    }

    Reply call(Request request) throws Exception;
}
