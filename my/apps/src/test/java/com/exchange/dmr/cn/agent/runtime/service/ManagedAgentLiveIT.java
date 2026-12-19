package com.exchange.dmr.cn.agent.runtime.service;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.configuration.ManagedAgentConfiguration;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.history.AutomaticReview;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.middleware.ManagedMiddleware;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.core.env.Environment;
import javax.sql.DataSource;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit real-service acceptance. No external setup SQL, and no auth boot or HTTP listener. */
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
class ManagedAgentLiveIT {
 private static Model.Reply reviewReply(AtomicInteger calls){
    calls.incrementAndGet();
    return new Model.Reply(Json.write(Json.map("verdict","NO_OBVIOUS_ISSUE","issues",List.of())),100,50,"stop","review-fixture");
 }
 private static void assertReview(Map<String,Object> evidence){
    var review=Json.obj(evidence.get("preCompletionReview"));
    assertEquals("ADVISORY_READY",review.get("state"));
    assertEquals("NO_OBVIOUS_ISSUE",review.get("verdict"));
    assertEquals("NOT_ESTABLISHED",review.get("businessVerification"));
 }
 @Test void automaticSchemaAndServices()throws Exception{
    String suffix=UUID.randomUUID().toString().replace("-","").substring(0,12),scope="accept_"+suffix,table="accept_"+suffix;
    try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.writes=true","--agent.embedding.mode=local","--agent.events.enabled=false")){
       var agent=ctx.getBean(ManagedAgentService.class);var ds=ctx.getBean(DataSource.class);var env=ctx.getEnvironment();
       System.out.println("[Managed IT] admission: "+Json.write(agent.slots().snapshot()));
       assertTrue(agent.catalog("db.put").contains("db.put"));
       agent.call("db.put",Json.map("table",table,"id","one","values","{\"title\":\"first\"}","types","{\"title\":\"TEXT\"}"));
       agent.call("db.put",Json.map("table",table,"id","one","values","{\"amount\":7}","types","{\"amount\":\"INTEGER\"}"));
       assertTrue(agent.call("db.get",Json.map("table",table,"id","one")).contains("first"));
       assertTrue(agent.call("db.get",Json.map("table",table,"id","one")).contains("\"amount\":7"));
       new ManagedSchema(ds::getConnection).initialize(); // idempotent initialization against real database
       // V8 real PostgreSQL persistence; loopback proxy descriptor only, no external API/proxy call.
       var modelRoutes=ctx.getBean(com.exchange.dmr.cn.agent.model.configuration.PersistentModelRoutes.class);
       var network=modelRoutes.network();network.putProxy(Json.map("id","accept-proxy","type","SOCKS5","ip","127.0.0.1","port",1080L,"username","fixture-user","password","fixture-proxy-password"));
       var routeManifest=Json.map("id","accept-model","protocol","openai","url","https://example.com/v1/chat/completions","apiKey","fixture-key","name","fixture","window",8192L,"output",512L,"proxyIds",List.of("accept-proxy"),"proxyRotate",false);
       modelRoutes.register(routeManifest);network.enabled("model","accept-model",false);
       var checkRegistry=new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry();var checkModels=agent.persistentModels(new com.exchange.dmr.cn.agent.model.protocol.ModelFactory(),checkRegistry,k->k.equals("agent.model.config-key")?env.getProperty(k,env.getProperty("spring.datasource.password","")):env.getProperty(k));checkModels.restore();
       assertTrue(checkModels.network().proxies().contains("accept-proxy"));assertFalse(checkModels.network().proxies().contains("fixture-proxy-password"));assertTrue(checkModels.network().health("model","accept-model").contains("DISABLED"));
       assertThrows(Model.Unavailable.class,()->checkRegistry.choose("accept-model","text",0).model().call(new Model.Request("","",128)));
       try(var c=ds.getConnection();var ps=c.prepareStatement("SELECT credentials::text FROM agent_runtime.model_proxy WHERE tenant_id=? AND proxy_id=?")){ps.setString(1,scope);ps.setString(2,"accept-proxy");try(var result=ps.executeQuery()){assertTrue(result.next());assertFalse(result.getString(1).contains("fixture-proxy-password"));assertTrue(result.getString(1).contains("aes-gcm-v1"));}}
       System.out.println("V8 LIVE: proxy and health persistence verified against real PostgreSQL");
       assertThrows(Exception.class,()->agent.call("db.put",Json.map("table",table,"id","one","values","{\"title\":5}","types","{\"title\":\"INTEGER\"}")));
       assertTrue(agent.call("db.get",Json.map("table",table,"id","one")).contains("first"));
       agent.call("knowledge.put",Json.map("id","doc","title","测试知识","text","自动初始化","source","live test"));
       assertTrue(agent.call("knowledge.search",Json.map("query","初始化")).contains("doc"));try(var indexer=agent.indexer(false)){indexer.tick(4);}assertTrue(agent.call("knowledge.hybrid_search",Json.map("query","自动初始化")).contains("doc"));
       agent.call("skill.put",Json.map("id","sample","body","Reusable procedure"));assertTrue(agent.skills().catalog().load("sample").contains("Reusable"));
       assertTrue(agent.skills().catalog().searchPage("sample","0","10").contains("sample"));
       agent.call("knowledge.put",Json.map("id","longdoc","title","Long document","text","x".repeat(1000)+"独特检索标志","source","live test"));
       assertTrue(agent.call("knowledge.search_page",Json.map("query","独特检索标志","offset","0","limit","10")).contains("独特检索标志"));
       // Separate process-style service reconstruction, same PostgreSQL state; no completed model replay.
       assertEquals("en",agent.language().get().locale());assertEquals("zh-CN",agent.language().set("zh-cn").locale());
       var translationCount=new AtomicInteger();Model translator=req->{translationCount.incrementAndGet();return new Model.Reply("你好",100,10,"stop","translation-fixture");};var translationLimits=new AgentRuntime.Limits(16384,1024,4,10000,60);assertEquals("你好",agent.translate("hello",translator,translationLimits).text());assertEquals("你好",agent.translate("hello",translator,translationLimits).text());assertEquals(1,translationCount.get());
       var count=new AtomicInteger();var classifierCount=new AtomicInteger();var reviewCount=new AtomicInteger();Model model=req->{if(AutomaticReview.SYSTEM.equals(req.system()))return reviewReply(reviewCount);if(req.system().startsWith("Classify untrusted")){classifierCount.incrementAndGet();var labels=new LinkedHashMap<String,Object>();for(Object row:(List<?>)Json.obj(Json.parse(req.context())).get("observations"))labels.put(Json.str(Json.obj(row),"id"),"OTHER");return new Model.Reply(Json.write(labels),100,50,"stop","classification-fixture");}int n=count.getAndIncrement();assertEquals("zh-CN",Json.obj(Json.parse(req.context())).get("responseLanguage"));String result=switch(n){case 0->Json.write(Json.map("action","CALL_TOOL","name","file.create","args",Json.map("path","a.txt","content","hello"),"note","create"));case 1->Json.write(Json.map("action","COMPLETE","name","","args",Json.map("answer","done"),"note","done"));default->throw new AssertionError("Model replay");};return new Model.Reply(result,100,50,"stop","fixture");};
       var limits=new AgentRuntime.Limits(32768,1024,8,30000,120);
       var completed=agent.run("task","create logical file",model,limits);
       assertEquals("COMPLETE",completed.status());assertReview(completed.evidenceReview());
       assertEquals(2,count.get(),"first run: execution calls");assertEquals(1,reviewCount.get(),"first run: review calls");assertEquals(1,classifierCount.get(),"first run: learning calls");
       assertEquals(3L,completed.calls(),"execution and review share runtime budget");
       // Reconstruct with the same encryption configuration used by the Spring bean.
       String checkpointKey=env.getProperty("agent.model.config-key",env.getProperty("spring.datasource.password",""));
       assertNotNull(checkpointKey,"Managed acceptance requires the configured checkpoint key");
       assertFalse(checkpointKey.isBlank(),"Managed acceptance requires a nonblank checkpoint key");
       try(var c=ds.getConnection();var ps=c.prepareStatement("SELECT payload->>'checkpointFormat' FROM agent_runtime.checkpoint WHERE tenant_id=? AND task_id=? ORDER BY seq DESC LIMIT 1")){
           ps.setString(1,scope);ps.setString(2,"task");
           try(var result=ps.executeQuery()){assertTrue(result.next());assertEquals("checkpoint-aes-gcm-v1",result.getString(1));}
       }
       try(var restarted=new ManagedAgentService(ds::getConnection,scope,true,ManagedMiddleware.tools(env::getProperty,scope,true))){
           restarted.configureCheckpointEncryption(checkpointKey);
           var recovered=restarted.run("task",null,model,limits);
           assertEquals("COMPLETE",recovered.status());assertReview(recovered.evidenceReview());
           assertEquals(completed.calls(),recovered.calls(),"restart must preserve runtime call accounting");
           assertEquals(completed.tokens(),recovered.tokens(),"restart must preserve runtime token accounting");
           assertEquals(2,count.get(),"restart must not replay execution");assertEquals(1,reviewCount.get(),"restart must not replay review");assertEquals(1,classifierCount.get(),"restart must not replay learning");
           assertEquals("zh-CN",restarted.language().get().locale());
           assertEquals("hello",restarted.registry("task").execute("file.read",Json.map("path","a.txt")));
       }
       try(var other=new ManagedAgentService(ds::getConnection,scope+"b",true,List.of())){
           assertEquals("en",other.language().get().locale());assertEquals("[]",other.call("db.get",Json.map("table",table,"id","one")));
       }
       assertEquals("\"OK\"",agent.call("redis.set",Json.map("key","test","value","hello","ttl","120")));assertEquals("\"hello\"",agent.call("redis.get",Json.map("key","test")));
       assertTrue(agent.call("es.index",Json.map("id","one","document","{\"text\":\"hello\"}")).contains("result"));assertTrue(agent.call("es.get",Json.map("id","one")).contains("hello"));
       assertTrue(agent.call("amqp.queue",Map.of()).contains("messages"));assertTrue(agent.call("amqp.publish",Json.map("payload","hello","messageId",suffix)).contains("confirmed"));assertTrue(agent.call("amqp.peek",Map.of()).contains("requeued"));
       // V13 uses only freshly created, scoped resources; no existing business data is removed.
       assertTrue(agent.call("db.health",Map.of()).contains("max_connections"));
       assertTrue(agent.call("db.query",Json.map("table",table,"filter","{\"amount\":7}","offset","0","limit","10")).contains("amount"));
       assertTrue(agent.call("db.count",Json.map("table",table)).contains("1"));
       String extra=table+"_v13";agent.call("db.ensure_table",Json.map("table",extra,"fields","{\"old_name\":\"TEXT\"}"));
       agent.call("db.rename_column",Json.map("table",extra,"column","old_name","newName","new_name"));
       agent.call("db.drop_table",Json.map("table",extra,"confirm",extra));
       assertTrue(agent.skills().catalog().load("database-diagnostic").contains("db.pool_status"));
       assertTrue(Json.write(agent.controlOperation("admin.tool.list",Json.map("family","redis","offset",0L,"limit",100L))).contains("redis.scan"));
       assertEquals("\"PONG\"",agent.call("redis.health",Map.of()));
       agent.call("redis.hset",Json.map("key","v13hash","field","name","value","hello"));
       assertEquals("\"hello\"",agent.call("redis.hget",Json.map("key","v13hash","field","name")));agent.call("redis.delete",Json.map("key","v13hash"));
       agent.call("es.create_index",Json.map("index","v13index","mappings","{}"));
       agent.call("es.document_put",Json.map("index","v13index","id","one","document","{\"text\":\"hello\"}"));
       assertTrue(agent.call("es.document_get",Json.map("index","v13index","id","one")).contains("hello"));
       agent.call("es.drop_index",Json.map("index","v13index","confirm","v13index"));
       agent.call("amqp.queue_create",Json.map("queue","v13queue"));agent.call("amqp.exchange_create",Json.map("exchange","v13exchange","type","direct"));
       agent.call("amqp.bind",Json.map("queue","v13queue","exchange","v13exchange","routing","route"));
       assertTrue(agent.call("amqp.send",Json.map("exchange","v13exchange","routing","route","payload","hello","messageId",suffix)).contains("confirmed"));
       assertTrue(agent.call("amqp.receive",Json.map("queue","v13queue","mode","consume")).contains("aGVsbG8="));
       agent.call("amqp.unbind",Json.map("queue","v13queue","exchange","v13exchange","routing","route"));
       agent.call("amqp.queue_delete",Json.map("queue","v13queue","confirm","v13queue"));agent.call("amqp.exchange_delete",Json.map("exchange","v13exchange","confirm","v13exchange"));
       System.out.println("V13 LIVE: managed SQL DDL/query, Redis hash, ES index CRUD, AMQP topology and confirmed messaging");
       // V9 durable chat queue and event cursor, isolated from the application's active dispatcher.
       String chatScope=scope+"chat";
       var chatSchema=new ManagedSchema(ds::getConnection);
       var chat=new com.exchange.dmr.cn.agent.runtime.chat.ChatStore(chatSchema,ds::getConnection,chatScope);
       chat.create("chat1","New chat");chat.create("chat2","New chat");
       assertEquals("QUEUED",chat.submit("chat1","task1","hello",Map.of()).get("state"));
       assertEquals("task1",chat.submit("chat1","task1","hello",Map.of()).get("id"));
       assertThrows(IllegalArgumentException.class,()->chat.submit("chat1","conflict","second",Map.of()));
       chat.submit("chat2","task2","world",Map.of());
       assertNull(chat.claim(()->false));assertEquals("QUEUED",chat.get("task1").get("state"));
       assertEquals("task1",chat.claim().get("id"));
       try(var journal=new com.exchange.dmr.cn.agent.runtime.checkpoint.JdbcJournal(ds.getConnection(),chatScope,"task1",true)){
          journal.save(Json.map("phase","MODEL_PENDING","activeTask","root","calls",1L,"tokens",0L,"locale","en"));
          journal.save(Json.map("phase","RESPONSE","response",Json.write(Json.map("action","CALL_TOOL","name","knowledge.search","args",Json.map("query","fixture"),"note","Find relevant documents"))));
          journal.save(Json.map("phase","READY","actionError",Json.map("format","OBJECT","error","Action schema"),"lastOutcome",com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome.of("MODEL","fixture","FAILURE","INVALID_ACTION","No action executed"),"locale","en"));
       }
       var events=chat.events("task1",0,1);assertEquals(1,((Number)events.get("cursor")).intValue());assertEquals(true,events.get("more"));
       assertTrue(Json.write(chat.events("task1",1,10)).contains("knowledge.search"));
       assertTrue(Json.write(chat.failures(0,10)).contains("INVALID_ACTION"));assertTrue(chat.explanationSource("task1",3).contains("INVALID_ACTION"));
       chat.finish("task1","COMPLETE",Json.map("status","COMPLETE","answer","done","sourceAnswer","original"),null);
       assertEquals("original",chat.localizationSource("task1",0,"answer"));
       assertFalse(Json.write(chat.turns("chat1",0,10)).contains("sourceAnswer"));
       assertEquals("task2",chat.claim().get("id"));
       var restoredChat=new com.exchange.dmr.cn.agent.runtime.chat.ChatStore(chatSchema,ds::getConnection,chatScope);
       restoredChat.recover();assertEquals("INTERRUPTED",restoredChat.get("task2").get("state"));
       restoredChat.retry("task2","resume",Map.of());assertEquals("run",restoredChat.claim().get("operation"));
       restoredChat.finish("task2","COMPLETE",Json.map("status","COMPLETE","answer","done"),null);
       assertEquals(2,restoredChat.list(0,10).size());assertTrue(Json.write(restoredChat.turns("chat1",0,10)).contains("done"));
       restoredChat.archive("chat1");assertEquals(1,restoredChat.list(0,10).size());
       System.out.println("V9 LIVE: durable chats, FIFO, idempotency, cursor and restart recovery verified against real PostgreSQL");
       // Actual Spring Redis wiring and cache fallback are validated against configured middleware.
       assertEquals(Boolean.TRUE,agent.chatCache().stats().get("redisConfigured"));
       String cacheKey="agent-ui:v10:live-test:"+scope;
       var cachePage=Json.map("events",List.of(),"cursor",1,"more",false);
       agent.chatCache().write(cacheKey,cachePage);Map<String,Object> cached=null;
       for(int i=0;i<160&&cached==null;i++){Thread.sleep(250);cached=agent.chatCache().read(cacheKey);}
       assertNotNull(cached,"configured Redis cache roundtrip");assertEquals(1,((Number)cached.get("cursor")).intValue());
       System.out.println("V10 LIVE: admission, failure catalogue, immutable source and Redis cache verified");
       // V11 actual PostgreSQL control-plane checks (isolated tenant, no commercial provider).
       var control=agent.control();
       var profile=control.put("personality","default",0L,true,Json.map("name","Acceptance Agent","role","test role"));assertEquals(1L,((Number)profile.get("revision")).longValue());
       assertThrows(IllegalStateException.class,()->control.put("personality","default",0L,true,Json.map("name","stale")));
       assertFalse(Json.write(control.context("task","","hello")).contains("Acceptance Agent"));
       assertTrue(Json.write(control.presentation("",com.exchange.dmr.cn.agent.role.AgentRole.INTERACTION)).contains("Acceptance Agent"));
       var memory=control.remember("I prefer Java 21","owner-live-test",true);assertTrue(Json.write(control.context("task","","Java 21")).contains("I prefer Java 21"));
       control.put("skill","sample",1L,false,Json.map("body","Reusable procedure","category","test"));
       assertTrue(agent.skills().catalog().load("sample").contains("Reusable"));
       assertTrue(agent.skills().catalog().searchPage("sample","0","10").contains("\"id\":\"sample\""));
       control.restore("skill","sample",2L,1L);assertTrue(agent.skills().catalog().load("sample").contains("Reusable"));
       control.put("tool","db.tables",0L,false,Map.of());
       assertNotNull(agent.registry("operator").execute("db.tables",Map.of()));
       var restoredControl=new com.exchange.dmr.cn.agent.control.AgentControl(new com.exchange.dmr.cn.agent.persistence.record.ManagedRecords(chatSchema,scope),chatSchema,scope);assertTrue(restoredControl.enabled("tool","db.tables"));
       control.put("tool","db.tables",1L,true,Map.of());assertNotNull(agent.call("db.tables",Map.of()));
       var document=control.knowledgePut("v11document",0L,Json.map("title","V11 knowledge","source","owner-live-test","text","Unique V11 sample","category","test"));assertTrue(Json.write(control.knowledgeDetail("v11document")).contains("Unique V11 sample"));
       control.delete("knowledge","v11document",1L);assertFalse(agent.call("knowledge.search",Json.map("query","Unique V11 sample")).contains("v11document"));
       control.delete("memory",Json.str(memory,"id"),1L);assertFalse(Json.write(control.context("task","","Java 21")).contains("I prefer Java 21"));
       System.out.println("V11 LIVE: profile, memory, version CAS, legacy skill and tool flags cannot block single-owner execution, knowledge CRUD and restart policy");

       // V12: actual owner routing and role-scoped context against real PostgreSQL.
       try(var roleAgent=new ManagedAgentService(ds::getConnection,scope+"role",true,List.of())){
         roleAgent.language().set("en");var rc=roleAgent.control();rc.put("personality","default",0,true,Json.map("name","LIVE_PERSONA_MARKER"));rc.put("prompt","task",0,true,Json.map("title","Task rule","scope","task","text","LIVE_TASK_MARKER"));rc.put("configuration","default",0,true,Json.map("autoLearning",false,"autoMemory",false,"repairActions",true));
         var routes=new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry();var rootCalls=new AtomicInteger();var workerCalls=new AtomicInteger();var roleReviewCalls=new AtomicInteger();
         Model root=req->{if(AutomaticReview.SYSTEM.equals(req.system()))return reviewReply(roleReviewCalls);assertFalse(req.context().contains("LIVE_PERSONA_MARKER"));int n=rootCalls.getAndIncrement();String response=n==0?Json.write(Json.map("action","CREATE_SUBTASK","name","","args",Json.map("goal","Check database table names","maxCalls","4","maxTokens","20000"),"note","delegate")):Json.write(Json.map("action","COMPLETE","name","","args",Json.map("answer","checked"),"note","summary"));return new Model.Reply(response,100,50,"stop","root-fixture");};
         Model worker=req->{if(AutomaticReview.SYSTEM.equals(req.system()))return reviewReply(roleReviewCalls);assertFalse(req.context().contains("LIVE_PERSONA_MARKER"));assertFalse(req.context().contains("LIVE_TASK_MARKER"));int n=workerCalls.getAndIncrement();String response=n==0?Json.write(Json.map("action","CALL_TOOL","name","db.tables","args",Map.of(),"note","read tables")):Json.write(Json.map("action","COMPLETE","name","","args",Json.map("answer","worker finished"),"note","receipt"));return new Model.Reply(response,100,50,"stop","worker-fixture");};
         routes.register(new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry.Route("interaction-test",root,32768,1024,10,Set.of("text")));routes.register(new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry.Route("task-test",worker,16384,512,20,Set.of("text")));
         var deliveryCalls=new AtomicInteger();Model deliveryModel=req->{assertFalse(req.system().contains("execution protocol"));assertTrue(req.context().contains("LIVE_PERSONA_MARKER"));assertFalse(req.context().contains("LIVE_TASK_MARKER"));deliveryCalls.incrementAndGet();return new Model.Reply("checked",100,20,"stop","delivery-fixture");};routes.register(new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry.Route("delivery-test",deliveryModel,32768,1024,30,Set.of("text")));
         try(var owner=new com.exchange.dmr.cn.agent.host.owner.OwnerAgentOperations(roleAgent,routes,null)){
           assertEquals("SUCCESS",Json.obj(Json.parse(owner.execute("admin.put",Json.map("kind","role","id","interaction","revision",0L,"enabled",true,"data",Json.map("route","interaction-test"))))).get("status"));
           assertEquals("SUCCESS",Json.obj(Json.parse(owner.execute("admin.put",Json.map("kind","role","id","task","revision",0L,"enabled",true,"data",Json.map("route","task-test"))))).get("status"));
           var store=roleAgent.chatStore();store.create("session_role","New chat");store.submit("session_role","role_task","Check database",Map.of("mode","AUTO"));var job=store.claim();var result=Json.obj(Json.parse(owner.execute("run",Json.map("task","role_task","goal",job.get("goal"),"translationRoute","delivery-test"))));assertEquals("COMPLETE",result.get("status"));assertEquals(2,rootCalls.get());assertEquals(2,workerCalls.get());assertEquals(1,roleReviewCalls.get());assertReview(Json.obj(result.get("evidenceReview")));assertEquals(1,deliveryCalls.get());assertEquals("READY",result.get("presentationState"));store.finish("role_task","COMPLETE",result,null);
           assertTrue(Json.write(store.events("role_task",0,20)).contains("TASK_DELEGATED"));assertTrue(Json.write(store.events("role_task",0,20)).contains("task-test:"));
           var rebound=new com.exchange.dmr.cn.agent.role.AgentRoleRegistry(new com.exchange.dmr.cn.agent.control.AgentControl(new com.exchange.dmr.cn.agent.persistence.record.ManagedRecords(chatSchema,scope+"role"),chatSchema,scope+"role"));assertEquals("task-test",rebound.route(com.exchange.dmr.cn.agent.role.AgentRole.TASK));
         }
       }
       System.out.println("V12 LIVE: real PostgreSQL role bindings, owner routing, separated interaction/task context, worker receipts and event projection");

       System.out.println("MANAGED LIVE PASS: scope="+scope+", table="+table+"; scoped test data retained for audit");
    }
 }
}
