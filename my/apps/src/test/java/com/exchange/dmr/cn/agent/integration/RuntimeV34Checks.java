package com.exchange.dmr.cn.agent.integration;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.model.protocol.*;
import com.exchange.dmr.cn.agent.runtime.chat.ConversationDecision;
import com.exchange.dmr.cn.agent.extension.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.sun.net.httpserver.HttpServer;
import java.net.*;import java.nio.charset.StandardCharsets;import java.util.*;import java.util.concurrent.atomic.AtomicReference;
public final class RuntimeV34Checks {
 private static int passed;
 private static void check(boolean b,String label){if(!b)throw new AssertionError(label);System.out.println("PASS V34 "+label);passed++;}
 private static Model.Reply reply(String text){return new Model.Reply(text,10,5,"stop","fixture");}
 private static void rejects(Runnable r,String label){try{r.run();throw new AssertionError(label);}catch(IllegalArgumentException expected){check(true,label);}}
 public static void main(String[] args)throws Exception{
  passed=0;
  for(String kind:List.of("ANSWER","QUESTION","TASK")){var d=ConversationDecision.parse(reply(Json.write(Json.map("kind",kind,"answer","用户能理解的回答","goal",kind.equals("TASK")?"check service":""))));check(d.kind().equals(kind)&&d.result("zh-CN",reply("unused")).get("tokens").equals(15L),"conversation "+kind+" and metering");}
  check(ConversationDecision.parse(reply("你好，有什么可以帮你？")).kind().equals("ANSWER"),"plain text never authorizes a task");
  rejects(()->ConversationDecision.parse(reply("{\"kind\":\"TASK\",\"answer\":\"ok\",\"goal\":\"\"}")),"empty task goal rejected");
  rejects(()->ConversationDecision.parse(new Model.Reply("你好",10,5,"incomplete","fixture")),"incomplete dialogue rejected");
  var captured=new AtomicReference<Map<String,Object>>();var header=new AtomicReference<String>();var server=HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(),0),0);
  server.createContext("/api",x->{try{captured.set(Json.obj(Json.parse(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8))));header.set(x.getRequestHeaders().getFirst("X-Test"));byte[] b="{\"text\":\"hello\",\"in\":12,\"out\":2}".getBytes(StandardCharsets.UTF_8);x.sendResponseHeaders(200,b.length);try(var out=x.getResponseBody()){out.write(b);}}finally{x.close();}});server.start();
  try{var url=URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/api");var resp=Json.map("content","/text","inputTokens","/in","outputTokens","/out");var context=Json.write(Json.map("user","current","history",List.of(Json.map("user","previous","assistant","previous answer"))));var req=new Model.Request("system instructions",context,128);
   var body=Json.map("prompt","{{user}}","stream","${stream}","options",Json.map("effort",3L,"enabled",true));var mapping=Json.map("request",Json.map("method","POST","headers",Json.map("X-Test","Token ${apiKey}"),"body",body),"response",resp);var model=new ModelFactory().create(new ModelConfiguration("http-template",url,"fixture-secret","unknown-model",true,32768,mapping));check(model.call(req).content().equals("hello"),"actual HTTP arbitrary provider response");var c=captured.get();check(c.get("prompt").toString().contains("system instructions")&&c.get("prompt").toString().contains("previous answer")&&c.get("prompt").toString().contains("current"),"single user placeholder merges system and history");check(Boolean.FALSE.equals(c.get("stream"))&&Json.obj(c.get("options")).get("effort").equals(3L)&&header.get().equals("Token fixture-secret")&&!Json.write(c).contains("fixture-secret"),"typed body parameters and header-only credential");
   var messages=Json.map("request",Json.map("body",Json.map("messages","${messages}")),"response",resp);new ModelFactory().create(new ModelConfiguration("http-template",url,"","unknown-model",true,32768,messages)).call(req);var list=(List<?>)captured.get().get("messages");check(list.size()==4&&Json.obj(list.get(2)).get("role").equals("assistant")&&Json.obj(list.get(3)).get("content").equals("current"),"structured conversation history roles");
   rejects(()->new HttpTemplateModel(new ModelConfiguration("http-template",url,"","x",true,32768,Json.map("request",Json.map("body",Json.map("model","x")),"response",resp)),false),"missing message placeholder rejected");
   rejects(()->new HttpTemplateModel(new ModelConfiguration("http-template",url,"","x",true,32768,Json.map("request",Json.map("body",Json.map("prompt","${user}","tools",List.of())),"response",resp)),false),"supplier tools rejected in template");
  }finally{server.stop(0);}
  Tool tool=new Tool(){public String id(){return "project.demo.status";}public String description(){return "Example project status";}public Map<String,String> arguments(){return Map.of();}public Effect effect(){return Effect.READ_ONLY;}public String execute(Map<String,String> args){return "real fixture status";}};
  ProjectExtension project=new ProjectExtension(){public String id(){return "demo";}public Collection<Tool> tools(){return List.of(tool);}public Map<String,String> skills(){return Map.of("project-demo-guide","Use the status tool.");}};var extensions=ProjectExtensions.collect(List.of(project));var registry=new CapabilityRegistry();extensions.tools().forEach(registry::register);check(registry.execute(tool.id(),Map.of()).equals("real fixture status")&&extensions.skills().containsKey("project-demo-guide"),"project extension registers executable tool and skill");rejects(()->ProjectExtensions.collect(List.of(project,project)),"duplicate project rejected");
  System.out.println("V34 PASS "+passed);
 }
}
