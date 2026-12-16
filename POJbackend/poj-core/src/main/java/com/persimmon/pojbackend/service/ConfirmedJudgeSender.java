package com.persimmon.pojbackend.service;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Component;

@Component
public class ConfirmedJudgeSender {
    private final RabbitTemplate rabbit;

    public ConfirmedJudgeSender(RabbitTemplate rabbit) {
        this.rabbit = rabbit;
    }

    public void send(String queue, long id, int retryCount) throws InterruptedException {
        // 每次发布单独创建关联对象。同一提交的不同发送尝试有独立的确认结果。
        CorrelationData correlation = new CorrelationData();
        rabbit.convertAndSend("", queue, Long.toString(id), message -> {
            var properties = message.getMessageProperties();
            properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            properties.setMessageId("judge-" + id);
            properties.setHeader("poj-retry", retryCount);
            return message;
        }, correlation);

        try {
            var confirm = correlation.getFuture().get(5, TimeUnit.SECONDS);
            if (correlation.getReturned() != null) {
                throw new IllegalStateException("UNROUTABLE");
            }
            if (!confirm.ack()) {
                throw new IllegalStateException("BROKER_NACK");
            }
        } catch (TimeoutException ex) {
            throw new IllegalStateException("CONFIRM_TIMEOUT", ex);
        } catch (ExecutionException ex) {
            throw new IllegalStateException("CONFIRM_FAILED", ex);
        }
    }
}
