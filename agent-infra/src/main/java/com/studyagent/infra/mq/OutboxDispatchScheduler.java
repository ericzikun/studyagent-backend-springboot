package com.studyagent.infra.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.infra.mq.OutboxDispatchTransactions.Admission;
import com.studyagent.common.verla.dispatch.AssignmentRunDispatchActions;
import com.studyagent.common.verla.dispatch.CapabilityRunDispatchActions;
import com.studyagent.service.application.verla.dispatch.AssignmentRunDispatchQueueEvents;
import com.studyagent.service.application.verla.dispatch.CapabilityRunDispatchQueueEvents;
import com.studyagent.service.domain.mq.MqOutbox;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageBuilder;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.core.ReturnedMessage;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 事务发件箱定时调度器
 * 负责扫描数据库中未发送的消息（包括初始发送失败的消息），并重试投递至 RabbitMQ。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OutboxDispatchScheduler {

    private final OutboxDispatchTransactions transactions;
    private final RabbitTemplate rabbitTemplate;
    private final ObjectMapper objectMapper;
    private final AssignmentRunDispatchQueueEvents assignmentRunDispatchQueueEvents;
    private final CapabilityRunDispatchQueueEvents capabilityRunDispatchQueueEvents;

    @Value("${mq.outbox.claim-lease-seconds:60}")
    private long claimLeaseSeconds = 60;

    @Scheduled(fixedDelayString = "${mq.outbox.scan-interval:5000}")
    public void dispatchPendingMessages() {
        for (Long id : transactions.candidates(100)) {
            try {
                dispatchMessageById(id);
            } catch (RuntimeException ex) {
                log.error("Outbox dispatch failed, id={}", id, ex);
            }
        }
    }

    public void dispatchMessageById(Long messageId) {
        MqOutbox message = transactions.claim(messageId, claimLeaseSeconds);
        if (message != null) sendMessage(message);
    }

    void sendMessage(MqOutbox message) {
        var admission = transactions.admit(message);
        if (admission == Admission.SKIP) return;
        if (admission == Admission.DEFERRED) {
            try {
                if (AssignmentRunDispatchActions.isGated(message.getAction())) {
                    assignmentRunDispatchQueueEvents.notifyDeferred(message);
                } else {
                    capabilityRunDispatchQueueEvents.notifyDeferred(message);
                }
            } catch (RuntimeException ex) {
                log.warn("Queue notification failed, id={}", message.getId(), ex);
            }
            return;
        }

        boolean uncertain = admission == Admission.UNCERTAIN;
        String failure;
        boolean publishing = false;
        try {
            String exchange = message.isVerla()
                    ? nullToDefault(message.getExchange(), RabbitMQConfig.COMMAND_EXCHANGE)
                    : RabbitMQConfig.COMMAND_EXCHANGE;
            String key = message.isVerla() ? message.getRoutingKey() : message.getAction();
            if (key == null || key.isEmpty()) throw new IllegalArgumentException("Outbox missing routingKey");
            Message body = message.isVerla() ? buildVerlaMessage(message) : buildLegacyMessage(message);
            // Publisher confirmations are per attempt. The consumer still gets the original messageId.
            CorrelationData correlation = new CorrelationData(message.getWorkerId());
            publishing = true;
            rabbitTemplate.send(exchange, key, body, correlation);
            CorrelationData.Confirm confirm = correlation.getFuture().get(3, TimeUnit.SECONDS);
            if (correlation.getReturned() != null) {
                failure = buildReturnedMessageError(correlation.getReturned());
            } else if (!confirm.isAck()) {
                failure = "Broker NACK: " + confirm.getReason();
                uncertain = true;
            } else {
                failure = null;
            }
        } catch (Exception ex) {
            if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
            log.error("Broker publish failed: eventId={}", message.getEventId(), ex);
            failure = ex.toString();
            uncertain |= publishing;
        }
        // A failed DB commit after broker ACK must be reclaimed, never classified as a broker failure.
        if (failure != null) {
            transactions.failed(message, failure, uncertain);
        } else if (transactions.sent(message)) {
            notifyDispatchedIfNeeded(message);
        }
    }

    private Message buildLegacyMessage(MqOutbox message) {
        Map<String, Object> body = new HashMap<>();
        body.put("eventId", message.getEventId());
        body.put("action", message.getAction());
        body.put("taskId", message.getTaskId());
        body.put("timestamp", LocalDateTime.now().toString());

        if (message.getPayload() != null && !message.getPayload().isEmpty()) {
            try {
                body.put("payload", objectMapper.readTree(message.getPayload()));
            } catch (Exception e) {
                body.put("payload", message.getPayload());
            }
        } else {
            body.put("payload", new HashMap<>());
        }

        MessageConverter converter = rabbitTemplate.getMessageConverter();
        MessageProperties props = new MessageProperties();
        props.setMessageId(message.getEventId());
        return converter.toMessage(body, props);
    }

    private Message buildVerlaMessage(MqOutbox message) {
        String payload = message.getPayload() == null ? "{}" : message.getPayload();
        return MessageBuilder.withBody(payload.getBytes(StandardCharsets.UTF_8))
                .setContentType(MessageProperties.CONTENT_TYPE_JSON)
                .setContentEncoding(StandardCharsets.UTF_8.name())
                .setMessageId(message.getEventId())
                .setHeader("messageId", message.getEventId())
                .setHeader("correlationId", message.getCorrelationId())
                .setHeader("orderingKey", message.getOrderingKey())
                .setHeader("schemaVersion", message.getSchemaVersion())
                .setHeader("conversationId", message.getConversationId())
                .setHeader("turnId", message.getTurnId())
                .setHeader("sessionId", message.getSessionId())
                .setHeader("action", message.getAction())
                .build();
    }

    /**
     * 门控命令成功发往 MQ 后通知前端离开排队态（进入派发中）。
     * 通知失败不影响已发送的 outbox。
     */
    private void notifyDispatchedIfNeeded(MqOutbox message) {
        if (message == null) {
            return;
        }
        try {
            if (AssignmentRunDispatchActions.isGated(message.getAction())) {
                assignmentRunDispatchQueueEvents.notifyDispatched(message);
            } else if (CapabilityRunDispatchActions.isGated(message.getAction())) {
                capabilityRunDispatchQueueEvents.notifyDispatched(message);
            }
        } catch (Exception e) {
            log.warn("[Verla/run-dispatch] dispatched notify failed outboxId={} action={}: {}",
                    message.getId(), message.getAction(), e.getMessage());
        }
    }

    private static String nullToDefault(String s, String def) {
        return (s == null || s.isEmpty()) ? def : s;
    }

    private String buildReturnedMessageError(ReturnedMessage returned) {
        return "NO_ROUTE: replyCode=" + returned.getReplyCode()
                + ", replyText=" + returned.getReplyText()
                + ", exchange=" + returned.getExchange()
                + ", routingKey=" + returned.getRoutingKey();
    }
}
