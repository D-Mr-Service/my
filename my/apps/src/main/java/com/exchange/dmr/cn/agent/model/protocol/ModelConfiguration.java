package com.exchange.dmr.cn.agent.model.protocol;

import java.net.URI;

public record ModelConfiguration(String protocol, URI endpoint, String key, String name, boolean local, int window,
                                 java.util.Map<String, Object> mapping) {
    public ModelConfiguration(String protocol, URI endpoint, String key, String name, boolean local, int window) {
        this(protocol, endpoint, key, name, local, window, java.util.Map.of());
    }

    public ModelConfiguration {
        if (protocol == null || protocol.isBlank() || endpoint == null || key == null || name == null || name.isBlank() || window < 4096 || window > 2_000_000)
            throw new IllegalArgumentException("Invalid model configuration");
        mapping = java.util.Map.copyOf(mapping);
    }

    @Override
    public String toString() {
        return protocol + ":" + name;
    }
}
