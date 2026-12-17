package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import com.studyagent.service.application.VerlaSharedState;

@Component
@RequiredArgsConstructor
public class OpsAlertRateLimiter {

    private final OpsAlertProperties properties;
    private final VerlaSharedState shared;

    public boolean tryAcquire() {
        int limit = properties.getMaxPerMinute();
        return limit <= 0 || shared.countThisMinute("ops") <= limit;
    }
}
