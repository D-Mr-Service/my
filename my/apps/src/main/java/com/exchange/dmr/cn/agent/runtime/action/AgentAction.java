package com.exchange.dmr.cn.agent.runtime.action;

import com.exchange.dmr.cn.agent.api.Json;
import java.util.*;

/** Strict provider-independent action contract. Models propose; Java validates. */
public record AgentAction(String kind, String name, Map<String,Object> args, String note, String explanation) {
 public AgentAction(String kind,String name,Map<String,Object> args,String note){this(kind,name,args,note,"");}
 public static AgentAction parse(String raw) {
  String text=raw.strip();if(text.startsWith("\uFEFF"))text=text.substring(1).strip();
  if(text.startsWith("```")){int line=text.indexOf('\n');if(line<0||!Set.of("```","```json","```JSON").contains(text.substring(0,line).strip())||!text.endsWith("```"))throw new IllegalArgumentException("Invalid JSON fence");text=text.substring(line+1,text.length()-3).strip();}
  var a=new LinkedHashMap<>(Json.obj(Json.parse(text)));
  if(a.keySet().equals(Set.of("answer"))&&a.get("answer") instanceof String answer)a=new LinkedHashMap<>(Json.map("action","COMPLETE","name","","args",Json.map("answer",answer),"note",""));
  if(!a.containsKey("action")&&a.containsKey("kind"))a.put("action",a.remove("kind"));
  if(a.get("action") instanceof String k){k=k.toUpperCase(Locale.ROOT);if(Set.of("FINAL","FINAL_ANSWER").contains(k))k="COMPLETE";a.put("action",k);if(Set.of("COMPLETE","BLOCKED","WAIT").contains(k)&&a.containsKey("answer")&&!a.containsKey("args"))a.put("args",Json.map("answer",a.remove("answer")));}
  a.putIfAbsent("name","");a.putIfAbsent("note","");
  if("LOAD_SKILL".equals(a.get("action")))a.putIfAbsent("args",Map.of());
  Object explanation=a.remove("explanation");String exp=explanation==null?"":explanation instanceof String t?t:null;if(exp==null||exp.length()>1600||!validText(exp))throw new IllegalArgumentException("Explanation bounds");
  if(!a.keySet().equals(Set.of("action","name","args","note")))throw new IllegalArgumentException("Action schema");
  String kind=Json.str(a,"action"),name=Json.str(a,"name"),note=Json.str(a,"note");
  if(note.length()>1200||name.length()>100||!validText(note)||!validText(name))throw new IllegalArgumentException("Action bounds");
  var args=new LinkedHashMap<>(Json.obj(a.get("args")));
  if(kind.equals("CALL_TOOL")&&name.equals("RUN_READ_WORKFLOW")&&args.keySet().equals(Set.of("plan"))){kind=name;name="";}
  if(kind.equals("CALL_TOOL")&&name.matches("[A-Z_]+"))throw new IllegalArgumentException("args.name expects a registered tool. Internal commands use action directly.");
  if(kind.equals("CALL_TOOL")){var call=com.exchange.dmr.cn.agent.registry.Domains.resolve(name,args);name=call.tool();args=new LinkedHashMap<>(call.args());}
  if(kind.equals("RUN_READ_WORKFLOW")&&args.get("plan") instanceof List<?>)args.put("plan",Json.write(args.get("plan")));
  if(Set.of("COMPLETE","WAIT","BLOCKED").contains(kind)&&args.size()==1&&!args.containsKey("answer")){for(String alias:List.of("text","content","message"))if(args.containsKey(alias)){args.put("answer",args.remove(alias));break;}}
  // Only normalize unambiguous scalar pagination/budget fields; tool arguments remain strict strings.
  if(!kind.equals("CALL_TOOL"))for(String k:List.of("offset","limit","maxCalls","maxTokens"))if(args.get(k) instanceof Long n)args.put(k,n.toString());
  // Journal IDs are positive sequence numbers. Never coerce tool, business or plan IDs.
  if(Set.of("READ_RESULT","READ_RESPONSE").contains(kind)&&args.get("id") instanceof Long seq){
   if(seq<=0||seq>Integer.MAX_VALUE)throw new IllegalArgumentException("Invalid journal ID");
   args.put("id",Long.toString(seq));
  }
  // Pure read searches: infer only the unambiguous pagination variant; never infer tool arguments.
  if(Set.of("SEARCH_TOOL","SEARCH_SKILL","SEARCH_TOOL_PAGE","SEARCH_SKILL_PAGE").contains(kind)){
   boolean paged=kind.endsWith("_PAGE")||args.containsKey("offset")||args.containsKey("limit");
   if(paged&&Set.of("query","offset","limit").containsAll(args.keySet())){kind=kind.endsWith("_PAGE")?kind:kind+"_PAGE";args.putIfAbsent("query","");args.putIfAbsent("offset","0");args.putIfAbsent("limit","12");}
  }
  if(args.size()>20)throw new IllegalArgumentException("Arguments");
  for(String k:args.keySet())if(Json.str(args,k).length()>65536||!validText(Json.str(args,k)))throw new IllegalArgumentException("Argument length");
  Set<String> required=switch(kind){
   case "COMPLETE","BLOCKED","WAIT"->Set.of("answer");
   case "SEARCH_TOOL","SEARCH_SKILL"->Set.of("query");
   case "SEARCH_TOOL_PAGE","SEARCH_SKILL_PAGE","SEARCH_HISTORY"->Set.of("query","offset","limit");
   case "LOAD_SKILL","LIST_CAPABILITIES","READ_PLAN"->Set.of();
   case "SET_PLAN"->Set.of("plan");
   case "UPDATE_PLAN"->Set.of("id","status","evidence","reason");
   case "READ_RESULT","READ_RESPONSE"->Set.of("id","offset","limit");
   case "LIST_RESULTS","LIST_TASKS","LIST_RESPONSES"->Set.of("offset","limit");
   case "REMEMBER_FACT"->Set.of("key","value","source");
   case "READ_FACT"->Set.of("key");
   case "LIST_FACTS"->Set.of("query","offset","limit");
   case "CREATE_SUBTASK"->Set.of("goal","maxCalls","maxTokens");
   case "RUN_READ_WORKFLOW","RUN_WORKFLOW","PARALLEL_SUBTASKS"->Set.of("plan");
   case "CALL_TOOL"->args.keySet();
   default->throw new IllegalArgumentException("Unknown action");
  };
  if(!args.keySet().equals(required))throw new IllegalArgumentException("Arguments mismatch for "+kind);
  if(Set.of("COMPLETE","BLOCKED","WAIT").contains(kind)&&Json.str(args,"answer").isBlank())throw new IllegalArgumentException("Empty answer");
  if(Set.of("CALL_TOOL","LOAD_SKILL").contains(kind)&&name.isBlank())throw new IllegalArgumentException("Missing capability ID");
  return new AgentAction(kind,name,Map.copyOf(args),note,exp);
 }
 public static Optional<AgentAction> plainFinal(String raw){String text=raw.strip();if(text.length()<1||text.length()>65536||!validText(text)||text.contains("{")||text.contains("}")||text.startsWith("[")||text.startsWith("<")||text.contains("```")||text.matches("(?is).*(?:CALL_TOOL|LOAD_SKILL|SEARCH_TOOL|SEARCH_SKILL|CREATE_SUBTASK|\\b(?:action|args|tool_calls|function_call|reasoning_content)\\s*[:=]|<think>).*"))return Optional.empty();return Optional.of(new AgentAction("COMPLETE","",Map.of("answer",text),""));}
 /** Structural diagnostics only; never publish hidden reasoning or secret-bearing raw payload. */
 public static Map<String,Object> diagnostic(String raw,Exception ex){String text=raw==null?"":raw.strip();String form=text.startsWith("```")?"FENCED":text.startsWith("{")?"OBJECT":text.startsWith("[")?"ARRAY":"TEXT_OR_OTHER";String error=ex.getMessage()==null||!com.exchange.dmr.cn.agent.learning.SourcePolicy.safe(ex.getMessage())?"Invalid action":ex.getMessage().replaceAll("[^a-zA-Z0-9 _:.()-]","?");return Json.map("format",form,"chars",text.length(),"error",error.substring(0,Math.min(160,error.length())));}
 private static boolean validText(String s){for(int i=0;i<s.length();i++){char c=s.charAt(i);if(c==0)return false;if(Character.isHighSurrogate(c)){if(i+1>=s.length()||!Character.isLowSurrogate(s.charAt(++i)))return false;}else if(Character.isLowSurrogate(c))return false;}return true;}
 public String arg(String key){return Json.str(args,key);}
 public String fingerprint(){if(kind.equals("RUN_READ_WORKFLOW"))try{
  var signatures=new TreeMap<String,String>();
  var nodes=com.exchange.dmr.cn.agent.runtime.workflow.ReadWorkflow.parse(arg("plan"));
  while(signatures.size()<nodes.size())for(var n:nodes)if(signatures.keySet().containsAll(n.after()))
   signatures.put(n.id(),com.exchange.dmr.cn.agent.extension.ProjectExtensions.hash(List.of(n.tool(),n.args(),n.after().stream().map(signatures::get).sorted().toList())));
  return Json.write(Json.map("action",kind,"nodes",signatures.values().stream().sorted().toList()));
 }catch(RuntimeException invalid){}return Json.write(Json.map("action",kind,"name",name,"args",new TreeMap<>(args)));}
}
