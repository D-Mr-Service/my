package com.exchange.dmr.cn.agent.tool.math;

import com.exchange.dmr.cn.agent.tool.math.Calculator.Q;
import java.math.BigInteger;
import java.util.List;
import static com.exchange.dmr.cn.agent.tool.math.Calculator.require;

/** Numeric operations all use the same rational parser, result precision and time budget. */
final class MathFunctions {
    private MathFunctions(){}
    private static final Q ZERO=Q.of(0), ONE=Q.of(1);
    private static BigInteger integer(Q a){
        require(a.d().equals(BigInteger.ONE));
        return a.n();
    }
    private static Q rational(BigInteger a){return new Q(a,BigInteger.ONE);}
    private static Q choose(int n,int k,boolean ordered){
        require(n>=0&&n<=1000&&k>=0&&k<=n);
        if(!ordered)k=Math.min(k,n-k);
        BigInteger value=BigInteger.ONE;
        for(int i=1;i<=k;i++){
            value=value.multiply(BigInteger.valueOf(n-i+1));
            if(!ordered)value=value.divide(BigInteger.valueOf(i));
        }
        return rational(value);
    }
    private static Q variance(List<Q> args,boolean sample){
        require(args.size()>(sample?1:0));
        Q mean=args.stream().reduce(ZERO,Q::add).div(Q.of(args.size()));
        Q sum=ZERO;
        for(Q arg:args)sum=sum.add(arg.add(mean.neg()).pow(2));
        return sum.div(Q.of(args.size()-(sample?1:0)));
    }
    static Q apply(Calculator c,String op,List<Q> a){
        int n=a.size();
        Q x=a.getFirst();
        switch(op){
            case "variance","var","stdev","std","svar","sstd" -> {
                Q v=variance(a,op.equals("svar")||op.equals("sstd"));
                return op.equals("std")||op.equals("stdev")||op.equals("sstd")?c.root(v):v;
            }
            case "gcd","lcm" -> {
                require(n>=2);
                BigInteger v=integer(x).abs();
                for(int i=1;i<n;i++){
                    BigInteger b=integer(a.get(i)).abs(),g=v.gcd(b);
                    v=op.equals("gcd")?g:g.signum()==0?BigInteger.ZERO:v.divide(g).multiply(b);
                    require(v.bitLength()<32767);
                }
                return rational(v);
            }
            case "factorial","fact" -> {require(n==1);return choose(x.integer(),x.integer(),true);}
            case "comb","choose","ncr","perm","npr","mod","hypot","logbase","atan2","pow","root","percent" -> {
                require(n==2);
                Q y=a.get(1);
                return switch(op){
                    case "mod" -> {require(integer(y).signum()>0);yield rational(integer(x).mod(integer(y)));}
                    case "hypot" -> c.root(x.pow(2).add(y.pow(2)));
                    case "percent" -> x.mul(y).div(Q.of(100));
                    case "logbase" -> {require(x.n().signum()>0&&!x.equals(ONE)&&y.n().signum()>0);yield c.estimated(Math.log(y.dbl())/Math.log(x.dbl()));}
                    case "atan2" -> {require(!x.equals(ZERO)||!y.equals(ZERO));yield c.estimated(Math.atan2(x.dbl(),y.dbl()));}
                    case "pow" -> y.d().equals(BigInteger.ONE)?x.pow(y.integer()):c.estimated(Math.pow(x.dbl(),y.dbl()));
                    case "root" -> {
                        int k=y.integer();require(k>0&&k<=1024&&(x.n().signum()>=0||k%2==1));
                        if(k==1)yield x;
                        if(k==2)yield c.root(x);
                        yield c.estimated(Math.copySign(Math.pow(Math.abs(x.dbl()),1.0/k),x.dbl()));
                    }
                    default -> choose(x.integer(),y.integer(),op.equals("perm")||op.equals("npr"));
                };
            }
            case "binom" -> {
                require(n==3);
                int trials=x.integer(),k=a.get(1).integer();
                Q p=a.get(2);require(p.n().signum()>=0&&p.n().compareTo(p.d())<=0);
                Q total=choose(trials,k,false);
                if(k>0)total=total.mul(p.pow(k));
                if(trials>k)total=total.mul(ONE.add(p.neg()).pow(trials-k));
                return total;
            }
            case "distance" -> {
                require(n==4);
                return c.root(x.add(a.get(2).neg()).pow(2).add(a.get(1).add(a.get(3).neg()).pow(2)));
            }
            case "triangle" -> {
                require(n==3&&a.stream().allMatch(v->v.n().signum()>0));
                Q p=a.stream().reduce(ZERO,Q::add).div(Q.of(2)),area=p;
                for(Q side:a){Q d=p.add(side.neg());require(d.n().signum()>0);area=area.mul(d);}
                return c.root(area);
            }
            case "circle","circumference","sphere","ball" -> {
                require(n==1&&x.n().signum()>=0);
                Q coefficient=switch(op){
                    case "circle"->x.pow(2);
                    case "circumference"->Q.of(2).mul(x);
                    case "sphere"->Q.of(4).mul(x.pow(2));
                    default->Q.of(4).mul(x.pow(3)).div(Q.of(3));
                };
                return coefficient.mul(c.estimated(Math.PI));
            }
            case "floor","ceil" -> {
                require(n==1);
                var qr=x.n().divideAndRemainder(x.d());
                int sign=qr[1].signum();
                return rational(qr[0].add(BigInteger.valueOf(op.equals("floor")?Math.min(0,sign):Math.max(0,sign))));
            }
            case "tan","sind","cosd","tand","asin","acos","atan","sinh","cosh","tanh","rad","deg","cbrt","logtwo","sign" -> {
                require(n==1);
                if(op.equals("sign"))return Q.of(x.n().signum());
                if(op.equals("sind")||op.equals("cosd")||op.equals("tand")){
                    x=new Q(x.n().mod(x.d().multiply(BigInteger.valueOf(360))),x.d());
                    if(x.d().equals(BigInteger.ONE)){
                        int degrees=x.integer();
                        if(op.equals("tand")){
                            require(degrees%180!=90);
                            if(degrees%180==0)return ZERO;
                            if(degrees%90==45)return Q.of(degrees%180==45?1:-1);
                        }else{
                            int angle=(degrees+(op.equals("cosd")?90:0))%360;
                            if(angle%180==0)return ZERO;
                            if(angle%180==90)return Q.of(angle==90?1:-1);
                            if(angle%180==30||angle%180==150)return Q.of(angle<180?1:-1).div(Q.of(2));
                        }
                    }
                }
                double v=x.dbl();require(Double.isFinite(v));
                return c.estimated(switch(op){
                    case "tan","tand" -> {
                        double angle=op.equals("tan")?v:Math.toRadians(v);
                        require(Math.abs(Math.cos(angle))>1e-14);
                        yield Math.tan(angle);
                    }
                    case "sind" -> Math.sin(Math.toRadians(v));
                    case "cosd" -> Math.cos(Math.toRadians(v));
                    case "asin" -> Math.asin(v);
                    case "acos" -> Math.acos(v);
                    case "atan" -> Math.atan(v);
                    case "sinh" -> Math.sinh(v);
                    case "cosh" -> Math.cosh(v);
                    case "tanh" -> Math.tanh(v);
                    case "rad" -> Math.toRadians(v);
                    case "deg" -> Math.toDegrees(v);
                    case "cbrt" -> Math.cbrt(v);
                    default -> Math.log(v)/Math.log(2);
                });
            }
            default -> {return null;}
        }
    }
}
