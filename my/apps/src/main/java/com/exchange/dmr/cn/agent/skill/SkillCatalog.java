package com.exchange.dmr.cn.agent.skill;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;

public final class SkillCatalog {
    private final Map<String, String> skills = new TreeMap<>();
    private final Path root;
    private final Source source;
    private final Index index;

    public record Page(int total, List<Map<String, Object>> items) {
    }

    public interface Index {
        Page search(String query, int offset, int limit) throws Exception;

        String load(String id) throws Exception;
    }

    @FunctionalInterface
    public interface Source {
        Map<String, String> load() throws Exception;
    }

    public SkillCatalog(Path root) throws IOException {
        this.root = root;
        this.source = null;
        this.index = null;
        reload();
    }

    public SkillCatalog(Source source) throws IOException {
        this.root = null;
        this.source = Objects.requireNonNull(source);
        this.index = null;
        reload();
    }

    public SkillCatalog(Index index) {
        this.root = null;
        this.source = null;
        this.index = Objects.requireNonNull(index);
    }

    private synchronized void reload() throws IOException {
        skills.clear();
        if (source != null) {
            try {
                skills.putAll(source.load());
                return;
            } catch (Exception e) {
                throw new IOException("Skill catalog unavailable", e);
            }
        }
        if (!Files.exists(root)) return;
        if (Files.isSymbolicLink(root) || !Files.isDirectory(root)) throw new IOException("Unsafe skills directory");
        try (var ds = Files.list(root)) {
            for (Path d : ds.sorted().toList()) {
                String id = d.getFileName().toString();
                if (!id.matches("[a-z][a-z0-9-]{0,63}") || Files.isSymbolicLink(d) || !Files.isDirectory(d)) continue;
                Path p = d.resolve("SKILL.md");
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS) && Files.size(p) <= 16000)
                    skills.put(id, Files.readString(p));
            }
        }
    }

    /**
     * Bounded explicit inventory, without model-driven page requests.
     */
    public synchronized Map<String, Object> catalog() {
        try {
            if (index == null) {
                reload();
                var ids = new ArrayList<>(skills.keySet());
                int n = ids.size();
                return Json.map("total", ids.size(), "ids", ids.subList(0, n), "truncated", n < ids.size(), "status", "READY");
            }
            var ids = new LinkedHashSet<String>();
            int total = -1;
            for (int offset = 0; offset < 100000; ) {
                var page = index.search("", offset, 20);
                if (total >= 0 && total != page.total())
                    return Json.map("status", "CHANGED", "ids", List.copyOf(ids), "truncated", true);
                total = page.total();
                if (page.items().isEmpty()) break;
                for (var item : page.items()) ids.add(Json.str(item, "id"));
                offset += page.items().size();
                if (offset >= total) break;
            }
            return Json.map("status", ids.size() == total ? "READY" : "PARTIAL", "total", Math.max(0, total), "ids", List.copyOf(ids), "truncated", ids.size() != total);
        } catch (Exception e) {
            return Json.map("status", "UNAVAILABLE", "ids", List.of(), "truncated", true);
        }
    }

    public synchronized String search(String q) {
        return searchInternal(q, 0, 12, false);
    }

    public synchronized String searchPage(String q, String offset, String limit) {
        return searchInternal(q, Integer.parseInt(offset), Integer.parseInt(limit), true);
    }

    private String searchInternal(String q, int offset, int limit, boolean paged) {
        if (q.length() > 300 || offset < 0 || limit < 1 || limit > 20)
            throw new IllegalArgumentException("Search bounds");
        if (index != null) {
            try {
                Page page = index.search(q, offset, limit);
                return Json.write(paged ? Json.map("offset", offset, "nextOffset", offset + page.items().size(), "total", page.total(), "items", page.items()) : page.items());
            } catch (Exception e) {
                throw new IllegalStateException("Skill index unavailable", e);
            }
        }
        try {
            reload();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        String query = q.toLowerCase(Locale.ROOT);
        var matches = skills.entrySet().stream().filter(e -> query.isBlank() || e.getKey().contains(query) || first(e.getValue()).toLowerCase(Locale.ROOT).contains(query)).sorted(Comparator.comparingInt((Map.Entry<String, String> e) -> e.getKey().equals(query) ? 0 : 1).thenComparing(Map.Entry::getKey)).toList();
        if (offset > matches.size()) throw new IllegalArgumentException("Search offset");
        int end = Math.min(matches.size(), offset + limit);
        var rows = matches.subList(offset, end).stream().map(e -> Json.map("id", e.getKey(), "summary", first(e.getValue()))).toList();
        return Json.write(paged ? Json.map("offset", offset, "nextOffset", end, "total", matches.size(), "items", rows) : rows);
    }

    private static String first(String s) {
        String line = s.lines().findFirst().orElse("");
        return line.substring(0, Math.min(200, line.length()));
    }

    public synchronized String load(String id) {
        if (!id.matches("[a-z][a-z0-9-]{0,63}")) throw new IllegalArgumentException("Skill id");
        if (index != null) {
            try {
                return index.load(id);
            } catch (Exception e) {
                throw new IllegalStateException("Skill load failed", e);
            }
        }
        try {
            reload();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        String s = skills.get(id);
        if (s == null) throw new IllegalArgumentException("Unknown skill");
        return s;
    }
}
