package com.exchange.dmr.cn.auth;

import com.exchange.dmr.cn.Log;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Semaphore;

/**
 * Three POST business routes; OPTIONS is only a browser transport handshake.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public final class AuthSurfaceFilter extends OncePerRequestFilter {
    private final Semaphore inFlight = new Semaphore(12, true);
    private static final String CORS_HEADERS = "Content-Type, Authorization, X-PA-Request, X-PA-Action, X-PA-Timezone, X-Pair-Id, X-Pair-Secret, X-PA-Token-Mode, X-PA-Rotation-Ticket";
    private static final Set<String> ALLOWED_HEADERS = Set.of("content-type", "authorization",
            "x-pa-request", "x-pa-action", "x-pa-timezone", "x-pair-id", "x-pair-secret", "x-pa-token-mode", "x-pa-rotation-ticket");

    static void securityHeaders(HttpServletRequest request, HttpServletResponse response) {
        response.setHeader("Cache-Control", "no-store, max-age=0");
        response.setHeader("Pragma", "no-cache");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("X-Frame-Options", "DENY");
        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("Content-Security-Policy", "default-src 'none'; frame-ancestors 'none'; sandbox");
        if (request.isSecure()) response.setHeader("Strict-Transport-Security", "max-age=31536000");
    }

    private static void reject(HttpServletResponse response, int status) throws IOException {
        response.setStatus(status);
        if (status != 404) {
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"Request rejected\"}");
        }
    }

    private static void cors(HttpServletResponse response) {
        // Deliberately NO Access-Control-Allow-Credentials. Cross-origin clients use explicit tokens.
        response.setHeader("Access-Control-Allow-Origin", "*");
        response.setHeader("Access-Control-Expose-Headers", "Content-Disposition");
    }

    private static boolean preflightHeaders(HttpServletRequest request) {
        var headers = request.getHeaders("Access-Control-Request-Headers");
        if (headers == null) return true;
        while (headers.hasMoreElements()) {
            String value = headers.nextElement();
            if (value.length() > 1024) return false;
            for (String name : value.split(",", -1))
                if (!ALLOWED_HEADERS.contains(name.strip().toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }

    @Override
    protected boolean shouldNotFilterErrorDispatch() {
        return false;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        securityHeaders(request, response);
        String uri = request.getRequestURI(), context = request.getContextPath();
        String path = uri.startsWith(context) ? uri.substring(context.length()) : "";
        String method = request.getMethod(), query = request.getQueryString();
        if (!AuthRoutes.allowed("POST", path, query)) {
            reject(response, 404);
            return;
        }
        if ("OPTIONS".equals(method)) {
            if (request.getHeader("Origin") == null || request.getHeader("Access-Control-Request-Method") == null) {
                reject(response, 404);
                return;
            }
            if (!"POST".equals(request.getHeader("Access-Control-Request-Method")) || !preflightHeaders(request)) {
                reject(response, 403);
                return;
            }
            cors(response);
            response.setHeader("Access-Control-Allow-Methods", "POST");
            response.setHeader("Access-Control-Allow-Headers", CORS_HEADERS);
            response.setHeader("Access-Control-Max-Age", "600");
            response.addHeader("Vary", "Access-Control-Request-Method");
            response.addHeader("Vary", "Access-Control-Request-Headers");
            response.setStatus(204);
            return; // No controller or database access.
        }
        if (!AuthRoutes.allowed(method, path, query)) {
            reject(response, 404);
            return;
        }
        cors(response);
        if (!inFlight.tryAcquire()) {
            reject(response, 429);
            return;
        }
        long start = System.nanoTime();
        try {
            chain.doFilter(request, response);
        } finally {
            inFlight.release();
            Log.info("Authorization HTTP completed status=" + response.getStatus() + " ms=" + (System.nanoTime() - start) / 1_000_000);
        }
    }
}
