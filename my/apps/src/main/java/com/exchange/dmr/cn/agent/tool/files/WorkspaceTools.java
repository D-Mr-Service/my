package com.exchange.dmr.cn.agent.tool.files;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolProvider;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * Dedicated task workspace only. No access to host auth, state, or arbitrary paths.
 */
public final class WorkspaceTools implements ToolProvider {
    public Collection<Tool> tools(Path workspace) throws Exception {
        Files.createDirectories(workspace);
        Path root = workspace.toRealPath();
        return List.of(
                tool("file.list", "List files in a task workspace directory", Map.of("path", "relative directory, . for root"), a -> {
                    Path p = path(root, a.get("path"));
                    try (var stream = Files.list(p)) {
                        return Json.write(stream.filter(x -> !Files.isSymbolicLink(x)).limit(100).map(x -> x.getFileName().toString()).toList());
                    }
                }),
                tool("file.read", "Read a bounded UTF-8 task file", Map.of("path", "relative file"), a -> {
                    Path p = path(root, a.get("path"));
                    if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > 16000)
                        throw new IllegalArgumentException("File unavailable or too large");
                    return Files.readString(p);
                }),
                tool("file.create", "Create a new UTF-8 file in the task workspace; never overwrites", Map.of("path", "relative file", "content", "UTF-8 content"), a -> {
                    Path p = path(root, a.get("path"));
                    byte[] bytes = a.get("content").getBytes(StandardCharsets.UTF_8);
                    if (bytes.length > 16000) throw new IllegalArgumentException("File too large");
                    Files.write(p, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                    return "Created " + root.relativize(p);
                }));
    }

    private static Path path(Path root, String name) throws Exception {
        Path raw = Path.of(name);
        if (raw.isAbsolute()) throw new IllegalArgumentException("Absolute path denied");
        for (Path part : raw) if (part.toString().equals("..")) throw new IllegalArgumentException("Traversal denied");
        Path p = root.resolve(raw).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("Outside workspace");
        Path current = root;
        for (Path part : root.relativize(p)) {
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw new IllegalArgumentException("Symbolic link denied");
        }
        return p;
    }

    private interface Operation {
        String run(Map<String, String> a) throws Exception;
    }

    private static Tool tool(String id, String description, Map<String, String> args, Operation op) {
        return new Tool() {
            public String id() {
                return id;
            }

            public String description() {
                return description;
            }

            public Map<String, String> arguments() {
                return args;
            }

            public String execute(Map<String, String> a) throws Exception {
                return op.run(a);
            }
        };
    }
}
