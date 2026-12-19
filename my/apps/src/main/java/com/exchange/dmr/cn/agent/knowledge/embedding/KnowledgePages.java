package com.exchange.dmr.cn.agent.knowledge.embedding;

import java.util.List;

public interface KnowledgePages {
    String read(String id, int offset, int limit) throws Exception;

    String search(String query) throws Exception;

    List<String> documentsAfter(String after, int limit) throws Exception;
}
