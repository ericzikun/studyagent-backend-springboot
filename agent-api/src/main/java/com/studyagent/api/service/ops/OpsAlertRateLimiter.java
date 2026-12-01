package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 进程内每分钟限流，避免故障风暴把飞书打爆或挤占支付/日报机器人。
 * 多实例下每实例独立计数；需要全局严格限流时再换 Redis/台账。
 */
@Component
@RequiredArgsConstructor
public class OpsAlertRateLimiter {

    private final OpsAlertProperties properties;

    private final AtomicLong windowStartMinute = new AtomicLong(-1);
    private final AtomicInteger windowCount = new AtomicInteger(0);

    public synchronized boolean tryAcquire() {
        int limit = properties.getMaxPerMinute();
        if (limit <= 0) {
            return true;
        }
        long minute = System.currentTimeMillis() / 60_000L;
        if (windowStartMinute.get() != minute) {
            windowStartMinute.set(minute);
            windowCount.set(0);
        }
        return windowCount.incrementAndGet() <= limit;
    }
}
