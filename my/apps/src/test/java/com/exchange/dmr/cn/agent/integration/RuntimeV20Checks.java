package com.exchange.dmr.cn.agent.integration;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow;
import com.exchange.dmr.cn.agent.runtime.history.*;
import com.exchange.dmr.cn.agent.runtime.repair.RepairEvidence;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.learning.RepairExperience;
import com.exchange.dmr.cn.agent.persistence.record.*;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.middleware.ProjectionOutbox;
import java.util.*;import java.util.concurrent.*;import java.util.concurrent.atomic.*;
public final class RuntimeV20Checks {
 private static int passed;
 static void check(boolean b,String name){if(!b)throw new AssertionError(name);passed++;System.out.println("PASS V20 "+name);}
 interface Attempt{void run()throws Exception;}
 static boolean rejected(Attempt a){try{a.run();return false;}catch(Exception expected){return true;}}
 static String plan(Object... n){return Json.write(List.of(n));}
 static Map<String,Object> node(String id,String tool,String... after){return Json.map("id",id,"tool",tool,"args",Map.of(),"after",List.of(after));}
 static List<?> rows(String raw){return (List<?>)Json.obj(Json.parse(raw)).get("nodes");}
 static String status(String raw,int i){return Json.str(Json.obj(rows(raw).get(i)),"status");}
 static long deadline(){return System.currentTimeMillis()+10000;}
 public static void main(String[] ignored)throws Exception{
  var revision=new AtomicLong(1);var guard=new AiDataGuard(()->new RedactionRules.Snapshot(revision.get(),List.of("customer_pin")));var policy=guard.policy();
  var r=new CapabilityRegistry();var calls=new AtomicInteger();var wrote=new AtomicInteger();String secret="fixture-v20-secret-unlabelled";
  r.register(Tools.of("db.health","fixture",Map.of(),Tool.Effect.READ_ONLY,a->{calls.incrementAndGet();return Json.write(secret);}));
  r.register(Tools.of("es.health","fixture",Map.of(),Tool.Effect.READ_ONLY,a->{calls.incrementAndGet();throw new java.io.IOException("read failure");}));
  r.register(Tools.of("db.write","fixture",Map.of(),Tool.Effect.WRITE,a->{wrote.incrementAndGet();return "ok";}));
  check(rejected(()->ReadWorkflow.parse(plan(node("a","db.health","b"),node("b","db.health","a")))),"cycle rejected");
  check(rejected(()->ReadWorkflow.parse(plan(node("a","db.health","absent")))),"missing dependency rejected");
  check(rejected(()->ReadWorkflow.run(plan(node("a","db.health"),node("b","db.write")),r,deadline(),()->false,()->null))&&calls.get()==0&&wrote.get()==0,"whole DAG preflight rejects writes before any effect");
  String graph=plan(node("a","es.health"),node("b","db.health","a"),node("c","db.health"));String raw=ReadWorkflow.run(graph,r,deadline(),()->false,()->null);
  check(status(raw,0).equals("UNKNOWN_READ")&&status(raw,1).equals("SKIPPED_DEPENDENCY")&&status(raw,2).equals("RETURNED")&&calls.get()==2,"failed branch skips dependents, independent node continues");
  check(raw.contains(secret)&&!ReadWorkflow.safeView(graph,raw,policy).contains(secret),"workflow raw results preserved but withheld from model");
  check(status(ReadWorkflow.run(plan(node("a","db.health")),r,0,()->false,()->null),0).equals("NOT_RUN")&&calls.get()==2,"expired workflow never invokes tool");
  var parallel=new CapabilityRegistry();var entered=new CountDownLatch(2);var released=new CountDownLatch(1);parallel.register(Tools.of("db.health","parallel",Map.of(),Tool.Effect.READ_ONLY,a->{entered.countDown();if(!entered.await(2,TimeUnit.SECONDS))throw new IllegalStateException();return "ok";}));String par=ReadWorkflow.run(plan(node("a","db.health"),node("b","db.health")),parallel,deadline(),()->false,()->released::countDown);
  check(status(par,0).equals("RETURNED")&&status(par,1).equals("RETURNED")&&released.await(2,TimeUnit.SECONDS),"independent read nodes overlap only with extra permit and release it");
  var runtimeCalls=new AtomicInteger();String single=plan(node("a","db.health"));Model script=req->{if(req.context().contains(secret))throw new AssertionError("workflow leak");return new Model.Reply(Json.write(runtimeCalls.incrementAndGet()==1?Json.map("action","RUN_READ_WORKFLOW","name","","args",Json.map("plan",single),"note",""):Json.map("action","COMPLETE","name","","args",Json.map("answer","done"),"note","")),1,1,"stop","fixture");};
  var runtime=new AgentRuntime(script,r,new com.exchange.dmr.cn.agent.skill.SkillCatalog(()->Map.of()),new AgentRuntime.Limits(16384,1024,8,100000,60),()->false,new com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver(){public AiDataGuard.Policy dataPolicy(){return policy;}});var result=runtime.run(java.nio.file.Files.createTempDirectory("v20-runtime-"),"run read workflow");
  check(result.status().equals("COMPLETE")&&((Number)result.evidenceReview().get("workflowReturned")).intValue()==1,"runtime workflow action commits deterministic evidence");
  var state=Json.map("publicAction",Json.map("args",Json.map("key","bad")));var fail=Json.map("id",1L,"kind","CALL_TOOL","name","redis.get","scope","root","status","FAILURE","code","TOOL_REJECTED_BEFORE_EXECUTION");RepairEvidence.observe(state,fail);state.put("publicAction",Json.map("args",Json.map("key","corrected")));RepairEvidence.observe(state,Json.map("id",2L,"kind","CALL_TOOL","name","redis.get","scope","root","status","RETURNED"));var episodes=RepairEvidence.episodes(state);check(episodes.isEmpty(),"different redis keys never form a repair pair");
  state.clear();state.put("publicAction",Json.map("args",Json.map("key","bad","unexpected","x")));RepairEvidence.observe(state,fail);
  state.put("publicAction",Json.map("args",Json.map("key","bad")));RepairEvidence.observe(state,Json.map("id",3L,"kind","CALL_TOOL","name","redis.get","scope","root","status","RETURNED"));episodes=RepairEvidence.episodes(state);
  check(episodes.size()==1,"same target corrected parameters paired");
  var fixture=new ManagedRecordsFixture();var schema=new ManagedSchema(fixture::open);var experience=new RepairExperience(new ManagedRecords(schema,"one"));experience.record("task1",episodes);experience.record("task1",episodes);check(((Number)experience.stats(0,10).get(0).get("success")).longValue()==1,"repair statistics idempotent");experience.record("task2",episodes);check(experience.hints("redis.get").size()==1&&new RepairExperience(new ManagedRecords(schema,"two")).stats(0,10).isEmpty(),"active hints and tenant isolation");check(RepairExperience.confidence(1,5).equals("RETIRED"),"low confidence retires hint");
  var redis=new CapabilityRegistry();var value=new AtomicReference<String>();var reads=new AtomicInteger();redis.register(Tools.of("redis.get","fixture",Map.of("key","key"),Tool.Effect.READ_ONLY,a->{reads.incrementAndGet();return Json.write(secret);}));redis.register(Tools.of("redis.set","fixture",Map.of("key","key","value","value","ttl","ttl"),Tool.Effect.WRITE,a->{value.set(a.get("value"));return Json.write("OK");}));var time=new AtomicLong(1000);var vault=new SecretReferenceVault(guard,time::get);String ref=Json.str(vault.create("task1","prod:api_key","backup:api_key",60),"reference");
  check(rejected(()->vault.copy("task2",ref,redis))&&reads.get()==0,"reference bound to task");String receipt=vault.copy("task1",ref,redis);check(secret.equals(value.get())&&!receipt.contains(secret)&&receipt.contains("REDIS_VALUE_MATCHED_BY_READBACK")&&reads.get()==2,"one-use copy preserves raw tool value and safe receipt");check(rejected(()->vault.copy("task1",ref,redis))&&reads.get()==2,"reference cannot replay");String old=Json.str(vault.create("task1","prod:api_key","backup:api_key",60),"reference");revision.incrementAndGet();check(rejected(()->vault.copy("task1",old,redis))&&reads.get()==2,"policy change revokes reference before read");String expired=Json.str(vault.create("task1","prod:api_key","backup:api_key",60),"reference");time.addAndGet(300001);check(rejected(()->vault.copy("task1",expired,redis))&&reads.get()==2,"reference expiry");check(rejected(()->vault.create("task1","prod:api_key","public:ordinary",60)),"destination must match redaction rule");
  var report=Json.map("status","COMPLETE","calls",1L,"tokens",20L,"sourceAnswer","done","evidenceReview",Json.map("toolReturned",1L));var reviewCalls=new AtomicInteger();Model reviewer=req->{reviewCalls.incrementAndGet();if(req.context().contains(secret))throw new AssertionError("review leak");return new Model.Reply("{\"verdict\":\"NEEDS_ATTENTION\",\"issues\":[\"No independent verification\"]}",1,1,"stop","fixture");};var limits=new AgentRuntime.Limits(16384,1024,8,100000,60);var review=AutomaticReview.run(Json.write(Json.map("customer_pin",secret)),report,reviewer,limits,guard);check("ADVISORY_READY".equals(review.get("state"))&&"NOT_ESTABLISHED".equals(review.get("businessVerification")),"guarded advisory review not business certification");check("TASK_BUDGET_UNAVAILABLE".equals(AutomaticReview.run("test",report,reviewer,new AgentRuntime.Limits(16384,1024,1,100000,60),guard).get("state"))&&reviewCalls.get()==1,"review obeys remaining call budget");check("REJECTED".equals(AutomaticReview.run("test",report,req->new Model.Reply("{}",1,1,"stop","fixture"),limits,guard).get("state")),"malformed review rejected");
  var event=new ProjectionOutbox.Event("task1",3,Json.write(Json.map("task","task1","chat","chat1","state","COMPLETE","updated",1000L)));check(((Number)Json.obj(Json.parse(ProjectionOutbox.wire(event))).get("version")).longValue()==3,"projection carries monotonic version");check(rejected(()->ProjectionOutbox.wire(new ProjectionOutbox.Event("task1",3,Json.write(Json.map("task","task1","chat","chat1","state","COMPLETE","updated",1000L,"answer",secret))))),"projection rejects unexpected secret-bearing fields");
  System.out.println("V20 PASS "+passed);
 }
}
