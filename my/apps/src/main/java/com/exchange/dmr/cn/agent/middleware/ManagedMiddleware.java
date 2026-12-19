package com.exchange.dmr.cn.agent.middleware;

import com.exchange.dmr.cn.agent.tool.api.Tool;
import com.exchange.dmr.cn.agent.tool.elasticsearch.ElasticsearchTools;
import com.exchange.dmr.cn.agent.tool.rabbitmq.AmqpTools;
import com.exchange.dmr.cn.agent.tool.redis.RedisTools;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;

/**
 * Host configuration only; separate adapters automatically register scoped tools.
 */
public final class ManagedMiddleware {
    private ManagedMiddleware() {
    }

    @FunctionalInterface
    public interface Settings {
        String get(String key, String fallback);
    }

    public static Collection<Tool> tools(Settings s, String tenant, boolean writes) {
        var tools = new ArrayList<Tool>();
        String redis = s.get("spring.data.redis.host", "");
        if (!redis.isBlank())
            tools.addAll(new RedisTools(redis, Integer.parseInt(s.get("spring.data.redis.port", "6379")), s.get("spring.data.redis.username", ""), s.get("spring.data.redis.password", ""), Integer.parseInt(s.get("spring.data.redis.database", "0")), "agent:" + tenant + ":", Boolean.parseBoolean(s.get("spring.data.redis.ssl.enabled", "false"))).tools(writes));
        String es = s.get("spring.elasticsearch.uris", "");
        if (!es.isBlank()) {
            String user = s.get("spring.elasticsearch.username", "");
            String auth = user.isEmpty() ? "" : "Basic " + Base64.getEncoder().encodeToString((user + ":" + s.get("spring.elasticsearch.password", "")).getBytes(StandardCharsets.UTF_8));
            tools.addAll(


                    ElasticsearchTools.managed(
                            es.split(",")[0].trim(),
                            "ai-agent-" + tenant,
                            auth
                    ).tools(writes)


            )


            ;
        }


        String mq = s.get("spring.rabbitmq.host", "");
        if (!mq.isBlank()) {
            String queue = "agent." + tenant;
            tools.addAll(new AmqpTools(mq, Integer.parseInt(s.get("spring.rabbitmq.port", "5672")), s.get("spring.rabbitmq.username", "guest"), s.get("spring.rabbitmq.password", "guest"), s.get("spring.rabbitmq.virtual-host", "/"), queue, "", queue, Boolean.parseBoolean(s.get("spring.rabbitmq.ssl.enabled", "false")), true).tools(writes));
        }
        return List.copyOf(tools);
    }
}
