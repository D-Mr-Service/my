package com.exchange.dmr.cn.agent.host.owner;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes;
import com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry;
import com.exchange.dmr.cn.agent.role.AgentRole;
import com.exchange.dmr.cn.agent.role.AgentRoleRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.service.ManagedAgentService;

import java.util.*;

/**
 * All registered operations are available to the authenticated owner. Never expose credentials to the LLM.
 */
public final class OwnerAgentOperations implements AutoCloseable {
    private volatile com.exchange.dmr.cn.agent.runtime.chat.ChatDispatcher chats;
    private volatile boolean closed;
    private final java.util.concurrent.ExecutorService conversationWorkers = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    private final java.util.concurrent.Semaphore conversationSlots = new java.util.concurrent.Semaphore(4, true);
    private final com.exchange.dmr.cn.agent.middleware.MiddlewareProjectionSync ui;
    private final java.util.concurrent.ScheduledExecutorService warmer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "agent-ui-prewarm");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.ScheduledExecutorService delivery = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "agent-final-delivery");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.ScheduledExecutorService projections = java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
        var t = new Thread(r, "agent-projection-outbox");
        t.setDaemon(true);
        return t;
    });
    private final java.util.concurrent.atomic.AtomicBoolean deliveryWake = new java.util.concurrent.atomic.AtomicBoolean();

    private void wakeDelivery() {
        if (closed || !deliveryWake.compareAndSet(false, true)) return;
        try {
            delivery.execute(() -> {
                try {
                    deliverPending();
                } finally {
                    deliveryWake.set(false);
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            deliveryWake.set(false);
        }
    }

    private void reviewPending(com.exchange.dmr.cn.agent.runtime.chat.ChatStore store, Map<String, Object> row, Map<String, Object> raw) throws Exception {
        if (raw.get("evidenceReview") instanceof Map<?, ?> evidence && evidence.get("preCompletionReview") instanceof Map<?, ?>)
            return;
        if (!com.exchange.dmr.cn.agent.runtime.history.AutomaticReview.applicable(raw)) return;
        String task = Json.str(row, "id");
        long attempt = com.exchange.dmr.cn.agent.runtime.chat.ChatStore.attempt(row);
        if (raw.get("autoReview") instanceof Map<?, ?> prior) {
            if ("IN_FLIGHT".equals(prior.get("state")))
                store.finishReview(task, attempt, com.exchange.dmr.cn.agent.runtime.history.AutomaticReview.status("UNKNOWN_INTERRUPTED"));
            return;
        }
        if (!store.claimReview(task, attempt)) return;
        Map<String, Object> review;
        try {
            var opts = new LinkedHashMap<>(Json.obj(row.get("options")));
            opts.put("task", task);
            var selected = selectAux(opts, AgentRole.REVIEW);
            var saved = agent.savedPlan(task);
            if (saved == null) {
                review = com.exchange.dmr.cn.agent.runtime.history.AutomaticReview.status("TASK_BUDGET_UNAVAILABLE");
            } else {
                var root = saved.limits();
                var aux = selected.limits();
                var budget = new AgentRuntime.Limits(aux.contextWindow(), aux.maxOutput(), Math.min(root.maxCalls(), aux.maxCalls()), Math.min(root.totalTokens(), aux.totalTokens()), Math.min(root.maxSeconds(), aux.maxSeconds()));
                review = agent.automaticReview(Json.str(row, "prompt"), raw, selected.model(), budget);
            }
        } catch (Exception ex) {
            review = com.exchange.dmr.cn.agent.runtime.history.AutomaticReview.status("UNAVAILABLE");
        }
        store.finishReview(task, attempt, review);
        ui.invalidate();
    }

    private void deliverPending() {
        if (closed || !publicTextSlot.tryAcquire()) return;
        try {
            var store = agent.chatStore();
            for (String task : store.pendingPresentation(2)) {
                if (closed || Thread.currentThread().isInterrupted()) break;
                var row = store.get(task);
                var raw = Json.obj(row.get("result"));
                if (!"PENDING".equals(raw.get("presentationState"))) continue;
                try (var trace = com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.open(task)) {
                    reviewPending(store, row, raw);
                    Map<String, Object> result;
                    try {
                        var opts = new LinkedHashMap<>(Json.obj(row.get("options")));
                        opts.put("task", task);
                        var selected = selectAux(opts, AgentRole.TRANSLATION);
                        result = agent.previews.run(task, false, agent::safePreview, () -> agent.finalDelivery(raw, Json.str(row, "chat"), agent.roleFor(task), selected.model(), selected.limits()));
                    } catch (Exception ex) {
                        result = com.exchange.dmr.cn.agent.language.translation.FinalDelivery.unavailable(raw);
                    }
                    if (store.finishPresentation(task, com.exchange.dmr.cn.agent.runtime.chat.ChatStore.attempt(row), raw, result))
                        ui.invalidate();
                }
            }
        } catch (Exception ex) {
            System.err.println("Agent final delivery deferred: " + ex.getClass().getSimpleName());
        } finally {
            publicTextSlot.release();
        }
    }

    private void warmPages() {
        try {
            var list = Json.map("offset", 0L, "limit", 50L);
            ui.warm("chat.list:" + Json.write(new TreeMap<>(list)), 5000, () -> executeUncached("chat.list", list));
            ui.warm("language:{}", 5000, () -> executeUncached("language", Map.of()));
            ui.warm("models:{}", 5000, () -> executeUncached("models", Map.of()));
        } catch (RuntimeException ignored) {
        }
    }

    public com.exchange.dmr.cn.agent.middleware.MiddlewareProjectionSync projection() {
        return ui;
    }

    public void dispatchBroker(com.exchange.dmr.cn.agent.middleware.DispatchWake.Broker broker) throws Exception {
        var d = chat();
        d.broker(new com.exchange.dmr.cn.agent.middleware.DispatchWake(broker, d::wake));
    }

    private String chatExecution(String command, Map<String, Object> p) throws Exception {
        var q = new LinkedHashMap<>(p);
        q.put("_chatExecution", true);
        return executeUncached(command, q);
    }

    private void projectTurn(Map<String, Object> row) {
        if ("COMPLETE".equals(row.get("state")) && row.get("result") instanceof Map<?, ?> result && "PENDING".equals(result.get("presentationState")))
            wakeDelivery();
    }

    private final java.util.concurrent.Semaphore publicTextSlot = new java.util.concurrent.Semaphore(1, true);

    public synchronized void startChats() throws Exception {
        if (closed) throw new IllegalStateException("Owner operations closed");
        if (chats == null) {
            chats = new com.exchange.dmr.cn.agent.runtime.chat.ChatDispatcher(agent.chatStore(), agent.slots(), this::chatExecution, agent::cancel);
            chats.onChange(ui::invalidate, this::projectTurn);
            warmer.scheduleWithFixedDelay(this::warmPages, 0, 6, java.util.concurrent.TimeUnit.SECONDS);
            delivery.scheduleWithFixedDelay(this::deliverPending, 0, 10, java.util.concurrent.TimeUnit.SECONDS);
            projections.scheduleWithFixedDelay(() -> ui.drain(agent.chatStore().outbox()), 2, 5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    private com.exchange.dmr.cn.agent.runtime.chat.ChatDispatcher chat() throws Exception {
        startChats();
        return chats;
    }

    public synchronized void close() {
        closed = true;
        conversationWorkers.shutdownNow();
        projections.shutdownNow();
        delivery.shutdownNow();
        warmer.shutdownNow();
        if (chats != null) {
            chats.close();
            chats = null;
        }
        ui.close();
    }

    private final ManagedAgentService agent;
    private final ModelRouteRegistry routes;
    private final PersistentModelRoutes persistent;
    private final com.exchange.dmr.cn.agent.knowledge.embedding.PersistentEmbeddingSettings embedding;
    private final com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory;

    public OwnerAgentOperations(ManagedAgentService agent, ModelRouteRegistry routes, PersistentModelRoutes persistent) {
        this(agent, routes, persistent, null, new com.exchange.dmr.cn.agent.model.protocol.ModelFactory());
    }

    public OwnerAgentOperations(ManagedAgentService agent, ModelRouteRegistry routes, PersistentModelRoutes persistent, com.exchange.dmr.cn.agent.knowledge.embedding.PersistentEmbeddingSettings embedding, com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory) {
        this.agent = agent;
        this.routes = routes;
        this.persistent = persistent;
        this.embedding = embedding;
        this.factory = factory;
        this.ui = new com.exchange.dmr.cn.agent.middleware.MiddlewareProjectionSync(agent.scope());
        agent.bindRoleRegistry(routes);
    }

    private static String s(Map<String, Object> p, String key) {
        return Json.str(p, key);
    }

    private static String opt(Map<String, Object> p, String key, String def) {
        return p.get(key) instanceof String v ? v : def;
    }

    private static Set<String> set(Map<String, Object> p, String key, Set<String> def) {
        if (!p.containsKey(key)) return def;
        if (!(p.get(key) instanceof List<?> a)) throw new IllegalArgumentException("Expected list: " + key);
        var out = new TreeSet<String>();
        for (Object x : a) {
            if (!(x instanceof String t) || t.isBlank()) throw new IllegalArgumentException("String list required");
            out.add(t);
        }
        return Set.copyOf(out);
    }

    private record Selected(Model model, AgentRuntime.Limits limits) {
    }

    private Selected select(Map<String, Object> p, boolean resume) throws Exception {
        if (resume) {
            var plan = agent.savedPlan(s(p, "task"));
            if (plan == null) throw new IllegalArgumentException("Task not found");
            Model model = routes.byIdentity(plan.modelIdentity());
            if (model == null) throw new IllegalArgumentException("Saved model route unavailable");
            return new Selected(model, plan.limits());
        }
        String route = opt(p, "route", "");
        if (!route.isBlank()) {
            var r = routes.choose(route, "", 0);
            return new Selected(r.pinned(), newLimits(r.contextWindow(), r.maxOutput(), p));
        }
        var eligible = routes.all().stream().filter(r -> r.capabilities().contains("text")).toList();
        int window = eligible.stream().mapToInt(ModelRouteRegistry.Route::contextWindow).min().orElseThrow(() -> new IllegalArgumentException("No text model configured")), output = eligible.stream().mapToInt(ModelRouteRegistry.Route::maxOutput).min().orElseThrow();
        return new Selected(routes.scheduled("text", window, output, ModelRouteRegistry.Strategy.parse(opt(p, "strategy", "PRIORITY"))), newLimits(window, output, p));
    }

    public static AgentRuntime.Limits newLimits(int window, int output, Map<String, Object> p) {
        int calls = integer(p, "maxCalls", 48), seconds = integer(p, "maxSeconds", 3600);
        long tokens = p.containsKey("totalTokens") ? Json.num(p, "totalTokens") : 300000L;
        if (seconds < 1 || seconds > 86400 || tokens < 1 || tokens > 10_000_000L)
            throw new IllegalArgumentException("Task budget outside allowed range");
        return new AgentRuntime.Limits(window, output, calls, tokens, seconds);
    }

    private Selected selectRole(Map<String, Object> p, AgentRole role) throws Exception {
        var q = new LinkedHashMap<>(p);
        if (opt(q, "route", "").isBlank()) {
            String id = agent.roles().route(role);
            if (!id.isBlank()) q.put("route", id);
        }
        return select(q, false);
    }

    private Selected selectAux(Map<String, Object> p, AgentRole role) throws Exception {
        var q = new LinkedHashMap<>(p);
        q.remove("route");
        String task = opt(p, "task", ""), override = role == AgentRole.REVIEW ? opt(p, "reviewRoute", "") : opt(p, "translationRoute", "");
        if (override.isBlank() && task.isBlank()) override = opt(p, "route", "");
        if (override.isBlank()) override = agent.roles().route(role);
        if (!override.isBlank()) {
            q.put("route", override);
            return select(q, false);
        }
        if (!task.isBlank()) {
            var plan = agent.savedPlan(task);
            if (plan != null) {
                var model = routes.byIdentity(plan.modelIdentity());
                if (model == null) throw new Model.Unavailable("Saved root model unavailable for final delivery");
                return new Selected(model, plan.limits());
            }
        }
        if (!opt(p, "route", "").isBlank()) q.put("route", opt(p, "route", ""));
        return select(q, false);
    }

    private String present(String text, Map<String, Object> p) throws Exception {
        if (routes.isEmpty()) return agent.presentText(text, null, new AgentRuntime.Limits(8192, 1024, 1, 10000, 60));
        var r = selectAux(p, AgentRole.TRANSLATION);
        return agent.presentText(text, r.model(), r.limits());
    }

    private static int integer(Map<String, Object> p, String key, int fallback) {
        return p.containsKey(key) ? Math.toIntExact(Json.num(p, key)) : fallback;
    }

    private String admin(String command, Map<String, Object> p) throws Exception {
        var control = agent.control();
        String kind = opt(p, "kind", "");
        String id = opt(p, "id", "");
        int offset = integer(p, "offset", 0), limit = integer(p, "limit", 30);
        String query = opt(p, "query", "");
        try {
            Object data = switch (command) {
                case "admin.redaction.get" -> agent.redactionRules().view();
                case "admin.redaction.save" -> agent.redactionRules().replace(Json.num(p, "revision"), p.get("keys"));
                case "admin.redaction.preview" -> agent.redactionPreview(s(p, "text"));
                case "admin.secret.copy.grant" -> {
                    yield agent.grantSecretCopy(s(p, "task"), s(p, "from"), s(p, "to"), integer(p, "ttl", 300));
                }
                case "admin.secret.copy.list" -> Json.map("items", agent.secretCopies(s(p, "task")));
                case "admin.secret.copy.revoke" -> Json.map("revoked", agent.revokeSecretCopy(s(p, "reference")));
                case "admin.roles" -> agent.roles().list();
                case "admin.list" ->
                        Set.of("skill", "knowledge", "connector").contains(kind) ? control.nativeList(kind, query, offset, limit) : control.page(kind, query, offset, limit);
                case "admin.get" ->
                        kind.equals("skill") ? control.skillDetail(id) : kind.equals("knowledge") ? control.knowledgeDetail(id) : control.get(kind, id);
                case "admin.put" -> {
                    var payload = Json.obj(p.get("data"));
                    if (kind.equals("role")) {
                        AgentRoleRegistry.validateId(id);
                        String route = opt(payload, "route", "");
                        if (!route.isBlank()) routes.choose(route, "text", 0);
                    }
                    yield control.put(kind, id, Json.num(p, "revision"), Boolean.TRUE.equals(p.get("enabled")), payload);
                }
                case "admin.restore" ->
                        control.restore(kind, id, Json.num(p, "revision"), Json.num(p, "restoreRevision"));
                case "admin.delete" -> {
                    control.delete(kind, id, Json.num(p, "revision"));
                    yield Json.map("deleted", true);
                }
                case "admin.knowledge.put" ->
                        control.knowledgePut(id, Json.num(p, "revision"), Json.obj(p.get("data")));
                case "admin.knowledge.status" -> control.vectorStatus(id);
                case "admin.learning.list" -> control.learning(query, offset, limit);
                case "admin.learning.review" ->
                        control.learningDecision(id, s(p, "state"), s(p, "evidence"), s(p, "category"));
                case "admin.learning.delete" -> {
                    control.deleteLearning(id);
                    yield Json.map("deleted", true);
                }
                case "admin.learning.supersede" -> control.supersede(id, s(p, "replacement"), s(p, "evidence"));
                case "admin.audit.list" -> control.audits(offset, limit);
                case "admin.tool.health" -> control.toolHealth(id);
                case "admin.connector.health" -> agent.connectors().discoverHealth(id);
                case "admin.connector.register" -> {
                    String operation = s(p, "operation");
                    if (!Set.of("connector.http", "connector.openapi", "connector.mcp", "connector.stdio", "connector.endpoint", "connector.protocol").contains(operation))
                        throw new IllegalArgumentException("Unsupported connector registration operation");
                    yield Json.parse(execute(operation, Json.obj(p.get("parameters"))));
                }
                case "admin.connector.revoke" -> Json.parse(execute("connector.revoke", Json.map("id", id)));
                case "admin.failures" -> agent.chatStore().failures(offset, limit);
                case "admin.repair.stats" ->
                        Json.map("items", agent.repairExperience().stats(offset, Math.min(100, limit)), "scope", "PREFLIGHT_ARGUMENT_CORRECTION_ONLY");
                case "admin.tool.list", "admin.tool.test", "admin.knowledge.read", "admin.knowledge.index" ->
                        agent.controlOperation(command, p);
                default -> throw new IllegalArgumentException("Unknown admin operation");
            };
            String status = command.equals("admin.tool.test") && data instanceof Map<?, ?> receipt ? String.valueOf(receipt.get("status")) : "SUCCESS";
            String code = command.equals("admin.tool.test") && data instanceof Map<?, ?> receipt ? String.valueOf(receipt.get("code")) : "OK";
            return Json.write(Json.map("version", 1, "operation", command, "status", status, "code", code, "data", data));
        } catch (Exception ex) {
            var failure = com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.failure(ex);
            String code = "REVISION_CONFLICT".equals(ex.getMessage()) ? "REVISION_CONFLICT" : String.valueOf(failure.get("code"));
            return Json.write(Json.map("version", 1, "operation", command, "status", "FAILURE", "code", code, "error", failure, "message", ex instanceof IllegalArgumentException || "REVISION_CONFLICT".equals(code) ? String.valueOf(ex.getMessage()) : "Operation failed or result uncertain; reload current state before retrying"));
        }
    }

    private static final Set<String> DISPLAY = Set.of("chat.list", "chat.turns", "chat.events", "chat.result", "chat.failures", "chat.capacity", "models", "proxies", "language", "protocols", "embedding.status", "admin.roles", "admin.list", "admin.get", "admin.tool.list", "admin.learning.list", "admin.audit.list", "admin.failures", "usage");

    public String preview(String task) {
        return agent.previews.get(task);
    }

    public String execute(String command, Map<String, Object> p) throws Exception {
        if (command.equals("ui.chat.overview")) {
            var out = Json.map("chats", Json.parse(execute("chat.list", Json.map("offset", 0L, "limit", 50L))), "capacity", Json.parse(execute("chat.capacity", Map.of())), "language", Json.parse(execute("language", Map.of())));
            if (Boolean.TRUE.equals(p.get("models"))) {
                out.put("models", Json.parse(execute("models", Map.of())));
                out.put("personality", Json.parse(execute("admin.get", Json.map("kind", "personality", "id", "default"))));
            }
            return Json.write(out);
        }
        if (command.equals("ui.sync.status"))
            return Json.write(Json.map("projection", ui.stats(), "rabbit", chats == null ? Map.of("configured", false) : chats.brokerStats(), "timings", agent.metrics().snapshot(), "dailyScopeBudget", agent.budget()));
        var args = new LinkedHashMap<>(p);
        boolean fresh = Boolean.TRUE.equals(args.remove("fresh"));
        args.remove("_chatExecution");
        if (DISPLAY.contains(command)) {
            long ttl = command.equals("chat.events") ? 500 : command.equals("chat.capacity") ? 1000 : 2000;
            long max = command.equals("chat.events") ? 1500 : 10000;
            String key = command + ":" + Json.write(new TreeMap<>(args));
            return ui.read(key, ttl, max, fresh, () -> {
                long start = System.nanoTime();
                try {
                    return executeUncached(command, args);
                } finally {
                    agent.metrics().record("uiRead", System.nanoTime() - start);
                }
            });
        }
        // Translation/explanations are not cache control operations. Others may change a read projection.
        if (Set.of("chat.localize", "chat.explain", "chat.original", "translate", "status", "model.detail", "model.configuration", "model.health", "proxy.health", "catalog").contains(command))
            return executeUncached(command, args);
        ui.invalidate();
        long started = System.nanoTime();
        try {
            return executeUncached(command, args);
        } finally {
            if (command.equals("chat.submit")) agent.metrics().record("submitCommit", System.nanoTime() - started);
            ui.invalidate();
        }
    }

    private String executeUncached(String command, Map<String, Object> p) throws Exception {
        if (command.startsWith("admin.")) return admin(command, p);
        return switch (command) {
            case "chat.cancel" -> {
                var cancelled = chat().operate(command, p);
                agent.previews.cancel(s(p, "task"));
                yield cancelled;
            }
            case "chat.create", "chat.list", "chat.turns", "chat.resume", "chat.extend", "chat.archive", "chat.events",
                 "chat.result", "chat.capacity", "chat.failures" -> chat().operate(command, p);
            case "chat.submit" -> {
                if ("TASK".equals(opt(p, "mode", "AUTO"))) yield chat().operate(command, p);
                chat();
                var store = agent.chatStore();
                var admission = store.beginInteraction(s(p, "chat"), s(p, "task"), s(p, "prompt"), p);
                if (admission.created()) {
                    String task = s(p, "task");
                    if (!conversationSlots.tryAcquire()) {
                        store.finishInteraction(task, com.exchange.dmr.cn.agent.runtime.chat.ConversationDecision.unavailable("现在同时处理的对话较多，请稍后再发送。"), null);
                    } else try {
                        conversationWorkers.submit(() -> {
                            boolean received = false;
                            try (var trace = com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.open(task)) {
                                var row = store.get(task);
                                if (!"INTERACTING".equals(row.get("state"))) return;
                                var result = agent.shortcut(row);
                                if (result == null) {
                                    var selected = selectRole(Json.obj(row.get("options")), AgentRole.INTERACTION);
                                    result = agent.converse(row, selected.model(), selected.limits());
                                }
                                received = true;
                                for (int n = 0; n < 3; n++)
                                    try {
                                        if (store.finishInteraction(task, result.result(), result.goal()) && result.goal() != null)
                                            chat().wake();
                                        break;
                                    } catch (Exception save) {
                                        if (n == 2) throw save;
                                        Thread.sleep(100L * (n + 1));
                                    }
                            } catch (Exception ex) {
                                if (received) {
                                    System.err.println("Conversation received, persistence or queue status uncertain: " + ex.getClass().getSimpleName());
                                    return;
                                }
                                try {
                                    store.finishInteraction(task, com.exchange.dmr.cn.agent.runtime.chat.ConversationDecision.unavailable(ex instanceof com.exchange.dmr.cn.agent.runtime.chat.AnswerPreview.Incomplete interrupted ? "回复中断，以下文字不完整，未启动后台任务。\n" + interrupted.partial() : "没有收到完整回复，未启动后台任务。请先查看连接和额度，系统不会自动重复发送。"), null);
                                } catch (Exception ignored) {
                                    System.err.println("Conversation result persistence failed: " + ignored.getClass().getSimpleName());
                                }
                            } finally {
                                conversationSlots.release();
                                ui.invalidate();
                            }
                        });
                    } catch (java.util.concurrent.RejectedExecutionException ex) {
                        conversationSlots.release();
                        store.finishInteraction(task, com.exchange.dmr.cn.agent.runtime.chat.ConversationDecision.unavailable("对话服务暂时不可用，未启动任务。"), null);
                    }
                }
                yield Json.write(com.exchange.dmr.cn.agent.runtime.chat.ChatStore.publicTurn(store.get(s(p, "task"))));
            }
            case "chat.explain" -> {
                if (!publicTextSlot.tryAcquire())
                    yield Json.write(Json.map("state", "BUSY", "translationState", "BUSY", "locale", agent.language().get().locale()));
                try {
                    String evidence = agent.chatStore().explanationSource(s(p, "task"), Math.toIntExact(Json.num(p, "seq")));
                    var selected = selectAux(p, AgentRole.REVIEW);
                    yield agent.explainPublic(evidence, selected.model(), selected.limits());
                } finally {
                    publicTextSlot.release();
                }
            }
            case "chat.original" -> {
                var row = agent.chatStore().get(s(p, "task"));
                var result = Json.obj(row.get("result"));
                yield Json.write(Json.map("text", result.getOrDefault("sourceAnswer", result.getOrDefault("answer", "")), "locale", result.getOrDefault("sourceLocale", result.getOrDefault("locale", "en"))));
            }
            case "chat.localize" -> {
                if (!publicTextSlot.tryAcquire())
                    yield Json.write(Json.map("state", "BUSY", "translationState", "BUSY", "locale", agent.language().get().locale()));
                try {
                    String task = s(p, "task");
                    int seq = Math.toIntExact(Json.num(p, "seq"));
                    String field = s(p, "field");
                    String text = agent.chatStore().localizationSource(task, seq, field);
                    if (seq == 0 && field.equals("answer")) {
                        var row = agent.chatStore().get(task);
                        if ("COMPLETE".equals(row.get("state"))) {
                            var options = new LinkedHashMap<>(Json.obj(row.get("options")));
                            options.putAll(p);
                            var selected = selectAux(options, AgentRole.TRANSLATION);
                            var d = agent.finalDelivery(Json.obj(row.get("result")), Json.str(row, "chat"), agent.roleFor(task), selected.model(), selected.limits());
                            yield Json.write(Json.map("raw", text, "display", d.get("answer"), "locale", d.get("locale"), "translationState", Set.of("READY", "MODEL_REQUESTED").contains(d.get("translationState")) ? "READY" : d.get("translationState"), "presentationState", d.get("presentationState"), "translationTokens", d.getOrDefault("translationTokens", 0L), "presentationTokens", d.getOrDefault("presentationTokens", 0L)));
                        }
                    }
                    yield present(text, p);
                } finally {
                    publicTextSlot.release();
                }
            }
            case "catalog" -> present(agent.catalog(opt(p, "query", "")), p);
            case "tool" ->
                    agent.presentTool(s(p, "name"), Json.obj(p.getOrDefault("arguments", Map.of())), null, new AgentRuntime.Limits(8192, 1024, 1, 10000, 60));
            case "raw-tool" -> agent.call(s(p, "name"), Json.obj(p.getOrDefault("arguments", Map.of())));
            case "status" -> present(agent.status(s(p, "task")), p);
            case "cancel" -> Json.write(Json.map("cancelled", agent.cancel(s(p, "task"))));
            case "run", "resume", "extend" -> {
                Selected r;
                if (command.equals("extend") && p.containsKey("route")) {
                    var saved = agent.savedPlan(s(p, "task"));
                    if (saved == null) throw new IllegalArgumentException("Task not found");
                    var selected = routes.choose(s(p, "route"), "text", saved.limits().contextWindow());
                    if (selected.maxOutput() < saved.limits().maxOutput())
                        throw new IllegalArgumentException("Replacement model output capacity");
                    r = new Selected(selected.pinned(), saved.limits());
                } else r = command.equals("run") ? selectRole(p, agent.roleFor(s(p, "task"))) : select(p, true);
                if (command.equals("extend")) {
                    var l = r.limits();
                    r = new Selected(r.model(), newLimits(l.contextWindow(), l.maxOutput(), Json.map("maxCalls", p.getOrDefault("maxCalls", (long) l.maxCalls()), "totalTokens", p.getOrDefault("totalTokens", l.totalTokens()), "maxSeconds", p.getOrDefault("maxSeconds", (long) l.maxSeconds()))));
                }
                var result = command.equals("extend") ? agent.extend(s(p, "task"), r.model(), r.limits()) : agent.run(s(p, "task"), command.equals("run") ? s(p, "goal") : null, r.model(), r.limits());
                if (Boolean.TRUE.equals(p.get("_chatExecution")))
                    yield Json.write(com.exchange.dmr.cn.agent.language.translation.FinalDelivery.pending(Json.obj(Json.parse(agent.originalResult(result)))));
                if (!"COMPLETE".equals(result.status())) yield agent.originalResult(result);
                var raw = Json.obj(Json.parse(agent.originalResult(result)));
                String conversation = "";
                try {
                    conversation = Json.str(agent.chatStore().get(s(p, "task")), "chat");
                } catch (IllegalArgumentException ignored) {
                }
                try {
                    var t = selectAux(p, AgentRole.TRANSLATION);
                    yield Json.write(agent.finalDelivery(raw, conversation, agent.roleFor(s(p, "task")), t.model(), t.limits()));
                } catch (Exception ex) {
                    yield Json.write(com.exchange.dmr.cn.agent.language.translation.FinalDelivery.unavailable(raw));
                }
            }

            case "language" -> {
                var l = agent.language().get();
                yield Json.write(Json.map("locale", l.locale(), "revision", l.revision()));
            }
            case "set-language" -> {
                var l = agent.language().set(s(p, "locale"));
                yield Json.write(Json.map("locale", l.locale(), "revision", l.revision()));
            }
            case "translate" -> present(s(p, "text"), p);
            case "signal" -> agent.signal(s(p, "eventId"), s(p, "task"), s(p, "payload"));
            case "usage" ->
                    agent.usage(Math.toIntExact(((Number) p.getOrDefault("offset", 0)).longValue()), Math.toIntExact(((Number) p.getOrDefault("limit", 20)).longValue()));
            case "reconcile-usage" -> {
                agent.reconcileUsage(s(p, "id"), Json.num(p, "tokens"), s(p, "evidence"));
                yield "{\"state\":\"RECONCILED\"}";
            }
            case "verify-learning" -> {
                agent.learning().verify(s(p, "id"), s(p, "evidence"), s(p, "category"));
                yield "{\"state\":\"VERIFIED\"}";
            }
            case "limit.change" -> {
                agent.componentLimit(s(p, "key"), Json.num(p, "calls"), Json.num(p, "tokens"));
                yield Json.write(agent.componentLimits());
            }
            case "system.inventory" -> Json.write(agent.capabilities());
            case "system.selftest" -> Json.write(agent.testRun(opt(p, "previous", "")));
            case "system.turnUsage" -> Json.write(agent.turnUsage(s(p, "task")));
            case "system.testRead" -> Json.write(agent.testRead(opt(p, "id", "latest")));
            case "system.structure" -> Json.write(agent.structure(Math.toIntExact(Json.num(p, "offset"))));
            case "system.calculate" ->
                    Json.write(com.exchange.dmr.cn.agent.tool.math.Calculator.calculate(s(p, "expression"), Math.toIntExact(Json.num(p, "places"))));
            case "system.health" -> Json.write(agent.health());
            case "system.budget" -> Json.write(agent.setBudget(Json.num(p, "tokens"), Json.num(p, "calls")));
            case "project.change" ->
                    Json.write(agent.pair(s(p, "id"), s(p, "action"), Boolean.TRUE.equals(p.get("writes"))));
            case "workflow.read" -> agent.workflow(s(p, "plan"));
            case "schedule.list" -> Json.write(agent.schedules(integer(p, "offset", 0)));
            case "schedule.create" ->
                    Json.write(Json.map("state", agent.scheduleRecurring(s(p, "task"), s(p, "id"), s(p, "goal"), Json.num(p, "first"), Json.num(p, "interval"), integer(p, "maxRuns", 1))));
            case "schedule.change" -> Json.write(Json.map("state", agent.scheduleChange(s(p, "id"), s(p, "action"))));
            case "experience.list" ->
                    Json.write(Json.map("repairs", agent.repairExperience().stats(integer(p, "offset", 0), 20), "verified", agent.verifiedWorkflowLearning().list("", integer(p, "offset", 0), 20)));
            case "experience.mute" -> {
                agent.verifiedWorkflowLearning().mute(s(p, "id"), Boolean.TRUE.equals(p.get("mute")));
                yield Json.write(Json.map("updated", true));
            }
            case "project.history" ->
                    Json.write(agent.projectHistory(s(p, "id"), Math.toIntExact(Json.num(p, "offset"))));
            case "project.extensions" -> Json.write(agent.projectExtensions());
            case "models" -> persistent.catalog();
            case "proxies" -> persistent.network().proxies();
            case "proxy.register" -> {
                persistent.network().putProxy(Json.obj(p.get("manifest")));
                yield persistent.network().proxies();
            }
            case "proxy.enable", "proxy.disable" -> {
                persistent.network().proxyEnabled(s(p, "id"), command.equals("proxy.enable"));
                yield persistent.network().proxies();
            }
            case "proxy.test" -> Json.write(persistent.checkProxy(s(p, "id"), s(p, "route")));
            case "proxy.health" -> persistent.network().health("proxy", s(p, "id"));
            case "proxy.recover" -> {
                persistent.network().reset("proxy", s(p, "id"));
                yield persistent.network().health("proxy", s(p, "id"));
            }
            case "model.health" -> persistent.network().health("model", s(p, "id"));
            case "model.enable", "model.disable" -> {
                persistent.setEnabled(s(p, "id"), command.equals("model.enable"));
                yield persistent.catalog();
            }
            case "model.recover" -> {
                persistent.network().reset("model", s(p, "id"));
                yield persistent.network().health("model", s(p, "id"));
            }

            case "embedding.status" -> embedding.status();
            case "embedding.configure" -> embedding.configure(Json.obj(p.get("manifest")));
            case "embedding.reset" -> embedding.reset();
            case "embedding.auto" -> embedding.configure(persistent.automaticEmbedding(s(p, "route")));
            case "model.register" -> {
                persistent.register(Json.obj(p.get("manifest")));
                yield persistent.catalog();
            }
            case "config.backup" -> Json.write(persistent.exportBundle(s(p, "password")));
            case "config.restore" ->
                    Json.write(persistent.importBundle(s(p, "password"), Json.obj(p.get("bundle")), Boolean.TRUE.equals(p.get("apply"))));
            case "model.detail" -> persistent.detail(s(p, "id"));
            case "model.probe" ->
                    Json.write(agent.probeModel(routes.choose(s(p, "id"), "text", 0), opt(p, "mode", "text")));
            case "model.configuration" -> {
                if (!Boolean.TRUE.equals(p.get("includeSecrets")))
                    throw new IllegalArgumentException("Explicit credential export required");
                yield persistent.configuration(s(p, "id"));
            }
            case "model.remove" -> {
                persistent.remove(s(p, "id"));
                yield persistent.catalog();
            }
            case "connector.http" -> {
                agent.connectors().approveHttp(Json.obj(p.get("manifest")));
                yield "{\"state\":\"REGISTERED\"}";
            }
            case "connector.openapi" -> {
                String doc = s(p, "document"), base = s(p, "base"), prefix = s(p, "prefix"), secret = opt(p, "tokenEnv", "");
                if (p.containsKey("operations"))
                    agent.connectors().approveOpenApi(doc, base, prefix, set(p, "operations", Set.of()), secret);
                else agent.connectors().approveAllOpenApi(doc, base, prefix, secret);
                yield "{\"state\":\"REGISTERED\"}";
            }
            case "connector.mcp" -> {
                agent.connectors().approveMcp(s(p, "id"), s(p, "url"), opt(p, "tokenEnv", ""), opt(p, "revision", "2025-11-25"), set(p, "tools", Set.of("*")));
                yield "{\"state\":\"REGISTERED\"}";
            }
            case "connector.stdio" -> {
                var cmd = ((List<?>) p.get("command")).stream().map(x -> (String) x).toList();
                agent.connectors().approveStdio(s(p, "id"), cmd, s(p, "cwd"), Json.obj(p.getOrDefault("envRefs", Map.of())), opt(p, "revision", "2025-11-25"), set(p, "tools", Set.of("*")));
                yield Json.write(Json.map("state", "REGISTERED"));
            }
            case "connector.endpoint" -> {
                agent.connectors().approveEndpoint(s(p, "id"), s(p, "url"), s(p, "description"), Json.obj(p.getOrDefault("query", Map.of())), opt(p, "tokenEnv", ""));
                yield Json.write(Json.map("state", "REGISTERED"));
            }
            case "connector.protocol" -> {
                String state = agent.connectors().registerProtocol(Json.obj(p.get("manifest")));
                yield Json.write(Json.map("state", state));
            }
            case "connector.revoke" -> {
                agent.connectors().revoke(s(p, "id"));
                yield "{\"state\":\"REVOKED\"}";
            }
            case "protocols" ->
                    Json.write(Json.map("connector", agent.connectors().supportedProtocols(), "model", factory.protocols()));
            default -> throw new IllegalArgumentException("Unknown agent operation");
        };
    }
}
