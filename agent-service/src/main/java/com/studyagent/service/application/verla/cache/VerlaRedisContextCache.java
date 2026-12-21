package com.studyagent.service.application.verla.cache;

import com.fasterxml.jackson.core.type.TypeReference;
import com.studyagent.service.config.VerlaContextCacheProperties;
import com.studyagent.service.domain.verla.state.SessionStatus;
import lombok.RequiredArgsConstructor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.Optional;
import java.util.List;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.util.concurrent.ThreadLocalRandom;

@RequiredArgsConstructor
public class VerlaRedisContextCache {

    // Newer commits win even when an earlier database read finishes later.
    private static final DefaultRedisScript<Long> ADVANCE = new DefaultRedisScript<>("""
            local old = redis.call('GET', KEYS[1])
            if old == ARGV[1] and redis.call('TTL', KEYS[1]) >= 0 then return 0 end
            if old and tonumber(old) > tonumber(ARGV[1]) then return 0 end
            if redis.call('EXISTS', KEYS[2]) == 1 then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'EX', 3600)
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> NEGATIVE = new DefaultRedisScript<>("""
            if redis.call('EXISTS', KEYS[1]) == 1 then return 0 end
            redis.call('SET', KEYS[2], '1', 'PX', ARGV[1])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> FILL = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            redis.call('DEL', KEYS[1], KEYS[3])
            redis.call('SET', KEYS[2], ARGV[2], 'PX', ARGV[3])
            return 1
            """, Long.class);
    private static final DefaultRedisScript<Long> BEGIN = new DefaultRedisScript<>("""
            if ARGV[2] == 'miss' and redis.call('EXISTS', KEYS[2], KEYS[3]) > 0 then return 0 end
            redis.call('SET', KEYS[1], ARGV[1], 'PX', ARGV[3])
            return 1
            """, Long.class);

    private static final DefaultRedisScript<Long> UNLOCK = new DefaultRedisScript<>("""
            if redis.call('GET', KEYS[1]) ~= ARGV[1] then return 0 end
            return redis.call('DEL', KEYS[1])
            """, Long.class);

    private final StringRedisTemplate redisTemplate;
    private final VerlaCacheJsonCodec codec;
    private final VerlaContextCacheProperties properties;

    public <T> Optional<VerlaCacheJsonCodec.CacheEnvelope<T>> get(String key,
                                                                  TypeReference<VerlaCacheJsonCodec.CacheEnvelope<T>> typeReference) {
        String json = ops().get(key);
        if (json == null) {
            return Optional.empty();
        }
        return Optional.of(codec.decode(json, typeReference));
    }

    public Optional<Long> getConversationLatestVersion(String key) {
        String value = ops().get(key);
        if (value == null || value.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(Long.parseLong(value));
    }

    public Optional<String> getRaw(String key) {
        return Optional.ofNullable(ops().get(key));
    }

    public Optional<VerlaCacheJsonCodec.CacheEnvelope<ConversationSummaryCacheValue>> getConversationSummary(String key) {
        return get(key, new TypeReference<>() {
        });
    }

    public Optional<VerlaCacheJsonCodec.CacheEnvelope<ConversationMessagesPageCacheValue>> getConversationMessagesPage(String key) {
        return get(key, new TypeReference<>() {
        });
    }

    public Optional<VerlaCacheJsonCodec.CacheEnvelope<SessionMetaCacheValue>> getSessionMeta(String key) {
        return get(key, new TypeReference<>() {
        });
    }

    public Optional<VerlaCacheJsonCodec.CacheEnvelope<TurnMetaCacheValue>> getTurnMeta(String key) {
        return get(key, new TypeReference<>() {
        });
    }

    public void put(String key, Duration ttl, Long version, Object data) {
        ops().set(key, codec.encode(version, data), applyJitter(ttl));
    }

    public void putConversationLatestVersion(Long conversationId, Long version) {
        VerlaCacheKeyFactory keys = new VerlaCacheKeyFactory(properties);
        String key = keys.convLatestVersionKey(conversationId);
        if (version == null) {
            delete(key);
            return;
        }
        String negative = keys.convNegativeKey(conversationId);
        redisTemplate.execute(ADVANCE, List.of(key, negative), version.toString());
    }

    public void putConversationSummary(String key,
                                       Long version,
                                       ConversationSummaryCacheValue value,
                                       Duration ttl) {
        put(key, ttl, version, value);
    }

    public void putConversationMessagesPage(String key,
                                            Long version,
                                            ConversationMessagesPageCacheValue value,
                                            Duration ttl) {
        put(key, ttl, version, value);
    }

    public void putSessionMeta(String key,
                               Long version,
                               SessionMetaCacheValue value) {
        put(key, resolveSessionMetaTtl(value), version, value);
    }

    public void putTurnMeta(String key,
                            Long version,
                            TurnMetaCacheValue value) {
        put(key, properties.getTurnMetaTtl(), version, value);
    }

    public void putConversationMissing(String latest, String negative) {
        redisTemplate.execute(NEGATIVE, List.of(latest, negative), Long.toString(applyJitter(properties.getNegativeTtl()).toMillis()));
    }

    /** A commit supersedes any outstanding load. Tokens expire if a reader exits. */
    public boolean beginMeta(String key, String negative, String token, boolean refresh) {
        return Long.valueOf(1).equals(redisTemplate.execute(BEGIN, List.of(key + ":fill", key, negative),
                token, refresh ? "refresh" : "miss", Long.toString(properties.getRedisLockTimeout().toMillis())));
    }

    public boolean finishMeta(String key, String negative, String token, Long id, Object value) {
        Duration ttl = value == null ? properties.getNegativeTtl()
                : value instanceof SessionMetaCacheValue session ? resolveSessionMetaTtl(session) : properties.getTurnMetaTtl();
        String encoded = value == null ? "1" : codec.encode(id, value);
        return Long.valueOf(1).equals(redisTemplate.execute(FILL,
                List.of(key + ":fill", value == null ? negative : key, value == null ? key : negative),
                token, encoded, Long.toString(applyJitter(ttl).toMillis())));
    }

    public void publish(String channel, String payload) {
        redisTemplate.convertAndSend(channel, payload);
    }

    public void delete(String key) {
        redisTemplate.delete(key);
    }

    public void unlock(String key, String token) {
        redisTemplate.execute(UNLOCK, List.of(key), token);
    }

    public boolean tryLock(String key, String token) {
        return tryLock(key, token, properties.getRedisLockTimeout());
    }

    public boolean tryLock(String key, String token, Duration ttl) {
        return Boolean.TRUE.equals(ops().setIfAbsent(key, token, ttl));
    }

    Duration applyJitter(Duration ttl) {
        double ratio = properties.getJitterRatio();
        if (ttl == null || ttl.isZero() || ttl.isNegative() || ratio <= 0D) {
            return ttl;
        }
        long millis = ttl.toMillis();
        long delta = Math.max(1L, Math.round(millis * ratio));
        long jitter = ThreadLocalRandom.current().nextLong(-delta, delta + 1);
        return Duration.ofMillis(Math.max(1L, millis + jitter));
    }

    private ValueOperations<String, String> ops() {
        return redisTemplate.opsForValue();
    }

    private Duration resolveSessionMetaTtl(SessionMetaCacheValue value) {
        if (value == null || value.session() == null || value.session().getStatus() == null) {
            return properties.getSessMetaTtl();
        }
        try {
            SessionStatus status = SessionStatus.valueOf(value.session().getStatus());
            return status.isTerminal() ? properties.getSessionTerminalTtl() : properties.getSessionRunningTtl();
        } catch (IllegalArgumentException ex) {
            return properties.getSessMetaTtl();
        }
    }
}
