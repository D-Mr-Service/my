package com.exchange.dmr.cn.agent.middleware;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.runtime.chat.ChatStore;
import javax.sql.DataSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import static org.junit.jupiter.api.Assertions.*;
/** Explicit opt-in, isolated PostgreSQL transactional outbox and review state test. */
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
final class RuntimeV20LiveIT {
 @Test void committedProjectionAndReviewFencing()throws Exception {
  String scope="v20it_"+UUID.randomUUID().toString().replace("-","").substring(0,12),tenant=scope+"c";
  try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.events.enabled=false","--agent.ui.es-metadata=false")){
   var ds=ctx.getBean(DataSource.class);var store=new ChatStore(new ManagedSchema(ds::getConnection),ds::getConnection,tenant);var box=store.outbox();
   try{
    store.submit("chat","first","v20 fixture",Json.map("createIfMissing",true,"mode","TASK","maxCalls",48L,"totalTokens",300000L,"maxSeconds",3600L));
    var old=box.pending(ProjectionOutbox.Target.REDIS,4).getFirst();assertEquals(1L,old.version());assertEquals(1,box.pending(ProjectionOutbox.Target.ES,4).size());
    long attempt=ChatStore.attempt(store.claim());var next=box.pending(ProjectionOutbox.Target.REDIS,4).getFirst();assertTrue(next.version()>old.version());assertFalse(box.acknowledge(ProjectionOutbox.Target.REDIS,old));
    assertThrows(java.io.IOException.class,()->box.drain(ProjectionOutbox.Target.REDIS,(e,b)->{throw new java.io.IOException("simulated sink outage");},4));assertEquals(next.version(),box.pending(ProjectionOutbox.Target.REDIS,4).getFirst().version());
    assertTrue(box.acknowledge(ProjectionOutbox.Target.REDIS,next));assertTrue(box.pending(ProjectionOutbox.Target.REDIS,4).isEmpty());assertEquals(1,box.pending(ProjectionOutbox.Target.ES,4).size());
    store.finish("first","COMPLETE",Json.map("answer","fixture answer","calls",1L,"tokens",2L),null,attempt);var terminal=box.pending(ProjectionOutbox.Target.REDIS,4).getFirst();assertTrue(terminal.version()>next.version());assertEquals("COMPLETE",Json.obj(Json.parse(ProjectionOutbox.wire(terminal))).get("state"));
    assertFalse(store.claimReview("first",attempt+1));assertTrue(store.claimReview("first",attempt));assertFalse(store.claimReview("first",attempt));assertFalse(store.finishReview("first",attempt+1,Json.map("state","ADVISORY_READY")));assertTrue(store.finishReview("first",attempt,Json.map("state","ADVISORY_READY")));assertFalse(store.finishReview("first",attempt,Json.map("state","ADVISORY_READY")));
    // The source transaction rolls back together with the outbox mutation.
    try(var c=ds.getConnection()){c.setAutoCommit(false);try{ProjectionOutbox.enqueue(c,tenant,"first");}finally{c.rollback();}}assertEquals(terminal.version(),box.pending(ProjectionOutbox.Target.REDIS,4).getFirst().version());
   }finally{try(var c=ds.getConnection()){for(String table:List.of("projection_outbox","checkpoint","chat_turn","chat_session"))try(var p=c.prepareStatement("DELETE FROM agent_runtime."+table+" WHERE tenant_id=?")){p.setString(1,tenant);p.executeUpdate();}}}
  }
 }
}
