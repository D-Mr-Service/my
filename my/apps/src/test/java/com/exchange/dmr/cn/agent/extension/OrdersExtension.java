package com.exchange.dmr.cn.agent.extension;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.runtime.repair.WriteReadback;

/** Test example. Inject a real business service instead of the in-memory instance in production. */
public final class OrdersExtension implements ProjectExtension {
 public interface Orders {
  String read(String id);
  boolean cancel(String id);
 }
 public static final class Demo implements Orders{
  private final Map<String,String> data=new ConcurrentHashMap<>();
  public String read(String id){return data.get(id);}
  public boolean cancel(String id){return data.replace(id,"NEW","CANCELLED");}
 }
 private final String id,version;private final Orders service;
 public OrdersExtension(){this("orders","1.0",new Demo());}
 public OrdersExtension(String id,String version,Orders orders){this.id=id;this.version=version;service=orders;}
 public String id(){return id;}
 public String version(){return version;}
 public String title(){return "订单管理 "+id;}
 public String purpose(){return "查询和取消未发货订单";}
 public List<String> aliases(){return List.of("订单","退单");}
 private String t(String key){return "project."+id+"."+key;}
 private String s(String key){return "project-"+id+"-"+key;}
 public Collection<Tool> tools(){
  var get=Tools.of(t("lookup"),"查询订单状态",Map.of("id","订单号"),Tool.Effect.READ_ONLY,a->Json.write(service.read(a.get("id"))));
  Tool cancel=new Tool(){
   public String id(){return t("cancel");}
   public String description(){return "只取消明确选中的待处理订单";}
   public Effect effect(){return Effect.WRITE;}
   public Map<String,String> arguments(){return Map.of("id","订单号","confirm","重复订单号");}
   public void validateInput(Map<String,String> a){if(a.get("id").isBlank()||!a.get("id").equals(a.get("confirm")))throw ToolInputException.invalid("confirm","Must match id");}
   public String execute(Map<String,String> a){validateInput(a);return Json.write(Json.map("changed",service.cancel(a.get("id"))));}
   public Optional<WriteReadback.Plan> readback(Map<String,Object> args){
    return Optional.of(new WriteReadback.Plan(t("lookup"),Map.of("id",args.get("id")),WriteReadback.Shape.SCALAR,"CANCELLED","NEW",false));
   }
  };
  return List.of(get,cancel);
 }
 public Map<String,String> skills(){return Map.of(s("check"),"查询订单。按原始订单号读取，不猜测。",s("cancel"),"取消订单。先查状态，确认目标，再取消并回查。结果不明时只能核对。",s("verify"),"核实状态。按同一订单号重新读取。");}
 public Map<String,List<String>> bindings(){return Map.of(t("lookup"),List.of(s("check"),s("verify"),s("cancel")),t("cancel"),List.of(s("cancel")));}
 public Map<String,Map<String,String>> writes(){return Map.of(t("cancel"),Map.of("identity","id","dedup","订单号 + NEW 状态条件更新","verify",t("lookup"),"compensation","禁止自动恢复"));}
 public Map<String,Object> knowledge(){return Json.map("dataSourceRef","ordersService","tables",Json.map("orders",Json.map("id","订单号，主键","state","状态 NEW 待处理，CANCELLED 已取消","customer_id","客户编号","amount","金额，元，精确到分"),"customers",Json.map("id","客户主键")),"relations",List.of(Json.map("type","LOGICAL","from",List.of("orders.customer_id"),"to",List.of("customers.id"))),"rules",List.of("仅 NEW 可取消。不能绕过订单服务直接修改表。","已发货或状态未知时停止。"));}
 public Map<String,List<Map<String,Object>>> flows(){return Map.of(s("cancel"),List.of(
  Json.map("id","before","tool",t("lookup"),"args","用户选定的订单号","failure","停止并核实"),
  Json.map("id","change","tool",t("cancel"),"after",List.of("before"),"when","NEW 并已确认","args","沿用同一订单号","failure","只读回查"),
  Json.map("id","verify","tool",t("lookup"),"after",List.of("change"),"when","核对结果","expect","CANCELLED","failure","交付未知，禁止重做")));}
 public Map<String,Check> checks(){
  if(!(service instanceof Demo demo))return Map.of();
  Check test=new Check(){
   public boolean verify(String resource){if(!resource.matches("test_[a-f0-9]{32}")||demo.data.putIfAbsent(resource,"NEW")!=null)throw new IllegalStateException();
    return "NEW".equals(service.read(resource))&&service.cancel(resource)&&"CANCELLED".equals(service.read(resource))&&!service.cancel(resource);}
   public void cleanup(String key){demo.data.remove(key);if(service.read(key)!=null)throw new IllegalStateException();}
  };
  return Map.of(t("cancel"),test,s("cancel"),test,t("lookup"),test);
 }
}
