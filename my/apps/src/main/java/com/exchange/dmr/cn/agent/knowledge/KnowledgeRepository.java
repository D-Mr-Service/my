package com.exchange.dmr.cn.agent.knowledge;

import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.api.Tools;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Map;

public interface KnowledgeRepository {
    void put(String id, String title, String text, String source) throws Exception;

    String read(String id, int offset, int limit) throws Exception;

    String search(String query) throws Exception;

    default Collection<Tool> tools(boolean writes) {
        var t = new ArrayList<Tool>();
        t.add(Tools.of("knowledge.search", "Search tenant knowledge by keyword", Map.of("query", "keywords"), a -> search(a.get("query"))));
        t.add(Tools.of("knowledge.read", "Read knowledge document page", Map.of("id", "document id", "offset", "offset", "limit", "length"), a -> read(a.get("id"), Integer.parseInt(a.get("offset")), Integer.parseInt(a.get("limit")))));
        if (writes)
            t.add(Tools.of("knowledge.put", "Store tenant knowledge with source", Map.of("id", "id", "title", "title", "text", "text", "source", "source reference"), a -> {
                put(a.get("id"), a.get("title"), a.get("text"), a.get("source"));
                return "Stored " + a.get("id");
            }));
        return t;
    }
}
