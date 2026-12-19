package com.exchange.dmr.cn.agent.model.tokenizer;

import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration;

/**
 * Optional local, deterministic tokenizer SPI. Include serialized provider framing and system/user input. Return a safe upper bound, or -1 if unknown. Never perform external inference.
 */
public interface TokenizerProvider {
    boolean supports(ModelConfiguration configuration);

    long inputUpperBound(ModelConfiguration configuration, Model.Request request);
}
