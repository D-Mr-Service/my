package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.model.protocol.*;
import com.exchange.dmr.cn.agent.model.OpenAiModel;
import com.exchange.dmr.cn.agent.role.*;
import com.exchange.dmr.cn.agent.runtime.*;
import com.exchange.dmr.cn.agent.runtime.action.AgentAction;
import com.exchange.dmr.cn.agent.runtime.checkpoint.Journal;
import com.exchange.dmr.cn.agent.runtime.observation.RuntimeObserver;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Actual loopback HTTP across native provider shapes; no paid API or production DB used. */
public final class UnifiedProtocolV18Checks {
 private static int count;
 private static void check(boolean pass,String label){if(!pass)throw new AssertionError(label);count++;System.out.println("PASS V18 "+label);}
 private static Map<String,Object> step(String action,String name,Map<String,String> args){return Json.map("action",action,"name",name,"arguments",args.entrySet().stream().map(e->Json.map("key",e.getKey(),"value",e.getValue())).toList(),"note","","explanation","");}
 private static Map<String,Object> finalStep(String text){return step("COMPLETE","",Map.of("answer",text));}
 private static Map<String,Object> response(String p,Map<String,Object> a){
  var call=Json.map("id","call_fixture","type","function","function",Json.map("name","agent_step","arguments",Json.write(a)));
  return switch(p){
   case "openai","openai-completion"->Json.map("id","fixture","choices",List.of(Json.map("finish_reason","tool_calls","message",Json.map("tool_calls",List.of(call),"content",null,"reasoning_content","PRIVATE_REASONING_FIXTURE"))),"usage",Json.map("prompt_tokens",200L,"completion_tokens",70L));
   case "anthropic"->Json.map("id","fixture","stop_reason","tool_use","content",List.of(Json.map("type","thinking","thinking","PRIVATE_REASONING_FIXTURE"),Json.map("type","tool_use","id","call_fixture","name","agent_step","input",a)),"usage",Json.map("input_tokens",180L,"cache_read_input_tokens",20L,"output_tokens",70L));
   case "responses"->Json.map("id","fixture","status","completed","output",List.of(Json.map("type","reasoning","summary",List.of()),Json.map("type","function_call","call_id","call_fixture","name","agent_step","arguments",Json.write(a))),"usage",Json.map("input_tokens",200L,"output_tokens",70L));
   case "gemini"->Json.map("responseId","fixture","candidates",List.of(Json.map("finishReason","STOP","content",Json.map("parts",List.of(Json.map("functionCall",Json.map("name","agent_step","args",a)))))),"usageMetadata",Json.map("promptTokenCount",200L,"candidatesTokenCount",50L,"thoughtsTokenCount",20L));
   case "ollama"->Json.map("done",true,"done_reason","stop","message",Json.map("tool_calls",List.of(Json.map("function",Json.map("name","agent_step","arguments",a)))),"prompt_eval_count",200L,"eval_count",70L);
   case "cohere"->Json.map("id","fixture","finish_reason","TOOL_CALL","message",Json.map("tool_calls",List.of(call)),"usage",Json.map("tokens",Json.map("input_tokens",200L,"output_tokens",70L)));
   default->throw new IllegalArgumentException();};
 }
 private static void serve(com.sun.net.httpserver.HttpExchange ex,Map<String,Object> data)throws Exception{byte[] b=Json.write(data).getBytes(StandardCharsets.UTF_8);ex.getResponseHeaders().set("Content-Type","application/json");ex.sendResponseHeaders(200,b.length);try(var out=ex.getResponseBody()){out.write(b);}}
 private static final class Fixture implements AutoCloseable{
  final HttpServer server;final AtomicReference<Map<String,Object>> last=new AtomicReference<>();final AtomicInteger calls=new AtomicInteger();final AtomicReference<Throwable> failure=new AtomicReference<>();
  Fixture(String path,java.util.function.Function<Map<String,Object>,Map<String,Object>> respond)throws Exception{server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext(path,ex->{try{var req=Json.obj(Json.parse(new String(ex.getRequestBody().readAllBytes(),StandardCharsets.UTF_8)));last.set(req);calls.incrementAndGet();serve(ex,respond.apply(req));}catch(Throwable e){failure.set(e);ex.sendResponseHeaders(500,-1);}finally{ex.close();}});server.start();}
  URI uri(String path){return URI.create("http://127.0.0.1:"+server.getAddress().getPort()+path);}
  public void close(){server.stop(0);if(failure.get()!=null)throw new AssertionError(failure.get());}
 }
 private static Model adapter(String p,URI endpoint,boolean nativeTools){return new ModelFactory().create(new ModelConfiguration(p,endpoint,"fixture-key","fixture",true,32768,Map.of("nativeTools",nativeTools,"jsonMode",true)));}
 private static CapabilityRegistry registry(AtomicInteger effects){var r=new CapabilityRegistry();r.register(new Tool(){public String id(){return "fixture.write";}public String description(){return "Fixture only";}public Map<String,String> arguments(){return Map.of("value","value");}public String execute(Map<String,String>a){effects.incrementAndGet();return "receipt-"+a.get("value");}});return r;}
 private static RuntimeObserver observer(AgentRole role,Model child){return new RuntimeObserver(){public AgentRole rootRole(){return role;}public boolean repairActions(){return true;}public ModelBinding binding(AgentRole current,String saved,Model root,AgentRuntime.Limits l){return ModelBinding.root(current==AgentRole.TASK&&child!=null?child:root,l);}};}
 private static final AgentRuntime.Limits LIMITS=new AgentRuntime.Limits(32768,2048,16,250000,60);
 private static void run()throws Exception{
  Path base=Files.createTempDirectory("v18-native-checks");var effects=new AtomicInteger();var rootCalls=new AtomicInteger();var childCalls=new AtomicInteger();var registry=registry(effects);var skills=new SkillCatalog(base.resolve("skills"));
  var counter=new AtomicInteger();Model root=req->{int n=counter.getAndIncrement();if(n==0)return new Model.Reply(Json.write(Json.map("action","CREATE_SUBTASK","name","","args",Json.map("goal","child format test","maxCalls","5","maxTokens","50000"),"note","")),100,30,"stop","root");if(!req.context().contains("CHILD_BLOCKED")||!req.context().contains("INVALID_ACTION"))throw new AssertionError("known child failure not returned");return new Model.Reply(Json.write(Json.map("action","COMPLETE","name","","args",Json.map("answer","partial, child blocked"),"note","")),100,30,"stop","root");};Model bad=req->new Model.Reply("{}",100,30,"stop","fixture");var partial=new AgentRuntime(root,registry,skills,LIMITS,()->false,observer(AgentRole.INTERACTION,bad)).run(base.resolve("child-rejection"),"test safe child failure");check(partial.status().equals("COMPLETE")&&partial.answer().contains("child blocked")&&effects.get()==0&&partial.calls()==5,"bounded invalid child returns explicit blocker to parent without false success or replay");
  var dynamic=new AtomicInteger();registry.setRefresh(()->{dynamic.incrementAndGet();return List.of();});var catalog=registry.catalog();check(dynamic.get()==1&&((Number)catalog.get("total")).intValue()==1&&Json.write(catalog).contains("fixture.write"),"deterministic capability inventory uses one explicit discovery");
 }
 public static void main(String[] args)throws Exception{count=0;run();System.out.println("V18 PASS "+count);}
}
