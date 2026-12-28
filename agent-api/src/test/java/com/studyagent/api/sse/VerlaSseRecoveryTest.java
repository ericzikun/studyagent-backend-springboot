package com.studyagent.api.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.config.VerlaSseProperties;
import com.studyagent.service.application.verla.sse.VerlaSseEventPayload;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class VerlaSseRecoveryTest {
    private final VerlaEventInboxRepository inbox = mock(VerlaEventInboxRepository.class);
    private final VerlaSseRedis redis = mock(VerlaSseRedis.class);
    private final VerlaSseLeases leases = mock(VerlaSseLeases.class);
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();
    private final VerlaSseProperties config = new VerlaSseProperties();
    private final VerlaSseGateway gateway = new VerlaSseGateway(inbox, new ObjectMapper(), metrics,
            config, leases, redis);

    private void openTabs() {
        when(leases.open("user", 42L)).thenReturn("a", "b");
        when(leases.renew(any(), any(), any())).thenReturn(true);
        when(inbox.latestDelivery(42L)).thenReturn(52L);
        gateway.register(42L, 52L, "user");
        gateway.register(42L, 52L, "user");
        clearInvocations(inbox, redis);
    }

    @Test
    void matchingCursorsAndRedisFailureNeverScanMysql() {
        openTabs();
        when(redis.latest(List.of(42L))).thenReturn(List.of("52")).thenThrow(new IllegalStateException("offline"));
        gateway.heartbeat();
        gateway.heartbeat();
        gateway.onProgress(43L, 99L);
        verifyNoInteractions(inbox);
        assertThat(metrics.get("verla.sse.heartbeat.errors").counter().count()).isEqualTo(1);
    }

    @Test
    void missingKeyAndMissedBroadcastRecoverOncePerConversation() {
        openTabs();
        when(redis.latest(List.of(42L))).thenReturn(Collections.singletonList(null)).thenReturn(List.of("54"));
        when(inbox.latestDelivery(42L)).thenReturn(54L);
        when(inbox.findReplayByConversation(42L, 52L, 200)).thenReturn(List.of(row(53L), row(54L)));
        gateway.heartbeat();
        gateway.heartbeat();
        gateway.onProgress(42L, 54L);
        gateway.onProgress(42L, 53L);
        verify(inbox).latestDelivery(42L);
        verify(redis).advance(42L, 54L, false);
        verify(inbox).findReplayByConversation(42L, 52L, 200);
        verifyNoMoreInteractions(inbox);
    }

    @Test
    void keepsNewConversationEmitterOpenUntilFirstEvent() {
        when(leases.open("user", 42L)).thenReturn("lease");
        when(inbox.latestDelivery(42L)).thenReturn(null);
        when(inbox.findReplayByConversation(42L, 0L, 200)).thenReturn(List.of(
                VerlaEventInbox.builder()
                        .id(100L)
                        .deliverySeq(1L)
                        .conversationId(42L)
                        .eventType("AGENT_STARTED")
                        .status(VerlaEventInbox.STATUS_PROCESSED)
                        .build()));

        SseEmitter emitter = gateway.register(42L, null, "user");
        gateway.onProgress(42L, 1L);

        @SuppressWarnings("unchecked")
        var earlySendAttempts = (java.util.Set<ResponseBodyEmitter.DataWithMediaType>)
                ReflectionTestUtils.getField(emitter, "earlySendAttempts");
        assertThat(earlySendAttempts).isNotNull();
        assertThat(earlySendAttempts.stream()
                .map(ResponseBodyEmitter.DataWithMediaType::getData)
                .filter(VerlaSseEventVO.class::isInstance)
                .map(VerlaSseEventVO.class::cast)
                .map(VerlaSseEventVO::id)
                .toList()).containsExactly(1L);
        assertThat(ReflectionTestUtils.getField(gateway, "emitters"))
                .asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                .containsKey(42L);
    }

    private VerlaEventInbox row(long seq) {
        return VerlaEventInbox.builder().id(200L - seq).conversationId(42L).deliverySeq(seq)
                .eventType("NOTE_EXTRAS_COMMIT").payloadJson("{}").build();
    }

    @Test
    @EnabledIfSystemProperty(named = "verla.redis.live.enabled", matches = "true")
    void redisDoesNotExtendTtlForDuplicatesOrMoveBackwards() {
        var factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("verla.redis.live.port", 6379));
        factory.afterPropertiesSet();
        try {
            var template = new StringRedisTemplate(factory);
            var progress = new VerlaSseRedis(template, metrics, UUID.randomUUID().toString());
            var key = progress.key(42L);
            progress.advance(42L, 0, false);
            assertThat(template.getExpire(key)).isBetween(3500L, 3600L);
            progress.publish(42L, VerlaSseEventPayload.builder().id(99L).build());
            template.expire(key, Duration.ofSeconds(60));
            progress.advance(42L, 99, false);
            progress.advance(42L, 98, false);
            assertThat(progress.latest(List.of(42L))).containsExactly("99");
            assertThat(template.getExpire(key)).isBetween(1L, 60L);
            progress.advance(42L, 100, false);
            assertThat(template.getExpire(key)).isBetween(3500L, 3600L);
            template.delete(key);
        } finally {
            factory.destroy();
        }
    }

    @EnableScheduling
    static class Scheduling {}

    @Test
    void bothTabsRenewWhileSharedSchedulerIsBlocked() throws Exception {
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        var shared = new ThreadPoolTaskScheduler();
        config.setHeartbeatIntervalMs(25);
        try (var ctx = new AnnotationConfigApplicationContext()) {
            ctx.register(Scheduling.class);
            ctx.registerBean("taskScheduler", ThreadPoolTaskScheduler.class, () -> shared);
            ctx.registerBean(VerlaSseGateway.class, () -> gateway);
            ctx.refresh();
            shared.execute(() -> {
                started.countDown();
                try { release.await(); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            });
            try {
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                when(redis.latest(List.of(42L))).thenReturn(List.of("52"));
                openTabs();
                verify(leases, timeout(2000).atLeast(2)).renew("user", 42L, "a");
                verify(leases, timeout(2000).atLeast(2)).renew("user", 42L, "b");
            } finally {
                release.countDown();
            }
        }
        clearInvocations(leases);
        verify(leases, after(100).never()).renew(any(), any(), any());
    }

    @Test
    void blockedFirstTabDoesNotDelayRenewalOfSecondTab() {
        openTabs();
        var tabs = (java.util.Map<?, ?>) ReflectionTestUtils.getField(gateway, "emitters");
        var first = ((List<?>) tabs.get(42L)).get(0);
        var lock = ReflectionTestUtils.getField(first, "deliveryLock");
        config.setHeartbeatIntervalMs(25);
        try {
            synchronized (lock) {
                gateway.start();
                verify(leases, timeout(2000).atLeast(2)).renew("user", 42L, "b");
            }
        } finally {
            gateway.closeAll();
        }
    }

    @Test
    void stalledWriteIsRetiredWithoutClosingTheHealthyTab() {
        openTabs();
        var tabs = (java.util.Map<?, ?>) ReflectionTestUtils.getField(gateway, "emitters");
        var first = ((List<?>) tabs.get(42L)).get(0);
        ReflectionTestUtils.setField(first, "writeStartedNanos", System.nanoTime() - Duration.ofSeconds(62).toNanos());
        try {
            synchronized (ReflectionTestUtils.getField(first, "deliveryLock")) {
                gateway.start();
                verify(leases, timeout(2000)).renew("user", 42L, "b");
                verify(leases).close("user", 42L, "a");
                verify(leases, never()).renew("user", 42L, "a");
                verify(leases, never()).close("user", 42L, "b");
            }
        } finally {
            gateway.closeAll();
        }
    }
}
