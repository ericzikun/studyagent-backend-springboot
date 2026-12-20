package com.studyagent.api.sse;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadPoolExecutor;

@Configuration(proxyBeanMethods = true)
@lombok.extern.slf4j.Slf4j
public class VerlaSseSubscription {
    @Bean
    RedisMessageListenerContainer verlaSseListener(RedisConnectionFactory factory, VerlaSseRedis redis,
                                                    VerlaSseGateway gateway) {
        var container = new RedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.setTaskExecutor(sseWorkers());
        container.addMessageListener((message, pattern) -> {
            String[] parts = new String(message.getBody(), StandardCharsets.UTF_8).split(":", 2);
            long cid = Long.parseLong(parts[0]);
            long seq = Long.parseLong(parts[1]);
            log.debug("[Verla/sse/diag] redis notification received cid={} through={}", cid, seq);
            gateway.onProgress(cid, seq);
        }, ChannelTopic.of(redis.channel()));
        return container;
    }

    @Bean(destroyMethod = "shutdown")
    java.util.concurrent.ExecutorService sseWorkers() {
        // A saturated listener may drop hints. Heartbeats recover from the durable cursor.
        return new ThreadPoolExecutor(4, 4, 0L, java.util.concurrent.TimeUnit.MILLISECONDS,
                new java.util.concurrent.ArrayBlockingQueue<>(1024), new ThreadPoolExecutor.DiscardOldestPolicy());
    }
}
