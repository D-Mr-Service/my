package com.exchange.dmr.cn.agent.tool.files;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Bounded direct child process; no shell, no model-controlled executable, flags or environment.
 * Not an OS sandbox: running Maven/tests executes project code. Deploy such a runner only in
 * an OS account/container isolated from private credentials and unintended network access.
 */
final class ProjectProcess {
    private static final int CAP = 64 * 1024;

    record Result(int exit, boolean timedOut, boolean omitted, byte[] bytes) {
        String text() throws Exception {
            return StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString();
        }

        String report() {
            String content = "";
            if (!omitted) try {
                content = text();
            } catch (Exception invalid) {
                content = "[WITHHELD: non-UTF-8 process output]";
            }
            return Json.write(Json.map("status", timedOut ? "TIMED_OUT" : exit == 0 ? "EXIT_ZERO" : "EXIT_NONZERO", "exitCode", exit, "outputOmitted", omitted, "output", omitted ? "[WITHHELD: output exceeded capture bound]" : content, "businessVerification", "PROCESS_EXIT_ONLY"));
        }
    }

    private static void stop(Process p) {
        var descendants = p.descendants().toList();
        for (var child : descendants) child.destroy();
        p.destroy();
        for (var child : descendants) if (child.isAlive()) child.destroyForcibly();
        if (p.isAlive()) p.destroyForcibly();
    }

    static Result run(Path root, List<String> command, Map<String, String> env, long timeout) throws Exception {
        return run(root, command, env, timeout, false);
    }

    static Result run(Path root, List<String> command, Map<String, String> env, long timeout, boolean stdoutOnly) throws Exception {
        if (timeout < 1 || timeout > 300 || command.isEmpty() || !Path.of(command.getFirst()).isAbsolute())
            throw new IllegalArgumentException("Process contract");
        var pb = new ProcessBuilder(command).directory(root.toFile()).redirectErrorStream(true);
        if (stdoutOnly) pb.redirectErrorStream(false).redirectError(ProcessBuilder.Redirect.DISCARD);
        var e = pb.environment();
        e.clear();
        e.putAll(env);
        Process p = pb.start();
        var future = new FutureTask<Result>(() -> {
            var out = new ByteArrayOutputStream();
            boolean overflow = false;
            try (var in = p.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) >= 0; ) {
                    if (!overflow) {
                        if (out.size() + n <= CAP) out.write(buf, 0, n);
                        else {
                            overflow = true;
                            out.reset();
                        }
                    }
                }
            }
            return new Result(0, false, overflow, out.toByteArray());
        });
        Thread reader = Thread.startVirtualThread(future);
        boolean finished = false;
        try {
            p.getOutputStream().close();
            finished = p.waitFor(timeout, TimeUnit.SECONDS);
            if (!finished) {
                stop(p);
                return new Result(-1, true, true, new byte[0]);
            }
            Result captured;
            try {
                captured = future.get(2, TimeUnit.SECONDS);
            } catch (TimeoutException ex) {
                return new Result(p.exitValue(), false, true, new byte[0]);
            }
            return new Result(p.exitValue(), false, captured.omitted(), captured.bytes());
        } finally {
            if (!finished || p.isAlive()) stop(p);
            if (!future.isDone()) {
                future.cancel(true);
                try {
                    p.getInputStream().close();
                } catch (IOException ignored) {
                }
            }
            reader.interrupt();
        }
    }

    static Map<String, String> environment(Path temp) {
        var e = new HashMap<String, String>();
        for (String k : List.of("SystemRoot", "WINDIR", "LANG", "LC_ALL")) {
            String v = System.getenv(k);
            if (v != null) e.put(k, v);
        }
        e.put("HOME", temp.toString());
        e.put("USERPROFILE", temp.toString());
        e.put("TMPDIR", temp.toString());
        e.put("TMP", temp.toString());
        e.put("TEMP", temp.toString());
        e.put("GIT_CONFIG_NOSYSTEM", "1");
        e.put("GIT_CONFIG_GLOBAL", temp.resolve("empty-git-config").toString());
        e.put("GIT_TERMINAL_PROMPT", "0");
        e.put("GIT_OPTIONAL_LOCKS", "0");
        return e;
    }

    static void clean(Path dir) throws IOException {
        try (var files = Files.walk(dir)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }
}
