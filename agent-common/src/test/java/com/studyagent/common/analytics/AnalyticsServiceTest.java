package com.studyagent.common.analytics;

import com.posthog.server.PostHogCaptureOptions;
import com.posthog.server.PostHogConfig;
import com.posthog.server.PostHogFeatureFlagOptions;
import com.posthog.server.PostHogInterface;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnalyticsServiceTest {

    @Test
    void capture_adds_environment_and_app_version_defaults() {
        AnalyticsService analyticsService = new AnalyticsService();
        PostHogInterface postHog = mock(PostHogInterface.class);
        ReflectionTestUtils.setField(analyticsService, "enabled", true);
        ReflectionTestUtils.setField(analyticsService, "environment", "staging");
        ReflectionTestUtils.setField(analyticsService, "appVersion", "v2");
        ReflectionTestUtils.setField(analyticsService, "postHog", postHog);

        analyticsService.capture("user_1", "assignment:generation:started", Map.of(
                "conversation_id", 418L,
                "task_type", "assignment"));

        ArgumentCaptor<PostHogCaptureOptions> optionsCaptor = ArgumentCaptor.forClass(PostHogCaptureOptions.class);
        verify(postHog).capture(org.mockito.ArgumentMatchers.eq("user_1"),
                org.mockito.ArgumentMatchers.eq("assignment:generation:started"),
                optionsCaptor.capture());

        assertThat(optionsCaptor.getValue().getProperties())
                .containsEntry("conversation_id", 418L)
                .containsEntry("task_type", "assignment")
                .containsEntry("event_source", "backend")
                .containsEntry("event_version", "v2")
                .containsEntry("environment", "staging")
                .containsEntry("app_version", "v2");
    }

    @Test
    void evaluateFlag_passes_distinct_id_before_flag_key() {
        AnalyticsService analyticsService = new AnalyticsService();
        PostHogInterface postHog = mock(PostHogInterface.class);
        ReflectionTestUtils.setField(analyticsService, "enabled", true);
        ReflectionTestUtils.setField(analyticsService, "postHog", postHog);
        Map<String, Object> personProperties = Map.of(
                "registered_at", "2026-12-11T04:25:29Z", "rollout_phase", "initial");
        when(postHog.getFeatureFlag(eq("user_qa"), eq("qa-pro-trial"), any(PostHogFeatureFlagOptions.class)))
                .thenReturn("test");

        assertThat(analyticsService.evaluateFlag("qa-pro-trial", "user_qa", personProperties))
                .isEqualTo("test");

        var options = ArgumentCaptor.forClass(PostHogFeatureFlagOptions.class);
        verify(postHog).getFeatureFlag(eq("user_qa"), eq("qa-pro-trial"), options.capture());
        assertThat(options.getValue().getPersonProperties()).isEqualTo(personProperties);
    }

    @Test
    void capture_skips_blank_distinct_id() {
        AnalyticsService analyticsService = new AnalyticsService();
        PostHogInterface postHog = mock(PostHogInterface.class);
        ReflectionTestUtils.setField(analyticsService, "enabled", true);
        ReflectionTestUtils.setField(analyticsService, "postHog", postHog);

        analyticsService.capture(" ", "billing:payment:succeeded", Map.of());

        verifyNoInteractions(postHog);
    }

    @Test
    void destroy_flushes_before_closing_client() {
        AnalyticsService analyticsService = new AnalyticsService();
        PostHogInterface postHog = mock(PostHogInterface.class);
        ReflectionTestUtils.setField(analyticsService, "postHog", postHog);

        analyticsService.destroy();

        var ordered = inOrder(postHog);
        ordered.verify(postHog).flush();
        ordered.verify(postHog).close();
    }

    @Test
    void buildConfig_enables_local_evaluation_when_personal_api_key_present() {
        AnalyticsService analyticsService = new AnalyticsService();
        ReflectionTestUtils.setField(analyticsService, "apiKey", "phc_test_key");
        ReflectionTestUtils.setField(analyticsService, "personalApiKey", " phx_personal_key ");
        ReflectionTestUtils.setField(analyticsService, "host", "https://us.i.posthog.com");
        ReflectionTestUtils.setField(analyticsService, "flushAt", 20);
        ReflectionTestUtils.setField(analyticsService, "flushIntervalSeconds", 5);

        PostHogConfig config = analyticsService.buildConfig();

        assertThat(config.getLocalEvaluation()).isTrue();
        assertThat(config.getPreloadFeatureFlags()).isTrue();
        assertThat(config.getPersonalApiKey()).isEqualTo("phx_personal_key");
    }

    @Test
    void buildConfig_disables_local_evaluation_when_personal_api_key_blank() {
        AnalyticsService analyticsService = new AnalyticsService();
        ReflectionTestUtils.setField(analyticsService, "apiKey", "phc_test_key");
        ReflectionTestUtils.setField(analyticsService, "personalApiKey", "   ");
        ReflectionTestUtils.setField(analyticsService, "host", "https://us.i.posthog.com");
        ReflectionTestUtils.setField(analyticsService, "flushAt", 20);
        ReflectionTestUtils.setField(analyticsService, "flushIntervalSeconds", 5);

        PostHogConfig config = analyticsService.buildConfig();

        assertThat(config.getLocalEvaluation()).isFalse();
        assertThat(config.getPreloadFeatureFlags()).isFalse();
        assertThat(config.getPersonalApiKey()).isNull();
    }
}
