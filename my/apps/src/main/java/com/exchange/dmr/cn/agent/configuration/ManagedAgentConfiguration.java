package com.exchange.dmr.cn.agent.configuration;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.middleware.ManagedMiddleware;
import com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.service.ManagedAgentService;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

import javax.sql.DataSource;
import java.net.URI;
import java.util.*;

/**
 * Automatically initialized by the existing Main @SpringBootApplication scan. No extra server or YAML file.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "agent.enabled", havingValue = "true", matchIfMissing = true)
public class ManagedAgentConfiguration {
    @Bean
    public ManagedAgentService managedAgentService(DataSource dataSource, Environment env, ObjectProvider<Tool> customTools, ObjectProvider<com.exchange.dmr.cn.agent.extension.ProjectExtension> projectExtensions, com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry protocols, ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redisTemplates) throws Exception {
        String scope = env.getProperty("agent.scope", "default");
        // Existing Spring-managed PostgreSQL pool and existing middleware connection properties.
        var tools = new ArrayList<Tool>(ManagedMiddleware.tools(env::getProperty, scope, true));
        customTools.orderedStream().forEach(tools::add);
        var service = new ManagedAgentService(dataSource::getConnection, scope, tools);
        try {
            service.acquireWorkerLock();
            String legacyEncryptionKey = env.getProperty("agent.model.config-key", env.getProperty("spring.datasource.password", ""));
            String encryptionKey = env.getProperty("AGENT_DATA_ENCRYPTION_KEY", legacyEncryptionKey);
            service.configureCheckpointEncryption(encryptionKey, encryptionKey.equals(legacyEncryptionKey) ? List.of() : List.of(legacyEncryptionKey));
            service.configureProject(env.getProperty("agent.workspace.root", ""), env.getProperty("agent.workspace.git", ""), env.getProperty("agent.workspace.maven-home", ""), env.getProperty("agent.workspace.maven-repo", ""), env.getProperty("agent.workspace.lsp-command", ""));
            if (dataSource instanceof com.zaxxer.hikari.HikariDataSource pool) {
                service.slots().connectionBudget(Math.max(0, pool.getMaximumPoolSize() - 3));
                service.poolMetrics(() -> {
                    var stats = pool.getHikariPoolMXBean();
                    if (stats == null) return Map.of("state", "NOT_STARTED");
                    return com.exchange.dmr.cn.agent.api.Json.map("max", pool.getMaximumPoolSize(), "active", stats.getActiveConnections(), "idle", stats.getIdleConnections(), "waiting", stats.getThreadsAwaitingConnection(), "saturated", stats.getThreadsAwaitingConnection() > 0 || stats.getActiveConnections() >= pool.getMaximumPoolSize());
                });
            }
            var redis = redisTemplates.getIfAvailable();
            if (redis != null && !env.getProperty("spring.data.redis.host", "").isBlank())
                service.chatCache().redis(new com.exchange.dmr.cn.agent.runtime.chat.ChatEventCache.Redis() {
                    public String get(String key) {
                        return redis.opsForValue().get(key);
                    }

                    public void set(String key, String value) {
                        redis.opsForValue().set(key, value, java.time.Duration.ofMinutes(10));
                    }
                });
            service.configureDurableRabbit(env::getProperty);
            if (redis != null && !env.getProperty("spring.data.redis.host", "").isBlank())
                service.businessSink(com.exchange.dmr.cn.agent.middleware.BusinessOutbox.Target.REDIS, (event, body) -> redis.opsForValue().set("agent-business:v24:" + scope + ":" + event.identity() + ":" + event.version(), body, java.time.Duration.ofMinutes(10)));
            String businessEs = env.getProperty("spring.elasticsearch.uris", "");
            if (!businessEs.isBlank()) {
                String user = env.getProperty("spring.elasticsearch.username", "");
                String auth = user.isEmpty() ? "" : "Basic " + Base64.getEncoder().encodeToString((user + ":" + env.getProperty("spring.elasticsearch.password", "")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                var sink = com.exchange.dmr.cn.agent.tool.elasticsearch.ElasticsearchTools.managed(businessEs.split(",")[0].trim(), "ai-business-v24-" + scope, auth);
                service.businessSink(com.exchange.dmr.cn.agent.middleware.BusinessOutbox.Target.ES, (event, body) -> sink.projectVersion(event.identity(), event.version(), body));
            }
            service.connectors().setProtocols(protocols);
            service.connectors().setConfigurationKey(env.getProperty("agent.model.config-key", env.getProperty("spring.datasource.password", "")));
            service.installExtensions(com.exchange.dmr.cn.agent.extension.ProjectExtensions.discover(projectExtensions.orderedStream().toList()));
            service.initializeBuiltinReference();
            service.inspectStartup();
            service.startHub(Integer.parseInt(env.getProperty("agent.sdk.port", "0")), env.getProperty("agent.model.config-key", env.getProperty("spring.datasource.password", "")));
            return service;
        } catch (Exception failure) {
            service.close();
            throw failure;
        }
    }

    @Bean
    public com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry protocolRegistry(ObjectProvider<com.exchange.dmr.cn.agent.connector.protocol.ProtocolProvider> providers) {
        var r = new com.exchange.dmr.cn.agent.connector.protocol.ProtocolRegistry();
        providers.orderedStream().forEach(r::register);
        return r;
    }

    @Bean
    public com.exchange.dmr.cn.agent.model.protocol.ModelFactory modelFactory(ObjectProvider<com.exchange.dmr.cn.agent.model.protocol.ModelProvider> providers, ObjectProvider<com.exchange.dmr.cn.agent.model.tokenizer.TokenizerProvider> tokenizers) {
        var f = new com.exchange.dmr.cn.agent.model.protocol.ModelFactory();
        providers.orderedStream().forEach(f::register);
        tokenizers.orderedStream().forEach(f::registerTokenizer);
        return f;
    }

    @Bean
    public ModelRouteRegistry managedModelRoutes(ObjectProvider<ModelRouteRegistry.Route> configured, Environment env, com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory) {
        var r = new ModelRouteRegistry();
        configured.orderedStream().forEach(r::register);
        String url = env.getProperty("agent.model.url", "");
        if (!url.isBlank()) {
            int w = env.getRequiredProperty("agent.model.context-window", Integer.class);
            int o = env.getProperty("agent.model.max-output", Integer.class, Math.min(4096, w / 4));
            var c = new com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration(env.getProperty("agent.model.protocol", com.exchange.dmr.cn.agent.model.protocol.ModelFactory.compatibleDefault(URI.create(url).getPath())), URI.create(url), env.getProperty("agent.model.key", ""), required(env, "agent.model.name"), env.getProperty("agent.model.allow-loopback", Boolean.class, false), w, Json.obj(Json.parse(env.getProperty("agent.model.mapping", "{}"))));
            r.register(new ModelRouteRegistry.Route("default", factory.create(c), w, o, 100, Set.of("text")));
        }
        return r;
    }

    @Bean
    public com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes persistentModels(ManagedAgentService service, com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory, ModelRouteRegistry routes, Environment env) throws Exception {
        var p = service.persistentModels(factory, routes, k -> k.equals("agent.model.config-key") ? env.getProperty(k, env.getProperty("spring.datasource.password", "")) : env.getProperty(k));
        p.restore();
        return p;
    }

    @Bean
    public com.exchange.dmr.cn.agent.knowledge.embedding.PersistentEmbeddingSettings persistentEmbeddings(ManagedAgentService service, Environment env, com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes models) throws Exception {
        var e = service.embeddingSettings(env.getProperty("agent.model.config-key", env.getProperty("spring.datasource.password", "")), () -> com.exchange.dmr.cn.agent.knowledge.embedding.EmbeddingConfiguration.select(env::getProperty), models.network());
        e.restore();
        return e;
    }

    @Bean(destroyMethod = "close")
    public com.exchange.dmr.cn.agent.host.owner.OwnerAgentOperations ownerAgentOperations(ManagedAgentService service, ModelRouteRegistry routes, com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes models, com.exchange.dmr.cn.agent.knowledge.embedding.PersistentEmbeddingSettings embedding, com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory, Environment env, ObjectProvider<org.springframework.data.redis.core.StringRedisTemplate> redisTemplates, ObjectProvider<org.springframework.amqp.core.AmqpAdmin> admins, ObjectProvider<org.springframework.amqp.rabbit.core.RabbitTemplate> rabbitTemplates) throws Exception {
        var ops = new com.exchange.dmr.cn.agent.host.owner.OwnerAgentOperations(service, routes, models, embedding, factory);
        var redis = redisTemplates.getIfAvailable();
        if (redis != null && !env.getProperty("spring.data.redis.host", "").isBlank())
            ops.projection().redis(new com.exchange.dmr.cn.agent.runtime.chat.ChatEventCache.Redis() {
                public String get(String key) {
                    return redis.opsForValue().get(key);
                }

                public void set(String key, String value) {
                    redis.opsForValue().set(key, value, java.time.Duration.ofSeconds(60));
                }
            });
        if (env.getProperty("agent.command", "").isBlank()) {
            ops.startChats();
            if (env.getProperty("agent.ui.rabbit-wake", Boolean.class, true) && !env.getProperty("spring.rabbitmq.host", "").isBlank()) {
                var admin = admins.getIfAvailable();
                var rabbit = rabbitTemplates.getIfAvailable();
                if (admin != null && rabbit != null)
                    ops.dispatchBroker(new SpringDispatchBroker(admin, rabbit, service.scope()));
            }
            if (env.getProperty("agent.ui.es-metadata", Boolean.class, true)) {
                String es = env.getProperty("spring.elasticsearch.uris", "");
                if (!es.isBlank()) {
                    String user = env.getProperty("spring.elasticsearch.username", "");
                    String auth = user.isEmpty() ? "" : "Basic " + Base64.getEncoder().encodeToString((user + ":" + env.getProperty("spring.elasticsearch.password", "")).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    var sink = com.exchange.dmr.cn.agent.tool.elasticsearch.ElasticsearchTools.managed(es.split(",")[0].trim(), "ai-ui-v20-" + service.scope(), auth);
                    ops.projection().durableMetadata((event, json) -> sink.projectVersion(event.task(), event.version(), json));
                }
            }
        }
        return ops;
    }

    @Bean(destroyMethod = "close")
    public com.exchange.dmr.cn.agent.knowledge.embedding.AutoKnowledgeIndexer agentIndexer(ManagedAgentService service, Environment env, com.exchange.dmr.cn.agent.knowledge.embedding.PersistentEmbeddingSettings embedding) {
        return service.indexer(env.getProperty("agent.command", "").isBlank());
    }

    @Bean(destroyMethod = "close")
    public com.exchange.dmr.cn.agent.runtime.event.EventDispatcher agentEvents(ManagedAgentService agent, ModelRouteRegistry routes, Environment env) {
        return new com.exchange.dmr.cn.agent.runtime.event.EventDispatcher(agent, routes, env.getProperty("agent.events.enabled", Boolean.class, true) && env.getProperty("agent.command", "").isBlank());
    }

    @Bean
    public ApplicationRunner managedAgentCommand(ManagedAgentService agent, Environment env, ModelRouteRegistry routes, com.exchange.dmr.cn.agent.model.protocol.ModelFactory factory, com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes persistedModels) {
        return args -> {
            String cmd = env.getProperty("agent.command", "");
            if (cmd.isBlank()) return;
            switch (cmd) {
                case "models" -> System.out.println(persistedModels.catalog());
                case "register-model" -> {
                    persistedModels.register(Json.obj(Json.parse(required(env, "agent.model.manifest"))));
                    System.out.println(persistedModels.catalog());
                }
                case "remove-model" -> {
                    persistedModels.remove(required(env, "agent.model.route"));
                    System.out.println(persistedModels.catalog());
                }
                case "usage" ->
                        System.out.println(agent.usage(env.getProperty("agent.offset", Integer.class, 0), env.getProperty("agent.limit", Integer.class, 20)));
                case "reconcile-usage" -> {
                    agent.reconcileUsage(required(env, "agent.request.id"), env.getRequiredProperty("agent.actual.tokens", Long.class), required(env, "agent.evidence"));
                    System.out.println("RECONCILED");
                }
                case "language" -> {
                    var l = agent.language().get();
                    System.out.println(Json.write(Json.map("locale", l.locale(), "revision", l.revision())));
                }
                case "set-language" -> {
                    var l = agent.language().set(required(env, "agent.language"));
                    System.out.println(Json.write(Json.map("locale", l.locale(), "revision", l.revision())));
                }
                case "verify-learning" -> {
                    agent.learning().verify(required(env, "agent.learning.id"), required(env, "agent.learning.evidence"), required(env, "agent.learning.category"));
                    System.out.println("VERIFIED");
                }
                case "signal" ->
                        System.out.println(agent.signal(required(env, "agent.event.id"), required(env, "agent.task"), required(env, "agent.event.payload")));
                case "dispatch-event" -> System.out.println(agent.dispatchEvent(routes::byIdentity));
                case "raw-catalog" -> System.out.println(agent.catalog(env.getProperty("agent.query", "")));
                case "raw-tool" ->
                        System.out.println(agent.call(required(env, "agent.tool"), Json.obj(Json.parse(env.getProperty("agent.arguments", "{}")))));
                case "localized-tool", "tool" ->
                        System.out.println(agent.presentTool(required(env, "agent.tool"), Json.obj(Json.parse(env.getProperty("agent.arguments", "{}"))), null, new AgentRuntime.Limits(8192, 1024, 1, 10000, 60)));
                case "protocols" ->
                        System.out.println(Json.write(Json.map("model", factory.protocols(), "connector", agent.connectors().supportedProtocols())));
                case "approve-protocol" -> {
                    System.out.println(agent.connectors().registerProtocol(Json.obj(Json.parse(required(env, "agent.endpoint.contract")))));
                }
                case "approve-all-openapi" -> {
                    agent.connectors().approveAllOpenApi(required(env, "agent.openapi.document"), required(env, "agent.endpoint.url"), required(env, "agent.endpoint.id"), env.getProperty("agent.endpoint.token-env", ""));
                    System.out.println("OpenAPI registered");
                }
                case "approve-http" -> {
                    agent.connectors().approveHttp(Json.obj(Json.parse(required(env, "agent.endpoint.contract"))));
                    System.out.println("HTTP contract approved");
                }
                case "approve-openapi" -> {
                    agent.connectors().approveOpenApi(required(env, "agent.openapi.document"), required(env, "agent.endpoint.url"), required(env, "agent.endpoint.id"), Set.copyOf(Arrays.asList(required(env, "agent.openapi.operations").split(","))), env.getProperty("agent.endpoint.token-env", ""));
                    System.out.println("OpenAPI operations approved");
                }
                case "approve-endpoint" -> {
                    agent.connectors().approveEndpoint(required(env, "agent.endpoint.id"), required(env, "agent.endpoint.url"), required(env, "agent.endpoint.description"), Json.obj(Json.parse(env.getProperty("agent.endpoint.query", "{}"))), env.getProperty("agent.endpoint.token-env", ""));
                    System.out.println("Endpoint approved");
                }
                case "approve-mcp" -> {
                    agent.connectors().approveMcp(required(env, "agent.endpoint.id"), required(env, "agent.endpoint.url"), env.getProperty("agent.endpoint.token-env", ""), env.getProperty("agent.endpoint.protocol", "2025-11-25"), new HashSet<>(Arrays.asList(required(env, "agent.endpoint.tools").split(","))));
                    System.out.println("MCP approved");
                }
                case "approve-stdio" -> {
                    var command = ((List<?>) Json.parse(required(env, "agent.endpoint.command"))).stream().map(x -> (String) x).toList();
                    agent.connectors().approveStdio(required(env, "agent.endpoint.id"), command, required(env, "agent.endpoint.cwd"), Json.obj(Json.parse(env.getProperty("agent.endpoint.env-refs", "{}"))), env.getProperty("agent.endpoint.protocol", "2025-11-25"), new HashSet<>(Arrays.asList(required(env, "agent.endpoint.tools").split(","))));
                    System.out.println("MCP stdio approved");
                }
                case "revoke" -> {
                    agent.connectors().revoke(required(env, "agent.endpoint.id"));
                    System.out.println("Approval revoked");
                }
                case "raw-status" -> System.out.println(agent.status(required(env, "agent.task")));
                case "run", "resume", "extend", "translate", "localized-status", "localized-catalog", "status",
                     "catalog" -> {
                    String routeId = env.getProperty("agent.model.route", "");
                    Model model;
                    int window, maxOutput;
                    if (Set.of("resume", "extend").contains(cmd) && routeId.isBlank() && agent.savedPlan(required(env, "agent.task")) != null) {
                        var saved = agent.savedPlan(required(env, "agent.task"));
                        model = routes.byIdentity(saved.modelIdentity());
                        if (model == null) throw new IllegalArgumentException("Saved model route unavailable");
                        window = saved.limits().contextWindow();
                        maxOutput = saved.limits().maxOutput();
                    } else if (!routeId.isBlank() || !routes.isEmpty()) {
                        var route = routes.choose(routeId, env.getProperty("agent.model.capability", ""), env.getProperty("agent.model.min-window", Integer.class, 0));
                        window = route.contextWindow();
                        maxOutput = route.maxOutput();
                        if (routeId.isBlank() && env.getProperty("agent.model.safe-fallback", Boolean.class, true)) {
                            String capability = env.getProperty("agent.model.capability", "");
                            int minimum = env.getProperty("agent.model.min-window", Integer.class, 0);
                            var eligible = routes.all().stream().filter(x -> x.contextWindow() >= minimum && (capability.isBlank() || x.capabilities().contains(capability))).toList();
                            window = eligible.stream().mapToInt(ModelRouteRegistry.Route::contextWindow).min().orElseThrow();
                            maxOutput = eligible.stream().mapToInt(ModelRouteRegistry.Route::maxOutput).min().orElseThrow();
                            model = routes.scheduled(capability, window, maxOutput, ModelRouteRegistry.Strategy.parse(env.getProperty("agent.model.strategy", "PRIORITY")));
                        } else model = route.pinned();
                    } else {
                        if (Set.of("translate", "localized-tool", "localized-status", "localized-catalog", "tool", "status", "catalog").contains(cmd) && env.getProperty("agent.model.url", "").isBlank()) {
                            String raw = switch (cmd) {
                                case "translate" -> required(env, "agent.text");
                                case "localized-tool", "tool" ->
                                        agent.call(required(env, "agent.tool"), Json.obj(Json.parse(env.getProperty("agent.arguments", "{}"))));
                                case "localized-status", "status" -> agent.status(required(env, "agent.task"));
                                default -> agent.catalog(env.getProperty("agent.query", ""));
                            };
                            System.out.println(agent.presentText(raw, null, new AgentRuntime.Limits(8192, 1024, 1, 10000, 60)));
                            return;
                        }
                        String protocol = env.getProperty("agent.model.protocol", "auto");
                        URI uri = URI.create(required(env, "agent.model.url"));
                        String key = env.getProperty("agent.model.key", ""), name = required(env, "agent.model.name");
                        boolean local = env.getProperty("agent.model.allow-loopback", Boolean.class, false);
                        window = env.getRequiredProperty("agent.model.context-window", Integer.class);
                        model = factory.create(new com.exchange.dmr.cn.agent.model.protocol.ModelConfiguration(protocol, uri, key, name, local, window, Json.obj(Json.parse(env.getProperty("agent.model.mapping", "{}")))));
                        maxOutput = env.getProperty("agent.model.max-output", Integer.class, Math.min(4096, window / 4));
                    }
                    var saved = Set.of("resume", "extend").contains(cmd) ? agent.savedPlan(required(env, "agent.task")) : null;
                    var limits = cmd.equals("resume") && saved != null ? saved.limits() : new AgentRuntime.Limits(window, maxOutput, env.getProperty("agent.max-calls", Integer.class, saved == null ? 24 : saved.limits().maxCalls()), env.getProperty("agent.total-tokens", Long.class, saved == null ? 150000L : saved.limits().totalTokens()), env.getProperty("agent.max-seconds", Integer.class, saved == null ? 900 : saved.limits().maxSeconds()));
                    if (Set.of("translate", "localized-tool", "localized-status", "localized-catalog", "tool", "status", "catalog").contains(cmd)) {
                        String raw = switch (cmd) {
                            case "translate" -> required(env, "agent.text");
                            case "localized-tool", "tool" ->
                                    agent.call(required(env, "agent.tool"), Json.obj(Json.parse(env.getProperty("agent.arguments", "{}"))));
                            case "localized-status", "status" -> agent.status(required(env, "agent.task"));
                            default -> agent.catalog(env.getProperty("agent.query", ""));
                        };
                        System.out.println(agent.presentText(raw, model, limits));
                        return;
                    }
                    String task = required(env, "agent.task");
                    var r = cmd.equals("extend") ? agent.extend(task, model, limits) : agent.run(task, cmd.equals("run") ? required(env, "agent.goal") : null, model, limits);
                    System.out.println(agent.present(r, model, limits));
                }
                default -> throw new IllegalArgumentException("Unknown agent command");
            }
        };
    }

    private static String required(Environment e, String key) {
        String v = e.getProperty(key);
        if (v == null || v.isBlank()) throw new IllegalArgumentException("Missing " + key);
        return v;
    }
}
