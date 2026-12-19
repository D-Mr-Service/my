package com.exchange.dmr.cn.agent.extension;
import java.util.*;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.persistence.record.*;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.registry.*;
import com.exchange.dmr.cn.agent.runtime.action.AgentAction;
import com.exchange.dmr.cn.agent.runtime.service.SelfTest;
import com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow;
import com.exchange.dmr.cn.agent.tool.math.Calculator;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.learning.*;
import com.exchange.dmr.cn.agent.runtime.chat.Dialogue;
public class V36Checks {
 static void ok(boolean b,String label){if(!b)throw new AssertionError(label);System.out.println("PASS "+label);}
 static void calc(String s,String v){ok(v.equals(Calculator.calculate(s,24).get("exact")),s+" = "+v);}
 public static void main(String[] a)throws Exception{
  calc("1+1","2");calc("0.1+0.2","3/10");calc("1/3+2/3","1");calc("3×（5−2）","9");calc("-2^2","-4");calc("99999999999999999999999999+1","100000000000000000000000000");
  calc("√9+4!","27");calc("100*20%","20");calc("x=2;3*x","6");calc("det(1,2,3,4)","-2");calc("mean(2,3,4)","3");calc("solve(2,-8)","4");calc("diff(3,0,0,1)","6");calc("integral(0,1,0,0,1)","1/3");calc("realmul(2,3,4,5)","-7");calc("km(2)","2000");
  for(String invalid:List.of("2/0","0^0","sqrt(-1)","10000!","1+","(".repeat(130)+"2"+")".repeat(130)))try{Calculator.calculate(invalid,3);throw new AssertionError(invalid);}catch(IllegalArgumentException e){ok(true,"reject unsafe or invalid expression");}
  ok(Calculator.detect("请问1+1等于多少？").isPresent()&&Calculator.detect("查订单12345").isEmpty(),"chat shortcut");
  var x=new OrdersExtension();var y=new OrdersExtension("other","1",new OrdersExtension.Demo());
  var catalog=ProjectExtensions.discover(List.of(x,y));ok(catalog.projects().size()==2&&catalog.tools().size()==4&&catalog.skills().size()==6,"same Java class / two IDs / multiple tools and skills");
  ProjectExtension missingReadback=new ProjectExtension(){public String id(){return "unsafe";}public String version(){return "1";}public Collection<Tool> tools(){return List.of(Tools.of("project.unsafe.read","read",Map.of("id","id"),Tool.Effect.READ_ONLY,a->"{}"),Tools.of("project.unsafe.write","write",Map.of("id","id"),Tool.Effect.WRITE,a->"ok"));}public Map<String,String> skills(){return Map.of("project-unsafe-write","Write safely");}public Map<String,List<String>> bindings(){return Map.of("project.unsafe.read",List.of("project-unsafe-write"),"project.unsafe.write",List.of("project-unsafe-write"));}public Map<String,Map<String,String>> writes(){return Map.of("project.unsafe.write",Map.of("identity","id","verify","project.unsafe.read","dedup","stable business request key"));}};
  ok(ProjectExtensions.discover(List.of(missingReadback)).projects().stream().anyMatch(p->"ISOLATED".equals(p.get("state"))),"write contract without executable readback is isolated at registration");
  ok(catalog.stamp().equals(ProjectExtensions.discover(List.of(y,x)).stamp()),"stable order and revision");
  ok(ProjectExtensions.discover(List.of(x,new OrdersExtension("orders","2",new OrdersExtension.Demo()),y)).tools().size()==2,"duplicate conflict isolated");
  try{Json.obj(catalog.projects().getFirst().get("bindings")).clear();throw new AssertionError("mutable snapshot");}
  catch(UnsupportedOperationException expected){ok(true,"nested registration snapshot cannot be mutated");}
  var db=new ManagedRecords(new ManagedSchema(new ManagedRecordsFixture()::open),"local");
  ProjectBook.publish(db,catalog);ProjectBook.publish(db,catalog);
  ok(Json.obj(db.get(ManagedRecords.Kind.CONTROL,"project-index").get("projects")).size()==2,"project book restart readback");
  var upgraded=ProjectExtensions.discover(List.of(new OrdersExtension("orders","2",new OrdersExtension.Demo())));ProjectBook.publish(db,upgraded);
  ok(!upgraded.stamp().equals(catalog.stamp())&&Json.obj(db.get(ManagedRecords.Kind.CONTROL,"project-index").get("projects")).size()==1,"revision change / offline");
  var control=new com.exchange.dmr.cn.agent.control.AgentControl(db,new ManagedSchema(new ManagedRecordsFixture()::open),"local");
  control.bindProjects(catalog::projects);control.rememberScoped("[orders] 订单按客户排序","chat:fixture");
  ok(control.context("test","chat","orders").containsKey("memory")&&!control.context("test","chat","other").containsKey("memory"),"project-scoped memory");
  control.bindProjects(upgraded::projects);ok(!control.context("test","chat","orders").containsKey("memory"),"new project revision retires stale memory");
  var r=new CapabilityRegistry();catalog.tools().forEach(r::register);r.register(Calculator.tool());
  r.register(Tools.of("db.health","demo",Map.of(),Tool.Effect.READ_ONLY,v->"[]"));
  var plan=Json.write(List.of(Json.map("id","a","tool","project.orders.lookup","args",Map.of("id","a")),Json.map("id","b","tool","project.orders.cancel","args",Map.of("id","a")),Json.map("id","c","tool","database","args",Map.of("operation","health"),"after",List.of("b"))));
  String result=ReadWorkflow.runIsolated(plan,r,System.currentTimeMillis()+2000,()->false,()->null);
  ok(result.contains("RETURNED")&&result.contains("REJECTED")&&result.contains("SKIPPED_DEPENDENCY"),"independent node isolation and blocked dependency");
  ok(ReadWorkflow.reuse(plan,result,catalog.stamp(),"root",3).isEmpty(),"live project reads are never cached");
  plan=Json.write(List.of(Json.map("id","a","tool","calculator","args",Map.of("expression","1+1")),
    Json.map("id","b","tool","project.orders.cancel","args",Map.of("id","a")),
    Json.map("id","c","tool","database","args",Map.of("operation","health"),"after",List.of("b"))));
  result=ReadWorkflow.runIsolated(plan,r,System.currentTimeMillis()+2000,()->false,()->null);
  var cache=ReadWorkflow.reuse(plan,result,catalog.stamp(),"root",3);
  var state=Json.map("resumeReads",cache);
  var eligible=ReadWorkflow.eligible(state,catalog.stamp(),"root");
  ok(!eligible.isEmpty()&&ReadWorkflow.eligible(state,catalog.stamp(),"s1").isEmpty()&&ReadWorkflow.eligible(state,"new","root").isEmpty(),"partial read cache bound to scope and revision");
  var repaired=ReadWorkflow.resumeReads(plan,r,System.currentTimeMillis()+2000,()->false,()->null,eligible);
  ok(repaired.contains("reusedFrom"),"partial success reused with receipt");
  cache.put("expires",0L);
  ok(ReadWorkflow.eligible(state,catalog.stamp(),"root").isEmpty(),"expired receipts cannot be reused");
  var act=AgentAction.parse(Json.write(Json.map("action","CALL_TOOL","name","RUN_READ_WORKFLOW","args",Json.map("plan",plan))));
  ok(act.kind().equals("RUN_READ_WORKFLOW")&&act.fingerprint().equals(new AgentAction(act.kind(),"",Map.of("plan",plan.replace("\"id\":\"c\"","\"id\":\"d\"")),"").fingerprint()),"internal action and stable graph identity");
  ok(r.execute("database",Json.map("operation","health")).equals("[]"),"domain dispatch");
  var service=new SelfTest(db);var report=service.run(catalog,r,"");var saved=service.read("latest");
  ok(saved.get("id").equals(report.get("id"))&&Json.write(saved).contains("DONE")&&Json.write(saved).contains("NOT_TESTED"),"durable selftest / cleanup / untested");
  var mathRows=((List<?>)saved.get("rows")).stream().map(Json::obj).filter(row->"calculator".equals(row.get("id"))).toList();
  ok(mathRows.size()==2&&mathRows.stream().anyMatch(m->m.get("kind").equals("SKILL")&&m.get("state").equals("NOT_TESTED"))&&mathRows.stream().anyMatch(m->m.get("kind").equals("TOOL")&&m.get("state").equals("PASS")),"a tool pass does not certify the same-name skill");
  orderIsolation();retries(db);events(db);
  var e=Json.map("writeTool","project.orders.cancel","verifyTool","project.orders.lookup","contract","f".repeat(64),"before","MISMATCHED","after","MATCHED","outcome","OBSERVED_REPAIR","writeNode","w","verifyNode","r","resultRef",2L);
  var learning=new VerifiedWorkflowLearning(db);learning.record("one",List.of(e));e.put("resultRef",4L);learning.record("one",List.of(e));ok(learning.activeSkills("").isEmpty(),"one task cannot activate learning");learning.record("two",List.of(e));ok(learning.activeSkills("").size()==1,"two independent tasks can activate recommendation");
  var updated=learning.scoped(upgraded::stamp);
  updated.record("three",List.of(e));
  ok(updated.activeSkills("").isEmpty(),"one example after upgrade cannot inherit old confidence");
  updated.record("four",List.of(e));
  ok(updated.activeSkills("").size()==1,"new version requires its own independent observations");
  ok(!Dialogue.repeated("确认删除订单12345？","确认删除订单12346？"),"different orders kept distinct");
 }
 static void orderIsolation()throws Exception{
  class Orders implements OrdersExtension.Orders {
   String state="NEW";int writes;
   public String read(String id){return "42".equals(id)?state:null;}
   public boolean cancel(String id){
    if(!"NEW".equals(read(id)))return false;
    writes++;state="CANCELLED";return true;
   }
  }
  var first=new Orders();var second=new Orders();
  var catalog=ProjectExtensions.discover(List.of(new OrdersExtension("first","1",first),new OrdersExtension("second","1",second)));
  var reg=new CapabilityRegistry();reg.bind(catalog,()->true);catalog.tools().forEach(reg::register);
  var args=Json.map("id","42","confirm","42");
  var probe=reg.readback("project.first.cancel",args).orElseThrow();
  ok(probe.tool().equals("project.first.lookup")&&reg.execute(probe.tool(),probe.args()).equals("\"NEW\""),"custom readback targets the selected order");
  reg.execute("project.first.cancel",args);
  var raw=reg.execute(probe.tool(),probe.args());
  ok(com.exchange.dmr.cn.agent.runtime.repair.WriteReadback.status(probe,raw).equals("CURRENT_VALUE_MATCHES_REPLACEMENT"),"cancel followed by project readback");
  reg.execute("project.first.cancel",args);
  ok(first.writes==1&&second.writes==0&&reg.execute("project.second.lookup",probe.args()).equals("\"NEW\""),"same order number in another project stays unchanged");
 }
 static void retries(ManagedRecords db)throws Exception{
  var calls=new TreeMap<String,Integer>();
  class Fixtures implements ProjectExtension{
   public String id(){return "fixture";}
   public String version(){return "1";}
   public Map<String,String> skills(){return Map.of("project-fixture-a","A","project-fixture-b","B","project-fixture-c","C","project-fixture-d","D");}
   public Map<String,Check> checks(){
    var tests=new TreeMap<String,Check>();
    for(String id:skills().keySet())tests.put(id,new Check(){
     public List<String> affected(){return switch(id){
      case "project-fixture-a"->List.of("project-fixture-b","project-fixture-c","project-fixture-d");
      case "project-fixture-b"->List.of("project-fixture-a");
      default->List.of();
     };}
     public boolean verify(String resource){
      calls.merge(id,1,Integer::sum);
      if(id.endsWith("-c"))throw new IllegalStateException();
      return !id.endsWith("-a");
     }
     public void cleanup(String resource){if(id.endsWith("-d"))throw new IllegalStateException();}
    });
    return tests;
   }
  }
  var catalog=ProjectExtensions.collect(List.of(new Fixtures()));
  var reg=new CapabilityRegistry();var service=new SelfTest(db);
  var first=service.run(catalog,reg,"");
  var second=service.run(catalog,reg,Json.str(first,"id"));
  var third=new SelfTest(db).run(catalog,reg,Json.str(second,"id"));
  ok(((List<?>)third.get("rows")).size()==2&&calls.get("project-fixture-a")==3&&calls.get("project-fixture-b")==3,"retry includes affected fixtures once even in a cycle");
  ok(calls.get("project-fixture-c")==1&&calls.get("project-fixture-d")==1&&((List<?>)third.get("held")).size()==2,"unknown and cleanup failure excluded across consecutive retries");
  try{service.run(catalog,reg,Json.str(first,"id"));throw new AssertionError("stale retry");}
  catch(IllegalArgumentException expected){ok(true,"stale retry rejected");}
 }
 static void events(ManagedRecords db)throws Exception{
  var inbox=new com.exchange.dmr.cn.agent.runtime.event.TaskEventInbox(db);
  inbox.submit("defer","a","payload");var event=inbox.claim();
  try{
   inbox.finish(new com.exchange.dmr.cn.agent.runtime.event.TaskEventInbox.Event("defer","a","payload"),"DONE");
   throw new AssertionError("missing claim");
  }catch(IllegalStateException expected){ok(true,"unclaimed event cannot be completed");}
  inbox.finish(event,"READY");
  ok(inbox.submit("defer","a","payload").equals("READY"),"resubmission after backoff preserves original due time");
  inbox.submit("next","b","payload2");var next=inbox.claim();
  ok(next.id().equals("next"),"deferred event does not block next due event");
  inbox.finish(next,"DONE");
 }
}
