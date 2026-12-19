package com.exchange.dmr.cn.agent.connector.protocol;

import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.Map;

/**
 * Trusted plugin SPI. A descriptor is data; no downloaded class or arbitrary script is executed.
 */
public interface ProtocolProvider {
    String protocol();

    Tool load(Map<String, Object> manifest);
}
