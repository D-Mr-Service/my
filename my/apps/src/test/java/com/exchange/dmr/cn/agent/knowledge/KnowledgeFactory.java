package com.exchange.dmr.cn.agent.knowledge;
import com.exchange.dmr.cn.agent.tenant.*;import java.util.*;
public final class KnowledgeFactory {
 private KnowledgeFactory(){}
 public static KnowledgeRepository open(TenantScope scope)throws Exception{String backend=System.getenv().getOrDefault("AGENT_STATE_BACKEND","file");if(backend.equals("file"))return new KnowledgeStore(scope.dir("knowledge"));if(!backend.equals("postgres"))throw new IllegalArgumentException("Unknown backend");return new JdbcKnowledgeStore(()->PostgresTenant.open(required("AGENT_STATE_JDBC_URL"),required("AGENT_STATE_DB_USER"),required("AGENT_STATE_DB_PASSWORD"),scope.id()),scope.id());}
 private static String required(String k){String s=System.getenv(k);if(s==null||s.isBlank())throw new IllegalArgumentException("Set "+k);return s;}
}
