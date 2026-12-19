package com.exchange.dmr.cn.agent.host.owner;

import java.net.URI;

/**
 * Ambient cookies are accepted only for the same origin, matching existing Auth transport policy.
 */
public final class OwnerOrigin {
    private static String origin(String scheme, String host, int port) throws Exception {
        if (!java.util.Set.of("http", "https").contains(scheme) || port < 1 || port > 65535)
            throw new IllegalArgumentException("Origin");
        URI u = new URI(scheme, null, host, port, null, null, null);
        if (u.getHost() == null) throw new IllegalArgumentException("Host");
        return new URI(scheme, null, u.getHost(), port == (scheme.equals("https") ? 443 : 80) ? -1 : port, null, null, null).toASCIIString();
    }

    public static boolean allowsCookie(String scheme, String host, int port, String source, String fetchSite) {
        if (fetchSite != null && !java.util.Set.of("same-origin", "none").contains(fetchSite)) return false;
        try {
            String expected = origin(scheme, host, port);
            if (source == null) return true;
            URI u = URI.create(source);
            if (u.getHost() == null || u.getUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null || !"".equals(u.getRawPath()) || u.getPort() == 0)
                return false;
            return expected.equalsIgnoreCase(origin(u.getScheme(), u.getHost(), u.getPort() < 0 ? ("https".equals(u.getScheme()) ? 443 : 80) : u.getPort()));
        } catch (Exception e) {
            return false;
        }
    }
}
