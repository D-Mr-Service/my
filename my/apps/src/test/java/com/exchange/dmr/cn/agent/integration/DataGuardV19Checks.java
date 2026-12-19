package com.exchange.dmr.cn.agent.integration;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.persistence.record.*;
import com.exchange.dmr.cn.agent.budget.global.DurableModelBudget;
import com.exchange.dmr.cn.agent.runtime.checkpoint.Journal;
import com.exchange.dmr.cn.agent.runtime.history.*;
import com.exchange.dmr.cn.agent.runtime.*;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.*;
import java.nio.file.*;import java.util.*;import java.util.concurrent.atomic.*;
public final class DataGuardV19Checks {
 private static int passed;
 private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);System.out.println("PASS V19 "+name);passed++;}
 private static String secret="fixture-value-987654";
 private static AiDataGuard.Policy policy(long v,String... names){return new AiDataGuard.Policy(new RedactionRules.Snapshot(v,List.of(names)));}
 private static boolean hidden(String text){return !text.contains(secret);}
 private static String action(String a,String name,Map<String,Object> args){return Json.write(Json.map("action",a,"name",name,"args",args,"note",""));}
 public static void main(String[] ignored)throws Exception{
  var p=policy(1,"customer_pin");String nested=Json.write(Json.map("normal","ok","customerPin",secret,"nested",Json.map("API-KEY",secret),"copy",secret));String filtered=p.filter(nested);check(hidden(filtered)&&filtered.contains("ok")&&filtered.contains("REDACTED"),"recursive custom and built-in fields plus duplicate aliases");check(nested.contains(secret),"raw input is unchanged");
  check(hidden(p.filter(Json.write(Json.map("name","customer_pin","value",secret,"other",secret)))) ,"name/value records");
  check(hidden(p.filter(Json.write(Json.map("data",Json.write(Json.map("customer_pin",secret)))))) ,"nested encoded JSON string");
  check(hidden(p.filter("configuration customer_pin="+secret)),"plain assignment");
  check(hidden(p.filter("history {\\\"customer_pin\\\":\\\""+secret+"\\\"}")),"escaped field inside history text");
  check(hidden(p.filter(Json.write(List.of("customer_pin",secret,"safe","ok")))),"alternating key/value array");
  check(hidden(p.tool("redis.get",Json.map("key","production:customer_pin"),Json.write(secret))),"Redis scalar source provenance");
  check(hidden(p.tool("redis.hget",Json.map("key","accounts","field","customerPin"),Json.write(secret))),"Redis hash field source provenance");
  String hash=p.tool("redis.hscan",Map.of(),Json.write(List.of("0",List.of("customer_pin",secret,"name","ok"))));check(hidden(hash)&&hash.contains("ok"),"Redis HSCAN pair shape");
  String payload=Json.write(Json.map("bodyBase64",Base64.getEncoder().encodeToString(nested.getBytes(java.nio.charset.StandardCharsets.UTF_8))));String mq=p.tool("amqp.receive",Map.of(),payload);check(hidden(mq)&&!mq.contains((String)Json.obj(Json.parse(payload)).get("bodyBase64"))&&mq.contains("ok"),"RabbitMQ strict UTF-8 body decode and filter");
  check(hidden(p.tool("knowledge.read",Map.of(),Json.write(Json.map("text",secret,"offset",10L)))),"pre-sliced knowledge output withheld");
  check(hidden(p.filter(Json.write(Json.map("bodyBase64",secret)))),"opaque generic payload withheld");
  var f=new ManagedRecordsFixture();var schema=new ManagedSchema(f::open);var records=new ManagedRecords(schema,"one");var rules=new RedactionRules(records);check(rules.snapshot().revision()==0,"default built-ins without custom record");rules.replace(0,List.of("customer_pin"));check(rules.snapshot().revision()==1&&new RedactionRules(new ManagedRecords(schema,"two")).snapshot().keys().isEmpty(),"durable tenant scoped rule and restart lookup");try{rules.replace(0,List.of());throw new AssertionError();}catch(IllegalArgumentException e){check(e.getMessage().equals("REVISION_CONFLICT"),"rule edit compare-and-set");}
  var guard=new AiDataGuard(rules::snapshot);var sends=new AtomicInteger();Model target=r->{sends.incrementAndGet();if(r.context().contains(secret))throw new AssertionError("wire secret");return new Model.Reply("ok",1,1,"stop","fixture");};var budget=new DurableModelBudget(records,1000000,100,guard).wrap(target);budget.call(new Model.Request("system",nested,128));check(sends.get()==1,"guarded budget reaches provider with safe context");
  try{budget.call(new Model.Request("system",nested,128,0));throw new AssertionError();}catch(AiDataGuard.Denied e){check(sends.get()==1,"stale policy revision prevents send");}
  var outage=new DurableModelBudget(records,1000000,100,new AiDataGuard(()->{throw new java.sql.SQLException("fixture outage");})).wrap(target);try{outage.call(new Model.Request("system",nested,128));throw new AssertionError();}catch(AiDataGuard.Denied e){check(sends.get()==1,"rule store failure fail closed before model");}
  var dir=Files.createTempDirectory("guard-v19-");try(var j=new Journal(dir)){String raw=Json.write(Json.map("padding","a".repeat(8170),"customer_pin",secret,"tail","ok"));var state=Json.map("activeTask","root","publicAction",Json.map("name","db.get","args",Map.of()),"lastOutcome",Json.map("status","RETURNED"));ResultArchive.commit(j,state,raw,"CALL_TOOL","db.get");String id=String.valueOf(state.get("lastResultId"));var all=new StringBuilder();int offset=0;for(int i=0;i<100;i++){var page=Json.obj(Json.parse(ResultArchive.readProtected(j,id,""+offset,"2000",false,p)));all.append(page.get("text"));offset=((Number)page.get("nextOffset")).intValue();if(offset==((Number)page.get("totalChars")).intValue())break;}check(hidden(all.toString())&&all.toString().contains("ok"),"full archive filtered before any page boundary");var original=new StringBuilder();for(int o=0;o<raw.length();){var page=Json.obj(Json.parse(ResultArchive.read(j,id,""+o,"2000")));original.append(page.get("text"));o=((Number)page.get("nextOffset")).intValue();}check(original.toString().equals(raw),"raw archive preserved exactly");}
  var old=Json.map("lastKind","READ_RESULT","protectedPage",1L);check(ResultArchive.protectObservation(old,secret,policy(2,"customer_pin")).equals(AiDataGuard.WITHHELD),"old policy page is withheld after rule update");
  // The actual runtime calls a tool using its original arguments; next model receives a safe view.
  var registry=new CapabilityRegistry();var toolSeen=new AtomicReference<String>();registry.register(Tools.of("redis.get","fixture read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->{toolSeen.set(a.get("key"));return Json.write(secret);}));var calls=new AtomicInteger();Model script=r->{int i=calls.incrementAndGet();if(r.context().contains(secret))throw new AssertionError("runtime leaked secret");return new Model.Reply(i==1?action("CALL_TOOL","redis.get",Json.map("key","customer_pin")):action("COMPLETE","",Json.map("answer","finished")),1,1,"stop","fixture");};var runtime=new AgentRuntime(script,registry,new SkillCatalog(()->Map.of()),new AgentRuntime.Limits(16384,1024,8,100000,60),()->false,new RuntimeObserver(){public AiDataGuard.Policy dataPolicy(){return policy(1,"customer_pin");}});var runDir=Files.createTempDirectory("guard-runtime-");var result=runtime.run(runDir,"read the configured value without showing it");check(result.status().equals("COMPLETE")&&"customer_pin".equals(toolSeen.get())&&calls.get()==2,"runtime raw tool execution and filtered next model request");check(((Number)result.evidenceReview().get("toolReturned")).longValue()==1&&"NOT_ESTABLISHED".equals(result.evidenceReview().get("coverage")),"deterministic review does not equate RETURNED to business PASS");
  System.out.println("V19 PASS "+passed);
 }
}
