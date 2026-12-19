package com.exchange.dmr.cn.agent.runtime.chat;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
/** Standalone admission regressions, with deterministic synthetic memory only. */
public final class DatabaseAdmissionChecks {
 private static final long G=1024L*1024*1024;
 private static void require(boolean v,String label){if(!v)throw new AssertionError(label);System.out.println("PASS DB stability "+label);}
 public static void main(String[] args)throws Exception{
  var mem=new AtomicReference<>(new AdaptiveSlots.Memory(64*G,32*G,64*G));var slots=new AdaptiveSlots(mem::get);slots.connectionBudget(1);
  require(slots.tryAcquire(),"initial connection budget");
  require(!slots.awaitEnter(20)&&"DATABASE_POOL".equals(slots.snapshot().get("admissionBlocker")),"bounded wait and explicit database blocker");
  try(var worker=Executors.newSingleThreadExecutor()){
   var waiting=new CountDownLatch(1);var future=worker.submit(()->{waiting.countDown();return slots.awaitEnter(5000);});waiting.await();slots.release();require(future.get(5,TimeUnit.SECONDS),"release wakes waiting admission");
  }
  slots.runReserved(()->{try{require(slots.awaitEnter(0),"pre-reserved worker never acquires twice");slots.exit();}catch(InterruptedException e){throw new AssertionError(e);}},()->false);
  require(((Number)slots.snapshot().get("active")).intValue()==0,"balanced release");
  mem.set(new AdaptiveSlots.Memory(64*G,0,64*G));require(!slots.awaitEnter(0)&&"SYSTEM_MEMORY".equals(slots.snapshot().get("admissionBlocker")),"memory guard unchanged");
  mem.set(new AdaptiveSlots.Memory(64*G,32*G,64*G));Thread.currentThread().interrupt();try{slots.awaitEnter(0);throw new AssertionError("interrupt ignored");}catch(InterruptedException expected){require(true,"interrupted waiter never acquires");}finally{Thread.interrupted();}
  require(((Number)slots.snapshot().get("active")).intValue()==0,"no leaked slot on interruption");
  // Reproduce the actual Windows report using an isolated memory supplier.
  long m=1024L*1024;var windows=new AdaptiveSlots(()->new AdaptiveSlots.Memory(3990*m,2228*m,16161*m));windows.connectionBudget(5);
  require(windows.availablePermits()==4&&((Number)windows.snapshot().get("reservedSystemBytes")).longValue()<1024*m,"Windows reported headroom admits four tasks");
  for(int i=0;i<5;i++)require(windows.tryAcquire(),"safe Windows admission "+(i+1));
  require(!windows.tryAcquire()&&"DATABASE_POOL".equals(windows.snapshot().get("admissionBlocker")),"database ceiling retained");
  for(int i=0;i<5;i++)windows.release();
  var low=new AdaptiveSlots(()->new AdaptiveSlots.Memory(3990*m,800*m,16161*m));require(!low.tryAcquire(),"insufficient OS headroom still blocked");
  var unknown=new AdaptiveSlots(()->new AdaptiveSlots.Memory(3990*m,-1,16161*m));require(!unknown.tryAcquire()&&"SYSTEM_MEMORY_UNKNOWN".equals(unknown.snapshot().get("admissionBlocker")),"unknown OS memory still blocked");
  var heap=new AdaptiveSlots(()->new AdaptiveSlots.Memory(64*m,8*G,16*G));require(!heap.tryAcquire()&&"JVM_HEAP".equals(heap.snapshot().get("admissionBlocker")),"low JVM heap still blocked");
  System.out.println("DB STABILITY PASS 18");
 }
}
