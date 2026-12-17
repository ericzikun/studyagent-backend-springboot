package com.studyagent.service.application.verla;

import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;

@Slf4j
@Component
public class VerlaUploadTickets {
    private final StringRedisTemplate redis;
    private final String prefix;

    public VerlaUploadTickets(StringRedisTemplate redis,
            @Value("${verla.attachment.ticket-namespace:${spring.profiles.active:default}}") String namespace) {
        this.redis = redis;
        this.prefix = "verla:" + namespace + ":upload:";
    }

    void issue(String resource, String userId, String token, long ttlSeconds) {
        redis.opsForValue().set(prefix + resource, digest(token) + ":" + userId, Duration.ofSeconds(ttlSeconds));
    }

    String requireOwner(String resource, String token) {
        String ticket = redis.opsForValue().get(prefix + resource);
        if (ticket == null || ticket.length() <= 65 || ticket.charAt(64) != ':') {
            throw new BusinessException(ApiCode.PARAM_ERROR, "upload token expired or missing");
        }
        if (token == null || !MessageDigest.isEqual(ticket.substring(0, 64).getBytes(StandardCharsets.US_ASCII),
                digest(token).getBytes(StandardCharsets.US_ASCII))) {
            throw new BusinessException(ApiCode.NO_PERMISSION, "bad upload token");
        }
        return ticket.substring(65);
    }

    // Each sign creates a new resource id. Never revoke a ticket before the database commit.
    void deleteAfterCommit(String resource) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            delete(resource);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                delete(resource);
            }
        });
    }

    private void delete(String resource) {
        try {
            redis.delete(prefix + resource);
        } catch (RuntimeException e) {
            log.warn("Upload ticket cleanup failed for {}, relying on TTL: {}", resource, e.getClass().getSimpleName());
        }
    }

    private static String digest(String token) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
