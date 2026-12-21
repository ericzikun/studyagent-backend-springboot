package com.studyagent.api.sse;

import com.studyagent.api.config.VerlaSseProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.UUID;

/** Both sorted sets share a slot. Expired members cannot be renewed or counted. */
@Component
public class VerlaSseLeases {
    private static final DefaultRedisScript<Long> LEASE = new DefaultRedisScript<>("""
            local clock = redis.call('TIME')
            local now = clock[1] * 1000 + math.floor(clock[2] / 1000)
            for i, key in ipairs(KEYS) do
                if ARGV[2] == 'close' then
                    redis.call('ZREM', key, ARGV[1])
                else
                    redis.call('ZREMRANGEBYSCORE', key, '-inf', now)
                    if ARGV[2] == 'renew' then
                        if not redis.call('ZSCORE', key, ARGV[1]) then return 0 end
                    else
                        local limit = tonumber(ARGV[i+2])
                        if limit > 0 and redis.call('ZCARD', key) >= limit then return 0 end
                    end
                end
            end
            if ARGV[2] ~= 'close' then
                for _, key in ipairs(KEYS) do
                    redis.call('ZADD', key, now + 60000, ARGV[1])
                    redis.call('PEXPIRE', key, 60000)
                end
            end
            return 1
            """, Long.class);

    private final StringRedisTemplate redis;
    private final VerlaSseProperties properties;
    private final String prefix;

    public VerlaSseLeases(StringRedisTemplate redis, VerlaSseProperties properties,
                          @Value("${verla.shared-namespace:${spring.profiles.active:default}}") String namespace) {
        this.redis = redis;
        this.properties = properties;
        this.prefix = "verla:" + namespace + ":{sse}:";
    }

    public String open(String user, Long conversation) {
        String id = UUID.randomUUID().toString();
        return apply(user, conversation, id, "open") ? id : null;
    }

    public boolean renew(String user, Long conversation, String id) {
        return apply(user, conversation, id, "renew");
    }

    public void close(String user, Long conversation, String id) {
        apply(user, conversation, id, "close");
    }

    private boolean apply(String user, Long conversation, String id, String action) {
        return Long.valueOf(1).equals(redis.execute(LEASE,
                List.of(prefix + "user:" + user, prefix + "conv:" + conversation),
                id, action, Integer.toString(properties.getMaxEmittersPerUser()),
                Integer.toString(Math.max(1, properties.getMaxEmittersPerConversation()))));
    }
}
