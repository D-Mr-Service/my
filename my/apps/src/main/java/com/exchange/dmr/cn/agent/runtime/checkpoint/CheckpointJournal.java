package com.exchange.dmr.cn.agent.runtime.checkpoint;

import java.util.Map;

public interface CheckpointJournal extends AutoCloseable {
    default String diagnosticTask() {
        return "";
    }

    Map<String, Object> last();

    Map<String, Object> record(int id) throws Exception;

    int nextId();

    void save(Map<String, Object> value) throws Exception;

    String readObservation(String id, String offset, String limit) throws Exception;

    void close() throws Exception;
}
