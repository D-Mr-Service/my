package com.exchange.dmr.cn.agent.runtime.history;
import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.role.ContextIsolation;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;
import com.exchange.dmr.cn.agent.security.data.AiDataGuard;
import java.util.*;
import com.exchange.dmr.cn.agent.runtime.observation.AgentTrace;
/** Persist source IDs and page coverage, not a second copy of raw business values. */
public final class EvidenceCoverage {
 private EvidenceCoverage(){}
 private static final int MAX=32, MAX_RANGES=48;
 private static List<Map<String,Object>> rows(Map<String,Object>s){return HistoryIndex.list(s,"evidenceCoverage").stream().map(v->new LinkedHashMap<>(Json.obj(v))).<Map<String,Object>>map(v->v).collect(java.util.stream.Collectors.toCollection(ArrayList::new));}
 public static void record(Map<String,Object>s,Map<String,Object>index,String text){
  if(!"RETURNED".equals(index.get("status")))return;
  String kind=String.valueOf(index.get("kind")),name=String.valueOf(index.get("name"));long id=Json.num(index,"id");
  if("READ_RESULT".equals(kind)&&index.get("sourceResultId") instanceof Number source){try{var p=Json.obj(Json.parse(text));if(!Objects.equals(source.longValue(),Json.num(p,"resultId"))||!(p.get("text") instanceof String page))return;long a=Json.num(p,"offset"),b=Json.num(p,"nextOffset"),total=Json.num(p,"totalChars"),rev=p.get("redactionRevision") instanceof Number n?n.longValue():-1L;if(a<0||b<a||b>total||page.length()!=b-a)return;merge(s,source.longValue(),rev,a,b,total);}catch(RuntimeException invalid){/* no coverage claim */}return;}
  // Keep complete small important original observations in the model's working view via journal references.
  if("LIST_CAPABILITIES".equals(kind)){s.put("catalogEvidenceId",id);return;}
  if(Set.of("CALL_TOOL","RUN_READ_WORKFLOW","RUN_WORKFLOW","LOAD_SKILL","SUBTASK_RESULT").contains(kind)){
   var retained=HistoryIndex.list(s,"retainedEvidence");String key=com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(String.valueOf(s.getOrDefault("lastAction","")));retained.removeIf(v->key.equals(Json.obj(v).get("key")));retained.add(Json.map("id",id,"kind",kind,"name",name,"chars",text.length(),"key",key));while(retained.size()>16)retained.removeFirst();s.put("retainedEvidence",retained);
  }
 }
 private static void merge(Map<String,Object>s,long id,long rev,long start,long end,long total){var list=rows(s);var old=list.stream().filter(r->Json.num(r,"id")==id).findFirst().orElse(null);var ranges=new ArrayList<long[]>();if(old!=null&&Json.num(old,"revision")==rev&&Json.num(old,"total")==total)for(Object v:(List<?>)old.get("ranges")){var a=(List<?>)v;ranges.add(new long[]{((Number)a.get(0)).longValue(),((Number)a.get(1)).longValue()});}ranges.add(new long[]{start,end});ranges.sort(Comparator.comparingLong(a->a[0]));var merged=new ArrayList<long[]>();for(var a:ranges){if(!merged.isEmpty()&&a[0]<=merged.getLast()[1])merged.getLast()[1]=Math.max(merged.getLast()[1],a[1]);else merged.add(a);}if(merged.size()>MAX_RANGES)return;var serial=merged.stream().map(a->List.of(a[0],a[1])).toList();if(old!=null)list.remove(old);list.add(Json.map("id",id,"revision",rev,"total",total,"ranges",serial,"complete",merged.size()==1&&merged.getFirst()[0]==0&&merged.getFirst()[1]==total));while(list.size()>MAX)list.removeFirst();s.put("evidenceCoverage",list);AgentTrace.info("EVIDENCE_PAGE","sourceId="+id+" offset="+start+" nextOffset="+end+" totalChars="+total+" complete="+(merged.size()==1&&merged.getFirst()[0]==0&&merged.getFirst()[1]==total));}
 public static boolean complete(Map<String,Object>s,long id,long rev){return rows(s).stream().anyMatch(r->Json.num(r,"id")==id&&Json.num(r,"revision")==rev&&Boolean.TRUE.equals(r.get("complete")));}
 public static List<Map<String,Object>> view(Map<String,Object>s,long revision){
  var visible=rows(s).stream().filter(r->Json.num(r,"revision")==revision).toList();
  for(var row:visible){
   // Half-open ranges: the end of the previous page is the first unread character.
   long start=0,end=Json.num(row,"total");
   for(var value:(List<?>)row.get("ranges")){
    var pair=(List<?>)value;
    long a=((Number)pair.getFirst()).longValue(),b=((Number)pair.getLast()).longValue();
    if(a>start){end=a;break;}
    start=Math.max(start,b);
   }
   if(start<end)row.put("nextRead",Json.map("action","READ_RESULT","name","","args",
    Json.map("id",Long.toString(Json.num(row,"id")),"offset",Long.toString(start),
     "limit",Long.toString(Math.min(2000,end-start))),"note",""));
  }
  return visible;
 }
 /** Per-run Java-only cache of bounded original source records; never persist or send raw cache. */
 public static final class Cache {
  private final LinkedHashMap<Long,Map<String,Object>> sources=new LinkedHashMap<>(16,0.75f,true);
  Map<String,Object> source(CheckpointJournal j,long id)throws Exception{var row=sources.get(id);if(row!=null)return row;row=ResultArchive.retainedSource(j,id);if(Json.write(row).length()<=20000){sources.put(id,row);while(sources.size()>12)sources.remove(sources.keySet().iterator().next());}return row;}
 }
 /** Current guard is applied to original evidence on every disclosure. Never stitch stale redacted fragments. */
 public static Map<String,Object> context(CheckpointJournal j,Map<String,Object>s,AiDataGuard.Policy policy,Cache cache)throws Exception{
  var refs=new LinkedHashSet<Long>();if(s.get("catalogEvidenceId") instanceof Number id)refs.add(id.longValue());long rev=policy==null?-1L:policy.revision();
  var completed=view(s,rev);for(int i=completed.size()-1;i>=0&&refs.size()<4;i--)if(Boolean.TRUE.equals(completed.get(i).get("complete"))&&Json.num(completed.get(i),"total")<=4000)refs.add(Json.num(completed.get(i),"id"));
  var retained=HistoryIndex.list(s,"retainedEvidence");for(int i=retained.size()-1;i>=0&&refs.size()<5;i--){var row=Json.obj(retained.get(i));if(((Number)row.get("chars")).longValue()<=1400&&!Objects.equals(row.get("id"),s.get("lastResultId")))refs.add(Json.num(row,"id"));}
  var evidence=new ArrayList<Map<String,Object>>();int remaining=6000;for(long id:refs){try{String ref=ContextIsolation.reference(s,"results",Long.toString(id));var row=cache.source(j,Long.parseLong(ref));String safe=ResultArchive.protectObservation(row,Json.str(row,"observation"),policy);if(safe.length()>Math.min(4000,remaining)||safe.startsWith("RESULT_TOO_LARGE")||AiDataGuard.WITHHELD.equals(safe))continue;remaining-=safe.length();Object value;try{value=Json.parse(safe);}catch(RuntimeException invalid){value=safe;}evidence.add(Json.map("id",id,"kind",row.get("lastKind"),"name",row.get("lastName"),"data",value,"status","RECORDED_OBSERVATION_NOT_PASS"));}catch(IllegalArgumentException invalid){/* inaccessible reference */}}
  return Json.map("pageCoverage",completed,"observations",evidence,"notice","Reuse these original committed observations. Complete ranges with retained observations need no further page reads. For missing text use pageCoverage.nextRead exactly. nextOffset is the next unread offset, never add 1. Data reflects observation time, not a fresh read or business PASS.");
 }
}
