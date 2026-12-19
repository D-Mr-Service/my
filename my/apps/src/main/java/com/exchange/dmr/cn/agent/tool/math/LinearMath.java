package com.exchange.dmr.cn.agent.tool.math;

import java.util.*;
import com.exchange.dmr.cn.agent.tool.math.Calculator.Q;
import static com.exchange.dmr.cn.agent.tool.math.Calculator.require;

final class LinearMath {
    private LinearMath(){}
    private static final Q ZERO=Q.of(0),ONE=Q.of(1);
    private static List<String> list(String text){
        require(text.startsWith("[")&&text.endsWith("]"));
        return StructuredMath.args(text.substring(1,text.length()-1));
    }
    private static Q[] vector(Calculator c,String input){
        var fields=list(input);
        require(!fields.isEmpty()&&fields.size()<=32);
        var result=new Q[fields.size()];
        for(int j=0;j<result.length;j++)result[j]=c.read(fields.get(j));
        return result;
    }
    private static Q[][] matrix(Calculator c,String input){
        var rows=list(input);
        require(!rows.isEmpty()&&rows.size()<=10);
        var result=new Q[rows.size()][];
        for(int i=0;i<rows.size();i++){
            result[i]=vector(c,rows.get(i));
            require(result[i].length<=10&&result[i].length==result[0].length);
        }
        return result;
    }
    private static Q dot(Q[] a,Q[] b){
        require(a.length==b.length);
        Q v=ZERO;
        for(int i=0;i<a.length;i++)v=v.add(a[i].mul(b[i]));
        return v;
    }
    private static Q[][] transpose(Q[][] m){
        var out=new Q[m[0].length][m.length];
        for(int i=0;i<m.length;i++)for(int j=0;j<out.length;j++)out[j][i]=m[i][j];
        return out;
    }
    static String run(Calculator c,String op,List<String> args){
        require(args.size()==(Set.of("matmul","dot","cross","linsolve","matadd").contains(op)?2:1));
        if(op.equals("norm")||op.equals("dot")||op.equals("cross")){
            var a=vector(c,args.getFirst());
            if(op.equals("norm"))return c.root(dot(a,a)).toString();
            var b=vector(c,args.get(1));
            if(op.equals("dot"))return dot(a,b).toString();
            require(a.length==3&&b.length==3);
            Q[] result=new Q[3];
            for(int i=0;i<3;i++){
                int j=(i+1)%3,k=(i+2)%3;
                result[i]=a[j].mul(b[k]).add(a[k].mul(b[j]).neg());
            }
            return Arrays.toString(result);
        }
        var a=matrix(c,args.getFirst());
        int n=a.length,m=a[0].length;
        if(op.equals("transpose"))return Arrays.deepToString(transpose(a));
        if(op.equals("matadd")){
            var b=matrix(c,args.get(1));require(b.length==n&&b[0].length==m);
            for(int i=0;i<n;i++)for(int j=0;j<m;j++)a[i][j]=a[i][j].add(b[i][j]);
            return Arrays.deepToString(a);
        }
        if(op.equals("matmul")){
            var bt=transpose(matrix(c,args.get(1)));
            require(m==bt[0].length);
            Q[][] product=new Q[n][bt.length];
            for(int i=0;i<n;i++)for(int j=0;j<bt.length;j++){
                c.checkTime();
                product[i][j]=dot(a[i],bt[j]);
            }
            return Arrays.deepToString(product);
        }
        require(op.equals("rank")||n==m);
        boolean solve=op.equals("linsolve");
        Q[] rhs=solve?vector(c,args.get(1)):null;
        if(solve)require(rhs.length==n);
        int extra=solve?1:op.equals("inverse")?n:0;
        for(int i=0;i<n;i++){
            a[i]=Arrays.copyOf(a[i],m+extra);
            for(int j=0;j<extra;j++)a[i][m+j]=solve?rhs[i]:i==j?ONE:ZERO;
        }
        int rank=0;
        Q det=ONE;
        for(int col=0;col<m&&rank<n;col++){
            c.checkTime();
            int pivot=rank;
            while(pivot<n&&a[pivot][col].equals(ZERO))pivot++;
            if(pivot==n)continue;
            if(pivot!=rank){Q[] tmp=a[pivot];a[pivot]=a[rank];a[rank]=tmp;det=det.neg();}
            Q factor=a[rank][col];
            if(op.equals("det"))det=det.mul(factor);
            for(int j=col;j<m+extra;j++)a[rank][j]=a[rank][j].div(factor);
            for(int i=0;i<n;i++){
                if(i==rank||a[i][col].equals(ZERO))continue;
                Q neg=a[i][col].neg();
                for(int j=col;j<m+extra;j++)a[i][j]=a[i][j].add(neg.mul(a[rank][j]));
            }
            rank++;
        }
        if(op.equals("det"))return rank<n?"0":det.toString();
        if(op.equals("rank"))return Integer.toString(rank);
        if(rank<n){
            if(!solve)return "奇异矩阵，无逆矩阵";
            for(int i=rank;i<n;i++)if(!a[i][m].equals(ZERO))return "无解";
            return "无穷多组解";
        }
        if(solve){
            for(int i=0;i<n;i++)rhs[i]=a[i][m];
            return Arrays.toString(rhs);
        }
        for(int i=0;i<n;i++)a[i]=Arrays.copyOfRange(a[i],m,m+n);
        return Arrays.deepToString(a);
    }
}
