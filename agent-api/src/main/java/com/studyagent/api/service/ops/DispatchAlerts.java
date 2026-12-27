package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.infra.mq.OutboxDispatchTransactions.Exhausted;
import com.studyagent.service.application.VerlaSharedState;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.event.TransactionalEventListener;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
public class DispatchAlerts {
    private final JdbcTemplate db;
    private final VerlaSharedState shared;
    private final OpsAlertProperties ops;
    private final RobotNotifyService robot;
    private final Executor executor;

    @Value("${VERLA_DISPATCH_ASSIGNMENT_ALERT_MINUTES:90}") int assignment;
    @Value("${VERLA_DISPATCH_DETECTION_ALERT_MINUTES:60}") int detection;
    @Value("${VERLA_DISPATCH_HUMANIZER_ALERT_MINUTES:120}") int humanizer;
    @Value("${VERLA_DISPATCH_ALERT_REPEAT_MINUTES:60}") int repeat;

    @Value("${VERLA_INBOX_GAP_ALERT_MINUTES:10}") int gapThreshold;
    @Value("${VERLA_INBOX_GAP_REPEAT_MINUTES:60}") int gapRepeat;
    @Value("${VERLA_EVENT_INBOX_GAP_ALERT_EXCLUSIONS:}") Set<String> excludedGaps = Set.of();

    public DispatchAlerts(JdbcTemplate db, VerlaSharedState shared, OpsAlertProperties ops,
                          RobotNotifyService robot, @Qualifier("opsAlertExecutor") Executor executor) {
        this.db = db;
        this.shared = shared;
        this.ops = ops;
        this.robot = robot;
        this.executor = executor;
    }

    @TransactionalEventListener
    public void exhausted(Exhausted event) {
        if (!ops.isEnabled()) return;
        try {
            executor.execute(() -> {
                try {
                    if (ops.getMaxPerMinute() > 0 && shared.countThisMinute("dispatch-exhausted") > ops.getMaxPerMinute()) {
                        log.warn("Dispatch alert rate limited outbox={}", event.id());
                        return;
                    }
                    send("exhausted:" + event.id(), "MQ 派发重试耗尽",
                            "Outbox " + event.id() + " " + event.action() + " Session " + event.sessionId()
                            + (event.uncertain() ? " 投递结果未知" : " 已确认未投递")
                            + (event.occupied() ? "，保留并发名额，请核查执行状态" : "，无占用"));
                } catch (RuntimeException ex) {
                    log.warn("Dispatch alert failed outbox={}", event.id(), ex);
                }
            });
        } catch (RuntimeException ex) {
            log.warn("Dispatch alert rejected outbox={}", event.id(), ex);
        }
    }

    @Scheduled(fixedDelayString = "${VERLA_DISPATCH_ALERT_SCAN_MINUTES:5}", timeUnit = TimeUnit.MINUTES)
    public void scan() {
        if (!ops.isEnabled()) return;
        var rows = db.queryForList("""
                SELECT x.pool_code,x.session_id,s.status,p.max_concurrency,
                  TIMESTAMPDIFF(MINUTE,x.acquired_at,NOW(6)) age_minutes,
                  COUNT(*) OVER(PARTITION BY x.pool_code) occupied
                FROM verla_dispatch_occupancy x JOIN verla_dispatch_pool p ON p.pool_code=x.pool_code
                LEFT JOIN verla_sessions s ON s.id=x.session_id
                """);
        for (var row : rows) {
            String pool = row.get("pool_code").toString();
            int threshold = switch (pool) {
                case "assignment" -> assignment;
                case "detection" -> detection;
                case "humanizer" -> humanizer;
                default -> throw new IllegalStateException("Unknown dispatch pool " + pool);
            };
            long age = ((Number) row.get("age_minutes")).longValue();
            if (age < threshold) continue;
            String key = "dispatch:long:" + ops.getEnv() + ":" + pool + ":" + row.get("session_id");
            remind(key, repeat, "并发名额长期占用", pool + " Session " + row.get("session_id")
                        + " " + row.get("status") + "，已占用 " + age + " 分钟，阈值 " + threshold
                        + " 分钟，池占用 " + row.get("occupied") + "/" + row.get("max_concurrency")
                        + "。请核查 Python 执行状态及终态事件。");
        }
    }

    static final String GAP_SQL = """
            SELECT g.*, COALESCE(NULLIF(s.feature_code,''),s.kind,'unknown') AS business
            FROM (
                SELECT i.session_id, c.next_expected_seq AS missing_seq,
                       MIN(i.event_seq) AS first_seq, MAX(i.event_seq) AS last_seq, COUNT(*) AS backlog,
                       TIMESTAMPDIFF(MINUTE,GREATEST(c.updated_at,MIN(i.received_at)),NOW()) AS age_minutes
                FROM verla_event_inbox i
                JOIN verla_event_cursor c ON c.session_id=i.session_id
                WHERE i.status='READY' AND i.event_seq>c.next_expected_seq
                  AND NOT EXISTS (SELECT 1 FROM verla_event_inbox e
                                  WHERE e.session_id=i.session_id AND e.event_seq=c.next_expected_seq)
                GROUP BY i.session_id,c.next_expected_seq,c.updated_at
            ) g LEFT JOIN verla_sessions s ON s.id=g.session_id
            """;

    @Scheduled(fixedDelayString = "${VERLA_INBOX_GAP_SCAN_MINUTES:5}", timeUnit = TimeUnit.MINUTES)
    public void scanGaps() {
        if (!ops.isEnabled()) return;
        for (var row : db.queryForList(GAP_SQL)) {
            long age = ((Number) row.get("age_minutes")).longValue();
            if (age < gapThreshold) continue;
            String gap = ops.getEnv() + ":" + row.get("session_id") + ":" + row.get("missing_seq");
            if (excludedGaps.contains(gap)) continue;
            remind("inbox:gap:" + gap, gapRepeat, "事件序号缺口",
                    row.get("business") + " Session " + row.get("session_id")
                    + "，缺少序号 " + row.get("missing_seq") + "，READY " + row.get("first_seq")
                    + "～" + row.get("last_seq") + " 共 " + row.get("backlog") + " 条，持续 " + age
                    + " 分钟。请核查 Python Outbox、RabbitMQ 和 Java Inbox。");
        }
    }

    private void remind(String key, int minutes, String title, String message) {
        String owner = shared.claim(key, Duration.ofMinutes(minutes));
        if (owner == null) return;
        try {
            send(key + ":" + owner, title, message);
        } catch (RuntimeException ex) {
            shared.release(key, owner);
            log.warn("OPS reminder failed key={}", key, ex);
        }
    }

    private void send(String id, String title, String message) {
        String heading = "[" + ops.getEnv() + "] " + title;
        if (ops.isDryRun()) {
            log.info("Dispatch alert dry-run {} {}", heading, message);
            return;
        }
        robot.dispatch(RobotNotifyRouteKind.OPS, id, "dispatch", "warning", heading, message, Map.of("env", ops.getEnv()));
    }
}
