package com.exchange.dmr.cn.agent.runtime.lifecycle;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.checkpoint.*;
import com.exchange.dmr.cn.agent.runtime.history.*;
import com.exchange.dmr.cn.agent.runtime.subtask.TaskTree;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.Tools;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Java 21 standalone checks of the same runtime used by the managed service. No remote calls. */
public final class TaskLifecycleChecks {
 static final AgentRuntime.Limits LIMITS=new AgentRuntime.Limits(16384,1024,80,250000,120);
 static int passed;static Path root;
 static String a(String kind,String name,Map<String,Object> args,String note){return Json.write(Json.map("action",kind,"name",name,"args",args,"note",note));}
 static Model.Reply r(String content){return new Model.Reply(content,100,50,"stop","fixture");}
 static String complete(String answer){return a("COMPLETE","",Json.map("answer",answer),"");}
 static void check(boolean ok,String msg){if(!ok)throw new AssertionError(msg);}
 static void pass(String msg){passed++;System.out.println("PASS "+msg);}
 static Map<String,Object> ctx(Model.Request q){return Json.obj(Json.parse(q.context()));}
 static AgentRuntime rt(Model m,CapabilityRegistry reg,AgentRuntime.Limits l)throws Exception{return new AgentRuntime(m,reg,new SkillCatalog(root.resolve("skills")),l);}
 static void delegation()throws Exception{
  var n=new AtomicInteger();var calls=new AtomicInteger();var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.child","Child execution",Map.of(),args->{calls.incrementAndGet();return "child-evidence";}));
  Model m=q->{int i=n.getAndIncrement();var c=ctx(q);check(RequestBudget.reserve(q.system(),q.context(),q.maxOutputTokens())<=LIMITS.contextWindow(),"admitted request");return r(switch(i){
   case 0->a("REMEMBER_FACT","",Json.map("key","constraint","value","preserve-exact-value-19453","source","goal"),"root-only-note");
   case 1->a("CREATE_SUBTASK","",Json.map("goal","inspect one permitted capability","maxCalls","8","maxTokens","35000"),"root-only-note");
   case 2->{check(c.get("scope").equals("s1")&&c.get("activeGoal").equals("inspect one permitted capability")&&!q.context().contains("root-only-note"),"independent child working context");check(q.context().contains("preserve-exact-value-19453"),"shared fact");yield a("CALL_TOOL","fixture.child",Map.of(),"child-only-note");}
   case 3->{check(q.context().contains("child-evidence"),"child observation");yield complete("verified child result");}
   case 4->{check(c.get("scope").equals("root")&&q.context().contains("verified child result")&&!q.context().contains("child-only-note"),"parent restored");yield complete("root answer");}
   default->throw new AssertionError("unexpected model replay");});};
  Path state=root.resolve("delegation");var runtime=rt(m,reg,LIMITS);var out=runtime.run(state,"root task must preserve its constraint");check(out.status().equals("COMPLETE")&&out.calls()==5&&out.tokens()==750&&calls.get()==1,"shared ledger and execution");check(runtime.run(state,null).calls()==5&&calls.get()==1,"completed no replay");try(var j=new Journal(state)){var s=j.last();check(HistoryIndex.list(s,"tasks").size()==1&&Json.obj(s.get("facts")).containsKey("constraint"),"durable task and facts");}pass("subtask context isolation, durable fact, shared root usage, parent restoration and no replay");
 }
 static void childLimits()throws Exception{
  var n=new AtomicInteger();Model m=q->r(switch(n.getAndIncrement()){
   case 0->a("CREATE_SUBTASK","",Json.map("goal","child limited","maxCalls","1","maxTokens","20000"),"delegate");
   case 1->a("SEARCH_TOOL","",Json.map("query","missing"),"child work");
   case 2->{check(ctx(q).get("scope").equals("root")&&q.context().contains("Child model call budget exhausted"),"child budget propagated");yield a("CREATE_SUBTASK","",Json.map("goal","child limited","maxCalls","1","maxTokens","20000"),"do not repeat");}
   case 3->{check(q.context().contains("ACTION_REJECTED"),"duplicate child rejected");yield complete("handled child block");}
   default->throw new AssertionError();});var res=rt(m,new CapabilityRegistry(),LIMITS).run(root.resolve("childlimits"),"root");check(res.status().equals("COMPLETE")&&res.calls()==4,"child bounded and duplicate rejected");pass("child budget exhaustion returns parent; same subtask cannot silently rerun");
 }
 static void archive()throws Exception{
  String payload="x".repeat(8190)+"跨界"+"y".repeat(300000)+"end-marker";var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.large","Large result",Map.of(),a->payload));var calls=new AtomicInteger();var id=new AtomicReference<String>();Model m=q->r(switch(calls.getAndIncrement()){
   case 0->a("CALL_TOOL","fixture.large",Map.of(),"read");
   case 1->{var c=ctx(q);check(!q.context().contains("end-marker")&&q.context().contains("RESULT_TOO_LARGE"),"not whole history");id.set(c.get("lastResultId").toString());yield a("READ_RESULT","",Json.map("id",id.get(),"offset","8188","limit","10"),"page cross boundary");}
   case 2->{check(q.context().contains("跨界"),"page preserved");yield a("READ_RESULT","",Json.map("id",id.get(),"offset",Integer.toString(payload.length()-10),"limit","10"),"read tail");}
   case 3->{check(q.context().contains("end-marker"),"tail restored");yield complete("done");}
   default->throw new AssertionError();});Path state=root.resolve("archive");var res=rt(m,reg,LIMITS).run(state,"read oversized result");check(res.status().equals("COMPLETE"),"archive completion");try(var j=new Journal(state)){var page=Json.obj(Json.parse(j.readObservation(id.get(),"8188","10")));check(Json.str(page,"text").equals(payload.substring(8188,8198)),"cross chunk page exact");check(Json.num(page,"totalChars")==payload.length(),"full length persisted");}pass("310KB tool result retained across chunk boundaries, page retrieval and restart without full context");
 }
 static void extension()throws Exception{
  var small=new AgentRuntime.Limits(16384,1024,1,25000,120);var bigger=new AgentRuntime.Limits(16384,1024,4,50000,120);var mCalls=new AtomicInteger();var effects=new AtomicInteger();var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.once","once",Map.of(),a->{effects.incrementAndGet();return "receipt-1";}));
  Model model=q->r(switch(mCalls.getAndIncrement()){case 0->a("CALL_TOOL","fixture.once",Map.of(),"first");case 1->{check(q.context().contains("receipt-1")&&Json.num(ctx(q),"callsUsed")==1,"resume same state");yield complete("continued");}default->throw new AssertionError();});
  Path path=root.resolve("extension");var s=rt(model,reg,small);var blocked=s.run(path,"one task");check(blocked.status().equals("BLOCKED")&&blocked.calls()==1&&effects.get()==1,"safe cap");check(s.run(path,null).calls()==1,"ordinary resume cannot increase");var result=rt(model,reg,bigger).extend(new Journal(path));check(result.status().equals("COMPLETE")&&result.calls()==2&&result.tokens()==300&&effects.get()==1,"authorized cumulative extension");try(var j=new Journal(path)){check(HistoryIndex.list(j.last(),"authorizations").size()==1,"authorization recorded");}pass("explicit budget extension resumes same task and preserves counters and receipts");
 }
 static void waitAndCancel()throws Exception{
  var n=new AtomicInteger();var reg=new CapabilityRegistry();Model model=q->r(switch(n.getAndIncrement()){case 0->a("WAIT","",Json.map("answer","await resource"),"wait");case 1->complete("ready");default->throw new AssertionError();});var rt=rt(model,reg,LIMITS);Path p=root.resolve("waiting");check(rt.run(p,"task").status().equals("WAITING")&&n.get()==1,"waiting no polling");check(rt.run(p,null).status().equals("COMPLETE")&&n.get()==2,"explicit resume");
  var cancel=new AtomicBoolean();var effects=new AtomicInteger();reg.register(Tools.of("fixture.never","never",Map.of(),a->{effects.incrementAndGet();return "bad";}));Model m=q->{cancel.set(true);return r(a("CALL_TOOL","fixture.never",Map.of(),"stop"));};var runtime=new AgentRuntime(m,reg,new SkillCatalog(root.resolve("skills")),LIMITS,cancel::get);check(runtime.run(root.resolve("cancel"),"cancel").status().equals("CANCELLED")&&effects.get()==0,"cancel after model response before tool");pass("waiting generates zero background calls; cancellation checked before dispatch");
 }
 static void factsAndRecovery()throws Exception{
  var n=new AtomicInteger();var reg=new CapabilityRegistry();Model m=q->r(switch(n.getAndIncrement()){
    case 0->a("REMEMBER_FACT","",Json.map("key","key1","value","immutable-important","source","goal"),"save");
    case 1->a("REMEMBER_FACT","",Json.map("key","key1","value","replacement","source","goal"),"reject overwrite");
    case 2->{check(q.context().contains("ACTION_REJECTED"),"immutable");yield a("READ_FACT","",Json.map("key","key1"),"load");}
    case 3->{check(q.context().contains("immutable-important"),"fact retained");yield a("LIST_RESPONSES","",Json.map("offset","0","limit","10"),"response list");}
    case 4->{check(q.context().contains("accepted"),"response index");yield complete("done");}default->throw new AssertionError();});var path=root.resolve("facts");check(rt(m,reg,LIMITS).run(path,"fact task").status().equals("COMPLETE"),"fact task");try(var j=new Journal(path)){var response=Json.obj(HistoryIndex.list(j.last(),"responses").getFirst());var page=Json.obj(Json.parse(ResultArchive.readResponse(j,response.get("id").toString(),"0","2000")));check(Json.str(page,"text").contains("immutable-important"),"exact saved visible response");}pass("immutable fact provenance, response index and paged raw model response");
 }
 static void rejectedCrashAndUnknown()throws Exception{
  var effects=new AtomicInteger();var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.never","never",Map.of(),a->{effects.incrementAndGet();return "bad";}));Path path=root.resolve("rejected");Model model=q->new Model.Reply(a("CALL_TOOL","fixture.never",Map.of(),"partial"),100,50,"length","fixture");var runtime=rt(model,reg,LIMITS);check(runtime.run(path,"task").status().equals("BLOCKED"),"truncation");Path crashed=root.resolve("rejected-crash");try(var j=new Journal(path);var dest=new Journal(crashed)){Map<String,Object> rejected=j.record(j.nextId()-2);check(rejected.get("phase").equals("RESPONSE_REJECTED"),"rejected durable phase");dest.save(rejected);}check(runtime.run(crashed,null).status().equals("BLOCKED")&&effects.get()==0,"rejected response cannot run after crash");
  Path unknown=root.resolve("unknown");var failing=rt(q->{throw new java.io.IOException("unknown");},reg,LIMITS);check(failing.run(unknown,"task").status().equals("BLOCKED"),"unknown model");try{failing.extend(new Journal(unknown));throw new AssertionError("unknown extended");}catch(IllegalArgumentException expected){}pass("crash after rejected response cannot execute tools; unknown requests cannot be extended");
 }
 static void preflightAndPaging()throws Exception{
  var reg=new CapabilityRegistry();var n=new AtomicInteger();for(int i=0;i<30;i++){final int k=i;reg.register(Tools.of(String.format("fixture.tool%02d",k),"tool entry",Map.of(),a->{n.incrementAndGet();return "ok";}));}var first=Json.obj(Json.parse(reg.searchPage("fixture","0","12")));var second=Json.obj(Json.parse(reg.searchPage("fixture","12","12")));check(Json.num(first,"total")==30&&Json.num(second,"nextOffset")==24&&!first.get("items").equals(second.get("items")),"paged registry");
  var calls=new AtomicInteger();Model model=q->r(switch(calls.getAndIncrement()){case 0->a("CALL_TOOL","fixture.notfound",Map.of(),"wrong tool");case 1->{check(q.context().contains("TOOL_REJECTED_BEFORE_EXECUTION"),"safe rejection");yield a("CALL_TOOL","fixture.tool29",Map.of(),"correct");}case 2->complete("done");default->throw new AssertionError();});check(rt(model,reg,LIMITS).run(root.resolve("preflight"),"task").status().equals("COMPLETE")&&n.get()==1,"only intended tool invoked");pass("paginated tool catalog and safe pre-execution correction");
 }
 static void longTask()throws Exception{
  var n=new AtomicInteger();var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.step","bounded step",Map.of("id","step"),a->"step-result-"+a.get("id")+"x".repeat(2500)));
  Model m=q->{int i=n.getAndIncrement();check(RequestBudget.reserve(q.system(),q.context(),q.maxOutputTokens())<=8192,"long-task request admitted");check(!q.context().contains("step-result-00000000")||i==1,"no old full history");if(i==0)return r(a("CALL_TOOL","fixture.step",Json.map("id","00000000"),"start"));if(i<=39)return r(a("CALL_TOOL","fixture.step",Json.map("id","step-"+i),"continue"));return r(complete("long done"));};var res=rt(m,reg,new AgentRuntime.Limits(8192,1024,60,300000,120)).run(root.resolve("long"),"40 independent steps");check(res.status().equals("COMPLETE")&&res.calls()==41&&res.tokens()==6150,"long done");pass("41 model calls with 8K window, bounded history and cumulative usage");
 }
 static void oscillation()throws Exception{
  var n=new AtomicInteger();Model model=q->r(a("SEARCH_TOOL","",Json.map("query",n.getAndIncrement()%2==0?"missingA":"missingB"),"no progress"));var res=rt(model,new CapabilityRegistry(),LIMITS).run(root.resolve("oscillation"),"bounded loop");check(res.status().equals("BLOCKED")&&res.calls()==5&&n.get()==5,"alternating no progress guard");pass("alternating A/B identical-result loop stopped before root call limit");
 }
 static void routeSelection()throws Exception{
  var routes=new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry();var smallCalls=new AtomicInteger();var largeCalls=new AtomicInteger();Model small=q->{smallCalls.incrementAndGet();return r(complete("small"));};Model large=q->r(largeCalls.getAndIncrement()==0?a("WAIT","",Json.map("answer","wait"),""):complete("large"));
  routes.register(new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry.Route("small",small,8192,1024,0,Set.of("text")));routes.register(new com.exchange.dmr.cn.agent.model.routing.ModelRouteRegistry.Route("large",large,32768,2048,1,Set.of("text","tools")));
  var selected=routes.choose("","tools",16384);check(selected.id().equals("large")&&smallCalls.get()==0&&largeCalls.get()==0,"selection does not call models");Path p=root.resolve("route");var reg=new CapabilityRegistry();check(rt(selected.pinned(),reg,LIMITS).run(p,"task").status().equals("WAITING"),"route waiting");try{rt(routes.choose("small","text",0).pinned(),reg,LIMITS).run(p,null);throw new AssertionError("route changed without approval");}catch(IllegalArgumentException expected){}check(smallCalls.get()==0,"wrong route no send");check(rt(selected.pinned(),reg,LIMITS).run(p,null).status().equals("COMPLETE")&&largeCalls.get()==2,"pinned route resumed");pass("multi-model route selection by capabilities and context, stable task identity, no fan-out");
 }
 static void registryResilience()throws Exception{
  var reg=new CapabilityRegistry();var fail=new AtomicBoolean();var called=new AtomicInteger();var dyn=Tools.of("fixture.dynamic","dynamic",Map.of(),a->{called.incrementAndGet();return "dynamic";});reg.register(Tools.of("fixture.static","local",Map.of(),a->"static"));reg.setRefresh(()->{if(fail.get())throw new java.io.IOException("external registry down");return List.of(dyn);});
  try{reg.prepare("fixture.dynamic",Map.of(),true);throw new AssertionError("undiscovered dynamic tool");}catch(IllegalStateException expected){}check(reg.search("fixture.dynamic").contains("fixture.dynamic"),"discovery");check(reg.prepare("fixture.dynamic",Map.of(),true).execute().equals("dynamic")&&called.get()==1,"approved dynamic");fail.set(true);check(reg.execute("fixture.static",Map.of()).equals("static"),"static remains available");check(reg.searchPage("fixture","0","12").contains("UNAVAILABLE"),"catalog reports failure");try{reg.prepare("fixture.dynamic",Map.of(),true);throw new AssertionError("stale dynamic used");}catch(java.io.IOException expected){}check(called.get()==1,"stale no invocation");pass("dynamic discovery required; failed external registry does not block local tools or reuse stale capabilities");
 }
 static void invalidUsageArchive()throws Exception{
  String content="x".repeat(300000)+"raw-tail";var reg=new CapabilityRegistry();Path path=root.resolve("invalidusage");var res=rt(q->new Model.Reply(content,-1,0,"length","fixture"),reg,LIMITS).run(path,"task");check(res.status().equals("BLOCKED")&&res.calls()==1&&res.tokens()==0,"unknown usage blocked");try(var j=new Journal(path)){var s=j.last();check(Json.num(s,"reserved")>0,"reserve retained");var response=Json.obj(HistoryIndex.list(s,"responses").getFirst());var page=Json.obj(Json.parse(ResultArchive.readResponse(j,response.get("id").toString(),Integer.toString(content.length()-8),"8")));check(Json.str(page,"text").equals("raw-tail"),"rejected response raw tail preserved");}pass("oversized rejected model result is archived; invalid metering retains reservation");
 }
 static void childCrashRecovery()throws Exception{
  var calls=new AtomicInteger();var effect=new AtomicInteger();var reg=new CapabilityRegistry();reg.register(Tools.of("fixture.child","child tool",Map.of(),a->{effect.incrementAndGet();return "receipt";}));Model m=q->r(switch(calls.getAndIncrement()){case 0->a("CREATE_SUBTASK","",Json.map("goal","one child","maxCalls","6","maxTokens","35000"),"delegate");case 1->a("CALL_TOOL","fixture.child",Map.of(),"child work");case 2->{check(q.context().contains("receipt")&&ctx(q).get("scope").equals("s1"),"resume child scope");yield complete("child done");}case 3->complete("root done");default->throw new AssertionError("unexpected repeat");});Path path=root.resolve("childcrash");var runtime=rt(m,reg,LIMITS);var delegate=new Journal(path);CheckpointJournal interrupted=new CheckpointJournal(){public Map<String,Object> last(){return delegate.last();}public Map<String,Object> record(int id)throws Exception{return delegate.record(id);}public int nextId(){return delegate.nextId();}public String readObservation(String id,String off,String len)throws Exception{return delegate.readObservation(id,off,len);}public void close()throws Exception{delegate.close();}public void save(Map<String,Object> v)throws Exception{delegate.save(v);if("RESPONSE".equals(v.get("phase"))&&"s1".equals(v.get("activeTask")))throw new java.io.IOException("simulated crash after durable child response");}};
  try{runtime.run(interrupted,"root task");throw new AssertionError("expected interrupted journal");}catch(java.io.IOException expected){}check(calls.get()==2&&effect.get()==0,"response saved before child effect");var res=runtime.run(path,null);check(res.status().equals("COMPLETE")&&res.calls()==4&&effect.get()==1,"resume without repeated model send");pass("interrupted child response resumes at exact action, restores parent and does not resend model");
 }
 public static void main(String[]args)throws Exception{root=Files.createTempDirectory("agent-lifecycle-");try{delegation();childLimits();archive();extension();waitAndCancel();factsAndRecovery();rejectedCrashAndUnknown();preflightAndPaging();longTask();oscillation();routeSelection();registryResilience();invalidUsageArchive();childCrashRecovery();System.out.println("LIFECYCLE PASS "+passed);}finally{try(var files=Files.walk(root)){for(Path p:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}}
}
