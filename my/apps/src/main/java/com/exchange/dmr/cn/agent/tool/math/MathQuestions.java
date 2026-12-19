package com.exchange.dmr.cn.agent.tool.math;

import java.util.*;
import java.util.regex.Pattern;

/** Match only complete, unambiguous questions. Other word problems remain for the planner. */
final class MathQuestions {
    private MathQuestions(){}
    private static final String NUM="([+-]?(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+))";
    private static final String LEAD="(?:请)?(?:帮我)?(?:计算一下|算一下|计算|求出|求)?";
    private static final String POLY="([0-9x()²³⁴⁵⁶⁷⁸⁹.+*/^-]+)";
    private static final Pattern SYSTEM=Pattern.compile(LEAD+"(?:解|求解)?方程组[:：]?([0-9xy.*+=-]+)[,;；]([0-9xy.*+=-]+)");
    private static final Pattern EQUATION=Pattern.compile(LEAD+"(?:解方程|求解方程|方程|解|求解)?"+POLY+"="+POLY+"(?:的解|的根)?");
    private static final Pattern ALG=Pattern.compile(LEAD+"(化简|展开|求导|因式展开)"+POLY);
    private static final Pattern SYMBOLIC=Pattern.compile(LEAD+"(?:函数)?"+POLY+"的(导数|不定积分)");
    private static final Pattern GEOMETRY=Pattern.compile(LEAD+"半径(?:为|是)?"+NUM+"的?(圆的?面积|圆的?周长|球的?表面积|球的?体积)");
    private static final Pattern TRIG=Pattern.compile(LEAD+"(sin|cos|tan|正弦|余弦|正切)\\("+NUM+"(?:°|度)\\)");
    private static final Pattern TRIANGLE=Pattern.compile(LEAD+"(?:三边|边长|三边长)(?:分别)?(?:为|是)?"+NUM+","+NUM+","+NUM+"的三角形(?:的)?面积");
    private static final Pattern COMB=Pattern.compile(LEAD+"(?:从)?([0-9]+)(?:个(?:不同的)?(?:元素|数|人|物品)?)?(?:中)?选(?:出|取)?([0-9]+)(?:个|人)?(?:有多少种(?:选法|组合)|的组合数|种选法)?");
    private static final Pattern MATRIX=Pattern.compile(LEAD+"(?:矩阵)?(\\[\\[[0-9+./,\\[\\]-]+\\]\\])的?(逆矩阵|逆|秩|转置|行列式)");
    private static final Pattern VECTOR=Pattern.compile(LEAD+"(?:向量)?(\\[[0-9+./,-]+\\])(?:和|与|,)(?:向量)?(\\[[0-9+./,-]+\\])的?(点积|内积|叉积)");
    private static final Pattern COMPLEX=Pattern.compile(LEAD+"\\("+NUM+"([+-][0-9.]+)i\\)([+*/-])\\("+NUM+"([+-][0-9.]+)i\\)");
    private static final Map<String,String> SUMMARY=Map.ofEntries(
        Map.entry("平均数","mean"),Map.entry("平均值","mean"),Map.entry("中位数","median"),Map.entry("总体方差","var"),Map.entry("总体标准差","std"),
        Map.entry("样本方差","svar"),Map.entry("样本标准差","sstd"),Map.entry("最大公约数","gcd"),Map.entry("最大公因数","gcd"),Map.entry("最小公倍数","lcm"),
        Map.entry("最大值","max"),Map.entry("最小值","min"),Map.entry("总和","sum"),Map.entry("组合数","comb"),Map.entry("排列数","perm"));
    static String match(String raw){
        String s=raw.strip().replaceAll("(?<=\\d)\\s+(?=\\d)","#").replaceAll("\\s+","")
            .replaceAll("[？?。！]+$","").replaceAll("(?:是多少|等于多少)$","")
            .replace('，',',').replace('、',',').replace('（','(').replace('）',')')
            .replace('×','*').replace('÷','/').replace('−','-').replace('＝','=');
        var pair=SYSTEM.matcher(s);
        if(pair.matches())return "system("+pair.group(1)+","+pair.group(2)+")";
        var eq=EQUATION.matcher(s);
        if(eq.matches()&&(eq.group(1)+eq.group(2)).contains("x"))return "solve("+eq.group(1)+"="+eq.group(2)+",x)";
        var symbolic=SYMBOLIC.matcher(s);
        if(symbolic.matches())return (symbolic.group(2).equals("导数")?"diff":"integral")+"("+symbolic.group(1)+",x)";
        var algebra=ALG.matcher(s);
        if(algebra.matches())return switch(algebra.group(1)){
            case "化简"->"simplify("+algebra.group(2)+")";
            case "求导"->"diff("+algebra.group(2)+",x)";
            default->"expand("+algebra.group(2)+")";
        };
        var matrix=MATRIX.matcher(s);
        if(matrix.matches()){
            String op=switch(matrix.group(2)){case "逆","逆矩阵"->"inverse";case "秩"->"rank";case "转置"->"transpose";default->"det";};
            return op+"("+matrix.group(1)+")";
        }
        var vector=VECTOR.matcher(s);
        if(vector.matches())return (vector.group(3).equals("叉积")?"cross":"dot")+"("+vector.group(1)+","+vector.group(2)+")";
        var cm=COMPLEX.matcher(s);
        if(cm.matches()){
            String op=switch(cm.group(3)){case "+"->"cadd";case "-"->"csub";case "*"->"cmul";default->"cdiv";};
            return op+"("+cm.group(1)+","+cm.group(2)+","+cm.group(4)+","+cm.group(5)+")";
        }
        var geom=GEOMETRY.matcher(s);
        if(geom.matches()){
            String op=switch(geom.group(2).replace("的","")){case "圆面积"->"circle";case "圆周长"->"circumference";case "球表面积"->"sphere";default->"ball";};
            return op+"("+geom.group(1)+")";
        }
        var tri=TRIANGLE.matcher(s);
        if(tri.matches())return "triangle("+tri.group(1)+","+tri.group(2)+","+tri.group(3)+")";
        var trig=TRIG.matcher(s.toLowerCase(Locale.ROOT));
        if(trig.matches()){
            String op=switch(trig.group(1)){case "sin","正弦"->"sind";case "cos","余弦"->"cosd";default->"tand";};
            return op+"("+trig.group(2)+")";
        }
        var comb=COMB.matcher(s);
        if(comb.matches())return "comb("+comb.group(1)+","+comb.group(2)+")";
        String q=s.replaceFirst("^"+LEAD,"");
        for(var entry:SUMMARY.entrySet()){
            String phrase=entry.getKey(),values;
            if(q.endsWith(phrase))values=q.substring(0,q.length()-phrase.length()).replaceFirst("的$","");
            else if(q.startsWith(phrase))values=q.substring(phrase.length()).replaceFirst("^[：:]","");
            else continue;
            values=values.replace("和",",").replace("与",",");
            if(values.contains(",")&&values.matches("[0-9+,./-]+"))return entry.getValue()+"("+values+")";
        }
        return null;
    }
}
