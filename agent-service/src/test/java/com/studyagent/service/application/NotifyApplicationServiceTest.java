package com.studyagent.service.application;

import com.studyagent.service.application.dto.NotifyDispatchResult;
import com.studyagent.service.application.request.NotifyDispatchRequest;
import com.studyagent.service.config.NotifyConfig;
import com.studyagent.service.domain.notify.NotifyMessage;
import com.studyagent.service.domain.notify.NotifySendResult;
import com.studyagent.service.domain.notify.NotifySender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class NotifyApplicationServiceTest {

    private NotifyApplicationService service;

    private VerlaSharedState sharedState() {
        var shared = org.mockito.Mockito.mock(VerlaSharedState.class);
        var keys = new java.util.HashSet<String>();
        var counts = new java.util.HashMap<String, Integer>();
        org.mockito.Mockito.when(shared.claim(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any()))
                .thenAnswer(i -> keys.add(i.getArgument(0)) ? "owner" : null);
        org.mockito.Mockito.when(shared.countThisMinute(org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(i -> counts.merge(i.getArgument(0), 1, Integer::sum));
        return shared;
    }

    @BeforeEach
    void setUp() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");
        config.getIdempotency().setEnabled(true);
        config.getIdempotency().setTtlSeconds(600);
        config.getRateLimit().setEnabled(true);
        config.getRateLimit().setPerServicePerMinute(10);

        NotifySender sender = new NotifySender() {
            @Override
            public NotifySendResult send(NotifyMessage message) {
                return NotifySendResult.builder()
                        .success(true)
                        .deliveryId("dt_test_001")
                        .build();
            }
        };

        service = new NotifyApplicationService(config, sender, sharedState());
    }

    @Test
    void shouldRejectWhenNotifyTokenInvalid() {
        NotifyDispatchResult result = service.dispatch(baseRequest(), "wrong-token");

        assertThat(result.getCode()).isEqualTo(4001);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError()).isNotNull();
        assertThat(result.getData().getError().getType()).isEqualTo("AUTH_ERROR");
    }

    @Test
    void shouldRejectWhenEnumInvalid() {
        NotifyDispatchRequest request = baseRequest().toBuilder()
                .level("panic")
                .build();

        NotifyDispatchResult result = service.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(4004);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError().getType()).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void shouldDeduplicateWhenEventIdRepeated() {
        NotifyDispatchRequest request = baseRequest().toBuilder()
                .eventId("evt_20260402_10001")
                .build();

        NotifyDispatchResult first = service.dispatch(request, "notify-token");
        NotifyDispatchResult second = service.dispatch(request, "notify-token");

        assertThat(first.getCode()).isEqualTo(0);
        assertThat(second.getCode()).isEqualTo(4003);
        assertThat(second.getData().getStatus()).isEqualTo("deduplicated");
    }

    @Test
    void shouldNotDeduplicateWhenEventIdMissing() {
        NotifyDispatchResult first = service.dispatch(baseRequest(), "notify-token");
        NotifyDispatchResult second = service.dispatch(baseRequest(), "notify-token");

        assertThat(first.getCode()).isEqualTo(0);
        assertThat(second.getCode()).isEqualTo(0);
    }

    @Test
    void shouldTriggerRateLimitBySourceService() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");
        config.getIdempotency().setEnabled(false);
        config.getRateLimit().setEnabled(true);
        config.getRateLimit().setPerServicePerMinute(1);

        NotifySender sender = message -> NotifySendResult.builder().success(true).deliveryId("dt_test_rl").build();
        NotifyApplicationService rateLimitService = new NotifyApplicationService(config, sender, sharedState());

        NotifyDispatchResult first = rateLimitService.dispatch(baseRequest().toBuilder().eventId("evt_rl_1").build(), "notify-token");
        NotifyDispatchResult second = rateLimitService.dispatch(baseRequest().toBuilder().eventId("evt_rl_2").build(), "notify-token");

        assertThat(first.getCode()).isEqualTo(0);
        assertThat(second.getCode()).isEqualTo(4002);
        assertThat(second.getData().getStatus()).isEqualTo("rejected");
        assertThat(second.getData().getError().getType()).isEqualTo("RATE_LIMIT");
    }

    @Test
    void shouldRejectWhenTokenMissing() {
        NotifyDispatchResult result = service.dispatch(baseRequest(), null);

        assertThat(result.getCode()).isEqualTo(4001);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError().getType()).isEqualTo("AUTH_ERROR");
    }

    @Test
    void shouldRejectWhenRequiredFieldMissing() {
        NotifyDispatchRequest request = baseRequest().toBuilder()
                .title(" ")
                .build();

        NotifyDispatchResult result = service.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(4000);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError().getType()).isEqualTo("VALIDATION_ERROR");
    }

    @Test
    void shouldRejectWhenTargetMissing() {
        NotifyDispatchRequest request = baseRequest().toBuilder()
                .target(" ")
                .build();

        NotifyDispatchResult result = service.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(4000);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError().getType()).isEqualTo("VALIDATION_ERROR");
        assertThat(result.getData().getError().getDetail()).contains("target is required");
    }

    @Test
    void shouldRejectWhenTargetRouteNotConfigured() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");

        NotifySender sender = new NotifySender() {
            @Override
            public boolean supportsTarget(String target) {
                return false;
            }

            @Override
            public NotifySendResult send(NotifyMessage message) {
                return NotifySendResult.builder().success(true).deliveryId("dt_unused").build();
            }
        };

        NotifyApplicationService routeService = new NotifyApplicationService(config, sender, sharedState());
        NotifyDispatchResult result = routeService.dispatch(baseRequest().toBuilder().target("payment").build(), "notify-token");

        assertThat(result.getCode()).isEqualTo(4004);
        assertThat(result.getData().getStatus()).isEqualTo("rejected");
        assertThat(result.getData().getError().getType()).isEqualTo("VALIDATION_ERROR");
        assertThat(result.getData().getError().getDetail()).contains("target is invalid");
    }

    @Test
    void shouldAllowComplexMetadataAndKeepCustomKeys() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");

        AtomicReference<NotifyMessage> captured = new AtomicReference<>();
        NotifySender sender = message -> {
            captured.set(message);
            return NotifySendResult.builder().success(true).deliveryId("dt_test_metadata").build();
        };
        NotifyApplicationService metadataService = new NotifyApplicationService(config, sender, sharedState());

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("taskId", "task_9527");
        metadata.put("customPayload", Map.of("k", "v", "count", 2));
        metadata.put("customArray", List.of(Map.of("name", "alpha"), "plain", 7));

        NotifyDispatchRequest request = baseRequest().toBuilder()
                .eventId("evt_metadata_complex")
                .metadata(metadata)
                .build();

        NotifyDispatchResult result = metadataService.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(0);
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getMetadata())
                .containsEntry("taskId", "task_9527")
                .containsKey("customPayload")
                .containsKey("customArray");
        assertThat(captured.get().getMetadata().get("customPayload")).isInstanceOf(Map.class);
        assertThat(captured.get().getMetadata().get("customArray")).isInstanceOf(List.class);
    }

    @Test
    void shouldMaskSensitiveMetadataKeysWithoutWhitelistFiltering() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");

        AtomicReference<NotifyMessage> captured = new AtomicReference<>();
        NotifySender sender = message -> {
            captured.set(message);
            return NotifySendResult.builder().success(true).deliveryId("dt_test_mask").build();
        };
        NotifyApplicationService metadataService = new NotifyApplicationService(config, sender, sharedState());

        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("apiToken", "secret-token-value");
        metadata.put("customInfo", "keep-me");
        metadata.put("profile", Map.of("email", "u@example.com", "region", "cn"));
        metadata.put("items", List.of(Map.of("phone", "13800000000", "ok", true)));

        NotifyDispatchRequest request = baseRequest().toBuilder()
                .eventId("evt_metadata_mask")
                .metadata(metadata)
                .build();

        NotifyDispatchResult result = metadataService.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(0);
        assertThat(captured.get()).isNotNull();

        Map<String, Object> sanitized = captured.get().getMetadata();
        assertThat(sanitized.get("apiToken")).isEqualTo("***");
        assertThat(sanitized.get("customInfo")).isEqualTo("keep-me");
        assertThat(sanitized).containsKey("profile").containsKey("items");

        assertThat(sanitized.get("profile")).isInstanceOf(Map.class);
        Map<?, ?> profile = (Map<?, ?>) sanitized.get("profile");
        assertThat(profile.get("email")).isEqualTo("***");
        assertThat(profile.get("region")).isEqualTo("cn");

        assertThat(sanitized.get("items")).isInstanceOf(List.class);
        List<?> items = (List<?>) sanitized.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0)).isInstanceOf(Map.class);
        Map<?, ?> item0 = (Map<?, ?>) items.get(0);
        assertThat(item0.get("phone")).isEqualTo("***");
        assertThat(item0.get("ok")).isEqualTo(true);
    }

    @Test
    void shouldTruncateContentBeforeSend() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");

        AtomicReference<NotifyMessage> captured = new AtomicReference<>();
        NotifySender sender = message -> {
            captured.set(message);
            return NotifySendResult.builder().success(true).deliveryId("dt_test_truncate").build();
        };
        NotifyApplicationService truncateService = new NotifyApplicationService(config, sender, sharedState());

        String longContent = "x".repeat(1200);
        NotifyDispatchRequest request = baseRequest().toBuilder()
                .eventId("evt_truncate")
                .content(longContent)
                .build();

        NotifyDispatchResult result = truncateService.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(0);
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getContent()).hasSize(1014);
        assertThat(captured.get().getContent()).endsWith("...(truncated)");
    }

    @Test
    void shouldFormatGeneratedTimestampAsReadableSeconds() {
        NotifyConfig config = new NotifyConfig();
        config.setEnabled(true);
        config.setApiToken("notify-token");

        AtomicReference<NotifyMessage> captured = new AtomicReference<>();
        NotifySender sender = message -> {
            captured.set(message);
            return NotifySendResult.builder().success(true).deliveryId("dt_test_ts").build();
        };
        NotifyApplicationService timestampService = new NotifyApplicationService(config, sender, sharedState());

        NotifyDispatchRequest request = baseRequest().toBuilder()
                .timestamp(null)
                .build();

        NotifyDispatchResult result = timestampService.dispatch(request, "notify-token");

        assertThat(result.getCode()).isEqualTo(0);
        assertThat(captured.get()).isNotNull();
        assertThat(captured.get().getTimestamp()).matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}");
        assertThat(captured.get().getTimestamp()).doesNotContain("T");
    }

    private NotifyDispatchRequest baseRequest() {
        return NotifyDispatchRequest.builder()
                .sourceService("springboot_backend")
                .scene("task.failed")
                .target("default")
                .title("任务失败")
                .content("任务 task_9527 执行失败")
                .level("error")
                .contentType("markdown")
                .env("test")
                .timestamp("2026-04-02T10:00:00+08:00")
                .metadata(Map.of("taskId", "task_9527", "errorCode", "E_TIMEOUT"))
                .build();
    }
}
