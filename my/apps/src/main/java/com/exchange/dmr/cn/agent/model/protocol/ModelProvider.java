package com.exchange.dmr.cn.agent.model.protocol;

import com.exchange.dmr.cn.agent.api.Model;

/**
 * Trusted Java SPI: adapters may be installed without editing MainAgent.
 */
public interface ModelProvider {
    String protocol();

    Model create(ModelConfiguration configuration);
}
