package com.exchange.dmr.cn.agent.runtime;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.runtime.checkpoint.Journal;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import java.nio.file.*;import java.util.*;import java.util.concurrent.atomic.AtomicInteger;

/** Runs with just JDK 21; fake model, real registry, real files, real checkpoint writes. */
public final class AgentRuntimeChecks {
 static int passed;
 static Path root;
 static AgentRuntime.Limits normal=new AgentRuntime.Limits(16384,1024,12,100000,120);
 static void check(boolean b,String message){if(!b)throw new AssertionError(message);}
 static String action(String kind,String name,Map<String,Object> args,String note){return Json.write(Json.map("action",kind,"name",name,"args",args,"note",note));}
 static Model.Reply reply(String s){return new Model.Reply(s,100,50,"stop","fixture");}
 static String complete(){return action("COMPLETE","",Json.map("answer","done"),"done");}
 static String search(){return action("SEARCH_TOOL","",Json.map("query","file"),"discover workspace tools");}
 static void pass(String n){passed++;System.out.println("PASS "+n);}
 static CapabilityRegistry registry(Path ws)throws Exception{var r=new CapabilityRegistry();r.discover(ws);return r;}
 static AgentRuntime runtime(Model model,CapabilityRegistry registry,AgentRuntime.Limits limits)throws Exception{return new AgentRuntime(model,registry,new SkillCatalog(root.resolve("skills")),limits);}
 static void demo()throws Exception{
  Path dir=root.resolve("demo"), ws=dir.resolve("workspace"), state=dir.resolve("state");var registry=registry(ws);AtomicInteger n=new AtomicInteger();
  String marker="unique-marker-only-in-first-tool-result";
  registry.register(new Tool(){public String id(){return "fixture.checkpoint";}public String description(){return "Inspect persisted model response";}public Map<String,String> arguments(){return Map.of();}public String execute(Map<String,String>a)throws Exception{try(var files=Files.list(state)){check(files.filter(p->p.toString().endsWith(".json")).anyMatch(p->{try{return Files.readString(p).contains("fixture.checkpoint")&&Files.readString(p).contains("RESPONSE");}catch(Exception e){throw new RuntimeException(e);}}),"response must be durable before tool runs");}return marker;}});
  Model model=r->{int i=n.getAndIncrement();return reply(switch(i){case 0->search();case 1->{check(r.context().contains("file.create"),"auto registered tool visible");yield action("CALL_TOOL","fixture.checkpoint",Map.of(),"inspect checkpoint");}case 2->{check(r.context().contains(marker),"tool observation visible");yield action("CALL_TOOL","file.create",Json.map("path","answer.txt","content","hello"),"checkpoint observed, create file");}case 3->{check(!r.context().contains(marker),"full history not replayed");check(r.context().contains("Created answer.txt"),"latest result visible");yield action("CALL_TOOL","file.read",Json.map("path","answer.txt"),"created file");}case 4->{check(r.context().contains("hello"),"real file read");yield complete();}default->throw new AssertionError("unexpected call");});};
  var rt=runtime(model,registry,normal);var result=rt.run(state,"create and read answer.txt");check(result.status().equals("COMPLETE")&&result.calls()==5&&result.tokens()==750,"completion/usage");check(Files.readString(ws.resolve("answer.txt")).equals("hello"),"file result");var again=rt.run(state,null);check(again.calls()==5&&n.get()==5,"completed task does not replay");pass("end-to-end, automatic SPI, checkpoint-before-tool, bounded history, no completed replay");
 }
 static void limits()throws Exception{
  var r=registry(root.resolve("limits-ws"));AtomicInteger count=new AtomicInteger();Model model=req->{count.incrementAndGet();return reply(search());};
  var a=runtime(model,r,new AgentRuntime.Limits(16384,1024,12,100,120)).run(root.resolve("budget"),"test");check(a.status().equals("BLOCKED")&&count.get()==0,"budget zero send");pass("insufficient budget prevents send");
  a=runtime(model,r,new AgentRuntime.Limits(4096,1024,12,100000,120)).run(root.resolve("overflow"),"中".repeat(1800));check(a.status().equals("BLOCKED")&&count.get()==0,"oversized goal zero send");pass("context overflow blocks before model");
  a=runtime(model,r,new AgentRuntime.Limits(16384,1024,1,100000,120)).run(root.resolve("calls"),"test");check(a.calls()==1&&count.get()==1&&a.status().equals("BLOCKED"),"call limit");pass("root call limit");
  count.set(0);a=runtime(model,r,normal).run(root.resolve("repeat"),"test");check(a.calls()==3&&count.get()==3&&a.status().equals("BLOCKED"),"repeat guard");pass("repeated action stops after 3 model calls");
 }
 static void failures()throws Exception{
  var r=registry(root.resolve("failure-ws"));AtomicInteger count=new AtomicInteger();
  Model bad=req->{count.incrementAndGet();throw new java.io.IOException("simulated ambiguous send");};var rt=runtime(bad,r,normal);Path state=root.resolve("unknown");var a=rt.run(state,"test");check(a.status().equals("BLOCKED")&&a.calls()==1,"unknown");check(rt.run(state,null).calls()==1&&count.get()==1,"unknown no replay");try(Journal j=new Journal(state)){check(Json.num(j.last(),"reserved")>0,"unknown reservation retained");}pass("unknown model outcome retained and never blindly retried");
  Path ws=root.resolve("failure-ws");String call=action("CALL_TOOL","file.create",Json.map("path","never.txt","content","bad"),"test");a=runtime(req->new Model.Reply(call,100,50,"length","fixture"),r,normal).run(root.resolve("truncated"),"test");check(a.status().equals("BLOCKED")&&!Files.exists(ws.resolve("never.txt")),"truncation no effect");pass("truncated model response cannot execute tool");
  a=runtime(req->new Model.Reply(call,100,2048,"stop","fixture"),r,normal).run(root.resolve("overusage"),"test");check(a.status().equals("BLOCKED")&&!Files.exists(ws.resolve("never.txt")),"actual over usage");pass("reported output beyond reservation blocks action");
  a=runtime(req->reply("not JSON"),r,normal).run(root.resolve("badjson"),"test");check(a.status().equals("BLOCKED"),"invalid json");pass("invalid action rejected");
  try{r.execute("file.read",Json.map("path","../secret"));throw new AssertionError("traversal allowed");}catch(IllegalArgumentException expected){}try{r.execute("file.read",Json.map("path","x","unexpected","x"));throw new AssertionError("unexpected allowed");}catch(IllegalArgumentException expected){}pass("tool schema and path traversal rejected");
 }
 static void deadlineAndToolFailure()throws Exception{
  var r=registry(root.resolve("deadline-ws"));AtomicInteger count=new AtomicInteger();
  Model slow=req->{count.incrementAndGet();Thread.sleep(5000);return reply(complete());};
  var rt=runtime(slow,r,new AgentRuntime.Limits(16384,1024,12,100000,1));Path state=root.resolve("deadline-state");long start=System.nanoTime();var a=rt.run(state,"deadline");check(a.status().equals("BLOCKED")&&a.calls()==1&&(System.nanoTime()-start)<3_000_000_000L,"deadline interrupt");check(rt.run(state,null).calls()==1&&count.get()==1,"no retry after deadline");pass("deadline bounds waiting; no automatic resend");
  AtomicInteger invoked=new AtomicInteger();r.register(new Tool(){public String id(){return "fixture.unknown";}public String description(){return "Simulate uncertain tool failure";}public Map<String,String> arguments(){return Map.of();}public String execute(Map<String,String>a)throws Exception{invoked.incrementAndGet();throw new java.io.IOException("uncertain effect");}});
  rt=runtime(req->reply(action("CALL_TOOL","fixture.unknown",Map.of(),"call")),r,normal);state=root.resolve("unknown-live-tool");a=rt.run(state,"call tool");check(a.status().equals("BLOCKED")&&a.calls()==1&&invoked.get()==1,"unknown tool stopped");rt.run(state,null);check(invoked.get()==1,"no tool replay");pass("tool failure stops task rather than blindly retrying side effects");
 }
 static void recover()throws Exception{
  Path ws=root.resolve("recover-ws"),state=root.resolve("recover-state");var r=registry(ws);var rt=runtime(req->reply(complete()),r,normal);
  // Simulate process crash after a valid response was persisted, before tool intent.
  Map<String,Object> s=Json.map("goal","recover","phase","RESPONSE","calls",1L,"tokens",150L,"note","","observation","","lastAction","","repeat",0L,"deadline",System.currentTimeMillis()+60000,"limits",normal.toString(),"response",action("CALL_TOOL","file.create",Json.map("path","recovered.txt","content","ok"),"recover"));
  try(Journal j=new Journal(state)){j.save(s);}var a=rt.run(state,null);check(a.status().equals("COMPLETE")&&Files.readString(ws.resolve("recovered.txt")).equals("ok")&&a.calls()==2,"resume saved reply");pass("resume persisted response without repeating model request");
  Path unknown=root.resolve("unknown-tool");s.put("phase","TOOL_PENDING");s.put("response",action("CALL_TOOL","file.create",Json.map("path","duplicate.txt","content","no"),"unknown"));try(Journal j=new Journal(unknown)){j.save(s);}a=rt.run(unknown,null);check(a.status().equals("BLOCKED")&&!Files.exists(ws.resolve("duplicate.txt")),"unknown tool no replay");pass("pending tool is not replayed after restart");
  Path pending=root.resolve("pending-model");s.put("phase","MODEL_PENDING");try(Journal j=new Journal(pending)){j.save(s);}a=rt.run(pending,null);check(a.status().equals("BLOCKED")&&a.calls()==1,"pending model no replay");pass("pending model is not replayed after restart");
 }
 static void history()throws Exception{
  Path state=root.resolve("history-state");var r=registry(root.resolve("history-ws"));AtomicInteger calls=new AtomicInteger();
  r.register(new Tool(){public String id(){return "fixture.large";}public String description(){return "Long result";}public Map<String,String> arguments(){return Map.of();}public String execute(Map<String,String>a){return "large-marker-"+"x".repeat(15000);}});
  Model m=req->{int n=calls.getAndIncrement();return reply(switch(n){case 0->action("CALL_TOOL","fixture.large",Map.of(),"read long result");case 1->{check(req.context().contains("RESULT_TOO_LARGE")&&!req.context().contains("large-marker"),"large result not put into context");var c=Json.obj(Json.parse(req.context()));yield action("READ_RESULT","",Json.map("id",c.get("lastResultId").toString(),"offset","0","limit","64"),"page result");}case 2->{check(req.context().contains("large-marker"),"historical result page visible");yield complete();}default->throw new AssertionError();});};
  var result=runtime(m,r,new AgentRuntime.Limits(8192,1024,12,100000,120)).run(state,"read a large result");check(result.status().equals("COMPLETE")&&result.calls()==3,"history recovery");pass("large tool result is stored and paged on demand without context overflow");
 }
 static void connectors()throws Exception{
  Path dir=root.resolve("connector-manifests");Files.createDirectories(dir);
  var manifest=Json.map("id","external.search","description","Approved external search","url","https://example.com/search","method","GET","query",Json.map("q","search term"),"tokenEnv","");Files.writeString(dir.resolve("search.json"),Json.write(manifest));
  var discovered=com.exchange.dmr.cn.agent.tool.http.ManifestHttpToolProvider.discover(dir);check(discovered.size()==1,"manifest discovered");var registry=registry(root.resolve("connector-ws"));registry.register(discovered.getFirst());check(registry.search("external").contains("external.search"),"registered");check(discovered.getFirst().arguments().keySet().equals(Set.of("q")),"schema bound");
  manifest.put("method","POST");Files.writeString(dir.resolve("bad.json"),Json.write(manifest));try{com.exchange.dmr.cn.agent.tool.http.ManifestHttpToolProvider.discover(dir);throw new AssertionError("write connector enabled");}catch(IllegalArgumentException expected){}
  pass("approved API manifests auto-discovered; unsafe write connector rejected (no live HTTP)");
 }
 static void skills()throws Exception{
  Path skill=root.resolve("skills/sample");Files.createDirectories(skill);Files.writeString(skill.resolve("SKILL.md"),"# sample skill\nunique detailed content");var c=new SkillCatalog(root.resolve("skills"));check(c.search("sample").contains("sample")&&!c.search("sample").contains("unique detailed"),"lazy summary");check(c.load("sample").contains("unique detailed"),"load");pass("skills automatically discovered; full content loaded only on demand");
 }
 public static void main(String[]args)throws Exception{root=Files.createTempDirectory("agent-checks-");try{demo();limits();failures();deadlineAndToolFailure();recover();history();connectors();skills();System.out.println("TOTAL PASS "+passed);}finally{try(var paths=Files.walk(root)){for(Path p:paths.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(p);}}}
}
