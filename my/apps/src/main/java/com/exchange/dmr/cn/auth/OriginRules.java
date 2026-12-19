package com.exchange.dmr.cn.auth;

import java.net.URI;

/**
 * Origin is used only to protect ambient cookies, never to authorize clients.
 */
final class OriginRules {
    private OriginRules() {
    }

    static String origin(String scheme, String host, int port) {
        try {
            if ((!"http".equals(scheme) && !"https".equals(scheme)) || port < 1 || port > 65535)
                throw new IllegalArgumentException();
            URI uri = new URI(scheme, null, host, port, null, null, null);
            if (uri.getHost() == null) throw new IllegalArgumentException();
            int standard = "https".equals(scheme) ? 443 : 80;
            return new URI(scheme, null, uri.getHost(), port == standard ? -1 : port,
                    null, null, null).toASCIIString();
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid request origin");
        }
    }

    /**
     * Native clients and same-origin browsers retain the existing HttpOnly cookie flow.
     */
    static boolean cookieAllowed(String expected, String source, String fetchSite) {
        if (fetchSite != null && !"same-origin".equals(fetchSite) && !"none".equals(fetchSite))
            return false;
        if (source == null) return true;
        try {
            URI a = URI.create(expected), b = URI.create(source);
            if (b.getHost() == null || b.getRawUserInfo() != null || b.getRawQuery() != null
                    || b.getRawFragment() != null || !"".equals(b.getRawPath())
                    || b.getPort() == 0 || b.getPort() > 65535) return false;
            int port = b.getPort() == -1 ? ("https".equals(b.getScheme()) ? 443 : 80) : b.getPort();
            return a.toASCIIString().equalsIgnoreCase(origin(b.getScheme(), b.getHost(), port));
        } catch (RuntimeException e) {
            return false;
        }
    }
}
