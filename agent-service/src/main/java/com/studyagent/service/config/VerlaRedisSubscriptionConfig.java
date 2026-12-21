package com.studyagent.service.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.service.application.verla.VerlaContextQueryService;
import com.studyagent.service.application.verla.VerlaRedisCacheInvalidationSubscriber;
import com.studyagent.service.application.verla.cache.VerlaCacheKeyFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

// Resolve dependencies at bean creation time. Boot registers RedisConnectionFactory after user configurations.
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(prefix = "verla.context-cache", name = "redis-enabled", havingValue = "true")
public class VerlaRedisSubscriptionConfig {
    @Bean
    @ConditionalOnMissingBean
    VerlaRedisCacheInvalidationSubscriber verlaRedisCacheInvalidationSubscriber(ObjectMapper objectMapper,
                                                                                VerlaContextQueryService queryService) {
        return new VerlaRedisCacheInvalidationSubscriber(objectMapper, queryService);
    }

    @Bean
    @ConditionalOnMissingBean(name = "verlaRedisCacheInvalidationListenerContainer")
    RedisMessageListenerContainer verlaRedisCacheInvalidationListenerContainer(
            RedisConnectionFactory connectionFactory,
            VerlaRedisCacheInvalidationSubscriber subscriber,
            VerlaCacheKeyFactory keyFactory) {
        RedisMessageListenerContainer container = new RedisMessageListenerContainer();
        container.setConnectionFactory(connectionFactory);
        container.addMessageListener(subscriber, ChannelTopic.of(keyFactory.invalidationChannel()));
        return container;
    }
}
