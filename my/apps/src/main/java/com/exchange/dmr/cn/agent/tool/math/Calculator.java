package com.exchange.dmr.cn.agent.tool.math;
import java.util.*;
import com.exchange.dmr.cn.agent.api.Json;

import java.math.*;
import com.exchange.dmr.cn.agent.tool.api.*;
/** Short, bounded expressions only. No evaluation of code, scripts, or model-supplied methods. */
public final class Calculator {
 static void require(boolean ok){if(!ok)throw new IllegalArgumentException("请检查算式、括号、定义域和数值范围");}
 public static final class ZeroDivisor extends IllegalArgumentException {
  ZeroDivisor(){super("Division by zero");}
 }
 record Q(BigInteger n,BigInteger d){
  Q{require(d.signum()!=0&&n.bitLength()+d.bitLength()<32768);var g=n.gcd(d);if(d.signum()<0)g=g.negate();n=n.divide(g);d=d.divide(g);}
  static Q of(long x){return new Q(BigInteger.valueOf(x),BigInteger.ONE);}
  static Q decimal(String s){var b=new BigDecimal(s);require(Math.abs((long)b.scale())<=2000);return new Q(b.unscaledValue().multiply(BigInteger.TEN.pow(Math.max(0,-b.scale()))),BigInteger.TEN.pow(Math.max(0,b.scale())));}
  Q add(Q b){return new Q(n.multiply(b.d).add(b.n.multiply(d)),d.multiply(b.d));}
  Q neg(){return new Q(n.negate(),d);}
  Q mul(Q b){return new Q(n.multiply(b.n),d.multiply(b.d));}
  Q div(Q b){if(b.n.signum()==0)throw new ZeroDivisor();return new Q(n.multiply(b.d),d.multiply(b.n));}
  int integer(){require(d.equals(BigInteger.ONE));return n.intValueExact();}
  Q pow(int k){require(k>=-1024&&k<=1024&&(long)(n.bitLength()+d.bitLength())*Math.abs(k)<32768&&(n.signum()!=0||k!=0));return k<0?of(1).div(pow(-k)):new Q(n.pow(k),d.pow(k));}
  String display(int p){return new BigDecimal(n).divide(new BigDecimal(d),p,RoundingMode.HALF_EVEN).stripTrailingZeros().toPlainString();}
  double dbl(){return new BigDecimal(n).divide(new BigDecimal(d),MathContext.DECIMAL64).doubleValue();}
  public String toString(){return d.equals(BigInteger.ONE)?n.toString():n+"/"+d;}
 }
 void checkTime(){require(System.nanoTime()<deadline);}
 private String s;private int pos,depth;private boolean approx;private final long deadline=System.nanoTime()+1_000_000_000L;
 private final Map<String,Q> vars=new HashMap<>();
 private boolean take(char c){if(pos<s.length()&&s.charAt(pos)==c){pos++;return true;}return false;}
 private Q expr(){Q x=term();while(true){if(take('+'))x=x.add(term());else if(take('-'))x=x.add(term().neg());else return x;}}
 private Q term(){Q x=power();while(true){if(take('*'))x=x.mul(power());else if(take('/'))x=x.div(power());else return x;}}
 private Q power(){
  require(++depth<=60&&System.nanoTime()<deadline);try{
   if(take('-'))return power().neg();if(take('+'))return power();
   Q x=atom();while(true){if(take('%'))x=x.div(Q.of(100));else if(take('!')){int n=x.integer();require(n>=0&&n<=1000);x=Q.of(1);for(int i=2;i<=n;i++)x=x.mul(Q.of(i));}else break;}
   if(take('^')){
    Q exponent=power();
    x=exponent.d.equals(BigInteger.ONE)?x.pow(exponent.integer()):exponent.equals(new Q(BigInteger.ONE,BigInteger.TWO))?root(x):estimated(Math.pow(x.dbl(),exponent.dbl()));
   }return x;
  }finally{depth--;}
 }
 Q estimated(double d){require(Double.isFinite(d));approx=true;return Q.decimal(Double.toString(d));}
 Q root(Q q){require(q.n.signum()>=0);var r=new Q(q.n.sqrt(),q.d.sqrt());if(r.mul(r).equals(q))return r;approx=true;return Q.decimal(new BigDecimal(q.n).divide(new BigDecimal(q.d),new MathContext(80)).sqrt(new MathContext(72)).toString());}
 private Q atom(){
  if(take('(')){Q x=expr();require(take(')'));return x;}
  if(take('√')){require(++depth<60);try{return root(atom());}finally{depth--;}}
  int start=pos;while(pos<s.length()&&Character.isLetter(s.charAt(pos)))pos++;
  if(pos==start){
   while(pos<s.length()&&"0123456789.".indexOf(s.charAt(pos))>=0)pos++;
   if(take('e')||take('E')){if(!take('-'))take('+');while(pos<s.length()&&Character.isDigit(s.charAt(pos)))pos++;}
   require(pos>start);return Q.decimal(s.substring(start,pos));
  }
  String name=s.substring(start,pos);
  if(vars.containsKey(name))return vars.get(name);
  if(name.equals("pi")||name.equals("π"))return estimated(Math.PI);
  if(name.equals("e"))return estimated(Math.E);
  require(take('('));var a=new ArrayList<Q>();do{a.add(expr());}while(take(','));require(take(')'));
  Q x=a.getFirst();int n=a.size();
  Q extra=MathFunctions.apply(this,name,a);if(extra!=null)return extra;
  if(name.equals("sum")||name.equals("mean")){Q total=a.stream().reduce(Q.of(0),Q::add);return name.equals("sum")?total:total.div(Q.of(n));}
  if(name.equals("min")||name.equals("max")||name.equals("median")){a.sort((u,v)->u.add(v.neg()).n.signum());return name.equals("min")?a.getFirst():name.equals("max")?a.getLast():a.get((n-1)/2).add(a.get(n/2)).div(Q.of(2));}
  if(name.equals("det")){require(n==4);return x.mul(a.get(3)).add(a.get(1).mul(a.get(2)).neg());}
  if(name.equals("solve")){require(n==2);return a.get(1).neg().div(x);}
  if(name.equals("poly")||name.equals("diff")||name.equals("integral")){
   int first=name.equals("integral")?2:1;require(n>first);Q v=Q.of(0);
   for(int i=first;i<n;i++){int k=i-first;Q c=a.get(i);if(first==2)v=v.add(c.mul(a.get(1).pow(k+1).add(x.pow(k+1).neg())).div(Q.of(k+1)));
    else if(name.equals("diff")){if(k>0)v=v.add(c.mul(Q.of(k)).mul(k==1?Q.of(1):x.pow(k-1)));}
    else v=v.add(k==0?c:c.mul(x.pow(k)));}
   return v;
  }
  if(name.equals("realmul")||name.equals("imagmul")){require(n==4);return name.equals("realmul")?x.mul(a.get(2)).add(a.get(1).mul(a.get(3)).neg()):x.mul(a.get(3)).add(a.get(1).mul(a.get(2)));}
  require(n==1);
  return switch(name){case "abs"->x.n.signum()<0?x.neg():x;case "sqrt"->root(x);case "sin"->estimated(Math.sin(x.dbl()));case "cos"->estimated(Math.cos(x.dbl()));case "ln"->estimated(Math.log(x.dbl()));case "log"->estimated(Math.log10(x.dbl()));case "exp"->estimated(Math.exp(x.dbl()));case "km","kg"->x.mul(Q.of(1000));case "cm"->x.div(Q.of(100));case "mm"->x.div(Q.of(1000));case "hour"->x.mul(Q.of(3600));default->throw new IllegalArgumentException("暂不支持这个函数");};
 }
 Q read(String input){s=input;pos=0;Q r=expr();require(pos==s.length());return r;}
 private static String clean(String text){return text.strip().replace("**","^").replace("，",",").replace("⁴","^4").replace("⁵","^5").replace("⁶","^6").replace("⁷","^7").replace("⁸","^8").replace("⁹","^9").replaceAll("^(?:请问|请|帮我|算一下|计算一下|计算|算算|算一算|求值|求)+[：: ]*","").replaceAll("(?:等于多少|是多少|等于几|结果|[？?。=])+$","").replaceAll("(?<=\\d)\\s+(?=\\d)","#").replaceAll("\\s+","").replace("加上","+").replace("减去","-").replace("乘以","*").replace("除以","/").replace('加','+').replace('减','-').replace('乘','*').replace('×','*').replace('÷','/').replace('−','-').replace('（','(').replace('）',')').replace("²","^2").replace("³","^3");}
 public static boolean derived(String value){return value.matches("(?is).*(?:[0-9]\\s*[+×*/÷]\\s*[0-9]|[0-9]\\s*[-−]\\s*[0-9].*(?:等于|=)|计算结果|算出|折合|相加|相乘|合计为|平均值为|百分之).*");}
 public static Optional<String> detect(String input){String t=clean(input);if(t.length()<=1500&&MathCatalog.isStructured(t))return Optional.of(t);return t.length()<=1500&&t.matches("[0-9a-zA-Zπ√+*/^().,!%=;-]+")&&t.matches(".*[0-9π].*")&&(t.matches(".*[+*/^!%√()].*")||t.matches("[0-9.]+-[0-9.]+"))&&!t.matches("[a-zA-Z]+[-0-9]+")?Optional.of(t):Optional.empty();}
 public static Map<String,Object> calculate(String expression,int places){
  require(places>=0&&places<=60&&expression.length()<=1500);var c=new Calculator();String[] parts=clean(expression).split(";",-1);require(parts.length<=15);
  for(int i=0;i<parts.length-1;i++){var p=parts[i].split("=",-1);require(p.length==2&&p[0].matches("[a-z]{1,8}")&&!Set.of("pi","e").contains(p[0]));c.vars.put(p[0],c.read(p[1]));}
  String body=parts[parts.length-1];
  var special=c.vars.containsKey("x")&&(body.startsWith("solve(")||body.startsWith("diff(")||body.startsWith("integral("))&&!body.contains("=")?null:StructuredMath.compute(c,body);
  if(special!=null){
   require(special.length()<=12000);
   return Json.map("tool","calculator","exact",c.approx?"":special,"value",special,"approximate",c.approx,"expressionHash",com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(expression));
  }
  Q q=c.read(c.vars.containsKey("x")?body:PolynomialInput.normalize(body));var value=q.display(places);boolean rounded=!Q.decimal(value).equals(q);
  return Json.map("tool","calculator","exact",c.approx?"":q.toString(),"value",value,"approximate",c.approx||rounded,"places",places,"rounding","HALF_EVEN","expressionHash",com.exchange.dmr.cn.agent.language.translation.TranslationService.digest(expression));
 }
 public static final class InvalidMath extends IllegalArgumentException {
  InvalidMath(){super("Unsupported math expression, input domain or limit");}
 }
 private static String invoke(String expression){
  try{return Json.write(calculate(expression,24));}
  catch(ZeroDivisor zero){throw zero;}
  catch(IllegalArgumentException|ArithmeticException invalid){throw new InvalidMath();}
 }
 public static Tool tool(){return Tools.of("calculator",MathCatalog.DESCRIPTION,Map.of("expression",MathCatalog.ARGUMENT),Tool.Effect.READ_ONLY,a->invoke(a.get("expression")));}
}
