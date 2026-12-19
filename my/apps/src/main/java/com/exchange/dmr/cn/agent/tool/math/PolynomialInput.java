package com.exchange.dmr.cn.agent.tool.math;

import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** Translate a bounded expanded polynomial into the existing low-to-high coefficient format. */
final class PolynomialInput {
    private PolynomialInput(){}
    private static final String DEC="(?:[0-9]+(?:\\.[0-9]+)?|\\.[0-9]+)";
    private static final String NUMBER="[+-]?"+DEC;
    private static final Pattern DIFF=Pattern.compile("diff\\(([^,]+),x,("+NUMBER+")\\)");
    private static final Pattern AREA=Pattern.compile("integral\\(([^,]+),x,("+NUMBER+"),("+NUMBER+")\\)");
    private static final Pattern TERM=Pattern.compile("([+-]?)(?:(?:("+DEC+")\\*?)?x(?:\\^([0-9]{1,2}))?|("+DEC+"))");

    static String normalize(String text){
        var derivative=DIFF.matcher(text);
        if(derivative.matches())return "diff("+derivative.group(2)+","+coefficients(derivative.group(1))+")";
        var integral=AREA.matcher(text);
        if(integral.matches())return "integral("+integral.group(2)+","+integral.group(3)+","+coefficients(integral.group(1))+")";
        return text;
    }
    private static String coefficients(String poly){
        BigDecimal[] values=new BigDecimal[65];
        Arrays.fill(values,BigDecimal.ZERO);
        var term=TERM.matcher(poly);
        int cursor=0,degree=0;
        while(cursor<poly.length()){
            term.region(cursor,poly.length());
            if(!term.lookingAt()||(cursor>0&&term.group(1).isEmpty()))throw new IllegalArgumentException("Expected expanded polynomial");
            boolean constant=term.group(4)!=null;
            int power=constant?0:(term.group(3)==null?1:Integer.parseInt(term.group(3)));
            if(power>=values.length)throw new IllegalArgumentException("Polynomial degree exceeds 64");
            var number=new BigDecimal(constant?term.group(4):Objects.requireNonNullElse(term.group(2),"1"));
            values[power]=values[power].add(term.group(1).equals("-")?number.negate():number);
            degree=Math.max(degree,power);
            cursor=term.end();
        }
        StringJoiner out=new StringJoiner(",");
        for(int i=0;i<=degree;i++)out.add(values[i].toPlainString());
        return out.toString();
    }
}
