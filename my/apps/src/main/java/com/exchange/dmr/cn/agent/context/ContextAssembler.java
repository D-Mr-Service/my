package com.exchange.dmr.cn.agent.context;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.runtime.subtask.TaskTree;
import com.exchange.dmr.cn.agent.runtime.history.HistoryIndex;
import com.exchange.dmr.cn.agent.context.facts.TaskFacts;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import java.util.*;
import com.exchange.dmr.cn.agent.role.*;

/** Deterministic bounded context reconstruction. Immutable goal survives every compaction. */
public final class ContextAssembler {
 private ContextAssembler(){}
 public static String assemble(Map<String,Object>s,AgentRuntime.Limits limits){return assemble(s,limits,limits.maxOutput(),limits.contextWindow());}
 public static String assemble(Map<String,Object>s,AgentRuntime.Limits limits,int output,long available){
  return assemble(s,limits,output,available,PromptResolver.system(AgentRole.LEGACY));
 }
 public static String assemble(Map<String,Object>s,AgentRuntime.Limits limits,int output,long available,String system){return assemble(s,limits,output,available,system,null);}
 public static String assemble(Map<String,Object>s,AgentRuntime.Limits limits,int output,long available,String system,com.exchange.dmr.cn.agent.api.Model model){
  long wireOverhead=model==null?0:Math.max(0,RequestBudget.reserve(model,system,"",output)-RequestBudget.reserve(system,"",output));
  boolean efficient=Boolean.TRUE.equals(s.get("efficientReference"));
  long hard=Math.max(0,Math.min(limits.contextWindow(),available)-wireOverhead),soft=Math.min(hard,efficient?Math.min(24000,hard*7/10):hard*7/10);
  var m=Json.map("goal",ContextIsolation.isolated(s)&&TaskTree.isChild(s)?TaskTree.goal(s):Json.str(s,"goal"),"scope",s.getOrDefault("activeTask","root"),"activeGoal",TaskTree.goal(s),"callsUsed",s.get("calls"),"tokensUsed",s.get("tokens"),"callLimit",TaskTree.callCeiling(s,limits),"tokenLimit",TaskTree.tokenCeiling(s,limits),"lastResultId",s.get("lastResultId"),"lastActionType",s.get("lastKind"),"lastActionName",s.get("lastName"),"factCount",TaskFacts.facts(s).size(),"resultCount",ContextIsolation.history(s,"results").size(),"responseCount",ContextIsolation.history(s,"responses").size(),"completedTaskCount",ContextIsolation.history(s,"tasks").size());
  if(ContextIsolation.isolated(s))m.put("agentRole",AgentRouter.current(s).name());
  m.put("responseLanguage",s.getOrDefault("locale","en"));
  // Keep root and active goals exact. Avoid duplicating root goal text on ordinary calls.
  if(!TaskTree.isChild(s))m.remove("activeGoal");
  add(m,"actionError",s.get("actionError"),hard,output,system);
  if(s.containsKey("actionError")){add(m,"actionRepairAttempt",s.getOrDefault("actionRepairCount",0L),hard,output,system);add(m,"repairFormatExampleOnly",Json.map("action","SEARCH_TOOL","name","","args",Json.map("query","relevant exact ID"),"note",""),hard,output,system);}
  add(m,"lastOutcome",s.get("lastOutcome"),hard,output,system);
  if(s.containsKey("failureDetail"))add(m,"failureDetail",s.get("failureDetail"),hard,output,system);
  if(s.containsKey("repairStrategy"))add(m,"repairStrategy",s.get("repairStrategy"),soft,output,system);
  if(s.containsKey("diagnostic"))add(m,"diagnostic",s.get("diagnostic"),soft,output,system);
  if(s.containsKey("buildEvidence"))add(m,"buildEvidence",s.get("buildEvidence"),soft,output,system);
  if(efficient)add(m,"planProtocol","Complex multi-stage tasks: SET_PLAN args plan=JSON array of 1..24 {id,goal,after:[dependency IDs]}; Java selects active objective. UPDATE_PLAN args id,status,evidence=JSON array of original numeric result IDs from this objective,reason. Status REPORTED_COMPLETE (requires returned evidence, not PASS), FAILED, SKIPPED, BLOCKED. Java advances independent objectives. READ_PLAN no args. Simple task: no plan required. Do not recreate plan, read complete ranges again, or replay writes. Report incomplete work honestly.",soft,output,system);
  if(com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.exists(s)){
   var plan=com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.view(s);if(!add(m,"objectivePlan",plan,soft,output,system))add(m,"objectivePlan",com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.compact(s),hard,output,system);
  }
  if(efficient&&s.get("evidenceView") instanceof Map<?,?> ev){
   add(m,"pageCoverage",ev.get("pageCoverage"),soft,output,system);
   var observations=new ArrayList<Object>();if(ev.get("observations") instanceof List<?> refs)for(Object item:refs){observations.add(item);if(!add(m,"retainedObservations",List.copyOf(observations),Math.min(hard,Math.max(soft,16000)),output,system))observations.removeLast();}
   add(m,"evidenceReuse",ev.get("notice"),soft,output,system);
  }
  if(efficient&&s.get("replanHistory") instanceof List<?> events&&!events.isEmpty())add(m,"replanHistory",events.subList(Math.max(0,events.size()-4),events.size()),soft,output,system);
  String obs=Json.str(s,"observation");
  if(efficient&&!add(m,"lastObservation",obs,Math.min(hard,Math.max(soft,16000)),output,system))add(m,"lastObservation","RESULT_TOO_LARGE: use READ_RESULT with original lastResultId, offset and limit",hard,output,system);
  if(efficient){add(m,"executionProgress",com.exchange.dmr.cn.agent.runtime.history.ExecutionProgress.view(s),soft,output,system);add(m,"replanAdvice",s.get("replanAdvice"),hard,output,system);if(s.get("sourceResultId")!=null)add(m,"originalResultId",s.get("sourceResultId"),hard,output,system);}
  if(ContextIsolation.isolated(s)&&!ContextIsolation.history(s,"results").isEmpty()){
   var counts=new TreeMap<String,Long>();for(Object item:ContextIsolation.history(s,"results")){var row=Json.obj(item);counts.merge(String.valueOf(row.getOrDefault("status","UNCLASSIFIED")),1L,Long::sum);}add(m,"evidenceCounts",counts,soft,output,system);
  }
  add(m,"workingState",s.getOrDefault("note",""),hard,output,system);
  if(s.get("progressMemory") instanceof Map<?,?> memory&&Objects.equals(memory.get("scope"),s.getOrDefault("activeTask","root"))){add(m,"progressMemory",memory,soft,output,system);add(m,"historySearch","SEARCH_HISTORY args query,offset,limit: rank paged result IDs; then READ_RESULT.",soft,output,system);}
  if(s.get("contextReduced") instanceof Number)add(m,"contextRecovery","Use short actions and paginated evidence; do not replay committed tools.",hard,output,system);

  if(!efficient&&!add(m,"lastObservation",obs,obs.length()<=2000?hard:soft,output,system))add(m,"lastObservation","RESULT_TOO_LARGE: use READ_RESULT with lastResultId, offset and limit",hard,output,system);
  if(s.get("ownerConfiguration") instanceof Map<?,?> owner&&!owner.isEmpty()){
   var selected=new LinkedHashMap<String,Object>();for(var entry:Json.obj(owner).entrySet()){
    if(Set.of("personality","prompts","presentation","rolePrompt").contains(entry.getKey()))continue;
    if(entry.getValue() instanceof List<?> list){var kept=new ArrayList<Object>();for(Object v:list){kept.add(v);var trial=new LinkedHashMap<>(selected);trial.put(entry.getKey(),List.copyOf(kept));if(add(m,"ownerConfiguration",trial,hard,output,system)){selected=trial;}else break;}}
    else{var trial=new LinkedHashMap<>(selected);trial.put(entry.getKey(),entry.getValue());if(add(m,"ownerConfiguration",trial,hard,output,system))selected=trial;}
   }
  }
  if(s.containsKey("capabilitySummary"))add(m,"capabilitySummary",s.get("capabilitySummary"),soft,output,system);
  add(m,"verifiedLearningReferences",s.getOrDefault("learnedReferences",List.of()),soft,output,system);
  // Facts and prior tasks are progressively disclosed, never destructively compacted.
  var factKeys=new ArrayList<String>();for(String k:TaskFacts.facts(s).keySet()){factKeys.add(k);if(!add(m,"factKeys",List.copyOf(factKeys),soft,output,system)){factKeys.removeLast();break;}}
  var rows=new ArrayList<Object>();for(var e:TaskFacts.facts(s).entrySet()){rows.add(Json.map("key",e.getKey(),"fact",e.getValue()));if(!add(m,"facts",List.copyOf(rows),soft,output,system)){rows.removeLast();break;}}
  if(efficient&&s.get("builtinToolReference") instanceof List<?> reference){compactReference(m,s,reference,hard,soft,output,system);}else if(s.get("builtinToolReference") instanceof List<?> reference){
   // Metadata is optional under the same hard reservation as evidence; no extra model requests.
   // Static field definitions and purposes are metadata, never live table contents.
   if(!system.contains(SystemKnowledge.STORAGE_TYPES))add(m,"builtinStorageSchema",SystemKnowledge.STORAGE_TYPES,hard,output,system);
   var descriptors=new ArrayList<Map<String,Object>>();for(Object v:reference)descriptors.add(Json.obj(v));
   var goals=(TaskTree.goal(s)+" "+Json.str(s,"goal")+" "+String.valueOf(s.getOrDefault("lastName",""))).toLowerCase(Locale.ROOT);
   var last=String.valueOf(s.getOrDefault("lastName",""));
   // Exact tool and namespace matches, then relevance to the goal; deterministic fallback.
   descriptors.sort(Comparator.<Map<String,Object>>comparingInt(t->priority(Json.str(t,"id"),last,goals)).reversed().thenComparing(t->Json.str(t,"id")));
   var ids=descriptors.stream().map(t->Json.str(t,"id")).sorted().toList();
   add(m,"builtinToolIds",ids,hard,output,system);
   add(m,"builtinSkillIds",SystemKnowledge.BUILTIN_SKILLS.keySet().stream().toList(),hard,output,system);
   var compact=new ArrayList<Object>();
   for(var t:descriptors){var signature=new ArrayList<String>();for(Object v:(List<?>)t.get("arguments")){var a=Json.obj(v);signature.add(Json.str(a,"argument")+" "+Json.str(a,"type")+(Boolean.TRUE.equals(a.get("required"))?"":"?")+(a.containsKey("default")?" default "+a.get("default"):""));}compact.add(Json.map("id",t.get("id"),"effect",t.get("effect"),"readWorkflow",t.get("readWorkflow"),"args",signature));}
   // Whole compact contract inventory if it fits; otherwise prioritize actual task contracts.
   boolean allCompact=add(m,"builtinToolSignatures",compact,hard,output,system);
   var selected=new ArrayList<Object>();
   // Avoid inflating every ordinary request; full descriptors fit on larger routes only.
   long refLimit=hard>=65536?hard:Math.min(hard,Math.max(soft,RequestBudget.reserve(system,Json.write(m),output)+Math.min(24000,hard/3)));
   for(var t:descriptors){if(!allCompact||priority(Json.str(t,"id"),last,goals)>0||hard>=65536){selected.add(t);if(!add(m,"builtinToolContracts",List.copyOf(selected),refLimit,output,system)){selected.removeLast();}}}
   add(m,"builtinReferenceCoverage",Json.map("staticTools",ids.size(),"allSignaturesIncluded",allCompact,"fullContractsIncluded",selected.size(),"note","Signatures: ? means optional. If omitted, tool.schema(id) returns exact contract. Metadata is not a tool result or permission."),hard,output,system);
   var skillRows=new ArrayList<Object>();for(var e:SystemKnowledge.BUILTIN_SKILLS.entrySet()){skillRows.add(Json.map("id",e.getKey(),"reference",e.getValue()));if(!add(m,"builtinSkillReferences",List.copyOf(skillRows),hard,output,system))skillRows.removeLast();}
  }
  return Json.write(m);
 }
 /** Full catalog remains loaded in Java; bounded per-request descriptions, not a copy of every contract. */
 private static void compactReference(Map<String,Object>m,Map<String,Object>s,List<?> reference,long hard,long soft,int out,String system){
  var descriptors=reference.stream().map(Json::obj).toList();String objective=com.exchange.dmr.cn.agent.runtime.plan.TaskPlan.activeGoal(s).toLowerCase(Locale.ROOT);String goal=(TaskTree.goal(s)+" "+s.getOrDefault("note","")+" "+objective).toLowerCase(Locale.ROOT),last=String.valueOf(s.getOrDefault("lastName",""));
  long limit=Math.min(hard,Math.max(soft,Math.min(24000,RequestBudget.reserve(system,Json.write(m),out)+7500)));
  var ids=descriptors.stream().map(t->Json.str(t,"id")).sorted().toList();add(m,"builtinToolIds",ids,limit,out,system);add(m,"builtinSkillIds",SystemKnowledge.BUILTIN_SKILLS.keySet().stream().toList(),limit,out,system);
  add(m,"toolUsage","Business projects are optional. Use the smallest registered operation for the requested live check, even with zero projects. One CALL_TOOL suffices for one service. Use configured defaults for unambiguous targets. Never infer availability from history or an empty project list. For visible tables use db.schemas then db.all_tables per schema, system.structure for comments. Respect read-only scope.",limit,out,system);
  var signatures=new ArrayList<String>();var ordered=new ArrayList<>(descriptors);ordered.sort(Comparator.<Map<String,Object>>comparingInt(t->priority(Json.str(t,"id"),last,goal)+(objective.isBlank()?0:2*priority(Json.str(t,"id"),"",objective))).reversed().thenComparing(t->Json.str(t,"id")));
  for(var t:ordered){String id=Json.str(t,"id");var args=new ArrayList<String>();for(Object v:(List<?>)t.get("arguments")){var a=Json.obj(v);args.add(Json.str(a,"argument")+":"+Json.str(a,"type")+(Boolean.TRUE.equals(a.get("required"))?"":"?")+(a.containsKey("default")?"="+a.get("default"):""));}signatures.add(id+"("+String.join(",",args)+") "+(Boolean.TRUE.equals(t.get("readWorkflow"))?"RWF":t.get("effect")));}
  // Add as a single compact list (or a bounded prefix), not O(n²) serialization of full schemas.
  for(int n=signatures.size();n>0;n=n/2){if(add(m,"builtinToolSignatures",signatures.subList(0,n),limit,out,system))break;}
  var selected=new ArrayList<Object>();for(var t:ordered){if(selected.size()>=8||priority(Json.str(t,"id"),last,goal)==0)break;selected.add(t);if(!add(m,"builtinToolContracts",List.copyOf(selected),limit,out,system))selected.removeLast();}
  if(goal.contains("schema")||goal.contains("表结构")||goal.contains("字段")||goal.contains("自身")||goal.contains("database")||goal.contains("field types")||goal.contains("db.ensure_table"))add(m,"builtinStorageSchema",SystemKnowledge.STORAGE_TYPES,limit,out,system);
  var skills=new ArrayList<Object>();for(var e:SystemKnowledge.BUILTIN_SKILLS.entrySet()){if(skills.size()>=3)break;if(goal.contains(e.getKey())||last.startsWith(e.getKey()+".")||e.getKey().equals("calculator")&&priority("calculator",last,goal)>0){skills.add(Json.map("id",e.getKey(),"reference",e.getValue()));if(!add(m,"builtinSkillReferences",List.copyOf(skills),limit,out,system))skills.removeLast();}}
  add(m,"builtinReferenceCoverage",Json.map("staticTools",ids.size(),"fullContractsIncluded",selected.size(),"note","RWF = eligible read-only middleware workflow; max 8 nodes. ? optional. Full references loaded by Java; tool.schema(id) and LOAD_SKILL supply exact missing details. Do not guess. Reuse original evidence; READ_RESULT aliases point to original source, not new evidence."),limit,out,system);
 }
 private static int priority(String id,String last,String goal){
  if(id.equals(last))return 100;
  if(id.equals("calculator")&&(goal.contains("计算")||goal.contains("方程")||goal.contains("矩阵")||goal.contains("概率")||goal.contains("几何")||goal.contains("统计")||goal.contains("向量")||goal.contains("导数")||goal.contains("积分")||goal.contains("diff(")||goal.contains("integral(")))return 75;
  if(goal.contains(id))return 80;
  String family=id.split("\\.",2)[0];
  // Hints only: these affect contract ranking, never authorize or launch an action.
  if((goal.contains("表")||goal.contains("tables"))&&Set.of("db.schemas","db.all_tables","system.structure","db.columns").contains(id))return 65;
  if((goal.contains("缓存")&&family.equals("redis")||goal.contains("搜索引擎")&&family.equals("es")||goal.contains("队列")&&family.equals("amqp")||goal.contains("数据库")&&family.equals("db")||goal.contains(family)||goal.contains("中间件"))&&id.endsWith(".health"))return 60;
  if(!last.isEmpty()&&last.startsWith(family+"."))return 40;
  if(family.equals("redis")&&goal.contains("缓存")||family.equals("es")&&goal.contains("搜索引擎")||family.equals("file")&&goal.contains("文件"))return 20;
  if(goal.contains(family)||family.equals("db")&&(goal.contains("postgres")||goal.contains("数据库")||goal.contains("表"))||family.equals("amqp")&&(goal.contains("rabbitmq")||goal.contains("队列"))||family.equals("es")&&(goal.contains("elasticsearch")||goal.contains("索引")))return 20;
  if(id.equals("tool.schema")||id.equals("runtime.health"))return 10;
  return 0;
 }
 private static boolean add(Map<String,Object>m,String k,Object v,long limit,int out,String system){Object prev=m.put(k,v);if(RequestBudget.reserve(system,Json.write(m),out)<=limit)return true;if(prev==null)m.remove(k);else m.put(k,prev);return false;}
}
