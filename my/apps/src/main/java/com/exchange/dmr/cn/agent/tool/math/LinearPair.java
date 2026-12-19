package com.exchange.dmr.cn.agent.tool.math;

import com.exchange.dmr.cn.agent.tool.math.Calculator.Q;
import static com.exchange.dmr.cn.agent.tool.math.Calculator.require;
import java.util.regex.Pattern;

/** Two linear equations, with x and y on either side of each equals sign. */
final class LinearPair {
    private LinearPair(){}
    private static final String NUMBER="(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)";
    private static final Pattern TERM=Pattern.compile("([+-]?)(?:(?:("+NUMBER+")\\*?)?([xy])|("+NUMBER+"))");
    private static final Q ZERO=Q.of(0);
    private static Q[] row(String equation){
        var parts=equation.split("=",-1);require(parts.length==2);
        Q[] row={ZERO,ZERO,ZERO};
        for(int side=0;side<=1;side++){
            String input=parts[side];require(!input.isEmpty());
            var term=TERM.matcher(input);
            int i=0;
            while(i<input.length()){
                term.region(i,input.length());
                require(term.lookingAt()&&(i==0||!term.group(1).isEmpty()));
                int column=term.group(3)==null?2:term.group(3).equals("x")?0:1;
                Q value=column==2?Q.decimal(term.group(4)):term.group(2)==null?Q.of(1):Q.decimal(term.group(2));
                if(term.group(1).equals("-")^(side==1)^(column==2))value=value.neg();
                row[column]=row[column].add(value);
                i=term.end();
            }
        }
        return row;
    }
    private static Q det(Q a,Q b,Q c,Q d){return a.mul(d).add(b.mul(c).neg());}
    private static boolean impossible(Q[] r){return r[0].equals(ZERO)&&r[1].equals(ZERO)&&!r[2].equals(ZERO);}
    static String solve(String first,String second){
        Q[] a=row(first),b=row(second);
        Q d=det(a[0],a[1],b[0],b[1]);
        Q dx=det(a[2],a[1],b[2],b[1]),dy=det(a[0],a[2],b[0],b[2]);
        if(d.equals(ZERO))return impossible(a)||impossible(b)||!dx.equals(ZERO)||!dy.equals(ZERO)?"无解":"无穷多组解";
        return "x = "+dx.div(d)+", y = "+dy.div(d);
    }
}
