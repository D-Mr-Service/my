package com.exchange.dmr.cn.agent.persistence.schema;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecordsFixture;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.service.ManagedAgentService;
import java.util.*;
public final class ConversationV36Checks{
 public static void main(String[] args)throws Exception{
  var ddl=new ManagedSchemaChecks.Fixture();var db=new ManagedRecordsFixture();var boot=new java.util.concurrent.atomic.AtomicBoolean(true);
  try(var agent=new ManagedAgentService(()->boot.get()?ddl.open():db.open(),"local",List.of())){
   boot.set(false);
   for(String prompt:List.of("1+1","请问0.1加0.2等于多少？","记住：我的爱好是游泳","更正：我的爱好是游泳改为我的爱好是跑步","忘记：我的爱好是跑步")){
    var result=agent.shortcut(Json.map("prompt",prompt,"id","test123"));
    if(result==null||result.goal()!=null||!Long.valueOf(0).equals(result.result().get("calls")))throw new AssertionError(prompt);
    var answer=Json.str(result.result(),"answer");if(!List.of("结果是 2","结果是 0.3","已记住。","已经更正。","已从长期记忆移除。历史对话和审计记录仍保留。").contains(answer))throw new AssertionError(answer);
    System.out.println("PASS direct, no background job or model: "+answer);
   }
  }
 }
}
