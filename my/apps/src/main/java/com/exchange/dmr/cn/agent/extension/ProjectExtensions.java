package com.exchange.dmr.cn.agent.extension;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.tool.api.Tool;

import java.util.*;

/**
 * Immutable, validated installation snapshot. No model-provided class names or arbitrary class loading.
 */
public record ProjectExtensions(List<Tool> tools, Map<String, String> skills, List<Map<String, Object>> projects,
                                Map<String, ProjectExtension.Check> checks) {
    public ProjectExtensions {
        tools = List.copyOf(tools);
        skills = Map.copyOf(skills);
        checks = Map.copyOf(checks);
        projects = projects.stream().map(row -> Json.obj(freeze(row)))
                .sorted(Comparator.comparing(row -> Json.str(row, "id"))).toList();
    }

    private static Object freeze(Object value) {
        if (value instanceof Map<?, ?> m) {
            var copy = new LinkedHashMap<String, Object>();
            m.forEach((k, v) -> copy.put((String) k, freeze(v)));
            return Collections.unmodifiableMap(copy);
        }
        if (value instanceof Collection<?> c) return c.stream().map(ProjectExtensions::freeze).toList();
        return value;
    }

    public ProjectExtensions(List<Tool> t, Map<String, String> s, List<Map<String, Object>> p) {
        this(t, s, p, Map.of());
    }

    public static ProjectExtensions discover(Iterable<ProjectExtension> spring) {
        var grouped = new TreeMap<String, List<ProjectExtension>>();
        var all = new ArrayList<ProjectExtension>();
        ServiceLoader.load(ProjectExtension.class).forEach(all::add);
        spring.forEach(all::add);
        for (var x : all) grouped.computeIfAbsent(String.valueOf(x.id()), k -> new ArrayList<>()).add(x);
        var tools = new ArrayList<Tool>();
        var skills = new TreeMap<String, String>();
        var projects = new ArrayList<Map<String, Object>>();
        var tests = new TreeMap<String, ProjectExtension.Check>();
        grouped.forEach((id, candidates) -> {
            try {
                var unit = collect(List.of(candidates.getLast()));
                for (var x : candidates)
                    if (x != candidates.getLast() && (x.getClass() != candidates.getLast().getClass() || !unit.projects.equals(collect(List.of(x)).projects)))
                        throw new IllegalArgumentException("conflict");
                if (!Collections.disjoint(unit.skills.keySet(), skills.keySet()))
                    throw new IllegalArgumentException("collision");
                tools.addAll(unit.tools);
                skills.putAll(unit.skills);
                projects.addAll(unit.projects);
                tests.putAll(unit.checks);
            } catch (RuntimeException invalid) {
                projects.add(Json.map("id", id.matches("[a-z][a-z0-9-]{0,30}") ? id : "invalid", "state", "ISOLATED", "reason", candidates.size() > 1 ? "ID_CONFLICT" : "INVALID_PROJECT", "tools", List.of(), "skills", List.of()));
            }
        });
        return new ProjectExtensions(List.copyOf(tools), Map.copyOf(skills), List.copyOf(projects), Map.copyOf(tests));
    }

    public static String hash(Object v) {
        return com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(Json.write(sorted(v)));
    }

    private static Object sorted(Object v) {
        if (v instanceof Map<?, ?> m) {
            var next = new TreeMap<String, Object>();
            m.forEach((k, e) -> next.put((String) k, sorted(e)));
            return next;
        }
        if (v instanceof Collection<?> list) return list.stream().map(ProjectExtensions::sorted).toList();
        return v;
    }

    public String stamp() {
        return hash(projects);
    }

    public List<Map<String, Object>> context(String goal) {
        var list = new ArrayList<Map<String, Object>>();
        int size = 0;
        for (var row : projects) {
            if ("ISOLATED".equals(row.get("state"))) continue;
            var item = new TreeMap<>(row);
            item.keySet().retainAll(Set.of("id", "title", "aliases", "version", "purpose", "state"));
            if (List.of("id", "title", "aliases", "tools", "skills").stream().anyMatch(k -> row.get(k) instanceof List<?> l ? l.stream().anyMatch(x -> goal.contains(x.toString())) : goal.contains(String.valueOf(row.get(k)))))
                item.put("bindings", row.get("bindings"));
            if ((size += Json.write(item).length()) > 4000) break;
            list.add(item);
        }
        return list;
    }

    public static ProjectExtensions collect(Iterable<ProjectExtension> providers) {
        var tests = new TreeMap<String, ProjectExtension.Check>();
        var ids = new HashSet<String>();
        var reg = new CapabilityRegistry();
        var tools = new ArrayList<Tool>();
        var skills = new TreeMap<String, String>();
        var projects = new ArrayList<Map<String, Object>>();
        for (var x : providers) {
            String id = x.id();
            if (id == null || !id.matches("[a-z][a-z0-9-]{0,30}") || !ids.add(id))
                throw new IllegalArgumentException("Duplicate or invalid project id");
            var names = new TreeSet<String>();
            for (var tool : x.tools()) {
                if (!tool.id().startsWith("project." + id + "."))
                    throw new IllegalArgumentException("Project tool namespace required");
                reg.register(tool);
                tools.add(tool);
                names.add(tool.id());
            }
            var skillIds = new TreeSet<String>();
            for (var e : x.skills().entrySet()) {
                String key = e.getKey(), value = e.getValue();
                if (!key.startsWith("project-" + id + "-") || !key.matches("[a-z][a-z0-9-]{0,63}") || value == null || value.isBlank() || value.length() > 16000 || skills.putIfAbsent(key, value) != null)
                    throw new IllegalArgumentException("Project skill namespace or bounds");
                skillIds.add(key);
            }
            var bindings = x.bindings();
            var flows = x.flows();
            var writes = x.writes();
            var cases = x.checks();
            var missing = new TreeSet<>(names);
            missing.removeAll(bindings.keySet());
            if (!names.containsAll(bindings.keySet()) || !skillIds.containsAll(flows.keySet()) || !names.containsAll(writes.keySet()))
                throw new IllegalArgumentException("Unknown project reference");
            for (var links : bindings.values())
                if (links.isEmpty() || !skillIds.containsAll(links) || links.size() != new HashSet<>(links).size())
                    throw new IllegalArgumentException("Invalid skill binding");
            for (var flow : flows.entrySet()) {
                if (flow.getValue().isEmpty()) throw new IllegalArgumentException("Empty project flow");
                var seen = new HashSet<String>();
                for (var step : flow.getValue()) {
                    String name = Json.str(step, "tool");
                    if (!Json.str(step, "id").matches("[a-z][a-z0-9_-]{0,39}") || !bindings.getOrDefault(name, List.of()).contains(flow.getKey()) || !(step.getOrDefault("after", List.of()) instanceof List<?> deps) || !seen.containsAll(deps) || !seen.add(Json.str(step, "id")))
                        throw new IllegalArgumentException("Flow references");
                }
            }
            for (var key : cases.keySet())
                if (!names.contains(key) && !skillIds.contains(key))
                    throw new IllegalArgumentException("Case reference");
            var affected = new TreeMap<String, List<String>>();
            for (var entry : cases.entrySet()) {
                var links = new TreeSet<>(entry.getValue().affected());
                if (!cases.keySet().containsAll(links)) throw new IllegalArgumentException("Unknown dependent case");
                affected.put(entry.getKey(), List.copyOf(links));
            }
            tests.putAll(cases);
            var defs = new TreeMap<String, Object>();
            var bodies = new TreeMap<String, String>();
            for (var k : skillIds) bodies.put(k, skills.get(k));
            for (var t : tools)
                if (names.contains(t.id())) {
                    defs.put(t.id(), Json.map("effect", t.effect().name(), "description", t.description(), "args", t.arguments(), "schema", t.contract() == null ? Map.of() : t.contract().schema()));
                    if (writes.containsKey(t.id())) {
                        var w = writes.get(t.id());
                        if (t.effect() != Tool.Effect.WRITE || !t.arguments().containsKey(w.get("identity")) || !names.contains(w.get("verify")) || !reg.staticReadOnly(w.get("verify")) || w.getOrDefault("dedup", "").isBlank())
                            throw new IllegalArgumentException("Write contract");
                        var probe = new TreeMap<String, Object>();
                        t.arguments().keySet().forEach(arg -> probe.put(arg, "__agent_contract_probe__"));
                        var readback = t.readback(probe).orElseThrow(() -> new IllegalArgumentException("Write tool has no executable readback plan"));
                        if (!readback.tool().equals(w.get("verify")) || readback.subset() || !readback.args().containsKey(w.get("identity")) || !Objects.equals(readback.args().get(w.get("identity")), probe.get(w.get("identity"))))
                            throw new IllegalArgumentException("Write readback target does not match declared identity");
                    } else if (t.effect() != Tool.Effect.READ_ONLY && !x.version().equals("legacy"))
                        throw new IllegalArgumentException("Missing write declaration");
                }
            if (x.title().isBlank() || x.title().length() > 150 || x.purpose().length() > 1000 || x.aliases().size() > 32 || !x.version().matches("[a-zA-Z0-9_.-]{1,64}") || (!missing.isEmpty() && !x.version().equals("legacy")))
                throw new IllegalArgumentException("Project version or skill missing");
            var row = Json.map("id", id, "title", x.title(), "purpose", x.purpose(), "aliases", x.aliases(), "version", x.version(), "state", missing.isEmpty() ? "ACTIVE" : "INCOMPLETE",
                    "tools", List.copyOf(names), "skills", List.copyOf(skillIds), "missingBindings", List.copyOf(missing), "bindings", bindings, "flows", flows, "knowledge", x.knowledge(), "writes", writes, "contracts", defs, "affected", affected, "checks", List.copyOf(new TreeSet<>(cases.keySet())), "skillDigest", hash(bodies));
            String encoded = Json.write(List.of(row, bodies));
            if (encoded.length() > 400000 || encoded.matches("(?is).*(?:bearer +[a-z0-9._-]{12,}|(?:api[_-]?key|password|secret) *= *[^ ]{4,}).*") || encoded.matches("(?is).*\\\"(?:password|secret|authorization|api[_-]?key|token)\\\"\\s*:.*"))
                throw new IllegalArgumentException("Project public metadata bounds");
            row.put("revision", hash(row));
            projects.add(Map.copyOf(Json.obj(Json.parse(Json.write(row)))));
        }
        return new ProjectExtensions(List.copyOf(tools), Map.copyOf(skills), List.copyOf(projects), Map.copyOf(tests));
    }
}
