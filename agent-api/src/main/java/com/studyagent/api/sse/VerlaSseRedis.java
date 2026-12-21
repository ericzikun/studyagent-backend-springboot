package com.studyagent.api.sse;

import com.studyagent.service.application.verla.sse.VerlaSseEventPayload;
import com.studyagent.service.application.verla.sse.VerlaSsePublisher;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;

@Slf4j
@Component
public class VerlaSseRedis implements VerlaSsePublisher {
    // Compare decimal strings without losing precision for BIGINT values.
    private static final DefaultRedisScript<Long> ADVANCE = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[1])
            local seq = ARGV[1]
            if old and (#old > #seq or (#old == #seq and old >= seq)) then return 0 end
            redis.call('SET', KEYS[1], seq, 'EX', 3600)
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final MeterRegistry metrics;
    private final String prefix;

    public VerlaSseRedis(StringRedisTemplate redis, MeterRegistry metrics,
                         @Value("${verla.shared-namespace:${spring.profiles.active:default}}") String namespace) {
        this.redis = redis;
        this.metrics = metrics;
        this.prefix = "verla:" + namespace + ":sse:";
    }

    String channel() {
        return prefix + "notify";
    }

    String key(Long cid) {
        return prefix + "{" + cid + "}:latestDeliverySeq";
    }

    @Override
    public void publish(Long cid, VerlaSseEventPayload payload) {
        advance(cid, payload.getId(), true);
    }

    void advance(Long cid, long seq, boolean notify) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                redis.execute(ADVANCE, List.of(key(cid)), Long.toString(seq));
                // Retry the notification even if a previous attempt already advanced the key.
                if (notify) redis.convertAndSend(channel(), cid + ":" + seq);
                return;
            } catch (RuntimeException e) {
                if (attempt == 3) {
                    metrics.counter("verla.sse.redis.write.errors").increment();
                    log.warn("[Verla/sse] redis progress failed cid={} seq={}", cid, seq, e);
                }
            }
        }
    }

    List<String> latest(List<Long> conversations) {
        return redis.opsForValue().multiGet(conversations.stream().map(this::key).toList());
    }
}
