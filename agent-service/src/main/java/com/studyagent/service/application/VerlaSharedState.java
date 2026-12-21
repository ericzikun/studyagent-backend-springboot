package com.studyagent.service.application;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** Cross-instance limits must fail closed when Redis is unavailable. */
@Component
public class VerlaSharedState {
    private static final DefaultRedisScript<Long> COUNT = new DefaultRedisScript<>("""
            local now = tonumber(redis.call('TIME')[1])
            local minute = math.floor(now / 60)
            if tonumber(redis.call('HGET', KEYS[1], 'minute')) ~= minute then
                redis.call('HSET', KEYS[1], 'minute', minute, 'count', 0)
                redis.call('EXPIREAT', KEYS[1], (minute + 1) * 60)
            end
            return redis.call('HINCRBY', KEYS[1], 'count', 1)
            """, Long.class);
    private static final DefaultRedisScript<Long> COMPLETE = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            if ARGV[2] == '' then return redis.call('DEL', KEYS[1]) end
            if ARGV[3] then
                redis.call('SET', KEYS[1], ARGV[2], 'EX', ARGV[3])
            else
                redis.call('SET', KEYS[1], ARGV[2], 'KEEPTTL')
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final String prefix;

    public VerlaSharedState(StringRedisTemplate redis,
            @Value("${verla.shared-namespace:${spring.profiles.active:default}}") String namespace) {
        this.redis = redis;
        this.prefix = "verla:" + namespace + ":";
    }

    public int countThisMinute(String scope) {
        return Math.toIntExact(Objects.requireNonNull(redis.execute(COUNT, List.of(prefix + "minute:" + scope))));
    }

    public String read(String key) {
        return redis.opsForValue().get(prefix + key);
    }

    public String claim(String key, Duration ttl) {
        String owner = "pending:" + UUID.randomUUID();
        return Objects.requireNonNull(redis.opsForValue().setIfAbsent(prefix + key, owner, ttl)) ? owner : null;
    }

    public boolean finish(String key, String owner, String result) {
        return Long.valueOf(1).equals(redis.execute(COMPLETE, List.of(prefix + key), owner, result));
    }

    void commitDraft(String key, String owner, long id, int ttlSeconds) {
        redis.execute(COMPLETE, List.of(prefix + key), owner, Long.toString(id), Integer.toString(ttlSeconds));
    }

    public void release(String key, String owner) {
        finish(key, owner, "");
    }
}
