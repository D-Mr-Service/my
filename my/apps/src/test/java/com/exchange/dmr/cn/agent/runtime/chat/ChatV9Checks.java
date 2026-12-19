package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.language.LanguageSettings;
import com.exchange.dmr.cn.agent.runtime.history.ResultArchive;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointJournal;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** Standalone deterministic checks; no remote model or PostgreSQL required. */
public final class ChatV9Checks {
    private static int count;
    private static final long G=1024L*1024*1024;
    private static void check(boolean condition,String label){if(!condition)throw new AssertionError(label);count++;System.out.println("PASS V9 "+label);}
    private static int number(Map<String,Object> m,String key){return ((Number)m.get(key)).intValue();}
    static final class Journal implements CheckpointJournal {
        final List<Map<String,Object>> records=new ArrayList<>();
        public Map<String,Object> last(){return records.isEmpty()?null:records.getLast();}public int nextId(){return records.size()+1;}
        public Map<String,Object> record(int i){return records.get(i-1);}public void save(Map<String,Object> m){records.add(new LinkedHashMap<>(m));}
        public String readObservation(String id,String offset,String limit)throws Exception{return ResultArchive.read(this,id,offset,limit);}public void close(){}
    }
    public static void main(String[] args)throws Exception{
        var mem=new AtomicReference<>(new AdaptiveSlots.Memory(64*G,32*G,64*G));var slots=new AdaptiveSlots(mem::get);
        for(int i=0;i<4;i++)if(!slots.tryAcquire())throw new AssertionError("base admission");check(number(slots.snapshot(),"capacity")==4,"base four simultaneous tasks");
        check(slots.tryAcquire()&&number(slots.snapshot(),"capacity")==7,"fifth task expands four to seven");for(int i=0;i<2;i++)if(!slots.tryAcquire())throw new AssertionError("seven");
        check(slots.tryAcquire()&&number(slots.snapshot(),"capacity")==10,"eighth task expands seven to ten");for(int i=0;i<2;i++)if(!slots.tryAcquire())throw new AssertionError("ten");
        mem.set(new AdaptiveSlots.Memory(64*G,1500*1024L*1024,8*G));check(!slots.tryAcquire()&&number(slots.snapshot(),"capacity")==10,"memory reserve prevents expansion without interrupting ten tasks");
        for(int i=0;i<10;i++)slots.release();mem.set(new AdaptiveSlots.Memory(64*G,32*G,64*G));check(slots.tryAcquire(),"finished worker frees admission for queued work");slots.runReserved(()->{if(!slots.enter())throw new AssertionError("reservation");slots.exit();},()->true);check(number(slots.snapshot(),"active")==0,"reserved worker does not double count runtime entry");
        var capped=new AdaptiveSlots(mem::get);capped.connectionBudget(7);for(int i=0;i<7;i++)if(!capped.tryAcquire())throw new AssertionError("DB cap");check(!capped.tryAcquire(),"connection-pool reserve blocks unsafe expansion");
        var action=Json.map("action","CALL_TOOL","name","knowledge.search","args",Json.map("query","天气","password","hidden-value"),"note","查询知识库");var event=ChatTrace.project(2,Json.map("phase","RESPONSE","response",Json.write(action),"locale","zh-CN","calls",1L,"tokens",20L));String trace=Json.write(event);
        check(trace.contains("knowledge.search")&&trace.contains("查询知识库")&&trace.contains("天气")&&!trace.contains("hidden-value")&&!trace.contains("\"response\""),"model response projection contains public action and redacts credentials, not raw response");
        var pending=ChatTrace.project(3,Json.map("phase","TOOL_PENDING","publicAction",Json.map("kind","LOAD_SKILL","name","sample","summary","加载技能","args",Map.of())));check(Json.write(pending).contains("LOAD_SKILL")&&Json.write(pending).contains("sample"),"pending skill action visible before execution");
        var j=new Journal();var state=Json.map("activeTask","root");ResultArchive.commit(j,state,"一".repeat(8500),"CALL_TOOL","knowledge.get");int seq=j.nextId()-1;var result=ChatTrace.project(seq,j.last());check(Boolean.TRUE.equals(result.get("paged"))&&number(result,"totalChars")==8500,"large tool result exposes real archive pointer and size");
        var page=Json.obj(Json.parse(ChatTrace.result(j,seq,2000,2000)));check(Json.str(page,"text").equals("一".repeat(2000)),"archive read returns exact requested page");
        var secretJ=new Journal();ResultArchive.commit(secretJ,Json.map("activeTask","root"),"x".repeat(1996)+"password=not-visible"+"x".repeat(5000),"CALL_TOOL","test");check(!ChatTrace.result(secretJ,secretJ.nextId()-1,2000,2000).contains("not-visible"),"archive secret spanning page boundary remains hidden");
        String goal=ChatStore.withHistory("新任务",List.of("latest history","older history"));check(goal.indexOf("older history")<goal.indexOf("latest history")&&goal.endsWith("新任务"),"chronological bounded server-side history");check(ChatStore.bytes(ChatStore.withHistory("新任务",List.of("x".repeat(7000))))<=6000,"large history never exceeds task goal bounds");
        check(LanguageSettings.normalize("aa").equals("aa")&&LanguageSettings.normalize("zh-CN").equals("zh-CN")&&LanguageSettings.normalize("custom:Qafar af").equals("custom:Qafar af"),"ISO language codes and custom autonym supported");
        try{LanguageSettings.normalize("custom:bad\ncommand");throw new AssertionError("invalid custom language");}catch(IllegalArgumentException expected){check(true,"custom locale rejects multiline instructions");}
        System.out.println("V9 PASS "+count);
    }
}
