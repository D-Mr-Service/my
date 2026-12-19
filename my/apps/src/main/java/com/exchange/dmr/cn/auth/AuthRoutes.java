package com.exchange.dmr.cn.auth;

import java.util.Set;

/**
 * Exact HTTP surface. Authentication routes plus one bearer-authenticated agent operation route.
 */
final class AuthRoutes {
    static final String REGISTER = "/api/auth/register/prepare";
    static final String LOGIN = "/api/auth/login";
    static final String SCAN = "/api/auth/scan";
    private static final Set<String> ALL = Set.of(REGISTER, LOGIN, SCAN, "/api/agent/operate");

    static boolean allowed(String method, String path, String query) {
        return "POST".equals(method) && query == null && path != null && ALL.contains(path);
    }

    private AuthRoutes() {
    }
}
