package com.studyagent.infra.service.billing;

import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.service.domain.user.User;
import com.studyagent.service.domain.user.UserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ProTrialExperimentTest {
    private final AnalyticsService analytics = mock(AnalyticsService.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final UserRepository users = mock(UserRepository.class);
    private final ProTrialExperiment experiment = new ProTrialExperiment(analytics, jdbc, users);

    private User user(String instant) {
        return User.builder().clerkUserId("user_test")
                .createdAt(LocalDateTime.ofInstant(Instant.parse(instant), ZoneId.systemDefault())).build();
    }

    private void configure() {
        ReflectionTestUtils.setField(experiment, "flagKey", "pro-trial");
        ReflectionTestUtils.setField(experiment, "startsAt", "2026-12-01T00:00:00Z");
        ReflectionTestUtils.setField(experiment, "fullRolloutAt", "2026-12-02T00:00:00Z");
    }

    @Test
    void doesNotEvaluateBeforeExperiment() {
        configure();
        assertThat(experiment.assign(user("2026-11-30T23:59:59Z"))).isNull();
        verifyNoInteractions(analytics, jdbc);
    }

    @Test
    void usesRegistrationPhaseEvenWhenEvaluatedLater() {
        configure();
        when(analytics.evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-01T12:00:00Z", "rollout_phase", "initial"))).thenReturn(false);
        assertThat(experiment.assign(user("2026-12-01T12:00:00Z"))).isNull();
        verify(analytics).evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-01T12:00:00Z", "rollout_phase", "initial"));
        verifyNoMoreInteractions(analytics);
    }

    @Test
    @SuppressWarnings("unchecked")
    void recordsFirstAssignmentOnceAndReusesItOnLaterLogins() {
        configure();
        var saved = new ProTrialExperiment.Assignment("pro-trial", "test", "full", Instant.parse("2026-12-02T00:00:00Z"));
        when(jdbc.query(anyString(), any(RowMapper.class), eq("pro-trial"), eq("user_test")))
                .thenReturn(List.of(), List.of(saved), List.of(saved));
        when(jdbc.update(anyString(), eq("pro-trial"), eq("user_test"), eq("test"), eq("full"))).thenReturn(1);
        when(analytics.evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-02T00:00:00Z", "rollout_phase", "full"))).thenReturn("test");
        User user = user("2026-12-02T00:00:00Z");
        assertThat(experiment.assign(user).hideTrial()).isTrue();
        assertThat(experiment.assign(user)).isEqualTo(saved);
        verify(analytics).capture(eq("user_test"), eq("pro_trial:experiment:assigned"), argThat(props ->
                "test".equals(props.get("variant")) && "full".equals(props.get("rollout_phase")) &&
                        "2026-12-02T00:00:00Z".equals(props.get("assigned_at"))));
    }

    @Test
    void evaluatesFlagWhenStartsAtIsBlankAndDefaultsToInitialPhase() {
        ReflectionTestUtils.setField(experiment, "flagKey", "pro-trial");
        when(analytics.evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-10T12:00:00Z", "rollout_phase", "initial"))).thenReturn(false);

        assertThat(experiment.assign(user("2026-12-10T12:00:00Z"))).isNull();

        verify(analytics).evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-10T12:00:00Z", "rollout_phase", "initial"));
        verifyNoMoreInteractions(analytics);
        verify(jdbc, never()).update(anyString(), any(), any(), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void assignsAndReusesPersistedVariantWhenStartsAtIsBlank() {
        ReflectionTestUtils.setField(experiment, "flagKey", "pro-trial");
        var saved = new ProTrialExperiment.Assignment("pro-trial", "control", "initial", Instant.parse("2026-12-13T07:00:00Z"));
        when(jdbc.query(anyString(), any(RowMapper.class), eq("pro-trial"), eq("user_test")))
                .thenReturn(List.of(), List.of(saved), List.of(saved));
        when(jdbc.update(anyString(), eq("pro-trial"), eq("user_test"), eq("control"), eq("initial"))).thenReturn(1);
        when(analytics.evaluateFlag("pro-trial", "user_test", Map.of(
                "registered_at", "2026-12-13T07:00:00Z", "rollout_phase", "initial"))).thenReturn("control");

        User user = user("2026-12-13T07:00:00Z");
        ProTrialExperiment.Assignment first = experiment.assign(user);
        ProTrialExperiment.Assignment second = experiment.assign(user);

        assertThat(first).isEqualTo(saved);
        assertThat(first.hideTrial()).isFalse();
        assertThat(second).isEqualTo(saved);
        verify(analytics, times(1)).evaluateFlag(eq("pro-trial"), eq("user_test"), anyMap());
        verify(analytics).capture(eq("user_test"), eq("pro_trial:experiment:assigned"), argThat(props ->
                "control".equals(props.get("variant")) && "initial".equals(props.get("rollout_phase")) &&
                        "2026-12-13T07:00:00Z".equals(props.get("assigned_at"))));
    }
}
