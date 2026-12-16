package com.persimmon.pojjudge.config;

import org.springframework.amqp.core.Queue;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.amqp.core.Declarables;
import org.springframework.amqp.core.DirectExchange;


@Configuration(proxyBeanMethods = false)
public class JudgeQueueConfig {
    public static final String QUEUE = "poj.judge.pending";
    public static final String RETRY = "poj.judge.retry.10s";
    public static final String DEAD = "poj.judge.dead";
    public static final String DLX = "poj.judge.dlx";

    @Bean
    Queue judgePendingQueue() {
        return new Queue(QUEUE, true);
    }

    @Bean
    Declarables judgeRetryTopology() {
        DirectExchange deadExchange = new DirectExchange(DLX, true, false);
        Queue dead = new Queue(DEAD, true);

        // 等待队列没有消费者。每条消息到期后，经默认交换机回到主队列。
        Queue retry = org.springframework.amqp.core.QueueBuilder.durable(RETRY)
                .ttl(10_000)
                .deadLetterExchange("")
                .deadLetterRoutingKey(QUEUE)
                .build();

        return new Declarables(deadExchange, dead, retry,
                org.springframework.amqp.core.BindingBuilder.bind(dead).to(deadExchange).with("dead"));
    }
}
