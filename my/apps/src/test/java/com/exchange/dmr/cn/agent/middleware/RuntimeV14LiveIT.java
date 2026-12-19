package com.exchange.dmr.cn.agent.middleware;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.host.owner.OwnerAgentOperations;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.runtime.chat.ChatStore;
import com.exchange.dmr.cn.agent.runtime.checkpoint.JdbcJournal;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import javax.sql.DataSource;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real PostgreSQL/Pgpool plus Spring middleware wiring. No DeepSeek key needed. */
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
final class RuntimeV14LiveIT {
 @Test void restoreCommittedAnswerAndFenceOldAttempt()throws Exception{
  String scope="v14it_"+UUID.randomUUID().toString().replace("-","").substring(0,12),chatScope=scope+"c";
  try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.events.enabled=false","--agent.ui.es-metadata=false")){
   var ds=ctx.getBean(DataSource.class);var ops=ctx.getBean(OwnerAgentOperations.class);var store=new ChatStore(new ManagedSchema(ds::getConnection),ds::getConnection,chatScope);
   try{
    var options=Json.map("createIfMissing",true,"mode","TASK","maxCalls",48L,"totalTokens",300000L,"maxSeconds",3600L);
    assertEquals("QUEUED",store.submit("chat","first","test only",options).get("state"));assertEquals("first",store.submit("chat","first","test only",options).get("id"));var claimed=store.claim();long attempt=ChatStore.attempt(claimed);assertEquals(1L,attempt);
    try(var journal=new JdbcJournal(ds.getConnection(),chatScope,"first",true)){journal.save(Json.map("phase","COMPLETE","activeTask","root","answer","committed answer","locale","zh-CN","calls",1L,"tokens",25L));}
    store.finish("first","INTERRUPTED",null,"simulated post-checkpoint SQL failure",attempt);assertEquals("INTERRUPTED",store.get("first").get("state"));assertTrue(store.interruptedTerminal(4).contains("first"));var recovered=store.reconcile("first");assertEquals("COMPLETE",recovered.get("state"));assertEquals("committed answer",Json.obj(recovered.get("result")).get("answer"));
    assertTrue(store.pendingPresentation(4).contains("first"));var source=Json.obj(store.get("first").get("result"));var styled=new LinkedHashMap<>(source);styled.put("answer","styled delivery");styled.put("presentationState","READY");styled.put("sourceAnswer","not allowed to overwrite");styled.put("calls",999L);assertFalse(store.finishPresentation("first",attempt+1,source,styled));assertTrue(store.finishPresentation("first",attempt,source,styled));assertFalse(store.finishPresentation("first",attempt,source,styled));assertEquals("committed answer",Json.obj(store.get("first").get("result")).get("sourceAnswer"));assertEquals(1L,Json.obj(store.get("first").get("result")).get("calls"));assertFalse(store.pendingPresentation(4).contains("first"));
    var auto=new LinkedHashMap<>(options);auto.put("mode","AUTO");store.submit("chat","second","second test",auto);assertTrue(Json.str(store.get("second"),"goal").contains("committed answer"));assertFalse(Json.str(store.get("second"),"goal").contains("styled delivery"));long old=ChatStore.attempt(store.claim());store.finish("second","BLOCKED",null,"test",old);store.retry("second","extend",Map.of());long next=ChatStore.attempt(store.claim());assertEquals(old+1,next);store.finish("second","COMPLETE",Json.map("answer","stale"),null,old);assertEquals("RUNNING",store.get("second").get("state"));store.finish("second","CANCELLED",null,null,next);assertEquals("CANCELLED",store.get("second").get("state"));
    var sync=Json.obj(Json.parse(ops.execute("ui.sync.status",Map.of())));assertEquals(Boolean.TRUE,Json.obj(sync.get("projection")).get("redisConfigured"));assertEquals(Boolean.TRUE,Json.obj(sync.get("rabbit")).get("configured"));
    System.out.println("V14 LIVE: PostgreSQL atomic first submit, idempotency, committed answer recovery, old attempt fencing and configured Spring Redis/Rabbit adapters");
   }finally{try(var c=ds.getConnection()){for(String table:List.of("checkpoint","projection_outbox","chat_turn","chat_session"))try(var p=c.prepareStatement("DELETE FROM agent_runtime."+table+" WHERE tenant_id=?")){p.setString(1,chatScope);p.executeUpdate();}}}
  }
 }
}
