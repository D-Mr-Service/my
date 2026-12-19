package com.exchange.dmr.cn.agent.middleware;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.cli.AgentCli;
import com.exchange.dmr.cn.agent.persistence.schema.ManagedSchema;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.runtime.checkpoint.*;
import com.exchange.dmr.cn.agent.security.data.*;
import javax.sql.DataSource;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import static org.junit.jupiter.api.Assertions.*;
@EnabledIfSystemProperty(named="agent.managed.live",matches="true")
final class RuntimeV22LiveIT {
 @Test void encryptedJournalAndAliasRestart()throws Exception{
  String scope="v22it_"+UUID.randomUUID().toString().replace("-","").substring(0,12), namespace=scope+"c",secret="fixture-secret-v22",key="fixture-key-v22";
  try(var ctx=new SpringApplicationBuilder(AgentCli.class).web(WebApplicationType.NONE).run("--agent.scope="+scope,"--agent.command=","--agent.events.enabled=false","--agent.ui.es-metadata=false","--agent.ui.rabbit-wake=false")){
   var ds=ctx.getBean(DataSource.class);var schema=new ManagedSchema(ds::getConnection);var cipher=new CheckpointCipher(key,namespace);
   try{try(var j=new JdbcJournal(ds.getConnection(),namespace,"task",true,cipher)){j.save(Json.map("phase","READY","observation",secret));}
    try(var c=ds.getConnection();var q=c.prepareStatement("SELECT payload FROM agent_runtime.checkpoint WHERE tenant_id=? AND task_id=?")){q.setString(1,namespace);q.setString(2,"task");try(var r=q.executeQuery()){assertTrue(r.next());assertFalse(r.getString(1).contains(secret));assertTrue(r.getString(1).contains("checkpoint-aes-gcm-v1"));}}
    try(var j=new JdbcJournal(ds.getConnection(),namespace,"task",true,new CheckpointCipher(key,namespace))){assertEquals(secret,j.last().get("observation"));assertEquals(secret,j.record(1).get("observation"));}
    var records=new ManagedRecords(schema,namespace);var guard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));guard.configureAliasPersistence(new EncryptedAliasStore(records,key,namespace));guard.filter(Json.write(Json.map("api_key",secret)));
    var restored=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));restored.configureAliasPersistence(new EncryptedAliasStore(records,key,namespace));assertFalse(restored.filter(Json.write(Json.map("renamed",secret))).contains(secret));
    try(var c=ds.getConnection();var q=c.prepareStatement("SELECT body FROM agent_runtime.redaction_rule WHERE tenant_id=?")){q.setString(1,namespace);try(var r=q.executeQuery()){int n=0;while(r.next()){n++;assertFalse(r.getString(1).contains(secret));}assertTrue(n>0);}}
   }finally{try(var c=ds.getConnection()){for(String table:List.of("checkpoint","redaction_rule"))try(var q=c.prepareStatement("DELETE FROM agent_runtime."+table+" WHERE tenant_id=?")){q.setString(1,namespace);q.executeUpdate();}}}
  }
 }
}
