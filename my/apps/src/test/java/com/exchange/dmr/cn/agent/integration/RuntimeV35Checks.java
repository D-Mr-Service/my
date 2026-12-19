package com.exchange.dmr.cn.agent.integration;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.extension.*;
import com.exchange.dmr.cn.agent.sdk.ProjectClient;
import com.exchange.dmr.cn.agent.model.network.*;
import com.exchange.dmr.cn.agent.model.protocol.*;
import com.exchange.dmr.cn.agent.connector.transport.HttpTransport;
import com.exchange.dmr.cn.agent.runtime.chat.*;
import com.exchange.dmr.cn.agent.tool.files.ProjectWorkspace;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import com.sun.net.httpserver.HttpServer;

public class RuntimeV35Checks {
    static void check(boolean value,String name){
        if(!value)throw new AssertionError(name);
        System.out.println("PASS V35 "+name);
    }
    static void rejects(Runnable work,String name){
        try{work.run();throw new AssertionError(name);}catch(IllegalArgumentException ok){check(true,name);}
    }
    public static class Demo {
        @ProjectClient.AgentTool(name="echo",description="Echo a single value",args={"value"},readOnly=true)
        public String echo(String value){return "from-child-"+value;}
        @ProjectClient.AgentTool(name="blocked",description="Not enabled")public String write(){return "unexpected";}
    }
    public static void main(String[] args)throws Exception{
        if(args.length==1){
            try(var client=new ProjectClient(Integer.parseInt(args[0]),"sample","1",System.getenv("PAIR_TEST"),Map.of("guide","Use echo."),new Demo())){
                Thread.sleep(30000);
            }
            return;
        }
        check(new ProxySpec("p",ProxySpec.Type.HTTP,"proxy.example",80,"","",true).host().equals("proxy.example"),"proxy domain");
        check(new ProxySpec("p",ProxySpec.Type.HTTP,"[::1]",80,"","",true).host().equals("::1"),"proxy IPv6");
        rejects(()->new ProxySpec("p",ProxySpec.Type.HTTP,"foo:80",80,"","",true),"host with port rejected");
        String endpoint="http://192.0.2.5:9000/test";
        rejects(()->HttpTransport.endpoint(endpoint,true),"loopback flag never authorizes LAN");
        check(HttpTransport.forModel(endpoint,endpoint,()->HttpTransport.endpoint(endpoint,false)).toString().equals(endpoint),"HTTP approval for exact address");
        rejects(()->HttpTransport.endpoint(endpoint,false),"HTTP grant closed after construction");
        rejects(()->HttpTransport.forModel(endpoint,endpoint+"/",()->1),"HTTP stale approval rejected");
        rejects(()->HttpTransport.endpoint("https://example.org:70000",false),"invalid port rejected");
        check(Dialogue.repeated("请问您要查哪一个订单？","要查哪个订单？"),"duplicate clarification");
        check(!Dialogue.repeated("是哪一个订单？","用哪种付款方式？"),"different question");
        check("PASS".equals(HealthSummary.check("redis.health","\"PONG\"").get("state")),"Redis evidence");
        check("UNKNOWN".equals(HealthSummary.check("redis.health","RETURNED").get("state")),"receipt alone insufficient");
        check("FAIL".equals(HealthSummary.check("es.health","{\"status\":\"red\",\"timed_out\":false}").get("state")),"ES red");
        check(AnswerPreview.extract("{\"kind\":\"TASK\",\"answer\":\"内部指令",true).isBlank(),"no task preview");
        check(!com.exchange.dmr.cn.agent.budget.global.DailyLimits.permits(1,0,1,0,0),"project admission cap");
        check(!com.exchange.dmr.cn.agent.budget.global.DailyLimits.permits(0,100,0,97,4),"model estimate cap");
        var vault=new com.exchange.dmr.cn.agent.model.configuration.ManifestCipher("temporary-testing-only");
        var box=vault.seal("scope","backup",Json.map("id","backup","secret","test-credential"));
        check(!Json.write(box).contains("test-credential")&&"test-credential".equals(vault.open("scope",box).get("secret")),"sealed backup round trip");
        try{vault.open("wrong-scope",box);throw new AssertionError();}catch(java.security.GeneralSecurityException expected){check(true,"backup rejects foreign scope");}
        stream();project();repair();
    }
    private static void stream()throws Exception{
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var first=new CountDownLatch(1);var early=new AtomicBoolean();var request=new AtomicReference<String>();
        server.createContext("/",x->{try(x){
            request.set(new String(x.getRequestBody().readAllBytes(),StandardCharsets.UTF_8));
            x.getResponseHeaders().set("Content-Type","text/event-stream");x.sendResponseHeaders(200,0);
            var out=x.getResponseBody();
            String text="data: "+Json.write(Json.map("delta","{\"kind\":\"ANSWER\",\"answer\":\"你好"))+"\r\n\r\n";
            for(byte b:text.getBytes(StandardCharsets.UTF_8))out.write(b);
            out.flush();try{early.set(first.await(3,TimeUnit.SECONDS));}catch(InterruptedException ignored){}
            out.write(("data: "+Json.write(Json.map("delta","世界\",\"goal\":\"\"}","finish","stop"))+"\n\ndata: [DONE]\n\n").getBytes(StandardCharsets.UTF_8));
        }});
        server.start();
        try{
            var m=new ModelFactory().create(new ModelConfiguration("http-template",URI.create("http://127.0.0.1:"+server.getAddress().getPort()),"","test",true,16384,
                Json.map("request",Json.map("body",Json.map("text","${user}","past","${history}")),"response",Json.map("mode","sse","content","/delta","finish","/finish","successValues",List.of("stop"),"usageMode","reserved"))));
            var view=new AnswerPreview();var result=view.run("test",true,t->{if(t.equals("你好"))first.countDown();return t;},()->m.call(new Model.Request("SYS","{\"user\":\"NOW\",\"history\":[{\"user\":\"PAST\"}]}",256)));
            check(early.get(),"UTF8 split SSE visible before provider released last frame");
            check(ConversationDecision.parse(result).answer().equals("你好世界")&&view.get("test").isEmpty(),"final validated answer and preview cleanup");
            check(request.get().split("PAST",-1).length==2&&request.get().contains("SYS"),"history sent once");
        }finally{server.stop(0);}
    }
    static void project()throws Exception{
        var snapshot=new AtomicReference<>(ProjectExtensions.collect(List.of()));
        var stored=new AtomicReference<Map<String,Object>>(Map.of());
        var storage=new ProjectHub.Storage(){public Map<String,Object> load(){return stored.get();}public void save(Map<String,Object> data){stored.set(data);}};
        try(var hub=new ProjectHub(0,storage,p->snapshot.set(ProjectExtensions.collect(p)))){
            var token=Json.str(hub.change("sample","pair",false),"token");
            check(!Json.write(hub.list()).contains(token)&&!Json.write(stored.get()).contains(token),"pairing token not listed");
            var pb=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-cp",System.getProperty("java.class.path"),RuntimeV35Checks.class.getName(),""+hub.port());
            pb.environment().put("PAIR_TEST",token);var process=pb.inheritIO().start();
            try{
                for(int i=0;i<100&&snapshot.get().tools().isEmpty();i++)Thread.sleep(50);
                var s=snapshot.get();
                check(s.tools().size()==1&&s.skills().size()==1,"independent JVM registered read tool and skill, write omitted");
                check(s.tools().getFirst().execute(Map.of("value","ok")).equals("\"from-child-ok\""),"independent JVM executed real call");
                hub.change("sample","disable",false);
                check(snapshot.get().tools().isEmpty(),"disable removes live capability");
                hub.change("sample","enable",false);
                for(int i=0;i<150&&snapshot.get().tools().isEmpty();i++)Thread.sleep(50);
                check(!snapshot.get().tools().isEmpty(),"automatic reconnect");
                hub.change("sample","remove",false);
                check(hub.list().isEmpty()&&snapshot.get().tools().isEmpty(),"revocation removes grant and capability");
            }finally{process.destroyForcibly().waitFor();}
        }
    }
    static void repair()throws Exception{
        var dir=Files.createTempDirectory("v35-check");var file=dir.resolve("Example.java");
        try{
            Files.writeString(file,"class Example {int number = nope;}");var w=new ProjectWorkspace(dir);
            var tools=new HashMap<String,com.exchange.dmr.cn.agent.tool.api.Tool>();w.tools().forEach(t->tools.put(t.id(),t));
            String hash=Json.str(Json.obj(Json.parse(tools.get("project.stat").execute(Map.of("path","Example.java")))),"sha256");
            var a=new HashMap<>(Map.of("path","Example.java","sha256",hash,"before","nope","after","bad"));
            var report=Json.obj(Json.parse(tools.get("project.check_repair").execute(a)));
            check(Boolean.FALSE.equals(report.get("compiled"))&&Files.readString(file).contains("nope"),"failed candidate leaves original intact");
            a.put("after","42");report=Json.obj(Json.parse(tools.get("project.check_repair").execute(a)));
            check(Boolean.TRUE.equals(report.get("compiled"))&&Files.readString(file).contains("nope"),"compile candidate in isolation");
            a.put("candidate",Json.str(report,"candidate"));tools.get("project.apply_repair").execute(a);
            check(Files.readString(file).contains("42"),"atomic apply and readback");
            tools.get("project.undo_repair").execute(Map.of("path","Example.java","sha256",a.get("candidate")));
            check(Files.readString(file).equals("class Example {int number = nope;}"),"revision-checked undo");
        }finally{Files.deleteIfExists(file);Files.deleteIfExists(dir);}
    }
}
