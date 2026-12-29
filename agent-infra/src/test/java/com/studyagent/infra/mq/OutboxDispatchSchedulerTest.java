package com.studyagent.infra.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.service.application.verla.dispatch.AssignmentRunDispatchQueueEvents;
import com.studyagent.service.application.verla.dispatch.CapabilityRunDispatchQueueEvents;
import com.studyagent.service.domain.mq.MqOutbox;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class OutboxDispatchSchedulerTest {

    private final OutboxDispatchTransactions tx = mock(OutboxDispatchTransactions.class);
    private final FakeRabbitTemplate rabbit = new FakeRabbitTemplate();
    private final AssignmentRunDispatchQueueEvents events = mock(AssignmentRunDispatchQueueEvents.class);
    private final OutboxDispatchScheduler scheduler = new OutboxDispatchScheduler(tx, rabbit, new ObjectMapper(),
            events, mock(CapabilityRunDispatchQueueEvents.class));
    private final MqOutbox message = claimedVerlaCommand("cmd.assignment.run", 0, 3, "worker");

    @BeforeEach
    void setUp() {
        when(tx.admit(any())).thenReturn(OutboxDispatchTransactions.Admission.FIRST);
        when(tx.sent(any())).thenReturn(true);
    }

    @Test
    void fullGateDefersWithoutSending() {
        when(tx.admit(message)).thenReturn(OutboxDispatchTransactions.Admission.DEFERRED);
        scheduler.sendMessage(message);
        verify(events).notifyDeferred(message);
        verify(tx, never()).sent(any());
        verify(tx, never()).failed(any(), any(), anyBoolean());
        assertThat(rabbit.sendCount).isZero();
    }

    @Test
    void scanClaimsOnlyWhenReadyToSend() {
        when(tx.candidates(100)).thenReturn(List.of(1001L,1002L));
        when(tx.claim(1001L,60)).thenReturn(message);
        scheduler.dispatchPendingMessages();
        var order = inOrder(tx, events);
        order.verify(tx).claim(1001L,60);
        order.verify(tx).admit(message);
        order.verify(tx).sent(message);
        order.verify(events).notifyDispatched(message);
        order.verify(tx).claim(1002L,60);
        assertThat(rabbit.sendCount).isOne();
    }

    @Test
    void immediateUsesSameClaimAndSkipsLostRace() {
        when(tx.claim(1001L,60)).thenReturn(message, (MqOutbox) null);
        scheduler.dispatchMessageById(1001L);
        scheduler.dispatchMessageById(1001L);
        verify(tx).sent(message);
        verify(events).notifyDispatched(message);
        assertThat(rabbit.sendCount).isOne();
    }

    @Test
    void returnBeatsAckAndDoesNotEraseEarlierUncertainty() {
        rabbit.returned = true;
        scheduler.sendMessage(message);
        verify(tx).failed(eq(message), contains("NO_ROUTE: replyCode=312"), eq(false));
        when(tx.admit(message)).thenReturn(OutboxDispatchTransactions.Admission.UNCERTAIN);
        scheduler.sendMessage(message);
        verify(tx).failed(eq(message), contains("routingKey=cmd.assignment.run"), eq(true));
        verify(tx, never()).sent(any());
        verifyNoInteractions(events);
    }

    @Test
    void nackAndInterruptedConfirmationAreUncertain() {
        rabbit.confirmAck = false;
        rabbit.confirmReason = "exchange unavailable";
        scheduler.sendMessage(message);
        verify(tx).failed(eq(message), contains("Broker NACK: exchange unavailable"), eq(true));
        rabbit.lost = true;
        scheduler.sendMessage(message);
        verify(tx).failed(eq(message), contains("lost confirm"), eq(true));
        verify(tx, never()).sent(any());
    }

    @Test
    void lostLeaseOrFailedWriteAfterAckNeverNotifiesOrRetriesAsBrokerFailure() {
        when(tx.sent(message)).thenReturn(false).thenThrow(new IllegalStateException("write failed"));
        scheduler.sendMessage(message);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> scheduler.sendMessage(message));
        verify(tx, never()).failed(any(), any(), anyBoolean());
        verifyNoInteractions(events);
    }

    @Test
    void legacyCommandsStillUseEventId() {
        var old = MqOutbox.builder().id(22L).action("EXECUTE_TASK").eventId("legacy")
                .workerId("w").taskId(33L).build();
        rabbit.setMessageConverter(new org.springframework.amqp.support.converter.Jackson2JsonMessageConverter());
        scheduler.sendMessage(old);
        assertThat(rabbit.body.getMessageProperties().getMessageId()).isEqualTo("legacy");
        verify(tx).sent(old);
        verifyNoInteractions(events);
    }
    private static MqOutbox claimedVerlaCommand(
            String routingKey,
            int retryCount,
            int maxRetries,
            String workerId) {
        return MqOutbox.builder()
                .id(1001L)
                .eventId("cmd-1001")
                .action("cmd.assignment.run")
                .payload("{}")
                .status(MqOutbox.STATUS_SENDING)
                .retryCount(retryCount)
                .maxRetries(maxRetries)
                .workerId(workerId)
                .leaseUntil(LocalDateTime.now().plusSeconds(60))
                .lastClaimedAt(LocalDateTime.now())
                .correlationId("conv:10:turn:20:sess:30")
                .orderingKey("session:30")
                .schemaVersion(1)
                .conversationId(10L)
                .turnId(20L)
                .sessionId(30L)
                .exchange("studyagent.command")
                .routingKey(routingKey)
                .build();
    }

    private static class FakeRabbitTemplate extends RabbitTemplate {
        boolean returned;
        boolean confirmAck = true;
        String confirmReason;
        int sendCount;
        boolean lost;
        Message body;

        @Override
        public void send(String exchange, String routingKey, Message message, CorrelationData correlationData) {
            sendCount++;
            body = message;
            if (lost) throw new IllegalStateException("lost confirm");
            if (returned) {
                correlationData.setReturned(new ReturnedMessage(
                        message,
                        312,
                        "NO_ROUTE",
                        exchange,
                        routingKey));
            }
            correlationData.getFuture().complete(new CorrelationData.Confirm(confirmAck, confirmReason));
        }
    }

}
