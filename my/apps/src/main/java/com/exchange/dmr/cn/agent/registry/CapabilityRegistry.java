package com.exchange.dmr.cn.agent.registry;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.ToolContract;
import com.exchange.dmr.cn.agent.tool.api.ToolInputException;
import com.exchange.dmr.cn.agent.tool.api.ToolProvider;

import java.nio.file.Path;
import java.util.*;

public final class CapabilityRegistry {
    private String revision = "";
    private final Map<String, String> primary = new HashMap<>();
    private final Map<String, String> targets = new HashMap<>();
    private Map<String, String> probes = new HashMap<>();
    private java.util.function.BooleanSupplier valid = () -> true;

    public synchronized void bind(com.exchange.dmr.cn.agent.extension.ProjectExtensions snapshot, java.util.function.BooleanSupplier current) {
        valid = current;
        for (var project : snapshot.projects()) {
            if (project.get("bindings") instanceof Map<?, ?> links)
                links.forEach((id, list) -> primary.put(id.toString(), ((List<?>) list).getFirst().toString()));
            if (project.get("writes") instanceof Map<?, ?> rules) rules.forEach((id, rule) -> {
                targets.put(id.toString(), Json.str(Json.obj(rule), "identity"));
                probes.put(id.toString(), Json.str(Json.obj(rule), "verify"));
            });
        }
    }

    public String targetField(String id) {
        return targets.getOrDefault(id, "");
    }

    private String skill(String id) {
        return primary.getOrDefault(id, Domains.primary(id));
    }

    public synchronized void revision(String id) {
        revision = id;
    }

    public synchronized String revision() {
        return revision;
    }

    public synchronized Map<String, List<String>> domains() {
        var out = new TreeMap<String, List<String>>();
        for (String id : all().keySet())
            if (enabled(id)) out.computeIfAbsent(Domains.group(id), k -> new ArrayList<>()).add(id);
        return out;
    }

    private final Map<String, Tool> tools = new TreeMap<>();
    private final Map<String, Map<String, Object>> builtinMetadata = new HashMap<>();
    private java.util.concurrent.locks.ReentrantReadWriteLock executionLock = new java.util.concurrent.locks.ReentrantReadWriteLock(true);

    /**
     * Share process-local coordination between all registries of the same private agent.
     */
    public synchronized void coordinateWith(java.util.concurrent.locks.ReentrantReadWriteLock lock) {
        executionLock = Objects.requireNonNull(lock);
    }

    private com.exchange.dmr.cn.agent.security.tool.ToolPolicy policy;

    public synchronized void setPolicy(com.exchange.dmr.cn.agent.security.tool.ToolPolicy policy) {
        this.policy = Objects.requireNonNull(policy);
    }

    @FunctionalInterface
    public interface Gate {
        boolean enabled(String id) throws Exception;
    }

    private Gate gate = id -> true;

    public synchronized void setGate(Gate gate) {
        this.gate = Objects.requireNonNull(gate);
    }

    private boolean enabled(String id) {
        try {
            return gate.enabled(id);
        } catch (Exception e) {
            throw new IllegalStateException("Tool policy unavailable", e);
        }
    }

    public synchronized List<Map<String, Object>> inventory() {
        return inventory(true);
    }

    /**
     * Static workflow contract; dynamic/unknown tools cannot be preflighted as a stable DAG.
     */
    public synchronized Tool.Effect staticContract(String id, Set<String> args) {
        Tool t = tools.get(id);
        if (t == null || !enabled(id)) throw new IllegalArgumentException("Unknown static tool");
        if (!(t.contract() == null ? t.arguments().keySet().equals(args) : t.contract().accepts(args)))
            throw ToolInputException.forTool(t, ToolInputException.names(t, args));
        return t.effect();
    }

    /**
     * Resolve a stable registered write's trusted postcondition, then require a static read-only probe.
     */
    public synchronized java.util.Optional<com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.Plan> readback(String id, Map<String, Object> arguments) {
        try {
            if (staticContract(id, arguments.keySet()) != Tool.Effect.WRITE) return java.util.Optional.empty();
            Tool tool = tools.get(id);
            var result = tool.readback(arguments);
            if (result.isEmpty()) result = com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.plan(id, arguments);
            if (result.isPresent() && probes.containsKey(id) && !probes.get(id).equals(result.get().tool()))
                return java.util.Optional.empty();
            if (result.isPresent() && staticContract(result.get().tool(), result.get().args().keySet()) != Tool.Effect.READ_ONLY)
                return java.util.Optional.empty();
            return result;
        } catch (RuntimeException unavailable) {
            return java.util.Optional.empty();
        }
    }

    public synchronized boolean reversible(String id) {
        Tool t = tools.get(id);
        return t != null && enabled(id) && t.effect() == Tool.Effect.WRITE && t.reversible();
    }

    public synchronized Map<String, Object> inverse(String id, Map<String, Object> forward) {
        Tool t = tools.get(id);
        if (t == null || !reversible(id)) throw new IllegalArgumentException("No certified inverse");
        return t.inverse(forward);
    }

    /**
     * Diagnostic label from trusted registration, never unrecognized model text.
     */
    public synchronized String diagnosticStaticId(String id) {
        return tools.containsKey(id) ? com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.label(id) : "unregistered-or-dynamic";
    }

    public synchronized boolean staticReadOnly(String id) {
        Tool t = tools.get(id);
        return t != null && t.effect() == Tool.Effect.READ_ONLY && enabled(id);
    }

    public synchronized boolean middlewareReadOnly(String id) {
        Tool t = tools.get(id);
        return t != null && t.effect() == Tool.Effect.READ_ONLY && id.matches("(db|redis|es|amqp|mq)\\..*");
    }

    public synchronized List<Map<String, Object>> inventory(boolean includeDynamic) {
        if (includeDynamic) try {
            refresh();
        } catch (Exception ignored) {
        }
        return (includeDynamic ? all() : tools).values().stream().map(t -> Json.map("id", t.id(), "domain", Domains.group(t.id()), "primarySkill", skill(t.id()), "description", t.description(), "args", t.arguments(), "effect", com.exchange.dmr.cn.agent.security.tool.ToolPolicy.readOnly(t) ? "READ_ONLY" : t.effect().name(), "enabled", enabled(t.id()), "dynamic", dynamic.containsKey(t.id()), "dynamicStatus", dynamicStatus)).toList();
    }

    private Map<String, Tool> dynamic = Map.of();

    @FunctionalInterface
    public interface Refresh {
        Collection<Tool> load() throws Exception;
    }

    private Refresh loader;
    private String dynamicStatus = "READY";
    private final Map<String, Tool> advertised = new HashMap<>();

    public synchronized void setRefresh(Refresh r) {
        loader = r;
    }

    public synchronized void refresh() throws Exception {
        if (loader == null) return;
        try {
            var next = new TreeMap<String, Tool>();
            for (Tool t : loader.load()) {
                validate(t);
                if (tools.containsKey(t.id()) || next.putIfAbsent(t.id(), t) != null)
                    throw new IllegalArgumentException("Duplicate dynamic tool");
            }
            dynamic = Map.copyOf(next);
            dynamicStatus = "READY";
            advertised.keySet().removeIf(id -> !tools.containsKey(id) && !dynamic.containsKey(id));
        } catch (Exception e) {
            dynamic = Map.of();
            dynamicStatus = "UNAVAILABLE";
            throw e;
        }
    }

    private Map<String, Object> describe(Tool t) {
        var m = Json.map("id", t.id(), "primarySkill", skill(t.id()), "description", t.description(), "args", t.arguments());
        if (t.contract() != null) {
            m.put("argumentSchema", t.contract().schema());
            m.put("wireEncoding", "Tool argument values are strings; serialize non-string types as JSON text; optional defaults may be omitted.");
        }
        return m;
    }

    private static void validate(Tool t) {
        Objects.requireNonNull(t);
        if (!t.id().matches("[a-z][a-z0-9_.-]{0,79}") || t.description().length() > 500 || t.arguments().size() > 20)
            throw new IllegalArgumentException("Invalid tool manifest");
    }

    /**
     * Compact static identifiers, grouped by namespace, not execution authorization. No connector discovery/network on every model request.
     */
    public synchronized Map<String, Object> summary() {
        var groups = new TreeMap<String, List<String>>();
        for (Tool t : tools.values())
            if (enabled(t.id())) {
                String id = t.id(), family = id.contains(".") ? id.substring(0, id.indexOf('.')) : "other";
                groups.computeIfAbsent(family, k -> new ArrayList<>()).add(id);
            }
        return Json.map("staticCount", groups.values().stream().mapToInt(List::size).sum(), "groups", groups, "dynamicStatus", dynamicStatus, "note", "Static IDs only. Search exact tool ID for argument contract. Dynamic tools require fresh discovery.");
    }

    /**
     * Static registered descriptors only; no discovery, tool execution, or model calls.
     */
    public synchronized List<Map<String, Object>> builtinReference() {
        var entries = new ArrayList<Map<String, Object>>();
        for (Tool t : tools.values())
            if (enabled(t.id())) {
                var cached = builtinMetadata.get(t.id());
                if (cached != null) {
                    entries.add(cached);
                    continue;
                }
                var contract = t.contract() == null ? ToolContract.legacy(t.arguments()) : t.contract();
                var schema = contract.schema();
                var args = new ArrayList<Map<String, Object>>();
                for (var entry : Json.obj(schema.get("properties")).entrySet()) {
                    var prop = Json.obj(entry.getValue());
                    var field = Json.map("argument", entry.getKey(), "type", prop.get("type"), "required", contract.requiredNames().contains(entry.getKey()), "description", prop.get("description"));
                    // Never inject arbitrary string/object defaults, which custom providers might populate from configuration.
                    if (prop.get("default") instanceof Number || prop.get("default") instanceof Boolean)
                        field.put("default", prop.get("default"));
                    else if (prop.containsKey("default"))
                        field.put("defaultNote", "optional; adapter supplies default; inspect exact schema if needed");
                    args.add(Map.copyOf(field));
                }
                var descriptor = Map.copyOf(Json.map("id", t.id(), "effect", t.effect().name(), "readWorkflow", staticReadOnly(t.id()), "primarySkill", skill(t.id()), "description", t.description(), "arguments", List.copyOf(args)));
                builtinMetadata.put(t.id(), descriptor);
                entries.add(descriptor);
            }
        return List.copyOf(entries);
    }

    /**
     * Explicit inventory snapshot; refresh dynamic entries once. Never grants permission.
     */
    public synchronized Map<String, Object> catalog() {
        try {
            refresh();
        } catch (Exception ignored) {
        }
        var ids = List.copyOf(domains().keySet());
        int n = ids.size();
        return Json.map("total", ids.size(), "ids", ids.subList(0, n), "truncated", n < ids.size(), "dynamicStatus", dynamicStatus, "note", "Search each domain for operation names. Use args.operation and operation fields directly. Project tools use exact IDs. Dynamic status UNAVAILABLE means not discovered, not absent.");
    }

    private Map<String, Tool> all() {
        var a = new TreeMap<>(tools);
        a.putAll(dynamic);
        return a;
    }

    /**
     * Branches share stable read-only capabilities; no dynamic discovery or mutation race.
     */
    public synchronized CapabilityRegistry readOnlySnapshot() {
        var branch = new CapabilityRegistry();
        branch.policy = policy;
        branch.revision = revision;
        branch.primary.putAll(primary);
        branch.valid = valid;
        branch.executionLock = executionLock;
        for (Tool t : tools.values()) if (t.effect() == Tool.Effect.READ_ONLY && enabled(t.id())) branch.register(t);
        return branch;
    }

    public synchronized void register(Tool tool) {
        validate(tool);
        if (dynamic.containsKey(tool.id())) throw new IllegalArgumentException("Duplicate dynamic tool");
        if (tools.putIfAbsent(tool.id(), tool) != null)
            throw new IllegalArgumentException("Duplicate tool: " + tool.id());
    }

    public void discover(Path workspace) throws Exception {
        var providers = new LinkedHashMap<Class<?>, ToolProvider>();
        var local = new com.exchange.dmr.cn.agent.tool.files.WorkspaceTools();
        providers.put(local.getClass(), local);
        for (ToolProvider p : ServiceLoader.load(ToolProvider.class)) providers.putIfAbsent(p.getClass(), p);
        for (ToolProvider p : providers.values()) for (Tool t : p.tools(workspace)) register(t);
    }

    public synchronized Map<String, Object> argumentSchema(String id) throws Exception {
        if (!tools.containsKey(id)) refresh();
        Tool t = all().get(id);
        if (t == null || !enabled(id)) throw new IllegalArgumentException("Unknown tool");
        advertised.put(id, t);
        return Json.map("id", id, "schema", (t.contract() == null ? ToolContract.legacy(t.arguments()) : t.contract()).schema(), "legacyStringWire", t.contract() == null, "wireEncoding", "Tool argument values are strings; serialize non-string types as JSON text; optional defaults may be omitted.", "reversible", t.reversible());
    }

    public synchronized String search(String query) {
        return searchInternal(query, 0, 12, false);
    }

    public synchronized String searchPage(String query, String offset, String limit) {
        return searchInternal(query, Integer.parseInt(offset), Integer.parseInt(limit), true);
    }

    private String searchInternal(String query, int offset, int limit, boolean paged) {
        if (query.length() > 300 || offset < 0 || limit < 1 || limit > 20)
            throw new IllegalArgumentException("Search bounds");
        String q = Domains.normalize(query);
        boolean exactStatic = tools.containsKey(q);
        if (!exactStatic) try {
            refresh();
        } catch (Exception ignored) {/* Static capabilities remain available; dynamic entries fail closed. */}
        var matches = (exactStatic ? List.of(tools.get(q)) : all().values()).stream().filter(t -> enabled(t.id())).filter(t -> q.isBlank() || Domains.group(t.id()).equals(q) || Arrays.stream(q.split("\\s+")).anyMatch(x -> (t.id() + " " + t.description()).toLowerCase(Locale.ROOT).contains(x))).sorted(Comparator.comparingInt((Tool t) -> t.id().equals(q) ? 0 : t.id().startsWith(q) ? 1 : 2).thenComparing(Tool::id)).toList();
        if (offset > matches.size()) throw new IllegalArgumentException("Search offset");
        int end = Math.min(matches.size(), offset + limit);
        var result = matches.subList(offset, end).stream().peek(t -> advertised.put(t.id(), t)).map(t -> {
            var m = describe(t);
            if (Domains.domain(Domains.group(t.id()))) {
                m.put("operationRef", t.id());
                m.put("id", Domains.group(t.id()));
                m.put("operation", t.id().substring(t.id().indexOf('.') + 1));
            }
            return m;
        }).toList();
        return Json.write(paged ? Json.map("offset", offset, "nextOffset", end, "total", matches.size(), "dynamicStatus", dynamicStatus, "items", result) : result);
    }

    @FunctionalInterface
    public interface Invocation {
        String execute() throws Exception;
    }

    public Invocation prepare(String id, Map<String, Object> args) throws Exception {
        return prepare(id, args, false);
    }

    public Invocation prepare(String id, Map<String, Object> args, boolean requireDiscovered) throws Exception {
        return prepare(id, args, requireDiscovered, false);
    }

    /**
     * Java-internal only: preserve audit without hashing raw protected values.
     */
    public Invocation prepareProtected(String id, Map<String, Object> args) throws Exception {
        return prepare(id, args, true, true);
    }

    private Invocation prepare(String id, Map<String, Object> args, boolean requireDiscovered, boolean protectedData) throws Exception {
        if (Domains.domain(id)) {
            var call = Domains.resolve(id, args);
            return prepare(call.tool(), call.args(), requireDiscovered, protectedData);
        }
        String fields = "tool=" + diagnosticStaticId(id) + " toolRef=" + AgentTrace.hash(id);
        long start = System.nanoTime();
        AgentTrace.info("TOOL_PREFLIGHT_START", fields + " argCount=" + (args == null ? -1 : args.size()) + " protectedTransfer=" + protectedData);
        final Invocation prepared;
        try {
            prepared = prepareInternal(id, args, requireDiscovered, protectedData);
        } catch (Exception e) {
            AgentTrace.warn("TOOL_PREFLIGHT_FAILURE", fields + " ms=" + AgentTrace.ms(start) + " exception=" + AgentTrace.error(e));
            throw e;
        }
        AgentTrace.info("TOOL_PREFLIGHT_OK", fields + " ms=" + AgentTrace.ms(start));
        return () -> {
            long entered = System.nanoTime();
            AgentTrace.info("TOOL_INVOKE_START", fields);
            try {
                String value = prepared.execute();
                AgentTrace.info("TOOL_INVOKE_END", fields + " ms=" + AgentTrace.ms(entered) + " resultChars=" + value.length() + " status=RETURNED");
                return value;
            } catch (Exception e) {
                AgentTrace.warn("TOOL_INVOKE_FAILURE", fields + " ms=" + AgentTrace.ms(entered) + " exception=" + AgentTrace.error(e));
                throw e;
            }
        };
    }

    private Invocation prepareInternal(String id, Map<String, Object> args, boolean requireDiscovered, boolean protectedData) throws Exception {
        Tool t;
        synchronized (this) {
            if (!tools.containsKey(id)) refresh();
            t = all().get(id);
            if (dynamic.containsKey(id) && ((requireDiscovered && !advertised.containsKey(id)) || (advertised.containsKey(id) && advertised.get(id) != t)))
                throw new IllegalStateException("Tool definition changed; rediscover before use");
        }
        if (t == null || !enabled(id)) throw new IllegalArgumentException("Unknown/unapproved/disabled tool");
        if (policy != null) policy.check(t);
        Map<String, String> p = new HashMap<>();
        try {
            if (!(t.contract() == null ? t.arguments().keySet().equals(args.keySet()) : t.contract().accepts(args.keySet())))
                throw ToolInputException.names(t, args.keySet());
            if (t.contract() != null) p.putAll(t.contract().normalize(args));
            else {
                for (String k : args.keySet()) {
                    if (!(args.get(k) instanceof String value)) throw ToolInputException.invalid(k, "Expected string");
                    p.put(k, value);
                }
            }
            for (var e : p.entrySet())
                if (e.getValue().length() > 65536 || e.getValue().indexOf(0) >= 0)
                    throw ToolInputException.invalid(e.getKey(), "Argument exceeds size or text bounds");
            t.validateInput(Map.copyOf(p));
        } catch (ToolInputException invalid) {
            throw ToolInputException.forTool(t, invalid);
        } catch (IllegalArgumentException invalid) {
            throw ToolInputException.forTool(t, ToolInputException.invalid("arguments", "Adapter business validation rejected input; inspect the schema and correct the parameters."));
        }
        return () -> {
            var lock = t.effect() == Tool.Effect.READ_ONLY ? executionLock.readLock() : executionLock.writeLock();
            lock.lockInterruptibly();
            try {
                synchronized (this) {
                    if (!tools.containsKey(id)) refresh();
                    if (!valid.getAsBoolean() || all().get(id) != t || !enabled(id))
                        throw new IllegalStateException("Tool was revoked or changed");
                }
                if (policy == null) return Objects.requireNonNull(t.execute(Map.copyOf(p)));
                String audit = policy.before(t, Map.copyOf(p), protectedData);
                String value;
                try {
                    value = Objects.requireNonNull(t.execute(Map.copyOf(p)));
                } catch (Exception e) {
                    policy.after(audit, e instanceof com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect ? "NO_EFFECT" : t.effect() == Tool.Effect.READ_ONLY ? "READ_FAILED" : "UNKNOWN", e.getClass().getSimpleName(), com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.failure(e));
                    throw e;
                }
                policy.after(audit, "RETURNED", value);
                return value;
            } finally {
                lock.unlock();
            }
        };
    }

    public String execute(String id, Map<String, Object> args) throws Exception {
        return prepare(id, args).execute();
    }
}
