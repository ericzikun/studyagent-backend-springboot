package com.studyagent.api.sse;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.config.VerlaSseProperties;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Forces the replay/live registration race at deterministic latch boundaries.
 * The test observes only emitted event ids and does not start Spring or a socket.
 */
class VerlaSseGatewayConcurrencyTest {

    private static final long CONVERSATION_ID = 42L;

    @Test
    void buffersLivePublishUntilReplayFinishesInEventIdOrder() throws Exception {
        VerlaEventInboxRepository inboxRepository = mock(VerlaEventInboxRepository.class);
        CountDownLatch replayQueryEntered = new CountDownLatch(1);
        CountDownLatch allowReplayToContinue = new CountDownLatch(1);
        VerlaEventInbox replayRow = VerlaEventInbox.builder()
                .id(101L).deliverySeq(100L)
                .conversationId(CONVERSATION_ID)
                .eventType("AGENT_PROGRESS")
                .status(VerlaEventInbox.STATUS_PROCESSED)
                .build();

        when(inboxRepository.findReplayByConversation(eq(CONVERSATION_ID), eq(99L), eq(200)))
                .thenAnswer(invocation -> {
                    replayQueryEntered.countDown();
                    if (!allowReplayToContinue.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("Timed out waiting to release replay");
                    }
                    return List.of(replayRow);
                });

        when(inboxRepository.latestDelivery(CONVERSATION_ID)).thenReturn(100L);
        when(inboxRepository.findReplayByConversation(CONVERSATION_ID, 100L, 200)).thenReturn(List.of(
                VerlaEventInbox.builder().id(100L).deliverySeq(101L).conversationId(CONVERSATION_ID)
                        .eventType("ASSIGNMENT_AGENT_FLOW_COMPLETED").build()));
        var leases = org.mockito.Mockito.mock(com.studyagent.api.sse.VerlaSseLeases.class);
        org.mockito.Mockito.when(leases.open(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any()))
                .thenReturn("lease");
        VerlaSseGateway gateway = new VerlaSseGateway(
                inboxRepository,
                new ObjectMapper(),
                new SimpleMeterRegistry(),
                new VerlaSseProperties(), leases, mock(VerlaSseRedis.class));

        SseEmitter emitter;
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<SseEmitter> registration = executor.submit(
                    () -> gateway.register(CONVERSATION_ID, 99L, "user_1"));
            assertTrue(replayQueryEntered.await(5, TimeUnit.SECONDS));

            gateway.onProgress(CONVERSATION_ID, 101L);
            allowReplayToContinue.countDown();
            emitter = registration.get(5, TimeUnit.SECONDS);
        } finally {
            allowReplayToContinue.countDown();
            executor.shutdownNow();
        }

        @SuppressWarnings("unchecked")
        Set<ResponseBodyEmitter.DataWithMediaType> earlySendAttempts =
                (Set<ResponseBodyEmitter.DataWithMediaType>) ReflectionTestUtils.getField(
                        emitter, "earlySendAttempts");
        assertNotNull(earlySendAttempts);
        List<Long> sentEventIds = earlySendAttempts.stream()
                .map(ResponseBodyEmitter.DataWithMediaType::getData)
                .filter(VerlaSseEventVO.class::isInstance)
                .map(VerlaSseEventVO.class::cast)
                .map(VerlaSseEventVO::id)
                .toList();
        assertEquals(List.of(100L, 101L), sentEventIds);
    }
}
