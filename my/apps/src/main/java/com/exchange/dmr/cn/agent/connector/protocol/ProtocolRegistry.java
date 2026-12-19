package com.exchange.dmr.cn.agent.connector.protocol;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.*;

public final class ProtocolRegistry {
    private final Map<String, ProtocolProvider> providers = new TreeMap<>();

    public ProtocolRegistry() {
        this(ServiceLoader.load(ProtocolProvider.class));
    }

    public ProtocolRegistry(Iterable<ProtocolProvider> extra) {
        for (var p : extra) register(p);
    }

    public synchronized void register(ProtocolProvider p) {
        if (p == null || !p.protocol().matches("[a-z][a-z0-9-]{0,60}") || builtins().contains(p.protocol()) || providers.putIfAbsent(p.protocol(), p) != null)
            throw new IllegalArgumentException("Duplicate protocol provider");
    }

    public static Set<String> builtins() {
        return Set.of("jsonrpc-http", "jsonrpc-websocket", "http-template", "websocket-template");
    }

    public synchronized Set<String> protocols() {
        var a = new TreeSet<>(builtins());
        a.addAll(providers.keySet());
        return Set.copyOf(a);
    }

    public Tool load(Map<String, Object> manifest) {
        String p = Json.str(manifest, "protocol");
        if (Set.of("http-template", "websocket-template").contains(p))
            return com.exchange.dmr.cn.agent.connector.template.TemplateTool.load(manifest);
        if (builtins().contains(p)) return JsonRpcTool.load(manifest);
        ProtocolProvider provider;
        synchronized (this) {
            provider = providers.get(p);
        }
        if (provider == null)
            throw new IllegalArgumentException("Unknown protocol; provide a trusted ProtocolProvider or MCP adapter: " + p);
        return Objects.requireNonNull(provider.load(manifest));
    }
}
