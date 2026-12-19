package com.exchange.dmr.cn.agent.persistence.schema;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.database.ManagedDatabaseTools;
import com.exchange.dmr.cn.agent.tool.workspace.DatabaseWorkspaceTools;
import com.exchange.dmr.cn.agent.middleware.ManagedMiddleware;
import com.exchange.dmr.cn.agent.tool.elasticsearch.ElasticsearchTools;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.*;

/** Deterministic JDBC contract fixture, NOT a PostgreSQL engine. Live test is separate. */
public final class ManagedSchemaChecks {
 private static int passed;
 private static void check(boolean b,String msg){if(!b)throw new AssertionError(msg);}
 private static void pass(String msg){passed++;System.out.println("PASS "+msg);}
 @FunctionalInterface interface Action{void run()throws Exception;}
 private static void rejected(Action a)throws Exception{try{a.run();}catch(IllegalArgumentException|SQLException expected){return;}throw new AssertionError("Expected rejection");}
 @SuppressWarnings("unchecked") static <T>T proxy(Class<T> type,InvocationHandler handler){return (T)Proxy.newProxyInstance(type.getClassLoader(),new Class<?>[]{type},handler);}
 static final class Fixture{
    final Map<String,LinkedHashMap<String,String>> tables=new LinkedHashMap<>();
    final Map<String,List<String>> keys=new HashMap<>();
    final List<String> sql=new ArrayList<>(); final List<Map<Integer,Object>> inserts=new ArrayList<>(); final List<Map<Integer,Object>> businessEvents=new ArrayList<>(); int commits,rollbacks;boolean failInsert,ignoreTypeChange;
    Connection open(){var before=new LinkedHashMap<String,LinkedHashMap<String,String>>();tables.forEach((k,v)->before.put(k,new LinkedHashMap<>(v)));var beforeKeys=new HashMap<>(keys);
        return proxy(Connection.class,(obj,m,a)->switch(m.getName()){
            case "setAutoCommit","close"->null;case "getAutoCommit"->false;case "commit"->{commits++;yield null;}case "rollback"->{rollbacks++;tables.clear();tables.putAll(before);keys.clear();keys.putAll(beforeKeys);yield null;}
            case "createStatement"->proxy(Statement.class,(o,n,b)->switch(n.getName()){case "close"->null;case "execute"->{ddl((String)b[0]);yield false;}default->throw new UnsupportedOperationException(n.getName());});
            case "prepareStatement"->prepared((String)a[0]);default->throw new UnsupportedOperationException(m.getName());});}
    PreparedStatement prepared(String text){sql.add(text);var params=new TreeMap<Integer,Object>();return proxy(PreparedStatement.class,(o,m,a)->switch(m.getName()){
        case "setString","setInt"->{params.put((Integer)a[0],a[1]);yield null;}case "setQueryTimeout","close"->null;case "execute"->true;
        case "executeQuery"->{String name=(String)params.get(2);var rows=new ArrayList<List<String>>();if(text.contains("information_schema.columns")){tables.getOrDefault(name,new LinkedHashMap<>()).forEach((k,v)->rows.add(List.of(k,v)));}else if(text.contains("PRIMARY KEY")){for(String k:keys.getOrDefault(name,List.of()))rows.add(List.of(k));}else if(!text.startsWith("SELECT 1 FROM ")||!text.contains(" WHERE tenant_id<>? LIMIT 1"))throw new UnsupportedOperationException(text);yield results(rows);}
        case "executeUpdate"->{if(failInsert)throw new SQLException("fixture failed insert");if(text.startsWith("INSERT INTO agent_runtime.business_outbox"))businessEvents.add(new TreeMap<>(params));else inserts.add(new TreeMap<>(params));yield 1;}
        default->throw new UnsupportedOperationException(m.getName());});}
    ResultSet results(List<List<String>> rows){int[] pos={-1};return proxy(ResultSet.class,(o,m,a)->switch(m.getName()){case "next"->++pos[0]<rows.size();case "getString"->rows.get(pos[0]).get((Integer)a[0]-1);case "close"->null;default->throw new UnsupportedOperationException(m.getName());});}
    void ddl(String text){sql.add(text);if(text.startsWith("SET LOCAL ")||text.startsWith("CREATE SCHEMA IF NOT EXISTS")||text.startsWith("CREATE INDEX IF NOT EXISTS")||text.startsWith("LOCK TABLE "))return;
       var create=Pattern.compile("CREATE TABLE IF NOT EXISTS \\\"agent_runtime\\\"\\.\\\"([a-z0-9_]+)\\\" \\((.*),PRIMARY KEY \\((.*)\\)\\)").matcher(text);
       if(create.matches()){var fields=new LinkedHashMap<String,String>();for(String def:create.group(2).split(",")){var f=Pattern.compile("\\\"([a-z0-9_]+)\\\" (.*?)(?: NOT NULL)?$").matcher(def);if(!f.matches())throw new AssertionError(def);fields.put(f.group(1),f.group(2));}tables.putIfAbsent(create.group(1),fields);keys.putIfAbsent(create.group(1),Arrays.stream(create.group(3).split(",")).map(x->x.replace("\"","")).toList());return;}
       var alter=Pattern.compile("ALTER TABLE \\\"agent_runtime\\\"\\.\\\"([a-z0-9_]+)\\\" ADD COLUMN IF NOT EXISTS \\\"([a-z0-9_]+)\\\" (.*)").matcher(text);
       if(alter.matches()){tables.get(alter.group(1)).putIfAbsent(alter.group(2),alter.group(3));return;}var conversion=Pattern.compile("ALTER TABLE \"agent_runtime\"\\.\"([a-z0-9_]+)\" ALTER COLUMN \"([a-z0-9_]+)\" TYPE (.+) USING .+").matcher(text);if(conversion.matches()){if(!ignoreTypeChange)tables.get(conversion.group(1)).put(conversion.group(2),conversion.group(3));return;}throw new AssertionError("Unexpected DDL "+text);}
    long count(String prefix){return sql.stream().filter(s->s.startsWith(prefix)).count();}
 }
 public static void main(String[] args)throws Exception{
    var f=new Fixture();var schema=new ManagedSchema(f::open);schema.initialize();check(f.tables.keySet().equals(Set.of("checkpoint","knowledge","workspace","skill","capability","language","translation","learning","usage","event","audit","vector","model_proxy","model_network_health","chat_session","chat_turn","control","redaction_rule","projection_outbox","repair_experience","business_outbox","message_receipt")),"core tables");check(f.count("CREATE TABLE")==22,"create count");pass("automatic initialization emits twenty-two managed CREATE TABLE statements");
    schema.initialize();check(f.count("CREATE TABLE")==22&&f.count("ALTER TABLE")==0,"repeat init");pass("second initialization skips existing tables and fields");
    f.tables.get("knowledge").remove("source_ref");schema.initialize();check(f.tables.get("knowledge").get("source_ref").equals("text")&&f.count("ALTER TABLE")==1,"missing field");pass("missing core field added without table replacement");
    var db=new ManagedDatabaseTools(schema,"default");var put=db.tools(true).stream().filter(t->t.id().equals("db.put")).findFirst().orElseThrow();String malicious="x'); DROP TABLE auth; --";
    put.execute(Map.of("table","notes","id","r1","values",Json.write(Json.map("title",malicious)),"types","{\"title\":\"TEXT\"}"));check(f.tables.containsKey("data_notes")&&f.inserts.getLast().get(3).equals(malicious)&&f.sql.stream().noneMatch(s->s.contains(malicious))&&f.businessEvents.size()==1&&f.businessEvents.getFirst().get(4).equals("UPSERT"),"typed bound value and transactional outbox");pass("db.put auto-creates table and binds data instead of concatenating SQL");
    put.execute(Map.of("table","notes","id","r1","values","{\"priority\":2}","types","{\"priority\":\"INTEGER\"}"));check(f.tables.get("data_notes").get("title").equals("text")&&f.tables.get("data_notes").get("priority").equals("bigint"),"add column");pass("db.put adds only the new field; old schema unchanged");
    int rollbacks=f.rollbacks;rejected(()->put.execute(Map.of("table","notes","id","r1","values","{\"title\":2}","types","{\"title\":\"INTEGER\"}")));check(f.rollbacks==rollbacks+1&&f.tables.get("data_notes").get("title").equals("text"),"type conflict");pass("incompatible existing field type rejected and rolled back");
    f.failInsert=true;rejected(()->put.execute(Map.of("table","notes","id","r2","values","{\"new_field\":\"abc\"}","types","{\"new_field\":\"TEXT\"}")));check(!f.tables.get("data_notes").containsKey("new_field"),"DDL and data transaction rollback");f.failInsert=false;pass("schema extension and row upsert use one transaction; simulated failed write rolls back");
    int statements=f.sql.size();rejected(()->schema.ensureBusiness("public.auth",List.of(new ManagedSchema.Field("x",ManagedSchema.Type.TEXT))));rejected(()->schema.ensureBusiness("notes",List.of(new ManagedSchema.Field("tenant_id",ManagedSchema.Type.TEXT))));rejected(()->new ManagedSchema.Field("x;drop",ManagedSchema.Type.TEXT));check(f.sql.size()==statements,"invalid input zero SQL");check(db.tools(false).stream().noneMatch(t->Set.of("db.put","db.ensure_table","db.delete").contains(t.id())),"read only");pass("unsafe identifiers, protected identity columns and read-only writes blocked");
    rejected(()->DatabaseWorkspaceTools.path("../auth"));rejected(()->DatabaseWorkspaceTools.path("/etc/passwd"));check(DatabaseWorkspaceTools.path("notes/a.txt").equals("notes/a.txt"),"logical path");pass("database workspace refuses arbitrary host paths");
    var props=Map.of("spring.data.redis.host","localhost","spring.elasticsearch.uris","http://127.0.0.1:9200","spring.rabbitmq.host","localhost");var tools=ManagedMiddleware.tools((k,d)->props.getOrDefault(k,d),"default",true);var ids=tools.stream().map(t->t.id()).toList();check(ids.containsAll(List.of("redis.set","es.index","amqp.publish")),"configured capabilities");pass("existing Spring property names automatically register middleware tools, no external manifests");
    var created=new AtomicBoolean(false);var heads=new java.util.concurrent.atomic.AtomicInteger();var creates=new java.util.concurrent.atomic.AtomicInteger();var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);server.createContext("/",x->{try{String path=x.getRequestURI().getPath(),method=x.getRequestMethod();int status=200;if(path.equals("/agent-default")&&method.equals("HEAD")){heads.incrementAndGet();status=created.get()?200:404;x.sendResponseHeaders(status,-1);return;}if(path.equals("/agent-default")&&method.equals("PUT")){created.set(true);creates.incrementAndGet();}byte[] body="{\"result\":\"created\"}".getBytes(StandardCharsets.UTF_8);x.sendResponseHeaders(status,body.length);x.getResponseBody().write(body);}finally{x.close();}});server.start();try{var es=ElasticsearchTools.managed("http://127.0.0.1:"+server.getAddress().getPort(),"agent-default","").tools(true).stream().filter(t->t.id().equals("es.index")).findFirst().orElseThrow();es.execute(Map.of("id","a","document","{\"hello\":1}"));es.execute(Map.of("id","b","document","{\"hello\":2}"));check(heads.get()==2&&creates.get()==1,"lazy create");pass("ES index automatically created on first write and skipped on second write (HTTP fixture)");}finally{server.stop(0);}
    System.out.println("MANAGED PASS "+passed);
 }
}
