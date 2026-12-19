package com.exchange.dmr.cn.agent.tool.math;

import java.util.*;
import com.exchange.dmr.cn.agent.tool.math.Calculator.Q;
import static com.exchange.dmr.cn.agent.tool.math.Calculator.require;

/** Exact polynomials over the rationals. Finite degree, work, depth and number-size limits. */
final class Algebra {
    private static final Q ZERO=Q.of(0),ONE=Q.of(1);
    private final Calculator engine;
    private final String s;
    private int index,depth,work;
    private Algebra(Calculator engine,String input){this.engine=engine;s=input;}
    private boolean eat(char c){if(index<s.length()&&s.charAt(index)==c){index++;return true;}return false;}
    private Q[] normalize(Q[] p){
        int last=p.length-1;
        while(last>0&&p[last].equals(ZERO))last--;
        return Arrays.copyOf(p,last+1);
    }
    private static Q get(Q[] a,int i){return i<a.length?a[i]:ZERO;}
    private Q[] add(Q[] a,Q[] b,boolean minus){
        Q[] p=new Q[Math.max(a.length,b.length)];
        for(int i=0;i<p.length;i++)p[i]=get(a,i).add(minus?get(b,i).neg():get(b,i));
        return normalize(p);
    }
    private Q[] multiply(Q[] a,Q[] b){
        engine.checkTime();
        require(a.length+b.length<=66&&(work+=a.length*b.length)<=40000);
        Q[] result=new Q[a.length+b.length-1];
        Arrays.fill(result,ZERO);
        for(int i=0;i<a.length;i++)for(int j=0;j<b.length;j++)
            if(!a[i].equals(ZERO)&&!b[j].equals(ZERO))result[i+j]=result[i+j].add(a[i].mul(b[j]));
        return normalize(result);
    }
    private Q[] expr(){
        Q[] a=product();
        for(;;){
            if(eat('+'))a=add(a,product(),false);
            else if(eat('-'))a=add(a,product(),true);
            else return a;
        }
    }
    private Q[] product(){
        Q[] a=power();
        while(index<s.length()){
            if(eat('/')){
                Q[] b=power();require(b.length==1);
                for(int i=0;i<a.length;i++)a[i]=a[i].div(b[0]);
            }else if(eat('*')||s.charAt(index)=='('||s.charAt(index)=='x'&&Character.isDigit(s.charAt(index-1))){
                a=multiply(a,power());
            }else break;
        }
        return a;
    }
    private Q[] power(){
        require(++depth<=40);
        try{
            if(eat('-'))return multiply(new Q[]{Q.of(-1)},power());
            if(eat('+'))return power();
            Q[] a;
            if(eat('(')){a=expr();require(eat(')'));}
            else if(eat('x'))a=new Q[]{ZERO,ONE};
            else{
                int start=index;
                while(index<s.length()&&"0123456789.".indexOf(s.charAt(index))>=0)index++;
                require(index>start);
                a=new Q[]{Q.decimal(s.substring(start,index))};
            }
            if(eat('^')){
                int start=index;
                while(index<s.length()&&Character.isDigit(s.charAt(index)))index++;
                require(index>start&&index-start<=2&&(index==s.length()||s.charAt(index)!='x'));
                int k=Integer.parseInt(s.substring(start,index));
                require(k<=64&&(k!=0||a.length>1||!a[0].equals(ZERO)));
                Q[] v={ONE};
                for(;k>0;k>>=1){if((k&1)==1)v=multiply(v,a);if(k>1)a=multiply(a,a);}
                return v;
            }
            return a;
        }finally{depth--;}
    }
    private static String format(Q[] a){
        var out=new StringBuilder();
        for(int i=a.length-1;i>=0;i--){
            Q q=a[i];
            if(q.equals(ZERO))continue;
            if(q.n().signum()<0){out.append('-');q=q.neg();}else if(!out.isEmpty())out.append('+');
            if(i==0||!q.equals(ONE))out.append(q);
            if(i>0){if(!q.equals(ONE))out.append('*');out.append('x');if(i>1)out.append('^').append(i);}
        }
        return out.isEmpty()?"0":out.toString();
    }
    static String complex(Q real,Q imag){
        if(imag.equals(ZERO))return real.toString();
        String sign=imag.n().signum()<0?"-":real.equals(ZERO)?"":"+";
        Q mag=imag.n().signum()<0?imag.neg():imag;
        return (real.equals(ZERO)?"":real.toString())+sign+(mag.equals(ONE)?"":mag.toString())+"i";
    }
    static String roots(Calculator c,Q a,Q b,Q k){
        if(a.equals(ZERO))return b.equals(ZERO)?k.equals(ZERO)?"任意 x 均成立":"无解":"x = "+k.neg().div(b);
        Q discriminant=b.pow(2).add(a.mul(k).mul(Q.of(-4)));
        Q base=b.neg().div(Q.of(2).mul(a));
        if(discriminant.equals(ZERO))return "x = "+base+"（重根）";
        boolean imaginary=discriminant.n().signum()<0;
        Q positive=imaginary?discriminant.neg():discriminant;
        Q denominator=Q.of(2).mul(a.n().signum()<0?a.neg():a);
        Q radical=new Q(positive.n().sqrt(),positive.d().sqrt());
        if(!radical.mul(radical).equals(positive))
            return "x = "+base+" ± sqrt("+positive+")/"+(denominator.d().bitLength()>1?"("+denominator+")":denominator)+(imaginary?" * i":"");
        Q offset=radical.div(denominator);
        return "x = "+(imaginary?complex(base,offset.neg())+", "+complex(base,offset):base.add(offset.neg())+", "+base.add(offset));
    }
    static String run(Calculator c,String op,String text){
        var parser=new Algebra(c,text);
        Q[] p=parser.expr();
        if(op.equals("solve")&&parser.eat('='))p=parser.add(p,parser.expr(),true);
        require(parser.index==text.length());
        return switch(op){
            case "solve" -> {require(p.length<=3);yield roots(c,get(p,2),get(p,1),p[0]);}
            case "diff" -> {
                var d=new Q[p.length-1];
                for(int i=1;i<p.length;i++)d[i-1]=p[i].mul(Q.of(i));
                yield format(d);
            }
            case "integral" -> {
                var v=new Q[p.length+1];v[0]=ZERO;
                for(int i=0;i<p.length;i++)v[i+1]=p[i].div(Q.of(i+1));
                yield format(v)+" + C";
            }
            default -> format(p);
        };
    }
}
