package com.exchange.dmr.cn.agent.runtime.chat;

import com.exchange.dmr.cn.agent.api.Json;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Single JVM admission control, with conservative heap, OS and Linux cgroup headroom.
 */
public final class AdaptiveSlots {
    public record Memory(long heapFree, long systemFree, long systemTotal) {
    }

    private static final long MIB = 1024L * 1024, PER_TASK = 96 * MIB, MIN_RESERVE = 512 * MIB, MAX_RESERVE = 1024 * MIB;
    private final Supplier<Memory> memory;
    private int active, capacity = 4, connectionBudget = Integer.MAX_VALUE;

    public synchronized void connectionBudget(int connections) {
        connectionBudget = Math.max(0, connections);
        notifyAll();
    }

    private int effectiveCapacity() {
        return Math.min(capacity, connectionBudget);
    }

    private final ThreadLocal<java.util.function.BooleanSupplier> reserved = new ThreadLocal<>();

    public void runReserved(Runnable work, java.util.function.BooleanSupplier cancelled) {
        reserved.set(cancelled);
        try {
            work.run();
        } finally {
            reserved.remove();
            release();
        }
    }

    public boolean enter() {
        return reserved.get() != null || tryAcquire();
    }

    /**
     * Direct callers wait a bounded time; reserved chat workers never double-acquire.
     */
    public synchronized boolean awaitEnter(long timeoutMillis) throws InterruptedException {
        if (timeoutMillis < 0 || timeoutMillis > 120_000)
            throw new IllegalArgumentException("Admission timeout bounds");
        if (reserved.get() != null) return true;
        long start = System.nanoTime(), budget = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (true) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException("Task admission interrupted");
            if (tryAcquire()) return true;
            long left = budget - (System.nanoTime() - start);
            if (left <= 0) return false;
            java.util.concurrent.TimeUnit.NANOSECONDS.timedWait(this, Math.min(left, 250_000_000L));
        }
    }

    public void exit() {
        if (reserved.get() == null) release();
    }

    public boolean reservedWorker() {
        return reserved.get() != null;
    }

    public boolean cancelled() {
        var flag = reserved.get();
        return flag != null && flag.getAsBoolean();
    }

    public AdaptiveSlots() {
        this(AdaptiveSlots::measure);
    }

    public AdaptiveSlots(Supplier<Memory> memory) {
        this.memory = memory;
    }

    static long read(String file) {
        try {
            return Long.parseLong(Files.readString(Path.of(file)).strip());
        } catch (Exception e) {
            return -1;
        }
    }

    public static Memory measure() {
        Runtime r = Runtime.getRuntime();
        long heap = r.maxMemory() - (r.totalMemory() - r.freeMemory());
        long free = -1, total = -1;
        if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
            free = os.getFreeMemorySize();
            total = os.getTotalMemorySize();
        }
        try {
            for (String line : Files.readAllLines(Path.of("/proc/meminfo")))
                if (line.startsWith("MemAvailable:")) {
                    long available = Long.parseLong(line.trim().split("\\s+")[1]) * 1024;
                    free = free < 0 ? available : Math.max(free, available);
                    break;
                }
        } catch (Exception ignored) {
        }
        for (String[] pair : new String[][]{{"/sys/fs/cgroup/memory.max", "/sys/fs/cgroup/memory.current"}, {"/sys/fs/cgroup/memory/memory.limit_in_bytes", "/sys/fs/cgroup/memory/memory.usage_in_bytes"}}) {
            long max = read(pair[0]), used = read(pair[1]);
            if (max > 0 && max < Long.MAX_VALUE / 2 && used >= 0) {
                total = total < 0 ? max : Math.min(total, max);
                free = free < 0 ? Math.max(0, max - used) : Math.min(free, Math.max(0, max - used));
            }
        }
        return new Memory(heap, free, total);
    }

    // Remote API workers do not need a fixed 20% of the host's physical RAM.
    // Reserve 5%, bounded to 512..1024 MiB; keep per-task, heap and DB guards.
    private static long systemReserve(Memory m) {
        return Math.max(MIN_RESERVE, Math.min(MAX_RESERVE, m.systemTotal() > 0 ? m.systemTotal() / 20 : MAX_RESERVE));
    }

    private long room(Memory m) {
        long reserve = systemReserve(m);
        long heapReserve = Math.max(128 * MIB, Runtime.getRuntime().maxMemory() / 10);
        return Math.min(m.heapFree() - heapReserve, m.systemFree() < 0 ? 0 : m.systemFree() - reserve) - active * PER_TASK;
    }

    public synchronized boolean tryAcquire() {
        Memory m = memory.get();
        long free = room(m);
        if (free < PER_TASK || active >= connectionBudget) return false;
        if (active >= capacity) {
            capacity = Math.addExact(capacity, 3);
        }
        active++;
        return true;
    }

    public synchronized void release() {
        if (active <= 0) throw new IllegalStateException("Unbalanced task admission");
        active--;
        notifyAll();
    }

    public synchronized int availablePermits() {
        return availablePermits(memory.get());
    }

    private int availablePermits(Memory m) {
        long free = room(m);
        if (free < PER_TASK || active >= connectionBudget) return 0;
        if (active < effectiveCapacity()) return (int) Math.min(effectiveCapacity() - active, free / PER_TASK);
        return (int) Math.min(3, Math.min(free / PER_TASK, connectionBudget - active));
    }

    private String blocker(Memory m) {
        if (active >= connectionBudget) return "DATABASE_POOL";
        if (room(m) >= PER_TASK) return "AVAILABLE";
        if (m.systemFree() < 0) return "SYSTEM_MEMORY_UNKNOWN";
        return m.heapFree() - Math.max(128 * MIB, Runtime.getRuntime().maxMemory() / 10) <= m.systemFree() - systemReserve(m) ? "JVM_HEAP" : "SYSTEM_MEMORY";
    }

    public synchronized Map<String, Object> snapshot() {
        Memory m = memory.get();
        return Json.map("admissionBlocker", blocker(m), "active", active, "capacity", effectiveCapacity(), "nominalCapacity", capacity, "connectionBudget", connectionBudget, "available", availablePermits(m), "heapFreeBytes", m.heapFree(), "systemFreeBytes", m.systemFree(), "systemTotalBytes", m.systemTotal(), "reservedSystemBytes", systemReserve(m), "estimatedPerTaskBytes", PER_TASK, "heapReserveBytes", Math.max(128 * MIB, Runtime.getRuntime().maxMemory() / 10), "nextCapacity", capacity + 3, "limitingFactor", connectionBudget < capacity || active >= connectionBudget ? "DATABASE_POOL" : room(m) < PER_TASK ? (m.systemFree() < 0 ? "SYSTEM_MEMORY_UNKNOWN" : m.heapFree() - Math.max(128 * MIB, Runtime.getRuntime().maxMemory() / 10) <= m.systemFree() - systemReserve(m) ? "JVM_HEAP" : "SYSTEM_MEMORY") : "AVAILABLE");
    }
}
