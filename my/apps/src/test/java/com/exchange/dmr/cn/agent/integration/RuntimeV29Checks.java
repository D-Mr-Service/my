package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.role.*;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.history.AutomaticReview;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Checks actual model requests; no external services or provider charges. */
public final class RuntimeV29Checks {
 private static int passed;
 private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);passed++;System.out.println("PASS V29 "+label);}
 private static Model.Reply done(){return new Model.Reply(Json.write(Json.map("action","COMPLETE","name","","args",Json.map("answer","fixture done"),"note","")),100,30,"stop","fixture");}
 public static void main(String[] args)throws Exception{
  PromptResolver.initialize();
  String core=SystemKnowledge.CORE,full=SystemKnowledge.DETAILS;
  check(Arrays.stream(ManagedSchema.Type.values()).allMatch(t->core.contains(t.name()+"="+t.sql)),"physical SQL type mapping derived from actual Java enum");
  check(core.contains(ManagedSchema.SCHEMA+"."+ManagedSchema.businessTable("t"))&&core.contains("db.columns physical schema/table")&&core.contains("db.alter_column confirm=column"),"physical table mapping and DDL usage described");
  check(Arrays.stream(ManagedRecords.Kind.values()).allMatch(k->full.contains(k.name().toLowerCase(Locale.ROOT)))&&full.contains("checkpoint(task_id,seq,payload)")&&full.contains("business_outbox(table_name,row_id,version,operation,updated_at"),"fixed storage dictionary includes all managed record kinds and runtime tables");
  check(full.contains("redis.info requires section")&&full.contains("redis.scan requires count")&&full.contains("amqp.queue_info requires queue")&&full.contains("Actual custom business schemas and domain meaning require real metadata"),"tool usage and unknown custom business semantics separated");
  for(var role:List.of(AgentRole.LEGACY,AgentRole.INTERACTION,AgentRole.TASK)){
   var small=PromptResolver.system(role,8192);var large=PromptResolver.system(role,65536);
   check(small.contains(core)&&!small.contains(full)&&large.contains(core)&&large.contains(full)&&PromptResolver.isActionSystem(small)&&PromptResolver.isActionSystem(large),role+" immutable compact/full prompts recognized by native protocol");
  }
  check(!PromptResolver.isActionSystem(PromptResolver.system(AgentRole.TASK)+" untrusted override")&&!PromptResolver.isActionSystem("Translate plain text")&&!PromptResolver.isActionSystem(AutomaticReview.SYSTEM),"exact action prompt recognition; no native action promotion for review/translation/modified text");
  var guard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));
  var protectedRequest=guard.request(new Model.Request(PromptResolver.system(AgentRole.TASK,65536),Json.write(Json.map("apiKey","fixture-secret-never-send","goal","read")),512));
  check(protectedRequest.system().contains(full)&&!protectedRequest.context().contains("fixture-secret-never-send"),"trusted static reference does not bypass dynamic redaction");
  var review=AutomaticReview.prepare("Review field mapping","Target type matched",Map.of(),List.of(),new ModelBinding(q->done(),8192,512),30000,guard.policy());
  check(review!=null&&review.request().system().contains("INTEGER=bigint")&&!PromptResolver.isActionSystem(review.request().system())&&guard.request(review.request()).system().equals(review.request().system()),"independent review knows logical mapping but remains non-action text");
  Path dir=Files.createTempDirectory("agent-v29-");
  try{
   for(int window:List.of(8192,32768)){
    var calls=new AtomicInteger();Model m=q->{calls.incrementAndGet();if(!q.system().contains(core)||!q.context().contains("exact owner goal")||q.system().contains("owner override sentinel"))throw new AssertionError("missing immutable core or goal");if(q.system().contains(full)!=(window>=16384)||RequestBudget.reserve(q.system(),q.context(),q.maxOutputTokens())>window)throw new AssertionError("incorrect knowledge tier or budget");return done();};
    var observer=new RuntimeObserver(){public AgentRole rootRole(){return AgentRole.TASK;}public Map<String,Object> configuration(AgentRole r,String goal){return Map.of("personality","owner override sentinel","prompts","owner override sentinel");}public AiDataGuard.Policy dataPolicy()throws Exception{return guard.policy();}};
    var rt=new AgentRuntime(m,new CapabilityRegistry(),new SkillCatalog((SkillCatalog.Source)Map::of),new AgentRuntime.Limits(window,512,10,100000,60),()->false,observer);
    var result=rt.run(dir.resolve("window-"+window),"exact owner goal");check(result.status().equals("COMPLETE")&&calls.get()==1&&result.calls()==1&&result.tokens()==130,"actual runtime auto-injection at window "+window+", no additional model call or owner setup");
   }
  }finally{try(var files=Files.walk(dir)){for(Path f:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(f);}}
  System.out.println("V29 PASS "+passed);
  com.exchange.dmr.cn.agent.persistence.schema.RuntimeV29CatalogChecks.main(new String[0]);
 }
}
