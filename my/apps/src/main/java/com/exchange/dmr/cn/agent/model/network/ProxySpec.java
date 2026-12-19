package com.exchange.dmr.cn.agent.model.network;

import com.exchange.dmr.cn.agent.api.Json;

import java.net.IDN;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Explicit owner-approved proxy; credentials are never exposed through toString/catalog.
 */
public record ProxySpec(String id, Type type, String host, int port, String username, String password,
                        boolean enabled) {
    public enum Type {HTTP, HTTPS, SOCKS4, SOCKS4A, SOCKS5, SOCKS5H}

    public static String validId(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{0,59}"))
            throw new IllegalArgumentException("Invalid proxy/route id");
        return id;
    }

    public ProxySpec {
        validId(id);
        Objects.requireNonNull(type);
        Objects.requireNonNull(host);
        if (host.startsWith("[") && host.endsWith("]") && host.contains(":"))
            host = host.substring(1, host.length() - 1);
        boolean literal = host.matches("[0-9.]+") || host.contains(":");
        if (!literal) {
            host = IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).toLowerCase(Locale.ROOT);
            if (host.isEmpty() || host.length() > 253 || host.endsWith(".") || host.matches("[0-9.]+"))
                throw new IllegalArgumentException("Invalid proxy domain");
        } else if (!host.matches("[0-9.]+|[0-9a-fA-F:]+") || host.length() > 45)
            throw new IllegalArgumentException("Invalid proxy address");
        if (literal)
            try {
                if (host.contains(":")) {
                    if (!(InetAddress.getByName(host) instanceof Inet6Address))
                        throw new IllegalArgumentException("IPv6 address");
                } else {
                    String[] parts = host.split("\\.", -1);
                    if (parts.length != 4) throw new IllegalArgumentException("IPv4 address");
                    for (String part : parts)
                        if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255)
                            throw new IllegalArgumentException("IPv4 address");
                }
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException("Invalid proxy IP");
            }
        if (port < 1 || port > 65535) throw new IllegalArgumentException("Proxy port required");
        username = Objects.requireNonNullElse(username, "");
        password = Objects.requireNonNullElse(password, "");
        if (username.getBytes(StandardCharsets.UTF_8).length > 255 || password.getBytes(StandardCharsets.UTF_8).length > 255 || username.chars().anyMatch(c -> c < 32 || c == 127) || password.chars().anyMatch(c -> c < 32 || c == 127))
            throw new IllegalArgumentException("Invalid proxy credentials");
        if ((type == Type.SOCKS4 || type == Type.SOCKS4A) && !password.isEmpty())
            throw new IllegalArgumentException("SOCKS4/4A has no password authentication");
        if ((type == Type.HTTP || type == Type.HTTPS) && username.contains(":"))
            throw new IllegalArgumentException("HTTP proxy username cannot contain colon");
        if (!password.isEmpty() && username.isEmpty())
            throw new IllegalArgumentException("Proxy password requires username");
    }

    public static ProxySpec from(Map<String, Object> m) {
        if (!Set.of("id", "type", "ip", "port", "username", "password", "enabled").containsAll(m.keySet()))
            throw new IllegalArgumentException("Unknown proxy fields");
        if (m.containsKey("enabled") && !(m.get("enabled") instanceof Boolean))
            throw new IllegalArgumentException("Proxy enabled flag");
        return new ProxySpec(Json.str(m, "id"), Type.valueOf(Json.str(m, "type").toUpperCase(Locale.ROOT)), Json.str(m, "ip"), Math.toIntExact(Json.num(m, "port")), m.containsKey("username") ? Json.str(m, "username") : "", m.containsKey("password") ? Json.str(m, "password") : "", !Boolean.FALSE.equals(m.get("enabled")));
    }

    public Map<String, Object> secretManifest() {
        return Json.map("id", id, "type", type.name(), "ip", host, "port", (long) port, "username", username, "password", password, "enabled", enabled);
    }

    public Map<String, Object> publicManifest() {
        return Json.map("id", id, "type", type.name(), "ip", host, "port", port, "hasUsername", !username.isEmpty(), "hasPassword", !password.isEmpty(), "enabled", enabled);
    }

    @Override
    public String toString() {
        return "ProxySpec[" + id + "," + type + "]";
    }
}
