package com.exchange.dmr.cn.agent.cli;

import com.exchange.dmr.cn.agent.configuration.ManagedAgentConfiguration;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.Import;

/**
 * Local trusted operator entry. Same application.yml and managed service as Main; no HTTP listener.
 */
@EnableAutoConfiguration
@Import(ManagedAgentConfiguration.class)
public final class AgentCli {
    public static void main(String[] args) {
        if (java.util.Arrays.stream(args).noneMatch(x -> x.startsWith("--agent.command=")))
            throw new IllegalArgumentException("Specify --agent.command (run, resume, extend, language, set-language, translate, catalog, tool, localized-tool, signal, dispatch-event, approve-http, approve-openapi, approve-mcp, revoke, ...)");
        try (var context = new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run(args)) { /* Runner executes synchronously. Context closes after completion. */ }
    }
}
