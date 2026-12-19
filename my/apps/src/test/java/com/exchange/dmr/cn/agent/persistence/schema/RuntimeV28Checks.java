package com.exchange.dmr.cn.agent.persistence.schema;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.action.ExecutionOutcome;
import com.exchange.dmr.cn.agent.runtime.checkpoint.Journal;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.runtime.repair.*;
import com.exchange.dmr.cn.agent.runtime.workflow.*;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.tool.database.ManagedDatabaseTools;
import com.exchange.dmr.cn.agent.tool.redis.RedisTools;
import com.exchange.dmr.cn.agent.tool.elasticsearch.ElasticsearchTools;
import com.exchange.dmr.cn.agent.tool.rabbitmq.AmqpTools;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.nio.file.*;
import java.io.IOException;

/** Regression of reported production trace; real Java runtime plus deterministic JDBC/wire fixtures, not live middleware. */
public final class RuntimeV28Checks {
 private static int passed;
 static void check(boolean yes,String label){if(!yes)throw new AssertionError(label);passed++;System.out.println("PASS V28 "+label);}
 interface Work{void run()throws Exception;}
 static Map<String,Object> rejected(Work w)throws Exception{try{w.run();}catch(ToolInputException e){return e.detail();}throw new AssertionError("Expected preflight rejection");}
 static CapabilityRegistry registry(Collection<Tool> tools){var r=new CapabilityRegistry();tools.forEach(r::register);return r;}
 static String action(String kind,String tool,Map<String,Object> a){return Json.write(Json.map("action",kind,"name",tool,"args",a,"note",""));}
 static Model.Reply reply(String kind,String tool,Map<String,Object> a){return new Model.Reply(action(kind,tool,a),100,100,"stop","v28-fixture");}
 static Model.Reply done(){return reply("COMPLETE","",Map.of("answer","done"));}
 static SkillCatalog skills()throws Exception{return new SkillCatalog((SkillCatalog.Source)Map::of);}
 static AgentRuntime.Limits limits(){return new AgentRuntime.Limits(65536,1024,24,300000,60);}
 static AiDataGuard guard(){return new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of("customer_pin")));}
 static RuntimeObserver observer(AiDataGuard g){return new RuntimeObserver(){public boolean progressMemory(){return true;}public AiDataGuard.Policy dataPolicy()throws Exception{return g.policy();}};}
 static Map<String,Object> node(String id,String tool,Map<String,Object> args){return Json.map("id",id,"tool",tool,"args",args,"after",List.of());}
 static void database()throws Exception{
  var f=new ManagedSchemaChecks.Fixture();var opens=new AtomicInteger();var db=registry(new ManagedDatabaseTools(new ManagedSchema(()->{opens.incrementAndGet();return f.open();}),"fixture").tools(true));
  String table="e2e_acceptance_tbl_20250612_a1";
  Map<String,Object> invalid=Json.map("table",table,"fields","{\"name\":\"VARCHAR\"}");
  var e=rejected(()->db.prepare("db.ensure_table",invalid));check("fields".equals(e.get("parameter"))&&Json.write(e).contains("TEXT")&&"NONE".equals(e.get("sideEffect"))&&opens.get()==0,"unsupported DDL field type rejected before database connection");
  e=rejected(()->db.prepare("db.ensure_table",Map.of("table",table,"fields","not-json")));check("fields".equals(e.get("parameter"))&&opens.get()==0,"malformed field JSON rejected before connection");
  e=rejected(()->db.prepare("db.ensure_table",Map.of("table",table,"fields","{\"tenant_id\":\"TEXT\"}")));check("fields".equals(e.get("parameter"))&&opens.get()==0,"reserved field rejected before connection");
  e=rejected(()->db.prepare("db.ensure_table",Map.of("table","public.auth","fields","{\"x\":\"TEXT\"}")));check("table".equals(e.get("parameter"))&&opens.get()==0,"invalid table identifier rejected before connection");
  e=rejected(()->db.prepare("db.put",Json.map("table",table,"id","a","values","{\"n\":\"bad\"}","types","{\"n\":\"INTEGER\"}")));check("values".equals(e.get("parameter"))&&opens.get()==0,"invalid row value rejected before database transaction");
  e=rejected(()->db.prepare("db.put",Json.map("table",table,"id","a","values","{\"d\":\"2020-01-01\"}","types","{\"d\":\"TIME\"}")));check("values".equals(e.get("parameter"))&&opens.get()==0,"invalid ISO time rejected before database transaction");
  e=rejected(()->db.prepare("db.drop_table",Map.of("table",table,"confirm","other")));check("confirm".equals(e.get("parameter"))&&opens.get()==0,"destructive confirmation mismatch rejected before SQL");
  e=rejected(()->db.prepare("db.alter_column",Map.of("table",table,"column","row_id","type","TEXT","confirm","row_id")));check("column".equals(e.get("parameter"))&&opens.get()==0,"identity field rejected before SQL");
  e=rejected(()->db.prepare("db.tables",Map.of("schema","public")));check("UNKNOWN_PARAMETER".equals(e.get("code"))&&Json.write(e).contains("additionalProperties")&&opens.get()==0,"exact zero-argument tool returns schema with safe error");
  db.prepare("db.all_tables",Map.of("schema","public"));check(opens.get()==0&&Json.write(db.argumentSchema("db.all_tables")).contains("default"),"metadata pagination defaults accepted without I/O");
  db.prepare("db.query",Map.of("table",table));check(opens.get()==0,"query filter and pagination defaults accepted without I/O");
  var schema=Json.obj(db.argumentSchema("db.ensure_table").get("schema"));check("object".equals(Json.obj(Json.obj(schema.get("properties")).get("fields")).get("type")),"DDL fields published as object contract");
  var g=guard();var calls=new AtomicInteger();Model model=req->{int n=calls.getAndIncrement();if(n==0)return reply("CALL_TOOL","db.ensure_table",invalid);if(n==1){if(!req.context().contains("TOOL_REJECTED_BEFORE_EXECUTION")||!req.context().contains("fields")||!req.context().contains("TEXT")||opens.get()!=0)throw new AssertionError("No actionable preflight context");return reply("CALL_TOOL","db.ensure_table",Map.of("table",table,"fields","{\"name\":\"TEXT\",\"amount\":\"INTEGER\"}"));}if(n==2)return reply("CALL_TOOL","db.describe",Map.of("table",table));if(n==3){if(!req.context().contains("bigint"))throw new AssertionError("No actual schema evidence");return done();}throw new AssertionError("Unexpected model request");};
  var dir=Files.createTempDirectory("v28-ddl-");var result=new AgentRuntime(model,db,skills(),limits(),()->false,observer(g)).run(dir,"Create a disposable table and verify columns");
  check("COMPLETE".equals(result.status())&&calls.get()==4&&f.count("CREATE TABLE")==1&&f.tables.get("data_"+table).get("amount").equals("bigint"),"actual runtime corrects rejected DDL and executes one successful fixture CREATE then readback");
  try(var j=new Journal(dir)){int rejects=0,pending=0;for(int i=1;i<j.nextId();i++){var rec=j.record(i);if("READY".equals(rec.get("phase"))&&rec.get("lastOutcome") instanceof Map<?,?> o&&"TOOL_REJECTED_BEFORE_EXECUTION".equals(o.get("code")))rejects++;if("TOOL_PENDING".equals(rec.get("phase"))&&rec.get("publicAction") instanceof Map<?,?> a&&"db.ensure_table".equals(a.get("name")))pending++;}check(rejects>=1&&pending==1,"durable evidence: invalid write had no pending intent; corrected write had one");}
  var plan=WriteReadback.plan("db.ensure_table",Map.of("table",table,"fields","{\"name\":\"TEXT\",\"amount\":\"INTEGER\"}")).orElseThrow();check(WriteReadback.status(plan,Json.write(f.tables.get("data_"+table))).equals("CURRENT_VALUE_MATCHES_REPLACEMENT"),"DDL current-state readback verifies required columns and types");
  check(!WriteReadback.status(plan,"{}").equals("CURRENT_VALUE_MATCHES_REPLACEMENT"),"empty metadata is not proof of DDL creation");
  check(!WriteReadback.status(plan,"{\"tenant_id\":\"text\",\"row_id\":\"text\",\"name\":\"text\",\"amount\":\"text\"}").equals("CURRENT_VALUE_MATCHES_REPLACEMENT"),"wrong type is not a matching DDL postcondition");
  var drop=WriteReadback.plan("db.drop_column",Map.of("table",table,"column","name","confirm","name")).orElseThrow();check(!WriteReadback.status(drop,"{}").equals("CURRENT_VALUE_MATCHES_REPLACEMENT")&&WriteReadback.status(drop,"{\"tenant_id\":\"text\",\"row_id\":\"text\"}").equals("CURRENT_VALUE_MATCHES_REPLACEMENT"),"column absence only projected for visible managed identity schema");
 }
 static void middleware()throws Exception{
  var r=registry(new RedisTools("127.0.0.1",1,"","",0,"fixture:",false).tools(true));
  check("ttl".equals(rejected(()->r.prepare("redis.set",Map.of("key","demo","ttl","0","value","x"))).get("parameter")),"Redis invalid TTL rejected without socket");
  check("key".equals(rejected(()->r.prepare("redis.set_value",Map.of("key","","ttl","0","value","x"))).get("parameter")),"Redis empty key rejected before socket");
  check("score".equals(rejected(()->r.prepare("redis.zadd",Map.of("key","demo","score","NaN","value","x"))).get("parameter")),"Redis invalid score rejected before socket");
  check("cursor".equals(rejected(()->r.prepare("redis.hscan",Map.of("key","demo","cursor","bad"))).get("parameter")),"Redis invalid cursor rejected before socket");
  r.prepare("redis.set",Map.of("key","demo","value","x","ttl",30L));check(Json.write(r.argumentSchema("redis.set")).contains("integer"),"Redis integer contract accepts typed value and legacy string wire");
  var es=registry(ElasticsearchTools.managed("http://127.0.0.1:1","fixture","").tools(true));
  check("document".equals(rejected(()->es.prepare("es.document_put",Map.of("index","demo","id","a","document","[]"))).get("parameter")),"ES invalid document rejected without HTTP");
  check("index".equals(rejected(()->es.prepare("es.drop_index",Map.of("index","*","confirm","*"))).get("parameter")),"ES wildcard rejected before HTTP");
  check("body".equals(rejected(()->es.prepare("es.query",Map.of("index","demo","body","{\"size\":101}"))).get("parameter")),"ES result size validated before HTTP");
  es.prepare("es.document_put",Map.of("index","demo","id","a","document",Map.of("x",1L)));check(Json.write(es.argumentSchema("es.document_put")).contains("object"),"ES JSON object contract accepts typed payload without HTTP");
  var mq=registry(new AmqpTools("127.0.0.1",1,"","","/","fixture","","fixture",false,true).tools(true));
  check("queue".equals(rejected(()->mq.prepare("amqp.queue_create",Map.of("queue","*"))).get("parameter")),"AMQP invalid queue rejected before connection or declaration");
  check("type".equals(rejected(()->mq.prepare("amqp.exchange_create",Map.of("exchange","demo","type","unknown"))).get("parameter")),"AMQP invalid exchange type rejected before connection");
  check("mode".equals(rejected(()->mq.prepare("amqp.receive",Map.of("queue","demo","mode","bad"))).get("parameter")),"AMQP invalid receive mode rejected before connection");
  check("routing".equals(rejected(()->mq.prepare("amqp.send",Map.of("exchange","demo","routing","中".repeat(100),"payload","x","messageId","id"))).get("parameter")),"AMQP short-string byte bounds validated before connection");
 }
 static void workflows()throws Exception{
  var r=new CapabilityRegistry();var called=new AtomicInteger();var wrote=new AtomicInteger();var g=guard();
  r.register(Tools.of("db.health","metadata",Map.of(),Tool.Effect.READ_ONLY,a->{called.incrementAndGet();return "[{\"recovery\":false,\"database\":\"opaque-fixture-private-value\"}]";}));
  r.register(Tools.of("redis.health","ping",Map.of(),Tool.Effect.READ_ONLY,a->"\"PONG\""));
  r.register(Tools.of("es.health","health",Map.of(),Tool.Effect.READ_ONLY,a->"{\"status\":\"green\"}"));
  r.register(Tools.of("amqp.health","health",Map.of(),Tool.Effect.READ_ONLY,a->"{\"connected\":true,\"channelOpen\":true}"));
  r.register(Tools.checked(Tools.of("db.write","write",Map.of("value","value"),Tool.Effect.WRITE,a->{wrote.incrementAndGet();return "ok";}),a->{if(a.get("value").equals("bad"))throw ToolInputException.invalid("value","Expected a valid fixture value");}));
  String bad=Json.write(List.of(node("pg","db.health",Map.of()),node("cache","redis.health",Map.of("extra","do-not-echo-raw-input"))));
  var e=rejected(()->ReadWorkflow.run(bad,r,System.currentTimeMillis()+10000,()->false,()->null));check("cache".equals(e.get("node"))&&"UNKNOWN_PARAMETER".equals(e.get("code"))&&called.get()==0&&!Json.write(e).contains("do-not-echo-raw-input"),"workflow preflight pinpoints invalid node before any tool runs and excludes raw input");
  check("after".equals(rejected(()->ReadWorkflow.parse(Json.write(List.of(Json.map("id","a","tool","db.health","args",Map.of(),"after",List.of("absent")))))).get("parameter")),"workflow dependency error carries actionable field");
  String good=Json.write(List.of(Json.map("id","pg","tool","db.health","args",Map.of()),node("cache","redis.health",Map.of()),node("es","es.health",Map.of()),node("mq","amqp.health",Map.of())));String raw=ReadWorkflow.run(good,r,System.currentTimeMillis()+10000,()->false,()->null);String safe=ReadWorkflow.safeView(good,raw,g.policy());check(safe.contains("PONG")&&safe.contains("green")&&safe.contains("channelOpen")&&safe.contains("recovery")&&!safe.contains("opaque-fixture-private-value"),"parallel health projections expose typed safe facts, not opaque raw payloads");
  String mixed=Json.write(List.of(node("a","db.write",Map.of("value","ok")),node("b","db.write",Map.of("value","bad"))));e=rejected(()->TaskWorkflow.run(mixed,r,g.policy(),()->false,CapabilityRegistry.Invocation::execute,rows->{}));check("b".equals(e.get("node"))&&wrote.get()==0,"mixed workflow validates every literal node before any write");
  var mCalls=new AtomicInteger();Model m=req->{int n=mCalls.getAndIncrement();if(n==0)return reply("RUN_READ_WORKFLOW","",Map.of("plan",bad));if(n==1){if(!req.context().contains("cache")||!req.context().contains("UNKNOWN_PARAMETER")||req.context().contains("do-not-echo-raw-input"))throw new AssertionError("missing safe node diagnostic");return reply("RUN_READ_WORKFLOW","",Map.of("plan",good));}if(n==2){if(!req.context().contains("PONG")||!req.context().contains("green")||req.context().contains("opaque-fixture-private-value"))throw new AssertionError("bad health projection");return done();}throw new AssertionError("unexpected request");};
  var result=new AgentRuntime(m,r,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v28-flow-"),"Inspect health workflow");check("COMPLETE".equals(result.status())&&mCalls.get()==3,"actual runtime receives node-specific failure and corrects read workflow without schema rediscovery");
 }
 static void failureBoundary()throws Exception{
  var cause=new CompletionException(new ExecutionException(new RepairPolicy.NoEffect("SAFE_REJECTION")));check(ExecutionOutcome.unwrap(cause) instanceof RepairPolicy.NoEffect&&"SAFE_REJECTION".equals(ExecutionOutcome.failure(cause).get("code")),"nested standard exception wrappers preserve certified no-effect cause");
  var g=guard();var r=new CapabilityRegistry();var writes=new AtomicInteger();var reads=new AtomicInteger();var mCalls=new AtomicInteger();
  r.register(Tools.of("db.ensure_table","write",Map.of("table","table","fields","fields"),Tool.Effect.WRITE,a->{writes.incrementAndGet();throw new IllegalArgumentException("after write private message");}));
  r.register(Tools.of("db.describe","read",Map.of("table","table"),Tool.Effect.READ_ONLY,a->{reads.incrementAndGet();return "{\"tenant_id\":\"text\",\"row_id\":\"text\",\"name\":\"text\"}";}));
  Model m=req->{mCalls.incrementAndGet();return reply("CALL_TOOL","db.ensure_table",Map.of("table","demo","fields","{\"name\":\"TEXT\"}"));};
  var runtime=new AgentRuntime(m,r,skills(),limits(),()->false,observer(g));var path=Files.createTempDirectory("v28-unknown-ddl-");var result=runtime.run(path,"Create table");
  check("BLOCKED".equals(result.status())&&writes.get()==1&&reads.get()==1&&mCalls.get()==1&&Json.write(result.evidenceReview()).contains("CURRENT_VALUE_MATCHES_REPLACEMENT"),"generic exception after write remains unknown despite matching DDL readback");
  runtime.run(path,null);check(writes.get()==1,"resuming unknown DDL never replays write");
  check(!Json.write(ExecutionOutcome.failure(new ExecutionException(new IllegalArgumentException("sensitive-payload")))).contains("sensitive-payload"),"generic failure diagnostics never echo raw exception messages");
  var readsOnly=new CapabilityRegistry();var count=new AtomicInteger();readsOnly.register(Tools.of("tool.schema","lookup",Map.of("id","tool"),Tool.Effect.READ_ONLY,a->{throw new IllegalArgumentException("unknown tool");}));
  Model recover=req->{if(count.getAndIncrement()==0)return reply("CALL_TOOL","tool.schema",Map.of("id","absent"));if(!req.context().contains("READ_FAILED"))throw new AssertionError("Missing read failure");return done();};
  check("COMPLETE".equals(new AgentRuntime(recover,readsOnly,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v28-read-"),"Check tool discovery").status()),"static non-middleware read failure no longer stops as unknown write");
 }
 static void isolationAndArchive()throws Exception{
  var g=guard();var r=new CapabilityRegistry();var executed=new AtomicInteger();r.register(Tools.of("db.health","health",Map.of(),Tool.Effect.READ_ONLY,a->{executed.incrementAndGet();return Json.write(List.of(Json.map("recovery",false,"database","opaque-private-archive-"+"x".repeat(5500))));}));
  String plan=Json.write(List.of(node("pg","db.health",Map.of())));var n=new AtomicInteger();Model model=req->{if(n.getAndIncrement()==0)return reply("RUN_READ_WORKFLOW","",Map.of("plan",plan));if(!req.context().contains("queryReturned")||req.context().contains("opaque-private-archive"))throw new AssertionError("Archived projection missing or unsafe");return done();};
  check("COMPLETE".equals(new AgentRuntime(model,r,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v28-archive-"),"Inspect database health").status())&&executed.get()==1,"archived workflow projects safe health facts without exposing raw data or replaying read");
  var calls=new AtomicInteger();Model child=req->{int i=calls.getAndIncrement();if(i==0)return reply("CREATE_SUBTASK","",Map.of("goal","Test a separate fixture module","maxCalls","8","maxTokens","150000"));if(i<=3)return reply("CALL_TOOL","db.health",Map.of("bad","input"));if(i==4){if(!req.context().contains("CHILD_BLOCKED"))throw new AssertionError("Missing child failure evidence");return reply("CALL_TOOL","db.health",Map.of());}if(i==5)return done();throw new AssertionError("unexpected call");};
  var isolated=new RuntimeObserver(){public com.exchange.dmr.cn.agent.role.AgentRole rootRole(){return com.exchange.dmr.cn.agent.role.AgentRole.INTERACTION;}public AiDataGuard.Policy dataPolicy()throws Exception{return g.policy();}};
  var res=new AgentRuntime(child,r,skills(),limits(),()->false,isolated).run(Files.createTempDirectory("v28-child-"),"Test independent modules safely");check("COMPLETE".equals(res.status())&&calls.get()==6&&executed.get()==2,"bounded repeated child preflight failure returns to parent; unrelated read executes");
 }
 public static void main(String[] args)throws Exception{database();middleware();workflows();failureBoundary();isolationAndArchive();System.out.println("V28 PASS "+passed);}
}
