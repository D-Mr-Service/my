package com.exchange.dmr.cn.agent.runtime.checkpoint;

import com.exchange.dmr.cn.agent.api.Json;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * One writer per task; atomic immutable records. Unknown pending actions are never blindly replayed.
 */
public final class Journal implements CheckpointJournal {
    private final Path dir;
    private final FileChannel channel;
    private final FileLock lock;
    private int seq;
    private Map<String, Object> last;

    public Journal(Path dir) throws IOException {
        Files.createDirectories(dir);
        this.dir = dir.toRealPath();
        channel = FileChannel.open(this.dir.resolve(".lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        FileLock acquired = null;
        try {
            acquired = channel.tryLock();
            if (acquired == null) throw new IOException("Task already running");
            lock = acquired;
            try (var stream = Files.list(this.dir)) {
                for (Path p : stream.filter(x -> x.getFileName().toString().matches("[0-9]{8}\\.json")).sorted().toList()) {
                    int n = Integer.parseInt(p.getFileName().toString().substring(0, 8));
                    if (n != ++seq) throw new IOException("Journal gap");
                }
                if (seq > 0) last = record(seq);
            }
        } catch (Exception e) {
            if (acquired != null) acquired.release();
            channel.close();
            throw e;
        }
    }

    public String diagnosticTask() {
        return dir.toString();
    }

    public Map<String, Object> last() {
        return last;
    }

    public int nextId() {
        return seq + 1;
    }

    public Map<String, Object> record(int id) throws IOException {
        if (id < 1 || id > seq) throw new IllegalArgumentException("Unknown record");
        return Json.obj(Json.parse(Files.readString(dir.resolve(String.format("%08d.json", id)))));
    }

    public String readObservation(String id, String offset, String limit) throws Exception {
        return com.exchange.dmr.cn.agent.runtime.history.ResultArchive.read(this, id, offset, limit);
    }

    public void save(Map<String, Object> value) throws IOException {
        long started = System.nanoTime();
        Path target = dir.resolve(String.format("%08d.json", seq + 1));
        Path tmp = Files.createTempFile(dir, "pending-", ".tmp");
        try {
            try (FileChannel f = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
                var b = StandardCharsets.UTF_8.encode(Json.write(value));
                while (b.hasRemaining()) f.write(b);
                f.force(true);
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE);
            seq++;
            last = new LinkedHashMap<>(value);
            com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.checkpoint(seq, value, started);
        } catch (IOException e) {
            com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.warn("CHECKPOINT_FAILURE", "seq=" + (seq + 1) + " exception=" + com.exchange.dmr.cn.agent.runtime.observation.AgentTrace.error(e));
            throw e;
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    public void close() throws IOException {
        try {
            lock.release();
        } finally {
            channel.close();
        }
    }
}
