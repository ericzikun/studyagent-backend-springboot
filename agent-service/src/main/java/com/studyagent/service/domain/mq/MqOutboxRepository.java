package com.studyagent.service.domain.mq;

import java.time.LocalDateTime;
import java.util.List;

/**
 * MQ 事务发件箱仓储接口
 */
public interface MqOutboxRepository {

    /** Caller holds the session lock. Return only a command confirmed never published. */
    MqOutbox revokeUnpublished(Long sessionId);

    MqOutbox save(MqOutbox mqOutbox);

    /**
     * 根据 ID 查询记录
     */
    MqOutbox findById(Long id);

    /**
     * 根据 eventId 查询记录
     */
    MqOutbox findByEventId(String eventId);

    /**
     * 统计在 FIFO 队列中排在本条 {@code cmd.assignment.run} / retry 之前的 UNSENT 条数。
     * 用于向前端返回 {@code queuePosition}（前方还有几条等待派发）。
     */
    int countDeferredAssignmentRunAhead(Long id, LocalDateTime createdAt);

    /**
     * 统计在 FIFO 队列中排在本条 capability run 之前的 UNSENT 条数（同 action 类型）。
     */
    int countDeferredCapabilityRunAhead(Long id, String action, LocalDateTime createdAt);

    /**
     * 查询 session 下最新一条指定 action 的 outbox status；无记录返回 null。
     */
    Integer findLatestStatusBySessionIdAndActions(Long sessionId, List<String> actions);
}
