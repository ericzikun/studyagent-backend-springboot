package com.studyagent.service.application.verla;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class TestUploadRedis {
    final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    final Map<String, String> values = new HashMap<>();

    @SuppressWarnings("unchecked")
    TestUploadRedis() {
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.get(anyString())).thenAnswer(i -> values.get(i.getArgument(0, String.class)));
        doAnswer(i -> {
            values.put(i.getArgument(0), i.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), eq(Duration.ofHours(1)));
        when(redis.delete(anyString())).thenAnswer(i -> values.remove(i.getArgument(0, String.class)) != null);
    }

    VerlaUploadTickets tickets() {
        return new VerlaUploadTickets(redis, "test");
    }
}
