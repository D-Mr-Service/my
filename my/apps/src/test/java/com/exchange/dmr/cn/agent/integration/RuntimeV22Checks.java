package com.exchange.dmr.cn.agent.integration;
import com.exchange.dmr.cn.agent.api.*;
import com.exchange.dmr.cn.agent.registry.CapabilityRegistry;
import com.exchange.dmr.cn.agent.runtime.checkpoint.CheckpointCipher;
import com.exchange.dmr.cn.agent.runtime.workflow.TaskWorkflow;
import com.exchange.dmr.cn.agent.security.data.*;
import com.exchange.dmr.cn.agent.tool.api.*;
import com.exchange.dmr.cn.agent.tool.files.ProjectWorkspace;
import com.exchange.dmr.cn.agent.runtime.repair.RepairPolicy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
public final class RuntimeV22Checks {
 private static int count;
 private static void check(boolean yes,String name){if(!yes)throw new AssertionError(name);count++;System.out.println("PASS V22 "+name);}
 @FunctionalInterface interface Action{void run()throws Exception;}
 private static boolean rejects(Action action){try{action.run();return false;}catch(Exception expected){return true;}}
 private static boolean noEffect(Action a,String code){try{a.run();return false;}catch(RepairPolicy.NoEffect e){return code.equals(e.code());}catch(Exception unexpected){throw new AssertionError(unexpected);}}
 private static Map<String,Object> node(String id,String tool,Map<String,Object> args,String... deps){return Json.map("id",id,"tool",tool,"args",args,"after",List.of(deps));}
 @SafeVarargs private static String plan(Map<String,Object>... nodes){return Json.write(List.of(nodes));}
 public static void main(String[] args)throws Exception{
  count=0;String secret="fixture-sensitive-value-for-v22";var c=new CheckpointCipher("fixture-key-not-production","default");var value=Json.map("phase","READY","checkpointAt",42L,"observation",secret,"lastOutcome",Json.map("status","RETURNED","detail",secret));String sealed=c.seal("default","task",1,value);
  check(!sealed.contains(secret)&&sealed.contains("RETURNED"),"checkpoint ciphertext hides raw observation and preserves SQL metadata");
  check(CheckpointCipher.read(c,"default","task",1,sealed).equals(value),"AES-GCM round-trip");
  check(!sealed.equals(c.seal("default","task",1,value)),"fresh nonce per checkpoint");
  check(rejects(()->CheckpointCipher.read(c,"default","task",2,sealed)),"sequence substitution rejected");
  check(rejects(()->CheckpointCipher.read(c,"default","another",1,sealed)),"task substitution rejected");
  check(rejects(()->CheckpointCipher.read(new CheckpointCipher("different-key","default"),"default","task",1,sealed)),"wrong key fails closed");
  check(rejects(()->CheckpointCipher.read(null,"default","task",1,sealed)),"missing key fails closed");
  check(rejects(()->CheckpointCipher.read(c,"default","task",1,sealed.replace("READY","BLOCKED"))),"clear metadata tampering detected");
  var tampered=Json.obj(Json.parse(sealed));String ct=Json.str(tampered,"ciphertext");tampered.put("ciphertext",(ct.charAt(0)=='A'?"B":"A")+ct.substring(1));check(rejects(()->CheckpointCipher.read(c,"default","task",1,Json.write(tampered))),"ciphertext tampering detected");
  check(CheckpointCipher.read(c,"default","task",1,Json.write(value)).equals(value),"legacy plaintext compatibility");
  var oldKey=new CheckpointCipher("legacy-encryption-key","default");String legacyCiphertext=oldKey.seal("default","rotation-task",4,value);var rotated=new CheckpointCipher("new-independent-encryption-key",List.of("legacy-encryption-key"),"default");check(CheckpointCipher.read(rotated,"default","rotation-task",4,legacyCiphertext).equals(value),"key rotation reads checkpoints using protected legacy key");String rewritten=rotated.seal("default","rotation-task",5,value);check(CheckpointCipher.read(new CheckpointCipher("new-independent-encryption-key","default"),"default","rotation-task",5,rewritten).equals(value)&&rejects(()->CheckpointCipher.read(oldKey,"default","rotation-task",5,rewritten)),"new checkpoints use primary key and can retire old key after migration");
  var storedAliases=new java.util.concurrent.atomic.AtomicReference<>(new SensitiveDataRegistry.Snapshot(List.of(),false));var store=new SensitiveDataRegistry.Store(){public SensitiveDataRegistry.Snapshot load(){return storedAliases.get();}public void save(SensitiveDataRegistry.Snapshot value){storedAliases.set(value);}};
  var firstGuard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));firstGuard.configureAliasPersistence(store);firstGuard.filter(Json.write(Json.map("api_key",secret)));var restartedGuard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));restartedGuard.configureAliasPersistence(store);check(!restartedGuard.filter(Json.write(Json.map("unknown_field",secret))).contains(secret),"alias registry restores cross-payload recognition after restart");
  var failedGuard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));failedGuard.configureAliasPersistence(new SensitiveDataRegistry.Store(){public SensitiveDataRegistry.Snapshot load(){return new SensitiveDataRegistry.Snapshot(List.of(),false);}public void save(SensitiveDataRegistry.Snapshot value)throws Exception{throw new java.io.IOException("storage unavailable");}});failedGuard.filter(Json.write(Json.map("api_key",secret)));check(rejects(()->failedGuard.request(new Model.Request("Summarize","ordinary text",128))),"alias persistence failure blocks model requests");
  var guard=new AiDataGuard(()->new RedactionRules.Snapshot(1,List.of()));var r=new CapabilityRegistry();var writes=new AtomicInteger();var received=new ArrayList<String>();var events=new ArrayList<List<Map<String,Object>>>();
  r.register(Tools.of("fixture.read","read",Map.of(),Tool.Effect.READ_ONLY,a->Json.write(Json.map("count",7,"api_key",secret))));
  r.register(Tools.of("fixture.write","write",Map.of("v","value"),Tool.Effect.WRITE,a->{check(events.getLast().stream().anyMatch(m->"PENDING".equals(m.get("status"))),"write intent saved before adapter execution");writes.incrementAndGet();received.add(a.get("v"));return "ok";}));
  r.register(Tools.of("fixture.unknown","unknown",Map.of(),Tool.Effect.WRITE,a->{writes.incrementAndGet();throw new java.io.IOException("unknown effect");}));
  String p=plan(node("read","fixture.read",Map.of()),node("write","fixture.write",Json.map("v",Json.map("node","read","pointer","/count")),"read"));
  var out=TaskWorkflow.run(p,r,guard.policy(),()->false,CapabilityRegistry.Invocation::execute,events::add);
  check(!out.unknownWrite()&&received.equals(List.of("7"))&&events.getLast().stream().allMatch(m->"RETURNED".equals(m.get("status"))),"mixed DAG executes typed scalar dependency and records outcomes");
  check(!TaskWorkflow.safeView(p,out.result(),guard.policy()).contains(secret),"workflow safe view excludes raw secret");
  String protectedPlan=plan(node("read","fixture.read",Map.of()),node("write","fixture.write",Json.map("v",Json.map("node","read","pointer","/api_key")),"read"));
  out=TaskWorkflow.run(protectedPlan,r,guard.policy(),()->false,CapabilityRegistry.Invocation::execute,events::add);check(writes.get()==1&&out.result().contains("REJECTED_BEFORE_EXECUTION"),"protected variable never written");
  String unknownPlan=plan(node("bad","fixture.unknown",Map.of()),node("later","fixture.write",Json.map("v","later")));
  out=TaskWorkflow.run(unknownPlan,r,guard.policy(),()->false,CapabilityRegistry.Invocation::execute,events::add);check(out.unknownWrite()&&writes.get()==2&&out.result().contains("NOT_RUN"),"unknown write halts all remaining nodes");
  check(rejects(()->TaskWorkflow.run(plan(node("a","fixture.write",Json.map("v","x")),node("b","absent.tool",Map.of())),r,guard.policy(),()->false,CapabilityRegistry.Invocation::execute,events::add))&&writes.get()==2,"all static contracts preflight before any writes");
  check(rejects(()->TaskWorkflow.parse(plan(node("a","fixture.read",Map.of(),"b"),node("b","fixture.read",Map.of(),"a")))),"cycle rejected");
  check(rejects(()->TaskWorkflow.parse(plan(node("a","fixture.write",Json.map("v",Json.map("node","b","pointer","/x")))))),"undeclared reference rejected");
  var rt=new com.exchange.dmr.cn.agent.runtime.AgentRuntime(req->new Model.Reply(Json.write(Json.map("action","RUN_WORKFLOW","name","","args",Json.map("plan",unknownPlan),"note","")),100,100,"stop","fixture"),r,new com.exchange.dmr.cn.agent.skill.SkillCatalog((com.exchange.dmr.cn.agent.skill.SkillCatalog.Source)Map::of),new com.exchange.dmr.cn.agent.runtime.AgentRuntime.Limits(32768,1024,8,100000,30));Path journal=Files.createTempDirectory("v22-workflow-runtime");var stopped=rt.run(journal,"execute workflow");check("BLOCKED".equals(stopped.status())&&writes.get()==3,"runtime blocks after unknown workflow write");rt.run(journal,null);check(writes.get()==3,"runtime does not replay unknown DAG on resume");
  Path root=Files.createTempDirectory("v22-project");var project=new CapabilityRegistry();for(Tool tool:new ProjectWorkspace(root).tools())project.register(tool);Files.writeString(root.resolve("Demo.java"),"class Demo { int n = 1; }");var old=Json.obj(Json.parse(project.execute("project.read",Json.map("path","Demo.java"))));String sha=Json.str(old,"sha256");
  var edit=Json.map("path","Demo.java","sha256",sha,"before","n = 1","after","n = 2");check(project.execute("project.replace",edit).contains("VERIFIED_BY_READBACK")&&Files.readString(root.resolve("Demo.java")).contains("n = 2"),"real project edit and readback");
  check(noEffect(()->project.execute("project.replace",edit),"PROJECT_REVISION_CONFLICT"),"stale local file digest rejected");
  check(noEffect(()->project.execute("project.read",Json.map("path","../outside")),"PROJECT_PATH_INVALID"),"workspace traversal rejected");
  check(noEffect(()->project.execute("project.create",Json.map("path","Demo.java","content","overwrite")),"PROJECT_ALREADY_EXISTS"),"create cannot overwrite");
  check(project.execute("project.create",Json.map("path","New.java","content","class New {}" )).contains("VERIFIED_BY_READBACK")&&Files.exists(root.resolve("New.java")),"real project create");
  Files.writeString(root.resolve(".env"),secret);check(noEffect(()->project.execute("project.read",Json.map("path",".env")),"PROJECT_PATH_INVALID"),"credential path not a model file input");
  System.out.println("V22 PASS "+count);
 }
}
