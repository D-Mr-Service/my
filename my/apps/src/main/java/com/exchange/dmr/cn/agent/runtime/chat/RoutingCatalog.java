package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.api.Model;
import com.exchange.dmr.cn.agent.budget.RequestBudget;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.AgentRuntime;
import com.exchange.dmr.cn.agent.skill.store.ManagedSkills;
import java.util.*;

/** Routing metadata, never execution authority. No argument values, tool defaults or skill bodies. */
public final class RoutingCatalog {
 private RoutingCatalog(){}
 public static Model.Request request(Model model, AgentRuntime.Limits limits, String system,
      Map<String,Object> input, CapabilityRegistry registry, boolean discover, Set<String> projectSkills) throws Model.NotSent {
    var info=new LinkedHashMap<>(input);
    var tools=new TreeSet<String>();
    var groups=new TreeMap<String,Integer>();
    for(var row:registry.inventory(discover)){
       if(!Boolean.TRUE.equals(row.get("enabled")))continue;
       if(tools.add(Json.str(row,"id")))groups.merge(Json.str(row,"domain"),1,Integer::sum);
    }
    var skills=new TreeSet<>(ManagedSkills.builtins().keySet());
    info.put("enabledTools",tools.stream().toList());
    info.put("builtinSkills",List.copyOf(skills));
    if(!projectSkills.isEmpty())info.put("projectSkills",projectSkills.stream().sorted().toList());
    info.put("catalogScope",discover?"current inventory; dynamic discovery may be incomplete":"static; dynamic tools require task discovery");
    info.put("listedToolCount",tools.size());
    info.put("builtinSkillCount",skills.size());
    long cap=Math.min(limits.totalTokens(),limits.contextWindow());
    int out=Math.min(limits.maxOutput(),2048);
    // Keep the original turn, owner constraints and project information even on small models.
    for(int tier=0;tier<4;tier++){
       if(tier==1){
          info.remove("enabledTools");info.remove("projectSkills");
          info.put("toolGroups",groups);
          info.put("catalogScope","partial groups; discover exact tools and skills in task");
       }
       if(tier==2){info.remove("builtinSkills");info.remove("toolGroups");}
       if(tier==3)out=Math.min(out,512);
       var context=Json.write(info);
       if(RequestBudget.reserve(model,system,context,out)<=cap)return new Model.Request(system,context,out);
    }
    throw new Model.NotSent("Conversation budget insufficient");
 }
}
