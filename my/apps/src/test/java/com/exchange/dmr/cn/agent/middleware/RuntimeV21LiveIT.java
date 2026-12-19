package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.chat.ChatStore;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy;
import com.exchange.dmr.cn.agent.tool.workspace.DatabaseWorkspaceTools;
import javax.sql.DataSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import static org.junit.jupiter.api.Assertions.*;

/** Explicit opt-in live PostgreSQL test; no commercial model or external sink is required. */
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
final class RuntimeV21LiveIT {
 @Test void logicalFileTransactionsAndOutboxFailureIsolation() throws Exception {
  String scope="v21it_"+UUID.randomUUID().toString().replace("-","").substring(0,12),namespace=scope+"c";
  try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.events.enabled=false","--agent.ui.es-metadata=false","--agent.ui.rabbit-wake=false")){
   var ds=ctx.getBean(DataSource.class);var schema=new ManagedSchema(ds::getConnection);var registry=new CapabilityRegistry();for(var tool:new DatabaseWorkspaceTools(schema,namespace,"filetask").tools())registry.register(tool);
   try{
    String original="class Demo { int n = 1; }";registry.execute("file.create",Json.map("path","Demo.java","content",original));String hash=Json.str(Json.obj(Json.parse(registry.execute("file.stat",Json.map("path","Demo.java")))),"sha256");
    var replace=Json.map("path","Demo.java","expectedSha256",hash,"oldText","n = 1","newText","n = 2");String receipt=registry.execute("file.replace",replace);assertEquals("class Demo { int n = 2; }",registry.execute("file.read",Json.map("path","Demo.java")));assertThrows(RepairPolicy.NoEffect.class,()->registry.execute("file.replace",replace));assertTrue(registry.execute("file.search",Json.map("query","n = 2","offset","0","limit","10")).contains("Demo.java"));
    String current=Json.str(Json.obj(Json.parse(receipt)),"sha256");registry.execute("file.move",Json.map("path","Demo.java","to","Moved.java","expectedSha256",current));assertEquals("class Demo { int n = 2; }",registry.execute("file.read",Json.map("path","Moved.java")));registry.execute("file.delete",Json.map("path","Moved.java","expectedSha256",current));assertThrows(IllegalArgumentException.class,()->registry.execute("file.read",Json.map("path","Moved.java")));
    var store=new ChatStore(schema,ds::getConnection,namespace);for(String task:List.of("first","second"))store.submit("chat-"+task,task,"v21 fixture",Json.map("createIfMissing",true,"mode","TASK","maxCalls",48L,"totalTokens",300000L,"maxSeconds",3600L));
    var box=store.outbox();var delivered=new ArrayList<String>();assertThrows(java.io.IOException.class,()->box.drain(ProjectionOutbox.Target.REDIS,(e,b)->{if(e.task().equals("first"))throw new java.io.IOException("fixture sink failure");delivered.add(e.task());},4));assertEquals(List.of("second"),delivered);assertEquals(List.of("first"),box.pending(ProjectionOutbox.Target.REDIS,4).stream().map(ProjectionOutbox.Event::task).toList());
   }finally{try(var c=ds.getConnection()){for(String table:List.of("workspace","projection_outbox","checkpoint","chat_turn","chat_session"))try(var statement=c.prepareStatement("DELETE FROM agent_runtime."+table+" WHERE tenant_id=?")){statement.setString(1,namespace);statement.executeUpdate();}}}
  }
 }
}
