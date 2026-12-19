package com.exchange.dmr.cn.agent.tool.files;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * Real filesystem adapter for a deployment-selected project, not a shell.
 * All task registries share one instance; revision checks coordinate agent edits.
 * External editors are not covered by the in-process lock.
 */
public final class ProjectWorkspace {
    private final Path root;
    private final Path git, mavenHome, mavenRepo;
    private static final int MAX_BYTES = 256000, MAX_CONTENT = 64000;

    public ProjectWorkspace(Path directory) throws IOException {
        this(directory, null, null, null);
    }

    public ProjectWorkspace(Path directory, Path git, Path mavenHome, Path mavenRepo) throws IOException {
        root = directory.toRealPath();
        if (!Files.isDirectory(root) || root.getParent() == null)
            throw new IllegalArgumentException("Dedicated project directory required");
        this.git = git == null ? null : git.toRealPath();
        this.mavenHome = mavenHome == null ? null : mavenHome.toRealPath();
        this.mavenRepo = mavenRepo == null ? null : mavenRepo.toRealPath();
        if (this.git != null && (!Files.isRegularFile(this.git) || this.git.startsWith(root)))
            throw new IllegalArgumentException("Git executable must be a deployment path outside the workspace");
        if (this.mavenHome != null && (this.mavenHome.startsWith(root) || this.mavenRepo == null || this.mavenRepo.startsWith(root) || !Files.isDirectory(this.mavenRepo)))
            throw new IllegalArgumentException("Maven installation and dependency repository must be configured outside the project");
    }

    private static NoEffect no(String code) {
        return new NoEffect(code);
    }

    private Path path(String relative) throws Exception {
        if (relative == null || relative.isBlank() || relative.indexOf(0) >= 0 || relative.indexOf(':') >= 0)
            throw no("PROJECT_PATH_INVALID");
        Path p = Path.of(relative);
        if (p.isAbsolute()) throw no("PROJECT_PATH_INVALID");
        Path current = root;
        for (Path part : p) {
            String n = part.toString();
            if (n.equals("..") || n.equalsIgnoreCase(".git") || n.equalsIgnoreCase(".ssh") || n.equalsIgnoreCase(".env") || n.toLowerCase(Locale.ROOT).startsWith(".env.") || n.toLowerCase(Locale.ROOT).matches(".*\\.(pem|p12|pfx|jks|key)"))
                throw no("PROJECT_PATH_INVALID");
            current = current.resolve(part);
            if (Files.isSymbolicLink(current)) throw no("PROJECT_SYMLINK");
        }
        current = current.normalize();
        if (!current.startsWith(root)) throw no("PROJECT_PATH_INVALID");
        return current;
    }

    private static String sha(byte[] bytes) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] bytes(Path p) throws Exception {
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > MAX_BYTES)
            throw no("PROJECT_FILE_UNAVAILABLE");
        try (var in = Files.newInputStream(p, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(MAX_BYTES + 1);
            if (data.length > MAX_BYTES) throw no("PROJECT_FILE_TOO_LARGE");
            return data;
        }
    }

    private static String text(byte[] data) throws Exception {
        String s = StandardCharsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(data)).toString();
        if (s.indexOf(0) >= 0 || s.length() > MAX_CONTENT) throw no("PROJECT_TEXT_UNAVAILABLE");
        return s;
    }

    private static byte[] encoded(String s) throws Exception {
        if (s.indexOf(0) >= 0 || s.length() > MAX_CONTENT) throw no("PROJECT_TEXT_UNAVAILABLE");
        var b = StandardCharsets.UTF_8.newEncoder().encode(java.nio.CharBuffer.wrap(s));
        byte[] data = new byte[b.remaining()];
        b.get(data);
        if (data.length > MAX_BYTES) throw no("PROJECT_FILE_TOO_LARGE");
        return data;
    }

    private synchronized String stat(String relative) throws Exception {
        var data = bytes(path(relative));
        return Json.write(Json.map("path", relative, "bytes", data.length, "sha256", sha(data)));
    }

    private synchronized String read(String relative) throws Exception {
        var data = bytes(path(relative));
        return Json.write(Json.map("path", relative, "sha256", sha(data), "content", text(data)));
    }

    private synchronized String list(String relative) throws Exception {
        Path p = path(relative);
        if (!Files.isDirectory(p, LinkOption.NOFOLLOW_LINKS)) throw no("PROJECT_PATH_INVALID");
        try (var stream = Files.list(p)) {
            var names = stream.filter(x -> !Files.isSymbolicLink(x)).map(x -> x.getFileName().toString()).filter(n -> !n.equalsIgnoreCase(".git") && !n.toLowerCase(Locale.ROOT).startsWith(".env")).sorted().limit(201).toList();
            return Json.write(Json.map("items", names.subList(0, Math.min(200, names.size())), "truncated", names.size() > 200));
        }
    }

    private synchronized String replace(Map<String, String> a) throws Exception {
        String relative = a.get("path");
        Path p = path(relative);
        var old = bytes(p);
        if (!sha(old).equalsIgnoreCase(a.get("sha256"))) throw no("PROJECT_REVISION_CONFLICT");
        String original = text(old), find = a.get("before"), after = a.get("after");
        if (find.isEmpty()) throw no("PROJECT_MATCH_EMPTY");
        int pos = original.indexOf(find);
        if (pos < 0 || original.indexOf(find, pos + 1) >= 0) throw no("PROJECT_MATCH_NOT_UNIQUE");
        byte[] next = encoded(original.substring(0, pos) + after + original.substring(pos + find.length()));
        return atomicReplace(relative, p, old, next);
    }

    private synchronized String create(Map<String, String> a) throws Exception {
        String relative = a.get("path");
        Path p = path(relative);
        byte[] data = encoded(a.get("content"));
        if (!Files.isDirectory(p.getParent(), LinkOption.NOFOLLOW_LINKS)) throw no("PROJECT_PATH_INVALID");
        try {
            Files.write(p, data, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        } catch (FileAlreadyExistsException e) {
            throw no("PROJECT_ALREADY_EXISTS");
        }
        if (!Arrays.equals(bytes(p), data)) throw new IOException("Project create verification failed");
        return Json.write(Json.map("status", "VERIFIED_BY_READBACK", "path", relative, "sha256", sha(data)));
    }

    private String atomicReplace(String relative, Path p, byte[] old, byte[] next) throws Exception {
        Path tmp = Files.createTempFile(p.getParent(), ".agent-edit-", ".tmp");
        try {
            Files.write(tmp, next, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(p, LinkOption.NOFOLLOW_LINKS));
            } catch (UnsupportedOperationException ignored) {
            }
            if (!path(relative).equals(p) || !Arrays.equals(bytes(p), old)) throw no("PROJECT_REVISION_CONFLICT");
            try {
                Files.move(tmp, p, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw no("PROJECT_ATOMIC_MOVE_UNAVAILABLE");
            }
            if (!Arrays.equals(bytes(p), next)) throw new IOException("Project write verification failed");
            return Json.write(Json.map("status", "VERIFIED_BY_READBACK", "path", relative, "beforeSha256", sha(old), "sha256", sha(next)));
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private synchronized String search(Map<String, String> a) throws Exception {
        String query = a.get("query"), relative = a.get("path");
        if (query.isBlank() || query.length() > 300) throw no("PROJECT_SEARCH_QUERY");
        Path start = path(relative);
        if (!Files.isDirectory(start, LinkOption.NOFOLLOW_LINKS)) throw no("PROJECT_PATH_INVALID");
        var matches = new ArrayList<Object>();
        int scanned = 0, visited = 0;
        boolean truncated = false;
        // Do not follow directory symlinks or traverse build outputs or credential directories.
        var queue = new ArrayDeque<Path>();
        queue.add(start);
        while (!queue.isEmpty() && !truncated) {
            Path dir = queue.removeFirst();
            try (var entries = Files.newDirectoryStream(dir)) {
                for (Path f : entries) {
                    if (++visited > 10000) {
                        truncated = true;
                        break;
                    }
                    String rel = root.relativize(f).toString();
                    try {
                        path(rel);
                    } catch (Exception unsafe) {
                        continue;
                    }
                    if (Files.isDirectory(f, LinkOption.NOFOLLOW_LINKS)) {
                        if (!Set.of("target", "node_modules", ".idea", ".gradle", "build", "dist").contains(f.getFileName().toString()))
                            queue.add(f);
                        continue;
                    }
                    if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) continue;
                    if (++scanned > 2000) {
                        truncated = true;
                        break;
                    }
                    String content;
                    try {
                        content = text(bytes(f));
                    } catch (Exception skip) {
                        continue;
                    }
                    String[] lines = content.split("\\R", -1);
                    for (int i = 0; i < lines.length; i++)
                        if (lines[i].contains(query)) {
                            if (matches.size() >= 100) {
                                truncated = true;
                                break;
                            }
                            matches.add(Json.map("path", rel, "line", i + 1));
                        }
                    if (truncated) break;
                }
            }
        }
        return Json.write(Json.map("items", matches, "scanned", Math.min(scanned, 2000), "truncated", truncated, "note", "Use project.read for guarded full file content; no partial line excerpts."));
    }

    private synchronized String move(Map<String, String> a) throws Exception {
        String from = a.get("from"), to = a.get("to");
        Path source = path(from), dest = path(to);
        byte[] old = bytes(source);
        if (!sha(old).equalsIgnoreCase(a.get("sha256"))) throw no("PROJECT_REVISION_CONFLICT");
        if (!Files.isDirectory(dest.getParent(), LinkOption.NOFOLLOW_LINKS) || Files.exists(dest, LinkOption.NOFOLLOW_LINKS))
            throw no("PROJECT_TARGET_EXISTS_OR_INVALID");
        if (!Arrays.equals(bytes(source), old)) throw no("PROJECT_REVISION_CONFLICT");
        try {
            Files.move(source, dest);
        } catch (FileAlreadyExistsException e) {
            throw no("PROJECT_TARGET_EXISTS_OR_INVALID");
        }
        if (Files.exists(source, LinkOption.NOFOLLOW_LINKS) || !Arrays.equals(bytes(dest), old))
            throw new IOException("Project move verification failed");
        return Json.write(Json.map("status", "VERIFIED_BY_READBACK", "path", to, "sha256", sha(old)));
    }

    private synchronized String delete(Map<String, String> a) throws Exception {
        Path f = path(a.get("path"));
        byte[] old = bytes(f);
        if (!sha(old).equalsIgnoreCase(a.get("sha256")) || !Arrays.equals(bytes(f), old))
            throw no("PROJECT_REVISION_CONFLICT");
        Files.delete(f);
        if (Files.exists(f, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Project delete verification failed");
        return Json.write(Json.map("status", "VERIFIED_ABSENT", "path", a.get("path"), "beforeSha256", sha(old)));
    }

    private ProjectProcess.Result git(List<String> args) throws Exception {
        return git(args, false);
    }

    private ProjectProcess.Result git(List<String> args, boolean raw) throws Exception {
        if (git == null) throw no("PROJECT_GIT_NOT_CONFIGURED");
        Path temp = Files.createTempDirectory("agent-git-");
        try {
            var command = new ArrayList<String>(List.of(git.toString(), "--no-optional-locks", "-c", "core.fsmonitor=false", "-c", "core.hooksPath=" + temp, "-c", "core.untrackedCache=false", "--literal-pathspecs"));
            var probe = new ArrayList<>(command);
            probe.addAll(List.of("rev-parse", "--show-toplevel"));
            var location = ProjectProcess.run(root, probe, ProjectProcess.environment(temp), 30, true);
            if (location.exit() != 0 || location.omitted() || location.timedOut() || !Path.of(location.text().strip()).toRealPath().equals(root))
                throw no("PROJECT_GIT_ROOT_MISMATCH");
            command.addAll(args);
            return ProjectProcess.run(root, command, ProjectProcess.environment(temp), 30, raw);
        } finally {
            ProjectProcess.clean(temp);
        }
    }

    private synchronized String gitStatus() throws Exception {
        return git(List.of("status", "--porcelain=v1", "--untracked-files=normal")).report();
    }

    private synchronized String gitDiff(String rel) throws Exception {
        Path f = path(rel);
        if (f.equals(root)) throw no("PROJECT_PATH_INVALID");
        return git(List.of("diff", "--no-ext-diff", "--no-textconv", "--no-color", "HEAD", "--", root.relativize(f).toString().replace('\\', '/'))).report();
    }

    private synchronized String gitRestore(Map<String, String> a) throws Exception {
        String relative = a.get("path");
        Path f = path(relative);
        byte[] old = bytes(f);
        if (!sha(old).equalsIgnoreCase(a.get("sha256"))) throw no("PROJECT_REVISION_CONFLICT");
        String rel = root.relativize(f).toString().replace('\\', '/');
        var result = git(List.of("show", "HEAD:" + rel), true);
        if (result.exit() != 0 || result.timedOut() || result.omitted()) throw no("PROJECT_GIT_BLOB_UNAVAILABLE");
        byte[] next = encoded(text(result.bytes()));
        return atomicReplace(relative, f, old, next);
    }

    private static Path javaBinary(String name) {
        return Path.of(System.getProperty("java.home"), "bin", name + (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win") ? ".exe" : "")).toAbsolutePath();
    }

    private record Undo(byte[] previous, String applied, long expires) {
    }

    private final LinkedHashMap<String, Undo> undo = new LinkedHashMap<>();

    private synchronized String undoRepair(Map<String, String> args) throws Exception {
        String name = args.get("path");
        var u = undo.get(name);
        if (u == null || System.nanoTime() - u.expires() > 0 || !u.applied().equals(args.get("sha256")))
            throw no("PROJECT_REVISION_CONFLICT");
        var p = path(name);
        byte[] current = bytes(p);
        if (!sha(current).equals(u.applied())) throw no("PROJECT_REVISION_CONFLICT");
        var result = atomicReplace(name, p, current, u.previous());
        undo.remove(name);
        return result;
    }

    /**
     * A candidate cannot touch the project unless its isolated compilation succeeded.
     */
    private synchronized String repairJava(Map<String, String> a, boolean apply) throws Exception {
        String relative = a.get("path");
        Path file = path(relative);
        if (!relative.endsWith(".java")) throw no("PROJECT_COMPILE_FILES");
        var old = bytes(file);
        if (!sha(old).equals(a.get("sha256"))) throw no("PROJECT_REVISION_CONFLICT");
        String source = text(old), find = a.get("before"), after = a.get("after");
        int pos = source.indexOf(find);
        if (find.isEmpty() || pos < 0 || source.indexOf(find, pos + 1) >= 0) throw no("PROJECT_MATCH_NOT_UNIQUE");
        byte[] candidate = encoded(source.substring(0, pos) + after + source.substring(pos + find.length()));
        Path temp = Files.createTempDirectory("checked-repair-");
        try {
            var staged = temp.resolve(file.getFileName());
            Files.write(staged, candidate, StandardOpenOption.CREATE_NEW);
            var cmd = List.of(javaBinary("javac").toString(), "--release", "21", "-proc:none", "-encoding", "UTF-8", "-classpath", temp.toString(), "-sourcepath", temp.toString(), "-d", temp.toString(), staged.toString());
            var report = Json.obj(Json.parse(ProjectProcess.run(temp, cmd, ProjectProcess.environment(temp), 60).report()));
            boolean ok = "EXIT_ZERO".equals(report.get("status")) && Json.num(report, "exitCode") == 0;
            var result = Json.map("compiled", ok, "compiler", report, "previous", sha(old), "candidate", sha(candidate), "applied", false, "line", source.substring(0, pos).lines().count() + 1);
            if (ok && apply) {
                if (!sha(candidate).equals(a.get("candidate"))) throw no("PROJECT_REVISION_CONFLICT");
                atomicReplace(relative, file, old, candidate);
                if (!Arrays.equals(bytes(file), candidate)) throw new IOException("Unconfirmed file change");
                undo.put(relative, new Undo(old, sha(candidate), System.nanoTime() + java.util.concurrent.TimeUnit.MINUTES.toNanos(30)));
                while (undo.size() > 12) undo.pollFirstEntry();
                result.put("applied", true);
                result.put("rollbackAvailableMinutes", 30L);
            }
            return Json.write(result);
        } finally {
            ProjectProcess.clean(temp);
        }
    }

    private synchronized String compileJava(String raw) throws Exception {
        if (!(Json.parse(raw) instanceof List<?> files) || files.isEmpty() || files.size() > 30)
            throw no("PROJECT_COMPILE_FILES");
        var command = new ArrayList<String>();
        Path temp = Files.createTempDirectory("agent-compile-");
        try {
            command.addAll(List.of(javaBinary("javac").toString(), "--release", "21", "-proc:none", "-encoding", "UTF-8", "-classpath", temp.toString(), "-sourcepath", temp.toString(), "-d", temp.toString()));
            for (Object item : files) {
                if (!(item instanceof String name) || !name.endsWith(".java")) throw no("PROJECT_COMPILE_FILES");
                Path f = path(name);
                bytes(f);
                command.add(f.toString());
            }
            return ProjectProcess.run(root, command, ProjectProcess.environment(temp), 60).report();
        } finally {
            ProjectProcess.clean(temp);
        }
    }

    private synchronized String maven(String goal) throws Exception {
        if (mavenHome == null || mavenRepo == null) throw no("PROJECT_MAVEN_NOT_CONFIGURED");
        if (!Set.of("compile", "test", "verify").contains(goal) || !Files.isRegularFile(root.resolve("pom.xml"), LinkOption.NOFOLLOW_LINKS))
            throw no("PROJECT_MAVEN_GOAL");
        Path boot = mavenHome.resolve("boot"), conf = mavenHome.resolve("bin/m2.conf");
        if (!Files.isRegularFile(conf)) throw no("PROJECT_MAVEN_INSTALLATION");
        Path jar;
        try (var files = Files.list(boot)) {
            var jars = files.filter(x -> x.getFileName().toString().matches("plexus-classworlds-.*\\.jar")).toList();
            if (jars.size() != 1) throw no("PROJECT_MAVEN_INSTALLATION");
            jar = jars.getFirst();
        }
        Path temp = Files.createTempDirectory("agent-maven-");
        try {
            Path settings = temp.resolve("settings.xml");
            Files.writeString(settings, "<settings xmlns=\"http://maven.apache.org/SETTINGS/1.0.0\"/>");
            var command = List.of(javaBinary("java").toString(), "-Duser.home=" + temp, "-Djava.io.tmpdir=" + temp, "-Dmaven.home=" + mavenHome, "-Dclassworlds.conf=" + conf, "-Dmaven.multiModuleProjectDirectory=" + root, "-classpath", jar.toString(), "org.codehaus.plexus.classworlds.launcher.Launcher", "-B", "-o", "-s", settings.toString(), "-Dmaven.repo.local=" + mavenRepo, "-f", root.resolve("pom.xml").toString(), goal);
            return ProjectProcess.run(root, command, ProjectProcess.environment(temp), 300).report();
        } finally {
            ProjectProcess.clean(temp);
        }
    }

    /**
     * Language-server commands are configured by the deployment, never by model input.
     */
    public Collection<Tool> lspTools(List<String> command) throws Exception {
        var server = new ProjectLsp(command, root);
        return List.of(
                Tools.of("project.lsp_symbols", "Query configured local LSP document symbols (zero-based UTF-16 positions)", Map.of("path", "relative source file", "language", "LSP language ID"), Tool.Effect.READ_ONLY, a -> lsp(server, a, "textDocument/documentSymbol")),
                Tools.of("project.lsp_definition", "Query configured local LSP definition at zero-based UTF-16 position", Map.of("path", "relative source file", "language", "LSP language ID", "line", "zero-based line", "character", "zero-based UTF-16 column"), Tool.Effect.READ_ONLY, a -> lsp(server, a, "textDocument/definition")),
                Tools.of("project.lsp_hover", "Query configured local LSP hover information at zero-based UTF-16 position", Map.of("path", "relative source file", "language", "LSP language ID", "line", "zero-based line", "character", "zero-based UTF-16 column"), Tool.Effect.READ_ONLY, a -> lsp(server, a, "textDocument/hover")));
    }

    private synchronized String lsp(ProjectLsp server, Map<String, String> args, String method) throws Exception {
        Path file = path(args.get("path"));
        byte[] original = bytes(file);
        String source = text(original);
        String result = server.query(root, file, source, args.get("language"), method, args.containsKey("line") ? Integer.valueOf(args.get("line")) : null, args.containsKey("character") ? Integer.valueOf(args.get("character")) : null);
        if (!Arrays.equals(original, bytes(file))) throw new IOException("LSP source changed during query");
        return result;
    }

    public Collection<Tool> tools() {
        var all = new ArrayList<Tool>(List.of(
                Tools.of("project.list", "List a directory in the configured real project", Map.of("path", "relative directory, . for root"), Tool.Effect.READ_ONLY, a -> list(a.get("path"))),
                Tools.of("project.stat", "Read a real project file SHA-256 and byte size", Map.of("path", "relative file"), Tool.Effect.READ_ONLY, a -> stat(a.get("path"))),
                Tools.of("project.read", "Read complete bounded UTF-8 project file and its version", Map.of("path", "relative file"), Tool.Effect.READ_ONLY, a -> read(a.get("path"))),
                Tools.of("project.replace", "Replace one exact code fragment in a real project file using its current SHA-256; atomic move and readback", Map.of("path", "relative file", "sha256", "current file digest", "before", "unique old text", "after", "new text"), Tool.Effect.WRITE, this::replace),
                Tools.of("project.create", "Create a new real project file, no overwrite", Map.of("path", "relative file", "content", "UTF-8 content"), Tool.Effect.WRITE, this::create),
                Tools.of("project.search", "Search bounded UTF-8 project files for literal text; returns paths and line numbers", Map.of("path", "relative directory", "query", "literal text"), Tool.Effect.READ_ONLY, this::search),
                Tools.of("project.move", "Move a file to an absent project path with SHA-256 version check", Map.of("from", "source file", "to", "destination file", "sha256", "current source digest"), Tool.Effect.WRITE, this::move),
                Tools.of("project.delete", "Delete a project file by current SHA-256 and verify absence", Map.of("path", "relative file", "sha256", "current digest"), Tool.Effect.WRITE, this::delete),
                Tools.of("project.compile_java", "Compile selected dependency-free Java21 files in temporary directory, annotation processing disabled; returns actual compiler exit and diagnostics", Map.of("files", "JSON array of relative Java file paths"), Tool.Effect.READ_ONLY, a -> compileJava(a.get("files")))));
        all.add(Tools.of("project.undo_repair", "Revert a previously authorized checked repair when validation fails. Only the latest edit at this path in this process, within 30 minutes, with exact applied hash.", Map.of("path", "same path", "sha256", "applied candidate hash"), Tool.Effect.WRITE, this::undoRepair));
        var patch = new LinkedHashMap<>(Map.of("path", "relative standalone .java file", "sha256", "verified source hash", "before", "one exact fragment", "after", "replacement"));
        all.add(Tools.of("project.check_repair", "Compile a proposed small Java edit in isolation. Does not change files. Inspect candidate hash, diagnostics and line.", Map.copyOf(patch), Tool.Effect.READ_ONLY, a -> repairJava(a, false)));
        patch.put("candidate", "exact candidate hash from project.check_repair");
        all.add(Tools.of("project.apply_repair", "Only for an authorized edit. Recompile and compare both hashes before atomic replacement. Verify tests separately.", Map.copyOf(patch), Tool.Effect.WRITE, a -> repairJava(a, true)));
        if (git != null) {
            all.add(Tools.of("project.git_status", "Inspect real Git working tree status", Map.of(), Tool.Effect.READ_ONLY, a -> gitStatus()));
            all.add(Tools.of("project.git_diff", "Read Git HEAD diff for one file without external diff/text conversion", Map.of("path", "relative file"), Tool.Effect.READ_ONLY, a -> gitDiff(a.get("path"))));
            all.add(Tools.of("project.git_restore", "Restore one existing file from Git HEAD with current SHA-256 check and atomic replacement; does not reset the repository", Map.of("path", "relative file", "sha256", "current digest"), Tool.Effect.WRITE, this::gitRestore));
        }
        if (mavenHome != null)
            all.add(Tools.of("project.maven", "Execute real offline Maven compile, test or verify in configured isolated build environment; inspect exit and output, then repair and re-run if appropriate", Map.of("goal", "compile, test or verify"), Tool.Effect.WRITE, a -> maven(a.get("goal"))));
        return List.copyOf(all);
    }

}
