package com.exchange.dmr.cn.agent.connector.mcp;

import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.nio.file.Path;
import java.util.*;

/**
 * Reopen the approved process for each actual tool call; verify its discovered contract again.
 */
public final class McpStdioProvider {
    private final List<String> command;
    private final Path cwd;
    private final Map<String, String> env;
    private final String version, namespace;
    private final Set<String> names;

    public McpStdioProvider(List<String> command, Path cwd, Map<String, String> env, String version, String namespace, Set<String> names) {
        this.command = List.copyOf(command);
        this.cwd = cwd;
        this.env = Map.copyOf(env);
        this.version = version;
        this.namespace = namespace;
        this.names = Set.copyOf(names);
    }

    private McpClient connect() throws Exception {
        return new McpClient(new McpStdioTransport(command, cwd, env), version);
    }

    public Collection<Tool> discover() throws Exception {
        var result = new ArrayList<Tool>();
        try (var client = connect()) {
            for (var t : client.discover(namespace, names)) {
                String id = t.id();
                Map<String, String> schema = t.arguments();
                result.add(Tools.of(id, t.description(), schema, a -> {
                    try (var call = connect()) {
                        var current = call.discover(namespace, names).stream().filter(x -> x.id().equals(id)).findFirst().orElseThrow();
                        if (!schema.equals(current.arguments()))
                            throw new IllegalStateException("MCP tool contract changed");
                        return current.execute(a);
                    }
                }));
            }
        }
        return result;
    }
}
