package com.exchange.dmr.cn.agent.tool.math;

import java.util.*;
import com.exchange.dmr.cn.agent.tool.math.Calculator.Q;
import static com.exchange.dmr.cn.agent.tool.math.Calculator.require;

/** Only named mathematical operations; never evaluates code or calls a scripting engine. */
final class StructuredMath {
    private StructuredMath(){}
    static List<String> args(String input){
        var fields=new ArrayList<String>();
        var stack=new ArrayDeque<Character>();
        int start=0;
        for(int i=0;i<input.length();i++){
            char ch=input.charAt(i);
            if(ch=='('||ch=='['){stack.push(ch=='('?')':']');require(stack.size()<=60);}
            if(ch==')'||ch==']')require(!stack.isEmpty()&&stack.pop()==ch);
            if(ch==','&&stack.isEmpty()){
                require(start<i);fields.add(input.substring(start,i));start=i+1;
            }
        }
        require(stack.isEmpty()&&start<input.length());
        fields.add(input.substring(start));
        return fields;
    }
    static String compute(Calculator c,String text){
        int open=text.indexOf('(');
        if(open<=0||!text.endsWith(")"))return null;
        String op=text.substring(0,open);
        if(!MathCatalog.STRUCTURED.contains(op))return null;
        if(op.equals("det")&&!text.startsWith("det(["))return null;
        if(op.equals("solve")&&!text.contains("x")&&!text.contains("="))return null;
        if((op.equals("integral")||op.equals("diff"))&&!text.contains(",x"))return null;
        var a=args(text.substring(open+1,text.length()-1));
        switch(op){
            case "expand","simplify","solve","diff","integral" -> {
                if(!op.equals("solve")&&!op.equals("simplify")&&!op.equals("expand")){
                    if(a.size()!=2||!a.getLast().equals("x"))return null;
                }
                if(op.equals("solve")&&a.size()==2&&!a.getLast().equals("x"))return null;
                require(a.size()==1||a.size()==2&&a.getLast().equals("x"));
                return Algebra.run(c,op,a.getFirst());
            }
            case "system" -> {
                require(a.size()==2);
                return LinearPair.solve(a.get(0),a.get(1));
            }
            case "quadratic" -> {
                require(a.size()==3);
                return Algebra.roots(c,c.read(a.get(0)),c.read(a.get(1)),c.read(a.get(2)));
            }
            case "cmul","cadd","cdiv","csub" -> {
                require(a.size()==4);
                Q r=c.read(a.getFirst()),i=c.read(a.get(1)),u=c.read(a.get(2)),v=c.read(a.get(3));
                if(op.equals("cadd"))return Algebra.complex(r.add(u),i.add(v));
                if(op.equals("csub"))return Algebra.complex(r.add(u.neg()),i.add(v.neg()));
                if(op.equals("cmul"))return Algebra.complex(r.mul(u).add(i.mul(v).neg()),r.mul(v).add(i.mul(u)));
                Q d=u.pow(2).add(v.pow(2));
                return Algebra.complex(r.mul(u).add(i.mul(v)).div(d),i.mul(u).add(r.mul(v).neg()).div(d));
            }
            default -> {return LinearMath.run(c,op,a);}
        }
    }
}
