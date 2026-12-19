package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.tool.workspace.DatabaseWorkspaceTools;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy;
import com.exchange.dmr.cn.agent.role.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Local deterministic checks: no external model, no real Redis or PostgreSQL. */
public final class RuntimeV21Checks {
 private static int passed;
 private static void check(boolean ok,String name){if(!ok)throw new AssertionError(name);passed++;System.out.println("PASS V21 "+name);}
 @FunctionalInterface interface Attempt {void run()throws Exception;}
 private static boolean noEffect(Attempt action,String code)throws Exception{try{action.run();return false;}catch(RepairPolicy.NoEffect e){return code.equals(e.code());}}
 private static boolean denied(Attempt action)throws Exception{try{action.run();return false;}catch(AiDataGuard.Denied e){return true;}}
 private static AiDataGuard guard(){return new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of("private_pin")));}
 public static void main(String[] args)throws Exception{
  passed=0;String secret="v21-hidden-value-@%";var guard=guard();
  String view=guard.filter(Json.write(Json.map("api_key",secret,"description","ordinary text")));
  check(!view.contains(secret)&&view.contains("ordinary text"),"structured secret masked without losing unrelated field");
  check(!guard.filter(Json.write(Json.map("unlabelled",secret))).contains(secret),"known secret tracked across fresh policy objects");
  check(guard.filter("prefix "+secret+" suffix").equals(AiDataGuard.MASK),"known alias masked in later plain text");
  check(guard.filter(Base64.getEncoder().encodeToString(secret.getBytes(StandardCharsets.UTF_8))).equals(AiDataGuard.MASK),"complete Base64 of known secret masked");
  check(guard.filter(java.net.URLEncoder.encode(secret,StandardCharsets.UTF_8)).equals(AiDataGuard.MASK),"URL-encoded known secret masked");
  check(!guard.request(new Model.Request("Summarize evidence",Json.write(Json.map("unlabelled",secret)),128)).context().contains(secret),"model request guard shares aliases");
  check(guard().filter(Json.write(Json.map("unlabelled",secret))).contains(secret),"registry is per service instance, not a static plaintext singleton");
  String scalar="fixture-private-redis-value";guard.policy().tool("redis.get",Json.map("key","prod:api_key"),Json.write(scalar));
  check(!guard.filter(Json.write(Json.map("renamed",scalar))).contains(scalar),"sensitive scalar Redis selector tracked across later payloads");
  var overflow=guard();for(int i=0;i<513;i++)overflow.filter(Json.write(Json.map("api_key","fixture-unique-secret-"+i)));check(denied(()->overflow.request(new Model.Request("Summarize","ordinary request",128))),"bounded registry overflow blocks model send instead of silent eviction");
  check(InteractionAgent.permits("CALL_TOOL")&&InteractionAgent.permits("LOAD_SKILL")&&InteractionAgent.permits("RUN_READ_WORKFLOW"),"interaction role can execute registered capabilities directly");
  check(MemoryResolver.allowed(AgentRole.TASK,Map.of("audience","interaction"))&&MemoryResolver.allowed(AgentRole.INTERACTION,Map.of("audience","task")),"single owner shares relevant memory across execution roles");
  var registry=new CapabilityRegistry();Map<String,String> redis=new HashMap<>();redis.put("source:api_key",secret);var writes=new AtomicInteger();var reads=new AtomicInteger();
  registry.register(Tools.of("redis.get","fixture read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->{reads.incrementAndGet();return Json.write(redis.get(a.get("key")));}));
  registry.register(Tools.of("redis.set","fixture write",Map.of("key","key","value","value","ttl","ttl"),Tool.Effect.WRITE,a->{writes.incrementAndGet();redis.put(a.get("key"),a.get("value"));return Json.write("OK");}));
  var vault=new SecretReferenceVault(guard);String result=vault.copyDirect("task1","source:api_key","target:api_key","60",registry);
  check(secret.equals(redis.get("target:api_key"))&&writes.get()==1&&reads.get()==2&&result.contains("REDIS_VALUE_MATCHED_BY_READBACK")&&!result.contains(secret),"direct Java copy needs no manual grant, uses actual destination readback and hides raw value");
  check(noEffect(()->vault.copyDirect("task1","source:api_key","ordinary","60",registry),"REFERENCE_INPUT_INVALID")&&writes.get()==1,"non-sensitive destination rejected before any write");
  check(noEffect(()->vault.copyDirect("task1","source:api_key","target:api_key","abc",registry),"REFERENCE_INPUT_INVALID")&&writes.get()==1,"invalid TTL is a proven no-effect error");
  var bad=new CapabilityRegistry();var attempts=new AtomicInteger();bad.register(Tools.of("redis.get","fixture read",Map.of("key","key"),Tool.Effect.READ_ONLY,a->Json.write(a.get("key").startsWith("source")?secret:"different")));
  bad.register(Tools.of("redis.set","fixture write",Map.of("key","key","value","value","ttl","ttl"),Tool.Effect.WRITE,a->{attempts.incrementAndGet();return Json.write("OK");}));
  String ref=Json.str(vault.create("task1","source:api_key","target:api_key",60),"reference");boolean unknown=false;try{vault.copy("task1",ref,bad);}catch(IllegalStateException e){unknown="SECRET_COPY_VERIFICATION_UNKNOWN".equals(e.getMessage());}
  check(unknown&&attempts.get()==1,"successful SET without matching destination readback is not verified");
  check(noEffect(()->vault.copy("task1",ref,bad),"REFERENCE_UNAVAILABLE")&&attempts.get()==1,"uncertain write cannot replay consumed reference");
  String before="class Demo { int n = 1; }",sha=DatabaseWorkspaceTools.digest(before);
  check(DatabaseWorkspaceTools.replaceExact(before,sha,"n = 1","n = 2").equals("class Demo { int n = 2; }"),"exact code replacement changes only requested literal");
  check(noEffect(()->DatabaseWorkspaceTools.replaceExact(before,"stale","n = 1","n = 2"),"FILE_REVISION_CONFLICT"),"stale file revision rejected without effect");
  check(noEffect(()->DatabaseWorkspaceTools.replaceExact("aa aa",DatabaseWorkspaceTools.digest("aa aa"),"aa","bb"),"FILE_MATCH_NOT_UNIQUE"),"ambiguous replacement rejected without effect");
  check(noEffect(()->DatabaseWorkspaceTools.replaceExact(before,sha,"missing","x"),"FILE_MATCH_NOT_UNIQUE"),"missing match rejected without effect");
  check(noEffect(()->DatabaseWorkspaceTools.replaceExact(before,sha,"","x"),"FILE_EMPTY_MATCH"),"empty code match rejected");
  check(noEffect(()->DatabaseWorkspaceTools.replaceExact(before,sha,"n = 1","x".repeat(65537)),"FILE_CONTENT_INVALID"),"oversized logical code edit rejected");
  System.out.println("V21 PASS "+passed);
 }
}
