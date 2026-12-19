package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.checkpoint.*;
import com.exchange.dmr.cn.agent.runtime.event.TaskEventInbox;
import com.exchange.dmr.cn.agent.tool.database.ManagedDatabaseTools;
import com.exchange.dmr.cn.agent.tool.rabbitmq.DurableMessageInbox;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import static org.junit.jupiter.api.Assertions.*;

/** Opt-in actual PostgreSQL test. The sinks are local callbacks, not real Redis/ES/MQ. */
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
final class RuntimeV24LiveIT {
 @Test void migrationTimerInboxAndBusinessTransaction()throws Exception {
  String scope="v24it_"+UUID.randomUUID().toString().replace("-","").substring(0,12), table=scope, secret="fixture-secret-v24";
  try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.events.enabled=false","--agent.ui.es-metadata=false","--agent.ui.rabbit-wake=false")) {
   var ds=ctx.getBean(DataSource.class);var schema=new ManagedSchema(ds::getConnection);var cipher=new CheckpointCipher("fixture-key-v24",scope);
   try {
    try(var j=new JdbcJournal(ds.getConnection(),scope,"task",true)){j.save(Json.map("phase","READY","observation",secret));}
    assertEquals(1,CheckpointMigration.batch(schema,cipher,scope,4));assertEquals(0,CheckpointMigration.batch(schema,cipher,scope,4));
    try(var c=ds.getConnection();var q=c.prepareStatement("SELECT payload FROM agent_runtime.checkpoint WHERE tenant_id=?")){q.setString(1,scope);try(var rows=q.executeQuery()){assertTrue(rows.next());assertFalse(rows.getString(1).contains(secret));assertTrue(rows.getString(1).contains("checkpoint-aes-gcm-v1"));}}
    try(var j=new JdbcJournal(ds.getConnection(),scope,"task",true,cipher)){assertEquals(secret,j.last().get("observation"));}
    var records=new ManagedRecords(schema,scope);var events=new TaskEventInbox(records);events.submitAt("future","task","fixture",System.currentTimeMillis()+60000);assertNull(events.claim());events.submit("now","task","fixture");var claimed=events.claim();assertEquals("now",claimed.id());events.finish(claimed,"DONE");assertNull(new TaskEventInbox(records).claim());
    var inbox=new DurableMessageInbox(records,cipher,scope);byte[] body=secret.getBytes(StandardCharsets.UTF_8);var stored=inbox.accept("fixture","id",body);assertFalse(stored.duplicate());assertTrue(new DurableMessageInbox(records,cipher,scope).accept("fixture","id",body).duplicate());assertThrows(IllegalStateException.class,()->inbox.accept("fixture","id",new byte[]{1}));
    assertFalse(Json.write(records.get(ManagedRecords.Kind.MESSAGE_RECEIPT,stored.id())).contains(Base64.getEncoder().encodeToString(body)));
    var registry=new CapabilityRegistry();for(var tool:new ManagedDatabaseTools(schema,scope).tools(true))registry.register(tool);
    registry.execute("db.put",Map.of("table",table,"id","fixture-id","values",Json.write(Json.map("value",secret)),"types","{\"value\":\"TEXT\"}"));
    assertThrows(IllegalStateException.class,()->schema.transaction(c->{BusinessOutbox.enqueue(c,scope,table,"rollback-id","UPSERT");throw new IllegalStateException("rollback fixture");}));
    var outbox=new BusinessOutbox(ds::getConnection,scope);var delivered=new ArrayList<String>();assertEquals(1,outbox.drain(BusinessOutbox.Target.REDIS,(e,wire)->delivered.add(wire),4));assertFalse(delivered.getFirst().contains(secret));assertFalse(delivered.getFirst().contains("fixture-id"));assertEquals(0,outbox.drain(BusinessOutbox.Target.REDIS,(e,wire)->fail("duplicate acknowledgement"),4));
    assertEquals(0,outbox.drain(BusinessOutbox.Target.ES,(e,wire)->{throw new IllegalStateException("fixture sink failure");},4));assertEquals(0,new BusinessOutbox(ds::getConnection,scope).drain(BusinessOutbox.Target.ES,(e,wire)->fail("persistent backoff not respected"),4));
    registry.execute("db.delete",Map.of("table",table,"id","fixture-id"));assertEquals(1,outbox.drain(BusinessOutbox.Target.REDIS,(e,wire)->{assertEquals(2,e.version());assertEquals("DELETE",e.operation());},4));
   }finally{try(var c=ds.getConnection()){for(String name:List.of("checkpoint","event","message_receipt","business_outbox"))try(var q=c.prepareStatement("DELETE FROM agent_runtime."+name+" WHERE tenant_id=?")){q.setString(1,scope);q.executeUpdate();}try(var s=c.createStatement()){s.execute("DROP TABLE IF EXISTS "+ManagedSchema.table(ManagedSchema.businessTable(table)));}}}
  }
 }
}
