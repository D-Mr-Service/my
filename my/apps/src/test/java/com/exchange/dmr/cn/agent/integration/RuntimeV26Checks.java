package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.context.*;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.learning.*;
import com.exchange.dmr.cn.agent.persistence.record.*;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.role.*;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.checkpoint.*;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.runtime.repair.*;
import com.exchange.dmr.cn.agent.runtime.workflow.TaskWorkflow;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Offline checks: real runtime and journal, simulated models and middleware. */
public final class RuntimeV26Checks {
 private static int passed;
 private static void check(boolean condition,String name){if(!condition)throw new AssertionError(name);System.out.println("PASS V26 "+name);passed++;}
 interface Work {void run()throws Exception;}
 private static void reject(Work w)throws Exception{try{w.run();}catch(Exception e){return;}throw new AssertionError("Expected rejection");}
 private static AiDataGuard guard(){return new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));}
 private static SkillCatalog skills()throws Exception{return new SkillCatalog((SkillCatalog.Source)Map::of);}
 private static AgentRuntime.Limits limits(){return new AgentRuntime.Limits(65536,1024,100,3000000,120);}
 private static String action(String kind,String name,Map<String,Object> args){return Json.write(Json.map("action",kind,"name",name,"args",args,"note",""));}
 private static Model.Reply reply(String text){return new Model.Reply(text,100,50,"stop","fixture");}
 private static Model.Reply done(){return reply(action("COMPLETE","",Map.of("answer","Done")));}
 private static RuntimeObserver observer(AiDataGuard g){return new RuntimeObserver(){public boolean progressMemory(){return true;}public AiDataGuard.Policy dataPolicy()throws Exception{return g.policy();}};}
 private static Map<String,Object> state(){return Json.map("goal","Inspect redis health and database","activeTask","root","rootRole","TASK","calls",2L,"tokens",300L,"note","","observation","");}
 private static void history()throws Exception{
  var s=state();var rows=new ArrayList<Object>();for(int i=1;i<=1200;i++)rows.add(Json.map("id",(long)i,"scope",i==1199?"s1":"root","name",i==1?"redis.health":"db.query","kind","CALL_TOOL","status",i%9==0?"FAILURE":"RETURNED","chars",30000L));s.put("results",rows);
  check(ProgressMemory.relevant(s,"redis health",2).getFirst().get("id").equals(1L),"old relevant receipt found despite 1200 history entries");
  var mem=ProgressMemory.snapshot(s);check(((Number)mem.get("receiptCount")).intValue()==1199&&!Json.write(mem).contains("\"id\":1199,"),"active-frame isolation and bounded index");
  check(Json.write(mem).length()<4500&&((List<?>)mem.get("recent")).size()==4&&((List<?>)mem.get("unresolved")).size()==4,"large history yields bounded metadata");
  s.put("progressMemory",mem);String sys=PromptResolver.system(AgentRole.TASK);for(int window:List.of(8192,16384,65536)){var l=new AgentRuntime.Limits(window,512,100,3000000,100);String ctx=ContextAssembler.assemble(s,l,512,window,sys);check(RequestBudget.reserve(sys,ctx,512)<=window&&Json.obj(Json.parse(ctx)).get("goal").equals(s.get("goal")),"context stress exact goal preserved at window "+window);}
  check(((List<?>)s.get("results")).size()==1200,"compaction never removes raw history index");
  var valid=ProgressMemory.advisory("{\"progress\":\"Read result 1\",\"remaining\":\"verify\",\"relevantIds\":[1]}",Set.of(1L));check("UNVERIFIED_MODEL_SUMMARY".equals(valid.get("trust")),"summary not treated as verified facts");
  reject(()->ProgressMemory.advisory("{\"progress\":\"x\",\"remaining\":\"y\",\"relevantIds\":[9]}",Set.of(1L)));check(true,"invented summary reference rejected");
  reject(()->ProgressMemory.advisory("{\"progress\":\"x\",\"remaining\":\"y\",\"action\":\"CALL_TOOL\"}"));check(true,"summary cannot carry action schema");
  long[] cap=TaskOrchestrator.boundedBudget(s,new AgentRuntime.Limits(8192,512,10,30000,60),100,100000);check(cap[0]==6&&cap[1]<29700&&cap[1]>0,"dynamic child allocation preserves parent calls and tokens");
 }
 private static void summaries()throws Exception{
  var g=guard();var reg=new CapabilityRegistry();var count=new AtomicInteger();var summaries=new AtomicInteger();var sawSummary=new AtomicBoolean();String secret="v26-protected-example-98765";
  reg.register(Tools.of("fixture.read","read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->Json.write(Json.map("api_key",secret,"value",a.get("key")))));
  Model model=req->{if(req.system().equals(ProgressMemory.SYSTEM)){summaries.incrementAndGet();if(req.context().contains(secret))throw new AssertionError("raw secret in summary");if(!req.context().contains("evidencePreviews"))throw new AssertionError("no evidence previews");return reply("{\"progress\":\"Observed bounded reads\",\"remaining\":\"Continue reading\"}");}if(req.context().contains(secret))throw new AssertionError("raw secret in action");if(req.context().contains("UNVERIFIED_MODEL_SUMMARY"))sawSummary.set(true);int i=count.incrementAndGet();return i<=26?reply(action("CALL_TOOL","fixture.read",Map.of("key","row"+i))):done();};
  Path dir=Files.createTempDirectory("v26-summary-");var r=new AgentRuntime(model,reg,skills(),limits(),()->false,observer(g)).run(dir,"Read 26 fixture rows");
  check(r.status().equals("COMPLETE")&&count.get()==27&&summaries.get()==2&&sawSummary.get(),"actual 26-result task summarizes twice and continues");
  check(r.calls()==29&&r.tokens()==29*150,"summary calls counted against task budget");
  try(var j=new Journal(dir)){var last=j.last();check(last.get("progressMemory") instanceof Map<?,?>&&"ADVISORY_READY".equals(last.get("summaryStatus")),"summary persists across journal reopen");check(((List<?>)last.get("results")).size()==26,"all original read receipts retained");}
  var small=new AgentRuntime.Limits(65536,1024,1,3000000,60);Path pause=Files.createTempDirectory("v26-pause-");var paused=new AgentRuntime(req->reply(action("CALL_TOOL","fixture.read",Map.of("key","first"))),reg,skills(),small,()->false,observer(g)).run(pause,"Read rows");check(paused.status().equals("BLOCKED")&&paused.evidenceReview().containsKey("continuationPlan"),"call exhaustion leaves durable continuation plan");
  var extended=new AgentRuntime(req->done(),reg,skills(),new AgentRuntime.Limits(65536,1024,5,3000000,60),()->false,observer(g)).extend(new Journal(pause));check(extended.status().equals("COMPLETE")&&extended.calls()==2&&!extended.evidenceReview().containsKey("continuationPlan"),"extension resumes checkpoint without resetting call usage");
  // Construct the durable state left immediately before an auxiliary summary call.
  Path interrupted=Files.createTempDirectory("v26-summary-crash-");try(var j=new Journal(interrupted)){var s=Json.map("goal","Resume a summary interruption","phase","SUMMARY_PENDING","calls",1L,"tokens",100L,"reserved",500L,"note","","observation","","lastAction","","repeat",0L,"deadline",System.currentTimeMillis()+60000,"limits",limits().toString(),"modelIdentity","","rootRole","LEGACY");com.exchange.dmr.cn.agent.runtime.subtask.TaskTree.init(s);j.save(s);}
  var recovered=new AgentRuntime(req->done(),reg,skills(),limits(),()->false,observer(g)).run(new Journal(interrupted),null);check(recovered.status().equals("COMPLETE")&&recovered.calls()==2&&recovered.tokens()==750,"interrupted summary charged conservatively without replaying it");
 }
 private static Model named(String id,Model impl){return new Model(){public String identity(){return id;}public Reply call(Request r)throws Exception{return impl.call(r);}};}
 private static void routes()throws Exception{
  var g=guard();var rejected=new AtomicInteger();Model original=named("small",r->{rejected.incrementAndGet();throw HttpTransport.status(400,Map.of(),"{\"error\":{\"code\":\"context_length_exceeded\"}}");});var largerCalls=new AtomicInteger();Model larger=named("large",r->{largerCalls.incrementAndGet();return done();});
  var ob=new RuntimeObserver(){public boolean progressMemory(){return true;}public AiDataGuard.Policy dataPolicy()throws Exception{return g.policy();}public ModelBinding recoveryBinding(String previous,int window,boolean large,AgentRuntime.Limits l){return new ModelBinding(larger,65536,1024);}};
  var small=new AgentRuntime.Limits(16384,1024,8,100000,60);var r=new AgentRuntime(original,new CapabilityRegistry(),skills(),small,()->false,ob).run(Files.createTempDirectory("v26-route-"),"Complete a task");check(r.status().equals("COMPLETE")&&rejected.get()==1&&largerCalls.get()==1&&r.calls()==2&&r.tokens()>150,"typed provider context rejection selects larger model and charges rejected attempt");
  var n=new AtomicInteger();Model compact=req->{if(n.incrementAndGet()==1)throw HttpTransport.status(400,Map.of(),"{\"error\":{\"code\":\"context_length_exceeded\"}}");if(!req.context().contains("contextRecovery"))throw new AssertionError("missing recovery hint");return done();};var compacted=new AgentRuntime(compact,new CapabilityRegistry(),skills(),small,()->false,observer(g)).run(Files.createTempDirectory("v26-compact-"),"Complete task");check(compacted.status().equals("COMPLETE")&&n.get()==2,"same provider retries bounded compacted request when no larger route");
  Model unavailable=named("small",req->{throw new Model.Unavailable("not sent");});var fallback=new AgentRuntime(unavailable,new CapabilityRegistry(),skills(),small,()->false,ob).run(Files.createTempDirectory("v26-fallback-"),"Complete task");check(fallback.status().equals("COMPLETE")&&fallback.calls()==1,"proven unsent failure switches route without charging unsent request");
  int prior=largerCalls.get();Model unknown=named("small",req->{throw new java.io.IOException("unknown send outcome");});var blocked=new AgentRuntime(unknown,new CapabilityRegistry(),skills(),small,()->false,ob).run(Files.createTempDirectory("v26-unknown-"),"Complete task");check(blocked.status().equals("BLOCKED")&&largerCalls.get()==prior,"unknown model outcome does not blindly fail over");
 }
 private static Map<String,Object> node(String id,String tool,Map<String,Object> args,String... after){return Json.map("id",id,"tool",tool,"args",args,"after",List.of(after));}
 private static List<?> measure(AiDataGuard g,boolean repair,boolean baseline,String writeTarget)throws Exception{var value=new AtomicReference<>("old");var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.read","read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->Json.write(Json.map("value",value.get()))));reg.register(Tools.of("fixture.write","write",Map.of("key","key"),Tool.Effect.WRITE,a->{if(repair)value.set("new");return "ok";}));var verify=node("verify","fixture.read",Map.of("key","same"),"write");verify.put("expect",Json.map("pointer","/value","equals","new"));var nodes=new ArrayList<Map<String,Object>>();if(baseline)nodes.add(node("before","fixture.read",Map.of("key","same")));nodes.add(baseline?node("write","fixture.write",Map.of("key",writeTarget),"before"):node("write","fixture.write",Map.of("key",writeTarget)));nodes.add(verify);var outcome=TaskWorkflow.run(Json.write(nodes),reg,g.policy(),()->false,CapabilityRegistry.Invocation::execute,x->{});return (List<?>)Json.obj(Json.parse(outcome.result())).get("verifiedEpisodes");}
 private static void learning()throws Exception{
  var g=guard();var good=Json.obj(measure(g,true,true,"same").getFirst());var bad=Json.obj(measure(g,false,true,"same").getFirst());var post=Json.obj(measure(g,true,false,"same").getFirst());
  var cross=Json.obj(measure(g,true,true,"different").getFirst());check(!"OBSERVED_REPAIR".equals(cross.get("outcome")),"read A/write B cannot produce observed repair learning");
  check(good.get("outcome").equals("OBSERVED_REPAIR")&&good.get("before").equals("MISMATCHED")&&good.get("after").equals("MATCHED"),"actual before/after assertion distinguishes observed repair");check(bad.get("outcome").equals("OBSERVED_NOT_REPAIRED"),"actual mismatched verification records repair failure");check(post.get("outcome").equals("POSTCONDITION_ONLY"),"no baseline does not count as repair");check(!Json.write(good).contains("\"new\"")&&!Json.write(good).contains("\"old\""),"learned evidence metadata excludes raw values");
  var fixture=new ManagedRecordsFixture();var store=new ManagedRecords(new ManagedSchema(fixture::open),"fixture");var learned=new VerifiedWorkflowLearning(store);good.put("resultRef",1L);learned.record("t1",List.of(good));learned.record("t1",List.of(good));var row=learned.list("",0,20).getFirst();check(Json.num(row,"success")==1&&"CANDIDATE".equals(row.get("state")),"learning durable event dedup and candidate lifecycle");learned.record("t2",List.of(good));row=learned.list("",0,20).getFirst();check(Json.num(row,"success")==2&&"ACTIVE".equals(row.get("state")),"verified repeated observations activate advisory pattern");var skill=learned.activeSkills("").getFirst();check(learned.loadSkill(Json.str(skill,"id")).contains("independent readback"),"generated active skill loads from durable evidence");
  post.put("resultRef",1L);learned.record("t3",List.of(post));check(Json.num(learned.list("",0,20).getFirst(),"success")==2,"postcondition-only observations do not inflate success rate");
  bad.put("resultRef",1L);learned.record("t4",List.of(bad));check("CONFLICT".equals(learned.list("",0,20).getFirst().get("state"))&&learned.activeSkills("").isEmpty(),"contradictory measured evidence suspends learned skill");reject(()->learned.loadSkill(Json.str(skill,"id")));check(true,"inactive generated skill cannot be recalled by old ID");
  for(int i=5;i<9;i++)learned.record("t"+i,List.of(bad));check("RETIRED".equals(learned.list("",0,20).getFirst().get("state")),"failed measured patterns retired with history retained");
 }
 private static void repair()throws Exception{
  var g=guard();var r=new CapabilityRegistry();var health=new AtomicInteger();r.register(Tools.of("redis.get","read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->{throw new java.net.ConnectException("fixture");}));r.register(Tools.of("redis.health","health",Map.of(),Tool.Effect.READ_ONLY,a->{health.incrementAndGet();return "{\"connected\":true}";}));var calls=new AtomicInteger();Model m=req->{if(calls.incrementAndGet()==1)return reply(action("CALL_TOOL","redis.get",Map.of("key","data")));if(!req.context().contains("redis.health"))throw new AssertionError("no diagnostic evidence");return done();};var res=new AgentRuntime(m,r,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v26-diag-"),"Diagnose redis");check(res.status().equals("COMPLETE")&&health.get()==1,"automatic read-only middleware health diagnosis executed once");
  var writes=new AtomicInteger();var reads=new AtomicInteger();var cas=new CapabilityRegistry();cas.register(Tools.of("redis.compare_hash","write",Map.of("key","key","field","field","expected","expected","replacement","replacement"),Tool.Effect.WRITE,a->{writes.incrementAndGet();throw new java.io.IOException("unknown");}));cas.register(Tools.of("redis.hget","read",Map.of("key","key","field","field"),Tool.Effect.READ_ONLY,a->{reads.incrementAndGet();return "\"new\"";}));var reconcile=new AgentRuntime(req->reply(action("CALL_TOOL","redis.compare_hash",Map.of("key","row","field","state","expected","old","replacement","new"))),cas,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v26-reconcile-"),"Update state");check(reconcile.status().equals("BLOCKED")&&writes.get()==1&&reads.get()==1&&Json.write(reconcile.evidenceReview()).contains("CURRENT_VALUE_MATCHES_REPLACEMENT"),"unknown CAS write triggers readback but never replay or automatic success");
  var s=state();BuildEvidence.observe(s,"project.maven",Map.of("goal","test"),"{\"status\":\"EXIT_NONZERO\",\"exitCode\":1}",1);check(BuildEvidence.unresolved(s,"Fix tests"),"nonzero exit prevents repair success");BuildEvidence.observe(s,"project.maven",Map.of("goal","test"),"{\"status\":\"EXIT_ZERO\",\"exitCode\":0}",2);check(!BuildEvidence.unresolved(s,"Fix tests"),"successful retest clears observed failure");BuildEvidence.observe(s,"project.replace",Map.of(),"ok",3);check(BuildEvidence.unresolved(s,"Fix tests")&&!BuildEvidence.unresolved(s,"Explain source code"),"code edit invalidates prior successful build; ordinary analysis unaffected");
  var build=new CapabilityRegistry();var builds=new AtomicInteger();var edits=new AtomicInteger();build.register(Tools.of("project.maven","test",Map.of("goal","goal"),Tool.Effect.WRITE,a->builds.incrementAndGet()==1?"{\"status\":\"EXIT_NONZERO\",\"exitCode\":1}":"{\"status\":\"EXIT_ZERO\",\"exitCode\":0}"));build.register(Tools.of("project.replace","edit",Map.of(),Tool.Effect.WRITE,a->{edits.incrementAndGet();return "ok";}));var seq=new AtomicInteger();Model repair=req->{return switch(seq.incrementAndGet()){case 1,4->reply(action("CALL_TOOL","project.maven",Map.of("goal","test")));case 3->reply(action("CALL_TOOL","project.replace",Map.of()));default->done();};};var repaired=new AgentRuntime(repair,build,skills(),limits(),()->false,observer(g)).run(Files.createTempDirectory("v26-build-"),"Fix tests");check(repaired.status().equals("COMPLETE")&&builds.get()==2&&edits.get()==1&&seq.get()==5,"failed build forces bounded replan, edit and successful retest fixture");
 }
 private static void realCompileRepair()throws Exception{
  Path project=Files.createTempDirectory("v26-real-project-");String bad="class Demo { int value = ; }";Files.writeString(project.resolve("Demo.java"),bad);
  var workspace=new com.exchange.dmr.cn.agent.tool.files.ProjectWorkspace(project);var registry=new CapabilityRegistry();for(var tool:workspace.tools())registry.register(tool);
  String digest=java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(project.resolve("Demo.java"))));var calls=new AtomicInteger();
  Model model=req->{return switch(calls.incrementAndGet()){case 1,4->reply(action("CALL_TOOL","project.compile_java",Map.of("files","[\"Demo.java\"]")));case 3->reply(action("CALL_TOOL","project.replace",Map.of("path","Demo.java","sha256",digest,"before","value = ;","after","value = 7;")));default->done();};};
  var result=new AgentRuntime(model,registry,skills(),limits(),()->false,observer(guard())).run(Files.createTempDirectory("v26-real-build-"),"Fix Java compile error");
  check(result.status().equals("COMPLETE")&&calls.get()==5&&Files.readString(project.resolve("Demo.java")).contains("value = 7;"),"real javac failure, bounded replan, actual source replacement and successful javac retest");
 }
 public static void main(String[] args)throws Exception{passed=0;history();summaries();routes();learning();repair();realCompileRepair();System.out.println("V26 PASS "+passed);}
}
