package com.exchange.dmr.cn.agent.configuration;

import com.exchange.dmr.cn.agent.middleware.DispatchWake;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.Map;

/**
 * Uses the existing authenticated RabbitMQ connection. No business payload, credential or model invocation in MQ.
 */
final class SpringDispatchBroker implements DispatchWake.Broker {
    private final AmqpAdmin admin;
    private final RabbitTemplate template;
    private final String queue;
    private volatile boolean ready;

    SpringDispatchBroker(AmqpAdmin admin, RabbitTemplate template, String scope) {
        this.admin = admin;
        this.template = template;
        this.queue = "agent-ui-wake." + scope;
    }

    private synchronized void ensure() {
        if (ready) return;
        String result = admin.declareQueue(new Queue(queue, true, false, false, Map.of("x-message-ttl", 60000, "x-max-length", 64, "x-expires", 3600000)));
        if (result == null) throw new IllegalStateException("Wake queue unavailable");
        ready = true;
    }

    @Override
    public void publish() {
        try {
            ensure();
            template.convertAndSend("", queue, "wake");
        } catch (RuntimeException e) {
            ready = false;
            throw e;
        }
    }

    @Override
    public boolean receive() {
        try {
            ensure();
            return template.receive(queue, 1000) != null;
        } catch (RuntimeException e) {
            ready = false;
            throw e;
        }
    }
}
