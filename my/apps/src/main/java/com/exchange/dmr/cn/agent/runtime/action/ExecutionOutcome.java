package com.exchange.dmr.cn.agent.runtime.action;
import com.exchange.dmr.cn.agent.api.Json;
import java.util.Map;
/** Common public receipt. RETURNED means adapter returned, not an unverified business assertion. */
public final class ExecutionOutcome {
 private ExecutionOutcome(){}
 public static Map<String,Object> of(String kind,String name,String status,String code,String explanation){return Json.map("version",1,"kind",kind,"name",name,"status",status,"code",code,"explanation",explanation);}
 public static Throwable unwrap(Throwable error){var seen=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());while(seen.add(error)&&(error instanceof java.util.concurrent.ExecutionException||error instanceof java.util.concurrent.CompletionException||error instanceof java.lang.reflect.InvocationTargetException)&&error.getCause()!=null)error=error.getCause();return error;}
 public static Map<String,Object> failure(Throwable error){
  error=unwrap(error);if(error instanceof com.exchange.dmr.cn.agent.tool.api.ToolInputException input){var details=new java.util.LinkedHashMap<String,Object>(input.detail());details.put("type","ToolInputException");return details;}
  if(error instanceof com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy.NoEffect no){return Json.map("type","NoEffect","code",no.code(),"sideEffect","NONE");}
  if(error instanceof com.exchange.dmr.cn.agent.tool.math.Calculator.ZeroDivisor)
    return Json.map("type","ZeroDivisor","code","DIVISION_BY_ZERO","guidance","Division by zero is undefined. Do not retry this expression. Continue independent questions.");
  if(error instanceof com.exchange.dmr.cn.agent.tool.math.Calculator.InvalidMath)
    return Json.map("type","InvalidMath","code","INVALID_ARGUMENT","guidance","Use LOAD_SKILL calculator to verify operation, dimensions and domain. Send one corrected expression per call. Skip unsupported items and continue independent questions.");
  var result=Json.map("type",error.getClass().getSimpleName(),"code","UNCLASSIFIED");
  var visited=java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<Throwable,Boolean>());
  for(Throwable t=error;t!=null&&visited.add(t);t=t.getCause()){
   if(t instanceof com.exchange.dmr.cn.agent.connector.transport.HttpTransport.StatusException h){result.put("type","HTTP");result.put("code",h.category());result.put("httpStatus",h.status);result.put("retryAfterSeconds",h.retryAfterSeconds);return result;}
   if(t instanceof com.exchange.dmr.cn.agent.tool.redis.RedisTools.Rejected r){result.put("type","REDIS");result.put("code","REDIS_"+r.code());return result;}
   if(t instanceof java.io.EOFException){result.put("code","CONNECTION_EOF");return result;}
   if(t instanceof java.sql.SQLException sql){result.put("type","SQL");String state=sql.getSQLState();if(state!=null&&state.matches("[A-Z0-9]{5}"))result.put("sqlState",state);result.put("code",state!=null&&state.startsWith("08")?"CONNECTION_FAILURE":"SQL_ERROR");return result;}
   if(t instanceof java.net.SocketTimeoutException||t instanceof java.util.concurrent.TimeoutException||t instanceof java.net.http.HttpTimeoutException){result.put("code","TIMEOUT");return result;}
   if(t instanceof javax.net.ssl.SSLException){result.put("code","TLS_FAILURE");return result;}
   if(t instanceof java.net.ConnectException||t instanceof java.net.UnknownHostException){result.put("code","CONNECT_FAILURE");return result;}
   if(t instanceof SecurityException){result.put("code","PERMISSION_DENIED");return result;}
   if(t instanceof IllegalArgumentException){result.put("code","INVALID_ARGUMENT");return result;}
  }return result;
 }
 public static String category(String kind,String name){if(kind.contains("SKILL")||name.startsWith("skill."))return "SKILL";if(name.startsWith("knowledge."))return "KNOWLEDGE";if(name.startsWith("redis."))return "REDIS";if(name.startsWith("es."))return "ES";if(name.startsWith("amqp.")||name.startsWith("mq."))return "MQ";if(name.startsWith("db."))return "SQL";return kind.equals("CALL_TOOL")?"TOOL":kind;}
}
