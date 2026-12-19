package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.model.*;
import com.exchange.dmr.cn.agent.model.protocol.*;
import com.exchange.dmr.cn.agent.model.network.*;
import com.exchange.dmr.cn.agent.role.*;
import com.exchange.dmr.cn.agent.runtime.action.AgentAction;
import com.sun.net.httpserver.HttpServer;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.*;

/** Actual local HTTP transport plus provider-independent configuration checks. */
public final class RuntimeV33Checks {
 private static int passed;
 private static void check(boolean condition,String label){if(!condition)throw new AssertionError(label);passed++;System.out.println("PASS V33 "+label);}
 @FunctionalInterface private interface Throwing {void run()throws Exception;}
 private static boolean rejected(Throwing work){try{work.run();return false;}catch(IllegalArgumentException expected){return true;}catch(Exception e){throw new AssertionError(e);}}
 private static final Model.Request TEXT=new Model.Request("Return marker","AGENT_PROBE_OK",128);
 private static final Model.Request ACTION=new Model.Request(PromptResolver.system(AgentRole.TASK),"{}",512);
 private static String response(){return Json.write(Json.map("id","fixture","choices",List.of(Json.map("finish_reason","stop","message",Json.map("content","AGENT_PROBE_OK"))),"usage",Json.map("prompt_tokens",8L,"completion_tokens",3L)));}
 private static String nativeResponse(){var action=Json.map("action","COMPLETE","name","","arguments",List.of(Json.map("key","answer","value","AGENT_PROBE_OK")),"note","","explanation","");return Json.write(Json.map("id","fixture","choices",List.of(Json.map("finish_reason","tool_calls","message",Json.map("tool_calls",List.of(Json.map("id","call_x","type","function","function",Json.map("name","agent_step","arguments",Json.write(action))))))),"usage",Json.map("prompt_tokens",8L,"completion_tokens",3L)));}
 private static String sse(){var a=Json.map("action","COMPLETE","name","","arguments",List.of(Json.map("key","answer","value","AGENT_PROBE_OK")),"note","","explanation","");String args=Json.write(a);return ": keepalive\n\n"+"data: "+Json.write(Json.map("id","sse_fixture","choices",List.of(Json.map("index",0L,"delta",Json.map("tool_calls",List.of(Json.map("index",0L,"id","call_x","type","function","function",Json.map("name","agent_step","arguments",args)))),"finish_reason",null))))+"\n\n"+"data: "+Json.write(Json.map("id","sse_fixture","choices",List.of(Json.map("index",0L,"delta",Map.of(),"finish_reason","tool_calls"))))+"\n\n"+"data: "+Json.write(Json.map("id","sse_fixture","choices",List.of(),"usage",Json.map("prompt_tokens",8L,"completion_tokens",3L)))+"\n\ndata: [DONE]\n\n";}
 private static Map<String,Object> config(long read,long total){return Map.of("timeouts",Map.of("connectMs",1000L,"readMs",read,"totalMs",total));}
 private static Model model(URI uri,String name,Map<String,Object> opts){return new ModelFactory().create(new ModelConfiguration("openai",uri,"fixture-key",name,true,32768,opts));}
 private static void configuration()throws Exception{
  var method=OpenAiModel.class.getDeclaredMethod("payload",Model.Request.class);method.setAccessible(true);
  var a=new OpenAiModel(URI.create("https://api.deepseek.com/chat/completions"),"fixture-key","deepseek-flash",false,Map.of());var b=new OpenAiModel(URI.create("https://api.openai.com/v1/chat/completions"),"fixture-key","gpt-5-future",false,Map.of());var c=new OpenAiModel(URI.create("https://unknown-provider.example/inference"),"fixture-key","future-unseen-model",false,Map.of());
  for(var m:List.of(a,b,c)){var body=Json.obj(method.invoke(m,ACTION));check(!body.containsKey("tools")&&!body.containsKey("thinking")&&body.containsKey("max_tokens")&&!body.containsKey("temperature"),"no host or model name capability inference: "+body.get("model"));}
  var opts=Json.map("nativeTools",true,"thinking",false,"toolChoice","forced","parallelToolCalls",true,"outputTokenField","max_completion_tokens","requestOptions",Json.map("temperature",0L,"reasoning_effort","low"));var p=new OpenAiModel(URI.create("https://unknown-provider.example/inference"),"fixture-key","arbitrary-model",false,opts);var payload=Json.obj(method.invoke(p,ACTION));check(payload.get("model").equals("arbitrary-model")&&payload.get("max_completion_tokens").equals(512)&&!payload.containsKey("max_tokens")&&!payload.containsKey("tools")&&!payload.containsKey("tool_choice")&&!payload.containsKey("parallel_tool_calls")&&Json.obj(payload.get("thinking")).get("type").equals("disabled")&&payload.get("reasoning_effort").equals("low"),"arbitrary model accepts reasoning settings, ignores retired tool settings");
  var text=Json.obj(method.invoke(p,TEXT));check(!text.containsKey("tools")&&!text.containsKey("tool_choice"),"translation/text requests do not acquire decision tools");
  check(rejected(()->new OpenAiModel(URI.create("https://example.com/model"),"key","x",false,Map.of("requestOptions",Map.of("max_tokens",999999L)))),"invalid capability or structural parameter override rejected before send");
  check(ModelTimeouts.from(Map.of()).readMs()==120000&&ModelTimeouts.from(Map.of("thinking",true)).readMs()==300000&&ModelTimeouts.from(Map.of()).totalMs()==600000,"vendor-independent default timeouts and explicit reasoning mode");
  check(rejected(()->ModelTimeouts.from(Map.of("timeouts",Map.of("readMs",-1L))))&&rejected(()->ModelTimeouts.from(Map.of("timeouts",Map.of("totalMs",500L))))&&rejected(()->ModelTimeouts.from(Map.of("timeouts",Map.of("typo",1L)))),"invalid timeout settings fail closed");
  var endpoint=URI.create("http://127.0.0.1:9/chat/completions");var x=model(endpoint,"x",Map.of("requestOptions",Json.map("top_p",1L,"temperature",0L)));var y=model(endpoint,"x",Map.of("requestOptions",Json.map("temperature",0L,"top_p",1L)));check(x.identity().equals(y.identity())&&x.identity().equals(model(endpoint,"x",Map.of("nativeTools",true,"requestOptions",Json.map("top_p",1L,"temperature",0L))).identity())&&!x.identity().equals(model(endpoint,"y",Map.of("requestOptions",Json.map("top_p",1L,"temperature",0L))).identity()),"canonical route identity ignores retired settings and fences changed semantics");
  check(!EmbeddingConfigurationBridge.localByDefault(),"known hostname alone cannot select or send remote embeddings");
 }
 private static final class EmbeddingConfigurationBridge {static boolean localByDefault(){return com.exchange.dmr.cn.agent.knowledge.embedding.EmbeddingConfiguration.select(Map.of("agent.model.url","https://api.openai.com/v1/chat/completions","agent.model.key","fixture")::get).remote();}}
 private static void send(com.sun.net.httpserver.HttpExchange ex,String body)throws Exception{byte[] b=body.getBytes(StandardCharsets.UTF_8);ex.sendResponseHeaders(200,b.length);try(var out=ex.getResponseBody()){out.write(b);}}
 private static void http()throws Exception{
  var seen=new AtomicReference<Map<String,Object>>();var hits=new AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.setExecutor(java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor());
  server.createContext("/chat/completions",ex->{try{hits.incrementAndGet();seen.set(Json.obj(Json.parse(new String(ex.getRequestBody().readAllBytes(),StandardCharsets.UTF_8))));if(Boolean.TRUE.equals(seen.get().get("stream"))){ex.getResponseHeaders().set("Content-Type","text/event-stream");ex.sendResponseHeaders(200,0);try(var out=ex.getResponseBody()){byte[] data=sse().getBytes(StandardCharsets.UTF_8);for(int i=0;i<data.length;i+=31){out.write(data,i,Math.min(31,data.length-i));out.flush();}}}else send(ex,seen.get().containsKey("tools")?nativeResponse():response());}catch(Exception ignored){}finally{ex.close();}});
  server.createContext("/keepalive",ex->{try{ex.getRequestBody().readAllBytes();ex.sendResponseHeaders(200,0);try(var out=ex.getResponseBody()){for(int n=0;n<5;n++){out.write('\n');out.flush();Thread.sleep(100);}out.write(response().getBytes(StandardCharsets.UTF_8));out.flush();}}catch(Exception ignored){}finally{ex.close();}});
  server.createContext("/slow",ex->{try{hits.incrementAndGet();ex.getRequestBody().readAllBytes();ex.sendResponseHeaders(200,0);try(var out=ex.getResponseBody()){out.write('\n');out.flush();Thread.sleep(700);out.write(response().getBytes(StandardCharsets.UTF_8));}}catch(Exception ignored){}finally{ex.close();}});
  server.createContext("/neverfinish",ex->{try{hits.incrementAndGet();ex.getRequestBody().readAllBytes();ex.sendResponseHeaders(200,0);try(var out=ex.getResponseBody()){for(int n=0;n<30;n++){out.write('\n');out.flush();Thread.sleep(80);}}}catch(Exception ignored){}finally{ex.close();}});
  server.start();try{String base="http://127.0.0.1:"+server.getAddress().getPort();var endpoint=URI.create(base+"/chat/completions");var plain=model(endpoint,"not-a-known-model",Map.of());var reply=plain.call(TEXT);check(reply.content().equals("AGENT_PROBE_OK")&&seen.get().get("model").equals("not-a-known-model")&&!seen.get().containsKey("tools"),"real HTTP arbitrary model identifier sent verbatim");var old=model(endpoint,"future-model",Map.of("nativeTools",true,"toolChoice","required","nativeStream",true));reply=old.call(ACTION);check(reply.content().equals("AGENT_PROBE_OK")&&!seen.get().containsKey("tool_choice")&&!seen.get().containsKey("tools"),"retired native configuration never sends provider tool declarations");int before=hits.get();check(ModelProbe.run(plain,"text",128).get("state").equals("PASS"),"explicit real text probe");
  var keep=model(URI.create(base+"/keepalive"),"slow-but-live",config(300,3000));long start=System.nanoTime();reply=keep.call(TEXT);check(reply.content().equals("AGENT_PROBE_OK")&&(System.nanoTime()-start)/1_000_000>=400,"non-streaming chunked whitespace keepalive allows completion beyond individual idle timeout");
  var slow=model(URI.create(base+"/slow"),"idle",config(200,3000));before=hits.get();try{slow.call(TEXT);throw new AssertionError("expected idle timeout");}catch(SocketTimeoutException expected){check(hits.get()==before+1,"real body idle timeout, no replay after send");}check(ModelTimeouts.current()==null,"per-route timeout scope restored after exception");
  var never=model(URI.create(base+"/neverfinish"),"unbounded",Map.of("timeouts",Map.of("connectMs",200L,"readMs",200L,"totalMs",500L)));before=hits.get();start=System.nanoTime();try{never.call(TEXT);throw new AssertionError("expected deadline");}catch(java.io.IOException expected){long elapsed=(System.nanoTime()-start)/1_000_000;check(hits.get()==before+1&&elapsed>=400&&elapsed<2000,"real total deadline stops endless keepalives without replay");}
  }finally{server.stop(0);}
 }
 public static void main(String[] args)throws Exception{passed=0;configuration();http();System.out.println("V33 PASS "+passed);}
}
