package com.exchange.dmr.cn.agent.tool.math;

import com.exchange.dmr.cn.agent.api.Json;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import java.util.*;
import java.util.regex.Pattern;

/** Self-contained math questions only. Never take a prefix of an unmatched user request. */
public final class CalculationQuestions {
    private CalculationQuestions(){}
    private static final String NUM="([+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+))";
    private static final String FORM="([x0-9+.*^²³×−-]+)";
    private static final Pattern DERIV=Pattern.compile("(?:请)?求(?:函数)?"+FORM+"在x="+NUM+"(?:处|时)?的?导数[？?。]?");
    private static final Pattern INTEGRAL=Pattern.compile("(?:请)?求(?:函数)?"+FORM+"从"+NUM+"到"+NUM+"的?定积分[？?。]?");
    private static String expression(String raw){
        String input=raw.strip().replaceAll("(?<=\\d)\\s+(?=\\d)","#").replaceAll("\\s+","");
        var d=DERIV.matcher(input);
        if(d.matches())return "diff("+d.group(1)+",x,"+d.group(2)+")";
        var a=INTEGRAL.matcher(input);
        if(a.matches())return "integral("+a.group(1)+",x,"+a.group(2)+","+a.group(3)+")";
        return MathQuestions.match(raw);
    }
    public static List<String> parse(String input){
        String[] items=input.strip().split("[\\s；;，,。]+(?=(?:请)?(?:求|计算|解方程|化简|展开|算一下))",13);
        if(items.length>12)return List.of();
        var result=new ArrayList<String>();
        for(String item:items){
            if(item.length()>500)return List.of();
            String math=expression(item);
            if(math==null){
                if(items.length==1)return List.of();
                math=Calculator.detect(item).orElse(null);
                if(math==null)return List.of();
            }
            result.add(math);
        }
        return List.copyOf(result);
    }
    public static Map<String,Object> execute(List<String> expressions, CapabilityRegistry registry)throws Exception{
        if(expressions.isEmpty()||expressions.size()>12)throw new IllegalArgumentException("Question count");
        var receipts=new ArrayList<Object>();
        var answer=new StringJoiner("\n");
        int index=0,successes=0;
        for(String expression:expressions){
            String prefix=(++index)+". ";
            try{
                var value=Json.obj(Json.parse(registry.execute("calculator",Json.map("expression",expression))));
                String exact=Json.str(value,"exact"),shown=Json.str(value,"value");
                String display=exact.isEmpty()?"≈ "+shown:exact.equals(shown)?shown:exact+"（约 "+shown+"）";
                answer.add(prefix+display);
                receipts.add(Json.map("index",index,"state","RETURNED","receipt",value));
                successes++;
            }catch(Calculator.ZeroDivisor e){
                answer.add(prefix+"除数为零，结果未定义。");
                receipts.add(Json.map("index",index,"state","DIVISION_BY_ZERO"));
            }catch(IllegalArgumentException|ArithmeticException e){
                answer.add(prefix+"未算出，请检查题型、参数格式、维度、定义域或数值范围。");
                receipts.add(Json.map("index",index,"state","INVALID_ARGUMENT"));
            }
        }
        String text=answer.toString();
        return Json.map("conversationKind","ANSWER","status","COMPLETE","answer",text,"sourceAnswer",text,
            "calculation",Json.map("items",receipts,"succeeded",successes),"locale","zh-CN","calls",0L,"tokens",0L);
    }
}
