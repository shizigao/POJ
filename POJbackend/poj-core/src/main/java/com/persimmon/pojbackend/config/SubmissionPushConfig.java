package com.persimmon.pojbackend.config;

import com.persimmon.pojbackend.service.SubmissionPublisher;
import com.persimmon.pojbackend.service.SubmissionStreams;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

@Configuration(proxyBeanMethods = false)
public class SubmissionPushConfig {
    private static final Logger log = LoggerFactory.getLogger(SubmissionPushConfig.class);

    @Bean
    RedisMessageListenerContainer submissionListener(
            RedisConnectionFactory factory, SubmissionStreams streams) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener((message, pattern) -> {
            String body = new String(message.getBody(), StandardCharsets.UTF_8);
            long id;
            try {
                id = Long.parseLong(body);
            } catch (NumberFormatException ex) {
                log.warn("Ignored invalid submission notification");
                return;
            }
            if (id <= 0) return;
            log.info("SSE_RECEIVE id={}", id);
            streams.changed(id);
        }, new ChannelTopic(SubmissionPublisher.CHANNEL));
        return container;
    }
}
