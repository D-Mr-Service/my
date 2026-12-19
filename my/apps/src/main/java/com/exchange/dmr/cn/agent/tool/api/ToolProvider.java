package com.exchange.dmr.cn.agent.tool.api;

import java.nio.file.Path;
import java.util.Collection;

/**
 * Trusted classpath SPI: providers are operator-installed, not generated and loaded by the model.
 */
public interface ToolProvider {
    Collection<Tool> tools(Path workspace) throws Exception;
}
