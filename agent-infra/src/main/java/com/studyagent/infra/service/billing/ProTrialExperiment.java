package com.studyagent.infra.service.billing;

import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.service.domain.user.User;
import com.studyagent.service.domain.user.UserRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class ProTrialExperiment {
    private final AnalyticsService analytics;
    private final JdbcTemplate jdbc;
    private final UserRepository users;

    @Value("${experiments.pro-trial.flag-key:}")
    private String flagKey;
    @Value("${experiments.pro-trial.starts-at:}")
    private String startsAt;
    @Value("${experiments.pro-trial.full-rollout-at:}")
    private String fullRolloutAt;

    public record Assignment(String experimentKey, String variant, String rolloutPhase, Instant assignedAt) {
        public boolean hideTrial() {
            return "test".equals(variant);
        }
    }

    public Assignment assignmentFor(String userId) {
        if (!configured() || userId == null || userId.isBlank()) {
            return null;
        }
        return users.findByClerkUserId(userId).map(this::assign).orElse(null);
    }

    public Assignment assign(User user) {
        if (!configured() || user.getCreatedAt() == null) {
            return null;
        }
        Instant registeredAt = user.getCreatedAt().atZone(ZoneId.systemDefault()).toInstant();
        boolean hasStartsAt = startsAt != null && !startsAt.isBlank();
        Instant start = hasStartsAt ? Instant.parse(startsAt.trim()) : null;
        if (start != null && registeredAt.isBefore(start)) {
            return null;
        }
        String userId = user.getClerkUserId();
        Assignment existing = find(userId);
        if (existing != null) {
            return existing;
        }
        String phase = "initial";
        if (start != null) {
            Instant full = (fullRolloutAt == null || fullRolloutAt.isBlank()) ? null : Instant.parse(fullRolloutAt.trim());
            if (full != null && full.isBefore(start.plus(24, ChronoUnit.HOURS))) {
                throw new IllegalStateException("Full Pro Trial rollout must follow the first 24 hours");
            }
            phase = full != null && !registeredAt.isBefore(full) ? "full" : "initial";
        }
        Object evaluation;
        try {
            evaluation = analytics.evaluateFlag(flagKey, userId, Map.of(
                    "registered_at", registeredAt.toString(), "rollout_phase", phase));
        } catch (RuntimeException failure) {
            log.warn("Could not evaluate Pro Trial experiment {}", flagKey, failure);
            return null;
        }
        if (!"control".equals(evaluation) && !"test".equals(evaluation)) {
            return null;
        }
        String variant = (String) evaluation;
        int inserted = jdbc.update("""
                INSERT IGNORE INTO pro_trial_experiment_assignments
                    (experiment_key, clerk_user_id, variant, rollout_phase, assigned_at)
                VALUES (?, ?, ?, ?, UTC_TIMESTAMP(6))
                """, flagKey, userId, variant, phase);
        Assignment assigned = find(userId);
        if (inserted == 1 && assigned != null) {
            analytics.capture(userId, "pro_trial:experiment:assigned", Map.of(
                    "experiment_key", assigned.experimentKey(),
                    "variant", assigned.variant(),
                    "user_id", userId,
                    "assigned_at", assigned.assignedAt().toString(),
                    "rollout_phase", assigned.rolloutPhase()));
        }
        return assigned;
    }

    private boolean configured() {
        return flagKey != null && !flagKey.isBlank();
    }

    private Assignment find(String userId) {
        return jdbc.query("""
                SELECT variant, rollout_phase, DATE_FORMAT(assigned_at, '%Y-%m-%dT%H:%i:%s.%fZ')
                  FROM pro_trial_experiment_assignments
                 WHERE experiment_key = ? AND clerk_user_id = ?
                """, (rs, rowNumber) -> new Assignment(flagKey, rs.getString(1), rs.getString(2),
                Instant.parse(rs.getString(3))), flagKey, userId).stream().findFirst().orElse(null);
    }
}
