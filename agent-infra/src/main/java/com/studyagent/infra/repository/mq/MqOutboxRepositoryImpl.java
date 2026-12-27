package com.studyagent.infra.repository.mq;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.studyagent.common.verla.dispatch.CapabilityRunDispatchActions;
import com.studyagent.common.verla.enums.VerlaCommandAction;
import com.studyagent.infra.entity.mq.MqOutboxEntity;
import com.studyagent.infra.mapper.mq.MqOutboxMapper;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.mq.MqOutboxRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MQ 事务发件箱仓储实现类
 */
@Repository
public class MqOutboxRepositoryImpl extends ServiceImpl<MqOutboxMapper, MqOutboxEntity> implements MqOutboxRepository {

    @Override
    public MqOutbox save(MqOutbox mqOutbox) {
        MqOutboxEntity entity = toEntity(mqOutbox);
        this.saveOrUpdate(entity);
        return toDomain(entity);
    }

    @Override
    public MqOutbox revokeUnpublished(Long sessionId) {
        var commands = list(new LambdaQueryWrapper<MqOutboxEntity>()
                .eq(MqOutboxEntity::getSessionId, sessionId)
                .in(MqOutboxEntity::getAction, "cmd.assignment.run", "cmd.agent.control.retry",
                        "cmd.assignment.chat", "cmd.assignment.chat.control.retry",
                        VerlaCommandAction.CMD_DETECTION_RUN.getCode(), VerlaCommandAction.CMD_HUMANIZER_RUN.getCode(),
                        "cmd.simulation.generate", "cmd.note.generate")
                .last("FOR UPDATE"));
        if (commands.size() != 1 || baseMapper.revokeUnpublished(commands.get(0).getId()) != 1) return null;
        return toDomain(commands.get(0));
    }

    @Override
    public MqOutbox findById(Long id) {
        MqOutboxEntity entity = this.getById(id);
        return entity != null ? toDomain(entity) : null;
    }

    @Override
    public MqOutbox findByEventId(String eventId) {
        MqOutboxEntity entity = this.getOne(new LambdaQueryWrapper<MqOutboxEntity>()
                .eq(MqOutboxEntity::getEventId, eventId));
        return entity != null ? toDomain(entity) : null;
    }

    private static final List<String> GATED_ASSIGNMENT_RUN_ACTIONS = List.of(
            VerlaCommandAction.CMD_ASSIGNMENT_RUN.getCode(),
            VerlaCommandAction.CMD_AGENT_RETRY.getCode());

    @Override
    public int countDeferredAssignmentRunAhead(Long id, LocalDateTime createdAt) {
        if (id == null || createdAt == null) {
            return 0;
        }
        long count = this.count(new LambdaQueryWrapper<MqOutboxEntity>()
                .eq(MqOutboxEntity::getStatus, MqOutbox.STATUS_UNSENT)
                .in(MqOutboxEntity::getAction, GATED_ASSIGNMENT_RUN_ACTIONS)
                .and(wrapper -> wrapper
                        .lt(MqOutboxEntity::getCreatedAt, createdAt)
                        .or(nested -> nested
                                .eq(MqOutboxEntity::getCreatedAt, createdAt)
                                .lt(MqOutboxEntity::getId, id))));
        return Math.toIntExact(count);
    }

    @Override
    public int countDeferredCapabilityRunAhead(Long id, String action, LocalDateTime createdAt) {
        if (id == null || createdAt == null || !CapabilityRunDispatchActions.isGated(action)) {
            return 0;
        }
        long count = this.count(new LambdaQueryWrapper<MqOutboxEntity>()
                .eq(MqOutboxEntity::getStatus, MqOutbox.STATUS_UNSENT)
                .eq(MqOutboxEntity::getAction, action)
                .and(wrapper -> wrapper
                        .lt(MqOutboxEntity::getCreatedAt, createdAt)
                        .or(nested -> nested
                                .eq(MqOutboxEntity::getCreatedAt, createdAt)
                                .lt(MqOutboxEntity::getId, id))));
        return Math.toIntExact(count);
    }

    @Override
    public Integer findLatestStatusBySessionIdAndActions(Long sessionId, List<String> actions) {
        if (sessionId == null || actions == null || actions.isEmpty()) {
            return null;
        }
        MqOutboxEntity entity = this.getOne(new LambdaQueryWrapper<MqOutboxEntity>()
                .eq(MqOutboxEntity::getSessionId, sessionId)
                .in(MqOutboxEntity::getAction, actions)
                .orderByDesc(MqOutboxEntity::getId)
                .last("LIMIT 1"), false);
        return entity == null ? null : entity.getStatus();
    }

    // --- Converter Methods ---

    private MqOutbox toDomain(MqOutboxEntity entity) {
        if (entity == null) {
            return null;
        }
        return MqOutbox.builder()
                .id(entity.getId())
                .eventId(entity.getEventId())
                .action(entity.getAction())
                .taskId(entity.getTaskId())
                .payload(entity.getPayload())
                .status(entity.getStatus())
                .retryCount(entity.getRetryCount())
                .maxRetries(entity.getMaxRetries())
                .nextRetryAt(entity.getNextRetryAt())
                .errorMessage(entity.getErrorMessage())
                .workerId(entity.getWorkerId())
                .leaseUntil(entity.getLeaseUntil())
                .lastClaimedAt(entity.getLastClaimedAt())
                .correlationId(entity.getCorrelationId())
                .orderingKey(entity.getOrderingKey())
                .schemaVersion(entity.getSchemaVersion())
                .conversationId(entity.getConversationId())
                .turnId(entity.getTurnId())
                .sessionId(entity.getSessionId())
                .exchange(entity.getExchange())
                .routingKey(entity.getRoutingKey())
                .createdAt(entity.getCreatedAt())
                .updatedAt(entity.getUpdatedAt())
                .build();
    }

    private MqOutboxEntity toEntity(MqOutbox domain) {
        if (domain == null) {
            return null;
        }
        return new MqOutboxEntity()
                .setId(domain.getId())
                .setEventId(domain.getEventId())
                .setAction(domain.getAction())
                .setTaskId(domain.getTaskId())
                .setPayload(domain.getPayload())
                .setStatus(domain.getStatus())
                .setRetryCount(domain.getRetryCount())
                .setMaxRetries(domain.getMaxRetries())
                .setNextRetryAt(domain.getNextRetryAt())
                .setErrorMessage(domain.getErrorMessage())
                .setWorkerId(domain.getWorkerId())
                .setLeaseUntil(domain.getLeaseUntil())
                .setLastClaimedAt(domain.getLastClaimedAt())
                .setCorrelationId(domain.getCorrelationId())
                .setOrderingKey(domain.getOrderingKey())
                .setSchemaVersion(domain.getSchemaVersion())
                .setConversationId(domain.getConversationId())
                .setTurnId(domain.getTurnId())
                .setSessionId(domain.getSessionId())
                .setExchange(domain.getExchange())
                .setRoutingKey(domain.getRoutingKey())
                .setCreatedAt(domain.getCreatedAt())
                .setUpdatedAt(domain.getUpdatedAt());
    }
}
