package com.exchange.dmr.cn.agent.tool.math;

import java.util.Set;

/** One compact interface for discovery, the detailed calculator skill and the model. */
public final class MathCatalog {
    private MathCatalog(){}
    static final Set<String> STRUCTURED=Set.of("system","solve","quadratic","expand","simplify","integral","diff","cmul","cadd","csub","cdiv",
        "det","matmul","matadd","rank","transpose","inverse","dot","norm","cross","linsolve");
    static boolean isStructured(String text){
        int p=text.indexOf('(');
        return p>0&&text.endsWith(")")&&STRUCTURED.contains(text.substring(0,p))&&text.matches("[a-zA-Z0-9π√+*/^().,!%=;\\[\\]-]+");
    }
    public static final String DESCRIPTION="通用数学计算器。精确有理数、幂、根、三角、对数、代数、方程、复数、线性代数、概率统计、组合、几何与多项式微积分。复杂题先 LOAD_SKILL calculator 获取格式。";
    public static final String ARGUMENT="One expression per call. Examples: 2^10, comb(8,3), mean(1,2,3), solve(x^2-5*x+6=0,x), inverse([[1,2],[3,4]]), diff(x^3,x,3), integral(x^2,x,0,1). Use LOAD_SKILL calculator for exact syntax.";
    public static final String SKILL="""
        通用数学 / calculator. 每次传入一个 expression 字符串。先区分题意、单位、角度和定义域，按题分步计算并核对回执，不得自行补数。证明与解释由模型负责，不把数值样例当作证明。遇到非法参数先校对写法，独立题继续。保留 exact、approximate 和多解，未支持时说明限制。
        标量可嵌套，乘法用 *，幂 ^，百分比 %，阶乘 !，变量 a=3;b=4;hypot(a,b)。常数 pi,e。支持 abs,sqrt,cbrt,root(value,n),exp,ln,log(十进制),logbase(base,value),floor,ceil,sign。sin,cos,tan 和 asin,acos,atan 用弧度，sind,cosd,tand 用度，deg,rad 转换。gcd,lcm,mod(n,m),comb(n,k),perm(n,k),binom(n,k,p) 恰好 k 次成功。sum,mean,median,min,max,var,std 用逗号分隔，var/std 总体，svar/sstd 样本。
        几何 hypot(a,b),distance(x1,y1,x2,y2),triangle(a,b,c) 面积,circle(r) 面积,circumference(r) 周长,sphere(r) 表面积,ball(r) 体积。
        以下单独调用。solve(2*x+1=7,x) 一次或二次，quadratic(a,b,c)，system(x+y=5,2x-y=1) 解二元一次方程组，expand((x+1)^3)，simplify(x+x)。复数 a+bi 和 c+di 用 cmul(a,b,c,d),cadd,csub,cdiv。向量 dot([1,2],[3,4]),norm([3,4]),cross 两个三维向量。矩阵 A 写成 [[1,2],[3,4]]，支持 det(A),inverse(A),rank(A),transpose(A),matadd(A,B),matmul(A,B),linsolve(A,[5,6]) 解方阵方程组。
        一元多项式 diff(x^3,x)、integral(x^2,x) 返回表达式。点导数 diff(x^3,x,3) 与定积分 integral(x^2,x,0,1) 用展开式和数字边界，或 diff(point,c0,c1,...)、integral(lower,upper,c0,c1,...) 按升幂列系数。
        """;
}
