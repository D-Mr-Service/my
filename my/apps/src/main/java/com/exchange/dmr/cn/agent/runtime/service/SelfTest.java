package com.exchange.dmr.cn.agent.runtime.service;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.extension.ProjectExtensions;
import com.exchange.dmr.cn.agent.persistence.record.ManagedRecords;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.chat.HealthSummary;
import com.exchange.dmr.cn.agent.skill.store.ManagedSkills;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Trusted, opt-in fixtures only. Never replay a pending or ambiguous test on a retry. */
public final class SelfTest {
 private static final ManagedRecords.Kind K=ManagedRecords.Kind.AUDIT;
 private final ManagedRecords db;
 private final AtomicBoolean busy=new AtomicBoolean();
 public SelfTest(ManagedRecords db){this.db=db;}

 // A skill and a tool may share the same ID. Keep their evidence separate.
 private record Item(String id,boolean skill) {}
 private static boolean uncertain(Map<String,Object> row){
  return "UNKNOWN".equals(row.get("state"))||Set.of("FAILED","PENDING").contains(row.get("cleanup"));
 }
 private static boolean available(Item item,Set<String> enabled,ProjectExtensions x){
  if(!item.skill())return enabled.contains(item.id());
  for(var project:x.projects()){
   if(!(project.get("bindings") instanceof Map<?,?> bindings))continue;
   for(var link:bindings.entrySet())
    if(((List<?>)link.getValue()).contains(item.id())&&!enabled.contains(link.getKey()))return false;
  }
  return true;
 }
 private static Set<String> retrySet(ProjectExtensions x,Map<String,Object> last,Set<String> held){
  var selected=new HashSet<String>();
  for(var k:(List<?>)last.getOrDefault("held",List.of()))held.add((String)k);
  for(var raw:(List<?>)last.get("rows")){
   var row=Json.obj(raw);
   String id=Json.str(row,"id");
   if(uncertain(row))held.add(id);
   else if("FAIL".equals(row.get("state")))selected.add(id);
  }
  selected.removeAll(held);
  var todo=new ArrayDeque<>(selected);
  var edges=new HashMap<String,Object>();
  for(var project:x.projects())
   if(project.get("affected") instanceof Map<?,?> map)edges.putAll(Json.obj(map));
  while(!todo.isEmpty()){
   String current=todo.removeFirst();
   for(var value:(List<?>)edges.getOrDefault(current,List.of())){
    String id=(String)value;
    if(!held.contains(id)&&selected.add(id))todo.addLast(id);
   }
  }
  if(selected.isEmpty())throw new IllegalArgumentException("没有可安全复验的失败项");
  return selected;
 }
 public Map<String,Object> run(ProjectExtensions x,CapabilityRegistry reg,String previous)throws Exception{
  if(!busy.compareAndSet(false,true))throw new IllegalStateException("已有验收在运行");
  try{
   var tools=new TreeSet<>(HealthSummary.IDS);
   var enabled=new HashSet<String>();
   for(var entry:reg.inventory(false)){
    String name=Json.str(entry,"id");
    tools.add(name);
    if(Boolean.TRUE.equals(entry.get("enabled")))enabled.add(name);
   }
   var skills=new TreeSet<>(ManagedSkills.builtins().keySet());
   skills.addAll(x.skills().keySet());
   var plan=new ArrayList<Item>();
   tools.forEach(id->plan.add(new Item(id,false)));
   skills.forEach(id->plan.add(new Item(id,true)));

   var held=new TreeSet<String>();
   long retry=0;
   String revision=x.stamp();
   if(!previous.isBlank()){
    var last=read("latest");
    if(!previous.equals(last.get("id"))||!revision.equals(last.get("revision"))||!"FINISHED".equals(last.get("stage")))
     throw new IllegalArgumentException("请核对最新验收记录和项目版本");
    var selected=retrySet(x,last,held);
    plan.removeIf(i->!selected.contains(i.id())||i.skill()&&!x.skills().containsKey(i.id()));
    retry=((Number)last.getOrDefault("retry",0L)).longValue()+1;
   }
   String run=UUID.randomUUID().toString();
   var rows=new ArrayList<Object>();
   var report=Json.map("id",run,"previous",previous,"revision",revision,"stage","RUNNING",
     "started",System.currentTimeMillis(),"calls",0L,"tokens",0L,"rows",rows,"retry",retry,
     "planned",plan.size(),"held",List.copyOf(held));
   db.locked(K,s->{
    s.put("selftest:"+run,report);
    s.put("selftest:latest",Json.map("id",run));
    return null;
   });
   for(var item:plan){
    String id=item.id();
    var row=Json.map("id",id,"kind",item.skill()?"SKILL":"TOOL","state","NOT_TESTED","cleanup","NOT_NEEDED");
    rows.add(row);
    var test=x.checks().get(id);
    if(test==null&&(item.skill()||!HealthSummary.IDS.contains(id)&&!id.equals("calculator")))continue;
    if(!available(item,enabled,x)){row.put("state","SKIPPED");continue;}
    String resource="test_"+UUID.randomUUID().toString().replace("-","");
    long start=System.nanoTime();
    row.put("state","UNKNOWN");
    if(test!=null){row.put("resource",resource);row.put("cleanup","PENDING");}
    db.put(K,"selftest:"+run,report);
    try{
     if(test!=null){
      row.put("state",test.verify(resource)?"PASS":"FAIL");
      row.put("evidence","ProjectExtension.Check");
     }else if(id.equals("calculator")){
      String receipt=reg.execute(id,Json.map("expression","0.1+0.2"));
      row.put("evidence",receipt);
      row.put("state","0.3".equals(Json.obj(Json.parse(receipt)).get("value"))?"PASS":"FAIL");
     }else{
      var check=HealthSummary.check(id,reg.execute(id,Map.of()));
      row.put("state",check.get("state"));
      row.put("evidence",check.get("fact"));
     }
    }catch(Exception failure){row.put("reason",failure.getClass().getSimpleName());}
    finally{
     if(test!=null)try{test.cleanup(resource);row.put("cleanup","DONE");}
     catch(Exception e){row.put("cleanup","FAILED");row.put("state","UNKNOWN");row.put("cleanupError",e.getClass().getSimpleName());}
     if(uncertain(row))held.add(id);
     report.put("held",List.copyOf(held));
     row.put("ms",(System.nanoTime()-start)/1000000);
     db.put(K,"selftest:"+run,report);
    }
   }
   var counts=new TreeMap<String,Long>();
   for(var o:rows)counts.merge(Json.str(Json.obj(o),"state"),1L,Long::sum);
   report.put("counts",counts);
   report.put("coverageNumerator",counts.getOrDefault("PASS",0L)+counts.getOrDefault("FAIL",0L));
   report.put("coverageDenominator",rows.size());
   report.put("stage","FINISHED");
   report.put("ended",System.currentTimeMillis());
   db.put(K,"selftest:"+run,report);
   return report;
  }finally{busy.set(false);}
 }
 // The full run stays in AUDIT. Build a bounded receipt from all rows, not a text prefix.
 public static Map<String,Object> receipt(Map<String,Object> report){
  if(report.isEmpty())return Json.map("stage","NO_REPORT","summary","还没有验收记录。");
  var counts=new TreeMap<String,Long>();
  var passed=new ArrayList<String>();
  var problems=new ArrayList<String>();
  long cleanup=0;
  var rows=(List<?>)report.get("rows");
  for(var raw:rows){
   var row=Json.obj(raw);
   String state=Json.str(row,"state"),id=Json.str(row,"id");
   counts.merge(state,1L,Long::sum);
   if("PASS".equals(state)&&passed.size()<6)passed.add(row.get("kind")+"/"+id);
   if(("FAIL".equals(state)||"UNKNOWN".equals(state))&&problems.size()<5)
    problems.add(state+"/"+row.get("kind")+"/"+id);
   if("FAILED".equals(row.get("cleanup"))||"PENDING".equals(row.get("cleanup")))cleanup++;
  }
  boolean finished="FINISHED".equals(report.get("stage"));
  String summary=(finished?"本轮验收已结束":"本轮验收尚未结束，仅显示已记录的进度")
    +"。通过 "+counts.getOrDefault("PASS",0L)+" 项，失败 "+counts.getOrDefault("FAIL",0L)
    +" 项，待核对 "+counts.getOrDefault("UNKNOWN",0L)+" 项，跳过 "+counts.getOrDefault("SKIPPED",0L)
    +" 项，未测试 "+counts.getOrDefault("NOT_TESTED",0L)+" 项。清理失败或待核对 "+cleanup+" 项。";
  if(report.get("held") instanceof List<?> held&&!held.isEmpty())summary+="复验排除清单有 "+held.size()+" 项。";
  return Json.map("reportId",report.get("id"),"stage",report.get("stage"),"counts",counts,
   "recorded",rows.size(),"planned",report.getOrDefault("planned",rows.size()),
   "cleanupUnresolved",cleanup,"summary",summary,"passExamples",passed,"issueExamples",problems,
   "scope","Registered checks only. Counts cover all recorded rows. Examples are partial. NOT_TESTED is not PASS. "
     +"Full report is saved in settings. Do not repeat selftest or page this summary. No automatic repair is implied.");
 }
 public Map<String,Object> read(String run)throws Exception{
  if(run.equals("latest")){
   var last=db.get(K,"selftest:latest");
   if(last==null)return Map.of();
   run=Json.str(last,"id");
  }
  UUID.fromString(run);
  return Objects.requireNonNull(db.get(K,"selftest:"+run));
 }
}
