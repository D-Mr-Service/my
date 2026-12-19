package com.exchange.dmr.cn.agent.knowledge;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.*;

/**
 * Tenant-local, bounded lexical retrieval. No model call for indexing or search.
 */
public final class KnowledgeStore implements KnowledgeRepository {
    private final Path dir;

    public KnowledgeStore(Path dir) throws IOException {
        Files.createDirectories(dir);
        if (Files.isSymbolicLink(dir)) throw new IOException("Unsafe knowledge directory");
        this.dir = dir;
    }

    private Path path(String id) {
        if (!id.matches("[a-zA-Z0-9_-]{1,80}")) throw new IllegalArgumentException("Invalid document id");
        return dir.resolve(id + ".json");
    }

    public void put(String id, String title, String text, String source) throws IOException {
        if (title.length() > 300 || source.isBlank() || source.length() > 1000 || text.getBytes(StandardCharsets.UTF_8).length > 240000)
            throw new IllegalArgumentException("Document too large");
        Path target = path(id);
        if (Files.isSymbolicLink(target)) throw new IOException("Unsafe document");
        Path tmp = Files.createTempFile(dir, "kb-", ".tmp");
        try {
            Files.writeString(tmp, Json.write(Json.map("id", id, "title", title, "text", text, "source", source)));
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private Map<String, Object> get(String id) throws IOException {
        Path p = path(id);
        if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) || Files.size(p) > 1500000)
            throw new IOException("Document missing or invalid");
        return Json.obj(Json.parse(Files.readString(p)));
    }

    public String read(String id, int offset, int limit) throws IOException {
        var d = get(id);
        String s = Json.str(d, "text");
        if (offset < 0 || offset > s.length() || limit < 1 || limit > 3000)
            throw new IllegalArgumentException("Invalid page");
        int end = Math.min(s.length(), offset + limit);
        return Json.write(Json.map("id", id, "title", d.get("title"), "source", d.get("source"), "offset", offset, "nextOffset", end, "total", s.length(), "text", s.substring(offset, end)));
    }

    public String search(String query) throws IOException {
        if (query.isBlank() || query.length() > 300) throw new IllegalArgumentException("Query required");
        record Hit(int score, Map<String, Object> data) {
        }
        List<Hit> hits = new ArrayList<>();
        String[] terms = query.toLowerCase(Locale.ROOT).split("\\s+");
        int scanned = 0;
        try (var files = Files.list(dir)) {
            for (Path p : files.filter(x -> x.getFileName().toString().matches("[a-zA-Z0-9_-]{1,80}\\.json")).limit(5001).toList()) {
                if (++scanned > 5000) throw new IOException("Knowledge search limit");
                if (!Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) continue;
                var d = get(p.getFileName().toString().replaceFirst("\\.json$", ""));
                String text = Json.str(d, "text"), lower = text.toLowerCase(Locale.ROOT), title = Json.str(d, "title");
                int score = 0, at = -1;
                for (String t : terms) {
                    int i = lower.indexOf(t);
                    if (i >= 0) {
                        score++;
                        if (at < 0) at = i;
                    }
                    if (title.toLowerCase(Locale.ROOT).contains(t)) score += 3;
                }
                if (score > 0) {
                    int start = Math.min(text.length(), Math.max(0, at - 80));
                    hits.add(new Hit(score, Json.map("id", d.get("id"), "title", title, "source", d.get("source"), "offset", start, "snippet", text.substring(start, Math.min(text.length(), start + 300)))));
                }
            }
        }
        return Json.write(hits.stream().sorted(Comparator.comparingInt(Hit::score).reversed()).limit(10).map(Hit::data).toList());
    }
}
