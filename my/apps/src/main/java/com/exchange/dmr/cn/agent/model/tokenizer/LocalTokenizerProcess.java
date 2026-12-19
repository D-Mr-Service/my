package com.exchange.dmr.cn.agent.model.tokenizer;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.language.translation.TranslationService;
import com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/**
 * Opt-in, owner-installed local tokenizer. No URL, API key or model-controlled executable is passed.
 * It is a supplemental estimator; never lower the conservative byte floor using an unverified count.
 */
public final class LocalTokenizerProcess implements TokenizerProvider {
    private final List<String> command;
    private final Set<String> routes;
    private long retryAfter;
    private final LinkedHashMap<String, Long> cache = new LinkedHashMap<>(64, .75f, true) {
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > 64;
        }
    };

    public LocalTokenizerProcess(List<String> command, Set<String> routes) {
        if (command.isEmpty() || command.size() > 16 || routes.isEmpty() || routes.size() > 128 || command.stream().anyMatch(x -> x.isBlank() || x.length() > 4096 || x.indexOf(0) >= 0))
            throw new IllegalArgumentException("Local tokenizer command bounds");
        Path exe = Path.of(command.getFirst());
        if (!exe.isAbsolute() || !Files.isRegularFile(exe))
            throw new IllegalArgumentException("Use an absolute installed tokenizer executable");
        this.command = List.copyOf(command);
        this.routes = Set.copyOf(routes);
    }

    public static Optional<LocalTokenizerProcess> configured() {
        String cmd = System.getProperty("agent.tokenizer.command", ""), rs = System.getProperty("agent.tokenizer.routes", "");
        if (cmd.isBlank() && rs.isBlank()) return Optional.empty();
        if (!(Json.parse(cmd) instanceof List<?> c) || !(Json.parse(rs) instanceof List<?> r))
            throw new IllegalArgumentException("Tokenizer command and routes must be JSON arrays");
        return Optional.of(new LocalTokenizerProcess(c.stream().map(x -> {
            if (!(x instanceof String s)) throw new IllegalArgumentException("Tokenizer argument");
            return s;
        }).toList(), new HashSet<>(r.stream().map(x -> {
            if (!(x instanceof String s)) throw new IllegalArgumentException("Tokenizer route");
            return s;
        }).toList())));
    }

    private static String route(ModelConfiguration c) {
        return c.protocol() + ":" + c.name();
    }

    public boolean supports(ModelConfiguration c) {
        return routes.contains(route(c));
    }

    public synchronized long inputUpperBound(ModelConfiguration c, Model.Request r) {
        if (!supports(c)) return -1;
        String text = Json.write(List.of(r.system(), r.context()));
        long floor = text.getBytes(StandardCharsets.UTF_8).length;
        if (text.length() > 500000 || System.currentTimeMillis() < retryAfter) return floor;
        String body = Json.write(Json.map("protocol", c.protocol(), "model", c.name(), "system", r.system(), "context", r.context()));
        String key = TranslationService.digest(body);
        Long saved = cache.get(key);
        if (saved != null) return Math.max(floor, saved);
        Process process = null;
        FutureTask<Long> task = null;
        try {
            var builder = new ProcessBuilder(command);
            var env = builder.environment();
            var inherited = new HashMap<>(env);
            env.clear();
            for (String k : List.of("SystemRoot", "WINDIR", "LANG", "LC_ALL", "TEMP", "TMP"))
                if (inherited.containsKey(k)) env.put(k, inherited.get(k));
            env.put("PYTHONNOUSERSITE", "1");
            env.put("HF_HUB_OFFLINE", "1");
            env.put("TRANSFORMERS_OFFLINE", "1");
            env.put("TOKENIZERS_PARALLELISM", "false");
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            process = builder.start();
            final Process p = process;
            task = new FutureTask<>(() -> {
                try (var out = p.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
                byte[] response;
                try (var in = p.getInputStream()) {
                    response = in.readNBytes(4097);
                }
                if (response.length > 4096 || !p.waitFor(1, TimeUnit.SECONDS) || p.exitValue() != 0)
                    throw new IllegalArgumentException("Tokenizer output");
                var obj = Json.obj(Json.parse(StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(response)).toString()));
                long n = Json.num(obj, "inputTokens");
                if (!obj.keySet().equals(Set.of("inputTokens")) || n < 0 || n > 4_000_000)
                    throw new IllegalArgumentException("Tokenizer count");
                return n;
            });
            Thread.startVirtualThread(task);
            long count = task.get(3, TimeUnit.SECONDS);
            cache.put(key, count);
            return Math.max(floor, count);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return floor;
        } catch (Exception invalid) {
            retryAfter = System.currentTimeMillis() + 30000;
            return floor;
        } finally {
            if (task != null && !task.isDone()) task.cancel(true);
            if (process != null && process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }
}
