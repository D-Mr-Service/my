package com.exchange.dmr.cn.agent.runtime.chat;
import com.exchange.dmr.cn.agent.api.Json;
import java.util.*;
/** Whitelisted facts only. Transport success alone never implies PASS. */
public final class HealthSummary {
    public static final List<String> IDS=List.of("db.health","redis.health","es.health","amqp.health");
    // Strict, self-contained, zero-argument checks only. Mixed goals stay with the task planner.
    private static final java.util.regex.Pattern SINGLE=java.util.regex.Pattern.compile(
      "(?:请)?(?:帮我)?(?:只|单独)?(?:看看|看下|查一下|查查|检查一下|检查|测试一下|测试|确认一下|确认)?(?:当前)?"
      +"(数据库|postgresql|postgres|缓存|redis|搜索引擎|elasticsearch|消息队列|rabbitmq)"
      +"(?:服务)?(?:现在|目前)?(?:的)?(?:通不通|能不能连上|能连上吗|能连接吗|连接正常吗|连通性|是否正常|正常吗|能用吗|是否可用|健康状态|健康检查|在线吗)[?？]?");
    public static List<String> requested(String prompt){
        if(Set.of("检查四大中间件","检查四大中间件健康状态","检查四项服务","检查四个中间件","一键检查中间件").contains(prompt))return IDS;
        String text=prompt.strip().toLowerCase(Locale.ROOT).replaceAll("[ \\t　]+","");
        var match=SINGLE.matcher(text);
        if(match.matches())return List.of(switch(match.group(1)){
           case "数据库","postgresql","postgres"->"db.health";
           case "缓存","redis"->"redis.health";
           case "搜索引擎","elasticsearch"->"es.health";
           case "消息队列","rabbitmq"->"amqp.health";
           default->throw new IllegalStateException();
        });
        if(!text.matches("(?:请)?(?:直接)?调用.*"))return List.of();
        String list=text.replaceFirst("^(?:请)?(?:直接)?调用","")
          .replaceFirst("(?:四个)?(?:内置)?工具(?:[，,]不依赖注册项目)?(?:[，,]返回真实执行结果)?(?:[，,]禁止模拟)?$","");
        List<String> ids=Arrays.asList(list.split("[、，,]",-1));
        return IDS.containsAll(ids)&&new HashSet<>(ids).size()==ids.size()?List.copyOf(ids):List.of();
    }
    public static Map<String,Object> check(String name,Object raw){
        Object value=raw;
        if(raw instanceof String s)try{value=Json.parse(s);}catch(Exception ignored){}
        String status="UNKNOWN",fact="未能核实返回内容";
        if(name.equals("db.health")&&value instanceof List<?> l&&!l.isEmpty()&&l.getFirst() instanceof Map<?,?> m
          &&m.get("database") instanceof String&&m.get("version") instanceof String version&&version.startsWith("PostgreSQL")){
            status="PASS";fact="数据库可以连接并完成查询";
        }
        if(name.equals("redis.health")&&"PONG".equals(value)){status="PASS";fact="缓存服务正常回应 PONG";}
        if(name.equals("es.health")&&value instanceof Map<?,?> m&&m.get("status") instanceof String color&&Set.of("green","red","yellow").contains(color)&&m.get("timed_out") instanceof Boolean timeout){
            status=!timeout&&"green".equals(color)?"PASS":"FAIL";fact="搜索服务状态为 "+color+(timeout?"，查询超时":"");
        }
        if(name.equals("amqp.health")&&value instanceof Map<?,?> m&&m.get("connected") instanceof Boolean c&&m.get("channelOpen") instanceof Boolean ch){
            status=c&&ch?"PASS":"FAIL";fact=c&&ch?"消息队列连接及通道已打开":"消息队列连接或通道未打开";
        }
        return Json.map("tool",name,"state",status,"fact",fact);
    }
    public static String describe(Collection<Map<String,Object>> rows){
        if(rows.isEmpty())return "";
        var b=new StringBuilder("这次已取得的检查结果：");
        for(var row:rows)b.append("\n• ").append(row.get("fact")).append(row.get("seq")==null?"":"（记录 "+row.get("seq")+"）");
        return b.toString();
    }
}
