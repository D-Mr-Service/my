package com.exchange.dmr.cn.agent.persistence.schema;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.middleware.ManagedMiddleware;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.role.*;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.runtime.service.ManagedAgentService;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real registry and DDL contract fixture; does not connect to production middleware. */
public final class RuntimeV29CatalogChecks {
 private static int passed;
 private static void check(boolean ok,String label){if(!ok)throw new AssertionError(label);passed++;System.out.println("PASS V29 "+label);}
 private static Map<String,Object> entry(List<?> items,String id){return items.stream().map(Json::obj).filter(t->id.equals(t.get("id"))).findFirst().orElseThrow();}
 public static void main(String[] args)throws Exception{
  var fixture=new ManagedSchemaChecks.Fixture();
  var privateFixtureValue="fixture-config-value-not-model-data-029";
  var props=Map.of("spring.data.redis.host","localhost","spring.elasticsearch.uris","http://127.0.0.1:9200","spring.rabbitmq.host","localhost","spring.rabbitmq.password",privateFixtureValue,"spring.data.redis.password",privateFixtureValue);
  var tools=new ArrayList<Tool>(ManagedMiddleware.tools((k,d)->props.getOrDefault(k,d),"default",true));
  var inbox=new com.exchange.dmr.cn.agent.tool.rabbitmq.DurableMessageInbox(new com.exchange.dmr.cn.agent.persistence.record.ManagedRecords(new ManagedSchema(fixture::open),"default"),new com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointCipher(privateFixtureValue,"default"),"default");
  for(boolean business:List.of(false,true))tools.addAll(new com.exchange.dmr.cn.agent.tool.rabbitmq.AmqpTools("localhost",5672,"fixture",privateFixtureValue,"/",business?"agent-business.default":"agent.default","","fixture",false,true).durableTools(inbox,business));
  try(var service=new ManagedAgentService(fixture::open,"default",tools)){
   int sqlBefore=fixture.sql.size();int count=service.initializeBuiltinReference();
   var registry=service.registry("system-reference-test");var metadata=registry.builtinReference();
   check(count==metadata.size()&&count==137&&fixture.sql.size()==sqlBefore,"startup constructs complete actual static tool catalog without middleware or database queries ("+count+" tools in fixture)");
   check(ManagedSchema.fixedTables().size()==22&&ManagedSchema.fixedTables().keySet().equals(fixture.tables.keySet()),"all 22 startup managed tables in one DDL/knowledge definition");
   boolean all=true;for(var t:ManagedSchema.fixedTables().values()){
    var expected=new LinkedHashMap<String,String>();for(var f:t.fields())expected.put(f.name(),f.type().sql);
    all&=expected.equals(fixture.tables.get(t.name()))&&t.primaryKey().equals(fixture.keys.get(t.name()))&&SystemKnowledge.STORAGE_TYPES.contains(t.name()+"(");
   }
   check(all,"all fixed columns, physical SQL types and primary keys match actual emitted startup DDL");
   check(SystemKnowledge.STORAGE_TYPES.contains("pa_auth_secure(id smallint primary key fixed 1,payload bytea not null encrypted state)")&&SystemKnowledge.STORAGE_TYPES.contains("credentials JSON"),"authorization table and protected configuration field definitions only, no record contents");
   var schemas=entry(metadata,"db.all_tables");var fields=(List<?>)schemas.get("arguments");
   check(fields.stream().map(Json::obj).anyMatch(a->"schema".equals(a.get("argument"))&&Boolean.TRUE.equals(a.get("required")))&&fields.stream().map(Json::obj).anyMatch(a->"offset".equals(a.get("argument"))&&Boolean.FALSE.equals(a.get("required"))&&((Number)a.get("default")).intValue()==0),"automatic tool metadata carries required fields and numeric defaults");
   check(Boolean.TRUE.equals(entry(metadata,"runtime.health").get("readWorkflow"))&&Boolean.FALSE.equals(entry(metadata,"amqp.queue").get("readWorkflow"))&&Boolean.TRUE.equals(entry(metadata,"redis.health").get("readWorkflow")),"automatically indicates exact read-only workflow eligibility");
   check(SystemKnowledge.BUILTIN_SKILLS.size()==22&&SystemKnowledge.BUILTIN_SKILLS.keySet().containsAll(Set.of("database-schema","calculator","web-research")),"all 21 built-in skill texts loaded automatically from real catalog");
   var guard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));
   Path dir=Files.createTempDirectory("v29-catalog-");
   try{
    for(int window:List.of(8192,32768,131072)){
     var calls=new AtomicInteger();var captured=new java.util.concurrent.atomic.AtomicReference<Model.Request>();
     Model model=q->{calls.incrementAndGet();captured.set(q);return new Model.Reply("{\"action\":\"COMPLETE\",\"name\":\"\",\"args\":{\"answer\":\"fixture\"},\"note\":\"\"}",100,20,"stop","fixture");};
     var observer=new RuntimeObserver(){public AgentRole rootRole(){return AgentRole.TASK;}public boolean builtinKnowledge(){return true;}public AiDataGuard.Policy dataPolicy()throws Exception{return guard.policy();}};
     var r=new AgentRuntime(model,registry,new SkillCatalog((SkillCatalog.Source)Map::of),new AgentRuntime.Limits(window,512,5,300000,60),()->false,observer).run(dir.resolve("w"+window),"Inspect db.ensure_table and PostgreSQL field types");
     var q=captured.get();check(r.status().equals("COMPLETE")&&calls.get()==1&&q.system().contains("INTEGER=64-bit bigint")&&q.context().contains("Inspect db.ensure_table")&&RequestBudget.reserve(q.system(),q.context(),q.maxOutputTokens())<=window,"actual managed-style request with fixed knowledge and no extra calls at window "+window);
     var ctx=Json.obj(Json.parse(q.context()));
     if(window==131072){
      var contracts=(List<?>)ctx.get("builtinToolContracts");var ids=(List<?>)ctx.get("builtinToolIds");
      check(contracts!=null&&contracts.size()<=8&&ids!=null&&ids.size()==count&&metadata.size()==count&&SystemKnowledge.BUILTIN_SKILLS.size()==22&&SystemKnowledge.BUILTIN_SKILLS.containsKey("calculator")&&SystemKnowledge.BUILTIN_SKILLS.containsKey("web-research")&&!q.system().contains(privateFixtureValue)&&!q.context().contains(privateFixtureValue)&&RequestBudget.reserve(q.system(),q.context(),q.maxOutputTokens())<=24000,"V30 supersedes full per-request injection: complete startup catalog, bounded request and no configuration values");
      var c=entry(contracts,"db.ensure_table");check(((List<?>)c.get("arguments")).stream().map(Json::obj).anyMatch(a->"fields".equals(a.get("argument")))&&q.context().contains("db.ensure_table"),"relevant exact schema contract injected before model asks for it");
     }
    }
   }finally{try(var files=Files.walk(dir)){for(Path f:files.sorted(Comparator.reverseOrder()).toList())Files.deleteIfExists(f);}}
   var branch=registry.readOnlySnapshot();var branchMetadata=branch.builtinReference();check(branchMetadata.size()<metadata.size()&&branchMetadata.stream().allMatch(t->"READ_ONLY".equals(t.get("effect")))&&branchMetadata.stream().noneMatch(t->"db.ensure_table".equals(t.get("id"))),"read-only branch metadata matches actual capabilities, not a write-enabled startup list");
   registry.setGate(id->!id.equals("db.ensure_table"));check(registry.builtinReference().stream().noneMatch(t->"db.ensure_table".equals(t.get("id"))),"metadata cache respects live capability gate");
   var dynamicCalls=new AtomicInteger();registry.setRefresh(()->{dynamicCalls.incrementAndGet();return List.of();});registry.builtinReference();check(dynamicCalls.get()==0,"reference injection never refreshes external connectors implicitly");
  }
  System.out.println("V29 CATALOG PASS "+passed);
 }
}
