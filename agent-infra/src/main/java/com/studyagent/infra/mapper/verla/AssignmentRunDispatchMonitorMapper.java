package com.studyagent.infra.mapper.verla;

import com.studyagent.service.application.verla.admin.dto.AssignmentRunDispatchTaskQueryRow;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.time.LocalDateTime;
import java.util.List;

public interface AssignmentRunDispatchMonitorMapper {

    @Select("SELECT "
            + "s.id AS session_id, "
            + "s.conversation_id, "
            + "s.turn_id, "
            + "s.status AS session_status, "
            + "s.feature_code, "
            + "CASE "
            + "WHEN s.kind = 'NOTE' AND EXISTS ("
            + "SELECT 1 FROM demo_note_conversation d "
            + "WHERE d.verla_conversation_id = s.conversation_id "
            + "AND (COALESCE(d.features, '') LIKE '%exam_prep%' "
            + "OR ((d.note_md IS NULL OR TRIM(d.note_md) = '') "
            + "AND d.quiz_json IS NOT NULL AND TRIM(d.quiz_json) <> ''))) "
            + "THEN 'EXAM_PREP' "
            + "ELSE s.kind "
            + "END AS kind, "
            + "s.started_at, "
            + "s.ended_at, "
            + "s.created_at AS session_created_at, "
            + "c.user_id AS clerk_user_id, "
            + "o.id AS outbox_id, "
            + "o.status AS outbox_status, "
            + "o.action AS outbox_action, "
            + "o.created_at AS outbox_created_at "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action IN ('cmd.assignment.run', 'cmd.agent.control.retry', 'cmd.simulation.generate', 'cmd.note.generate') "
            + "LEFT JOIN verla_conversations c ON c.id = s.conversation_id "
            + "ORDER BY COALESCE(s.started_at, s.created_at) DESC "
            + "LIMIT #{limit}")
    List<AssignmentRunDispatchTaskQueryRow> selectRecentAssignmentRuns(@Param("limit") int limit);

    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action IN ('cmd.assignment.run', 'cmd.agent.control.retry') "
            + "WHERE s.status = #{terminalStatus} "
            + "AND s.ended_at IS NOT NULL "
            + "AND s.ended_at >= #{since}")
    Integer countTerminalAssignmentRunsSince(@Param("terminalStatus") String terminalStatus,
                                             @Param("since") LocalDateTime since);

    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action IN ('cmd.assignment.run', 'cmd.agent.control.retry') "
            + "WHERE COALESCE(s.started_at, s.created_at) >= #{since}")
    Integer countStartedAssignmentRunsSince(@Param("since") LocalDateTime since);

    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action IN ('cmd.assignment.run', 'cmd.agent.control.retry') "
            + "WHERE COALESCE(s.started_at, s.created_at) >= #{start} "
            + "AND COALESCE(s.started_at, s.created_at) < #{end}")
    Integer countStartedAssignmentRunsBetween(@Param("start") LocalDateTime start,
                                              @Param("end") LocalDateTime end);

    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action IN ('cmd.assignment.run', 'cmd.agent.control.retry') "
            + "WHERE s.status = #{terminalStatus} "
            + "AND s.ended_at IS NOT NULL "
            + "AND s.ended_at >= #{start} "
            + "AND s.ended_at < #{end}")
    Integer countTerminalAssignmentRunsBetween(@Param("terminalStatus") String terminalStatus,
                                               @Param("start") LocalDateTime start,
                                               @Param("end") LocalDateTime end);

    /**
     * 按单一 outbox action 统计启动 session 数（Detection / Humanizer 等）。
     * 调用方需传入与 session 落库时区一致的时间窗（报表侧对 UTC 墙钟做 BJT→UTC 换算）。
     */
    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action = #{action} "
            + "WHERE COALESCE(s.started_at, s.created_at) >= #{start} "
            + "AND COALESCE(s.started_at, s.created_at) < #{end}")
    Integer countStartedRunsByActionBetween(@Param("action") String action,
                                            @Param("start") LocalDateTime start,
                                            @Param("end") LocalDateTime end);

    @Select("SELECT COUNT(DISTINCT s.id) "
            + "FROM verla_sessions s "
            + "INNER JOIN mq_outbox o ON o.session_id = s.id "
            + "AND o.action = #{action} "
            + "WHERE s.status = #{terminalStatus} "
            + "AND s.ended_at IS NOT NULL "
            + "AND s.ended_at >= #{start} "
            + "AND s.ended_at < #{end}")
    Integer countTerminalRunsByActionBetween(@Param("action") String action,
                                             @Param("terminalStatus") String terminalStatus,
                                             @Param("start") LocalDateTime start,
                                             @Param("end") LocalDateTime end);

    @Select("SELECT COUNT(*) FROM mq_outbox "
            + "WHERE status = 0 "
            + "AND action IN ('cmd.assignment.run', 'cmd.agent.control.retry')")
    Integer countPendingAssignmentRunOutbox();

    /**
     * 全局排队 session 数：存在 UNSENT run/retry outbox 的去重 session。
     */
    @Select("SELECT COUNT(DISTINCT session_id) FROM mq_outbox "
            + "WHERE status = 0 "
            + "AND action IN ('cmd.assignment.run', 'cmd.agent.control.retry')")
    Integer countQueuedAssignmentRunSessions();
}
