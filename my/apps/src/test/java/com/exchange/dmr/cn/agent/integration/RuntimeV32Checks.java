package com.exchange.dmr.cn.agent.integration;

import com.exchange.dmr.cn.Log;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.model.network.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.checkpoint.Journal;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;
import com.exchange.dmr.cn.agent.skill.SkillCatalog;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.*;

/** Actual loopback HTTP requests and runtime checkpoint tests; no external provider or secrets. */
public final class RuntimeV32Checks {
 private static final String SECRET="v32-private-canary-not-for-logs";
 private static int passed;
 private static void check(boolean ok,String what){if(!ok)throw new AssertionError(what);System.out.println("PASS V32 "+what);passed++;}
 private static final class Capture extends Handler implements AutoCloseable {
  private final Logger logger=Logger.getLogger("com.exchange.dmr.cn");private final List<String> rows=Collections.synchronizedList(new ArrayList<>());private final Level oldLevel=logger.getLevel();private final boolean oldParents=logger.getUseParentHandlers(),oldEnabled=Log.isEnabled();
  Capture(){setLevel(Level.ALL);logger.setLevel(Level.ALL);logger.setUseParentHandlers(false);logger.addHandler(this);Log.setEnabled(true);}
  public void publish(LogRecord r){rows.add(r.getMessage());}public void flush(){}public void close(){logger.removeHandler(this);logger.setLevel(oldLevel);logger.setUseParentHandlers(oldParents);Log.setEnabled(oldEnabled);}
  String text(){synchronized(rows){return String.join("\n",rows);}}
  void clear(){rows.clear();}
 }
 @FunctionalInterface private interface ServerWork {void run(Socket s)throws Exception;}
 private static final class Fixture implements AutoCloseable {
  final ServerSocket server;final FutureTask<Void> task;final Thread thread;final AtomicInteger requests=new AtomicInteger();
  Fixture(ServerWork work)throws Exception {server=new ServerSocket(0,4,InetAddress.getByName("127.0.0.1"));task=new FutureTask<>(()->{try(Socket s=server.accept()){requests.incrementAndGet();s.setSoTimeout(10000);readRequest(s.getInputStream());work.run(s);}return null;});thread=Thread.startVirtualThread(task);}
  URI uri(){return URI.create("http://127.0.0.1:"+server.getLocalPort()+"/"+SECRET+"?key="+SECRET);}
  void completed()throws Exception{task.get(5,TimeUnit.SECONDS);}
  public void close()throws Exception{server.close();task.cancel(true);thread.join(2000);}
 }
 private static void readRequest(InputStream in)throws Exception {var b=new ByteArrayOutputStream();int match=0;byte[] terminator={13,10,13,10};while(match<4){int c=in.read();if(c<0||b.size()>65536)throw new EOFException();b.write(c);match=c==terminator[match]?match+1:c==13?1:0;}String h=b.toString(StandardCharsets.ISO_8859_1);for(String line:h.split("\r\n"))if(line.toLowerCase(Locale.ROOT).startsWith("content-length:")){int n=Integer.parseInt(line.substring(15).trim());if(in.readNBytes(n).length!=n)throw new EOFException();break;}}
 private static void response(Socket s,String content,int length,int status)throws Exception{var out=s.getOutputStream();out.write(("HTTP/1.1 "+status+" Fixture\r\nContent-Length: "+length+"\r\nConnection: close\r\nX-Private: "+SECRET+"\r\n\r\n"+content).getBytes(StandardCharsets.UTF_8));out.flush();}
 private static final Map<String,String> HEADERS=Map.of("Authorization","Bearer "+SECRET,"Content-Type","application/json");
 private static void wire(Capture logs)throws Exception{
  try(var scope=AgentTrace.open("chat_0123456789abcdef0123456789abcdef")){
   try(var f=new Fixture(s->response(s,"{}",2,200))){var r=ProxyWire.send(null,f.uri(),"POST",HEADERS,SECRET,4096);f.completed();check(r.status()==200&&r.body().equals("{}")&&f.requests.get()==1,"managed direct socket response unchanged");}
   String t=logs.text();check(t.contains("task=chat_0123456789abcdef0123456789abcdef")&&t.contains("event=HTTP_START")&&t.contains("stage=TCP_CONNECT")&&t.contains("stage=REQUEST_WRITE")&&t.contains("stage=RESPONSE_HEADERS")&&t.contains("stage=RESPONSE_BODY")&&t.contains("event=HTTP_END"),"actual TCP/write/header/body lifecycle logged and correlated");check(t.contains("connectTimeoutMs=15000")&&t.contains("readOrHeaderTimeoutMs=45000")&&t.contains("socketDeadlineMs=90000"),"existing managed transport timeout values logged accurately");check(!t.contains(SECRET),"request payload, credentials, URL path/query and response headers not logged");
   logs.clear();try(var f=new Fixture(s->{})){try{ProxyWire.send(null,f.uri(),"POST",HEADERS,SECRET,4096);throw new AssertionError("expected EOF");}catch(EOFException expected){}f.completed();}check(logs.text().contains("event=HTTP_FAILURE stage=RESPONSE_HEADERS")&&logs.text().contains("EOFException"),"real connection EOF before response headers identified");
   logs.clear();try(var f=new Fixture(s->response(s,"x",5,200))){try{ProxyWire.send(null,f.uri(),"POST",HEADERS,SECRET,4096);throw new AssertionError("expected EOF");}catch(EOFException expected){}f.completed();}check(logs.text().contains("event=HTTP_HEADERS status=200")&&logs.text().contains("event=HTTP_FAILURE stage=RESPONSE_BODY"),"real truncated response distinguished from header failure");
   logs.clear();try(var f=new Fixture(s->response(s,"{}",2,429))){try{ProxyWire.send(null,f.uri(),"POST",HEADERS,SECRET,4096);throw new AssertionError("expected status");}catch(HttpTransport.StatusException e){check(e.status==429&&e.category().equals("RATE_LIMIT"),"HTTP error classification unchanged");}f.completed();}check(logs.text().contains("event=HTTP_HEADERS status=429")&&logs.text().contains("exception=StatusException"),"HTTP status logged without error body");
   logs.clear();try(var f=new Fixture(s->response(s,"{}",2,200))){var r=new HttpTransport().send(f.uri(),"POST",HEADERS,SECRET,4096);f.completed();check(r.status()==200&&logs.text().contains("route=JDK_HTTP_CLIENT")&&logs.text().contains("stage=HTTP_CLIENT_WAIT_HEADERS"),"JDK direct transport separately identified");}
   logs.clear();try(var f=new Fixture(s->{})){var proxy=new ProxySpec("fixture_proxy",ProxySpec.Type.HTTP,"127.0.0.1",f.server.getLocalPort(),"", "",true);try{ProxyWire.send(proxy,f.uri(),"POST",HEADERS,SECRET,4096);throw new AssertionError("expected proxy failure");}catch(ProxyWire.ProxyFailure expected){}f.completed();}check(logs.text().contains("stage=PROXY_TCP_CONNECT")&&logs.text().contains("event=HTTP_FAILURE stage=PROXY_TUNNEL"),"proxy pre-send failure stage retained without reclassifying it as unknown");
  }
 }
 private static class HealthStore implements NetworkManager.Store{
  final Map<String,Map<String,Object>> h=new HashMap<>();public void saveProxy(ProxySpec p){}public List<ProxySpec> proxies(){return List.of();}public Map<String,Map<String,Object>> health(){return Map.copyOf(h);}public void saveHealth(String id,Map<String,Object> body){h.put(id,new LinkedHashMap<>(body));}
 }
 private static void runtime(Capture logs)throws Exception {
  logs.clear();var manager=new NetworkManager(new HealthStore());var counter=new AtomicInteger();Model target=r->{counter.incrementAndGet();throw new SocketTimeoutException(SECRET);};var policy=NetworkPolicy.from(Map.of());var route=manager.wrap("fixture_model",target,policy);manager.activate("fixture_model",route,policy);
  var dir=Files.createTempDirectory("v32-"+SECRET);var rt=new AgentRuntime(route,new CapabilityRegistry(),new SkillCatalog((SkillCatalog.Source)Map::of),new AgentRuntime.Limits(65536,1024,10,100000,60));var result=rt.run(dir,SECRET);check(result.status().equals("BLOCKED")&&counter.get()==1&&result.calls()==1&&result.tokens()==0,"timeout stops after one dispatch with no fabricated usage");try(var j=new Journal(dir)){var s=j.last();check("UNKNOWN_MODEL".equals(s.get("stopCode"))&&Json.num(s,"reserved")>0,"unknown model outcome retains original reservation");}
  String t=logs.text();check(t.contains("event=CONTEXT_READY")&&t.contains("event=MODEL_START")&&t.contains("event=ROUTE_DISPATCH route=fixture_model proxy=DIRECT")&&t.contains("event=MODEL_FAILURE")&&t.contains("event=TASK_STOP")&&t.contains("code=UNKNOWN_MODEL")&&t.contains("SocketTimeoutException"),"runtime, network and task-stop metadata correlated");var ids=t.lines().filter(l->l.contains("[AGENT]")).map(l->l.split("trace=")[1].split(" ")[0]).distinct().toList();check(ids.size()==1&&!ids.getFirst().equals("standalone"),"same run trace across virtual-thread model dispatch and journal");check(t.contains("event=CHECKPOINT_COMMITTED")&&t.contains("phase=MODEL_PENDING")&&t.contains("phase=BLOCKED"),"pending and terminal checkpoint commits logged");check(!t.contains(SECRET),"goal, local path and exception message withheld");rt.run(dir,null);check(counter.get()==1,"reopen never replays unknown provider request");
  logs.clear();Log.setEnabled(false);AgentTrace.info("DISABLED_TEST","flag=true");Log.setEnabled(true);check(logs.text().isEmpty(),"existing Log enable/disable switch honored");
 }
 private static void executionTrace(Capture logs)throws Exception{
  logs.clear();var registry=new CapabilityRegistry();var count=new AtomicInteger();
  registry.register(new com.exchange.dmr.cn.agent.tool.api.Tool(){public String id(){return "db.trace_fixture";}public String description(){return "local trace fixture";}public Map<String,String> arguments(){return Map.of("value","text");}public Effect effect(){return Effect.READ_ONLY;}public String execute(Map<String,String> args){count.incrementAndGet();return args.get("value");}});
  try(var trace=AgentTrace.open("trace-fixture")){
   try{registry.prepare("db.trace_fixture",Map.of());throw new AssertionError("expected preflight rejection");}catch(IllegalArgumentException expected){}
   check(count.get()==0&&logs.text().contains("event=TOOL_PREFLIGHT_FAILURE"),"tool preflight logs before any operation");
   String plan=Json.write(List.of(Json.map("id","a","tool","db.trace_fixture","args",Map.of("value",SECRET)),Json.map("id","b","tool","db.trace_fixture","args",Map.of("value",SECRET))));
   com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow.run(plan,registry,System.currentTimeMillis()+10000,()->false,()->()->{});
   String t=logs.text();check(count.get()==2&&t.contains("event=READ_WORKFLOW_START")&&t.contains("event=READ_WORKFLOW_NODE")&&t.contains("event=READ_WORKFLOW_END")&&t.contains("event=TOOL_INVOKE_END"),"actual parallel read nodes and tool returns logged");
   check(t.lines().filter(l->l.contains("[AGENT]")).map(l->l.split("trace=")[1].split(" ")[0]).distinct().count()==1,"parallel workflow trace propagated to both nodes");
   Map<String,Object> state=new LinkedHashMap<>();com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.create(state,Json.write(List.of(Json.map("id","a","goal",SECRET,"after",List.of()),Json.map("id","b","goal",SECRET,"after",List.of()))));
   check(com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.stall(state,SECRET)&&"b".equals(state.get("activeObjective"))&&logs.text().contains("event=OBJECTIVE_STALLED")&&logs.text().contains("event=PLAN_ADVANCE"),"objective stall and independent target advance traced");
   check(!logs.text().contains(SECRET),"tool values, workflow parameters and objective text absent from trace");
  }
 }
 private static void realTimeout(Capture logs)throws Exception{
  logs.clear();try(var trace=AgentTrace.open("timeout-fixture");var f=new Fixture(s->Thread.sleep(60000))){long start=System.nanoTime();try{ProxyWire.send(null,f.uri(),"POST",HEADERS,SECRET,4096);throw new AssertionError("expected timeout");}catch(SocketTimeoutException expected){long elapsed=AgentTrace.ms(start);check(elapsed>=44000&&elapsed<65000&&f.requests.get()==1,"actual 45-second header read timeout, one request only");}String t=logs.text();check(t.contains("event=HTTP_FAILURE stage=RESPONSE_HEADERS")&&t.contains("SocketTimeoutException")&&!t.contains(SECRET),"real SocketTimeoutException reports exact header-wait stage safely");}
 }
 public static void main(String[] args)throws Exception{passed=0;try(var logs=new Capture()){if(args.length>0&&args[0].equals("--real-timeout"))realTimeout(logs);else{wire(logs);runtime(logs);executionTrace(logs);}}System.out.println("V32 PASS "+passed);}
}
