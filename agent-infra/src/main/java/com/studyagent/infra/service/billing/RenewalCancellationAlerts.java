package com.studyagent.infra.service.billing;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Predicate;

/** Independent notice delivery for exhausted cancellation tasks. Never modifies billing state. */
@Slf4j
@Component
@RequiredArgsConstructor
public class RenewalCancellationAlerts {
    private final JdbcTemplate jdbc;

    public enum Kind { FIRST, REMINDER, ESCALATION, URGENT, CLOSED }
    public record Notice(long id, Kind kind, String user, String subscription, String invoice,
                         int attempts, Long periodEnd) {
        public String eventId() {
            return "renewal-review-" + id + "-" + kind.name().toLowerCase(Locale.ROOT);
        }
    }

    private record Alert(long id, String invoice, long opened, int stage, boolean urgentSent,
                         int failures, String user, String subscription, int attempts,
                         boolean pending) {
        Kind due(long now, Long periodEnd) {
            if (subscription == null) return Kind.CLOSED;
            if (!pending) return null;
            if (stage < 3 && now >= opened + 86400) return Kind.ESCALATION;
            if (stage < 3 && !urgentSent && (periodEnd == null || periodEnd <= now + 86400)) return Kind.URGENT;
            if (stage < 2 && now >= opened + 7200) return Kind.REMINDER;
            return stage == 0 ? Kind.FIRST : null;
        }
    }

    // Read tasks separately so the insert never takes billing-row locks during a scan.
    public void scan(long now, Predicate<Notice> deliver) {
        var newCases = jdbc.query("""
                SELECT t.invoice_id, t.created_at, UNIX_TIMESTAMP(t.updated_at)
                FROM renewal_cancellation_tasks t
                LEFT JOIN renewal_cancellation_alerts a
                  ON a.invoice_id=t.invoice_id AND a.task_created_at=t.created_at
                WHERE t.next_run_at IS NULL AND t.attempts >= 10 AND a.id IS NULL
                ORDER BY t.updated_at LIMIT 25
                """, (rs, n) -> new Object[]{rs.getString(1), rs.getTimestamp(2), rs.getLong(3), now});
        for (var row : newCases) {
            jdbc.update("""
                    INSERT IGNORE INTO renewal_cancellation_alerts(invoice_id,task_created_at,opened_at,next_check)
                    VALUES(?,?,?,?)
                    """, row);
        }
        var ids = jdbc.queryForList("""
                SELECT id FROM renewal_cancellation_alerts WHERE next_check <= ?
                ORDER BY next_check, id LIMIT 25
                """, Long.class, now);
        for (long id : ids) {
            String token = UUID.randomUUID().toString();
            if (jdbc.update("""
                    UPDATE renewal_cancellation_alerts SET lease_token=?, next_check=?
                    WHERE id=? AND next_check <= ?
                    """, token, now + 120, id, now) != 1) continue;
            try {
                dispatch(id, token, now, deliver);
            } catch (RuntimeException failure) {
                // Do not log webhook URLs, responses or user data. The lease expires automatically.
                log.error("Cancellation alert scan failed: id={}, reason={}", id, failure.getClass().getSimpleName());
            }
        }
    }

    // Legacy user tables and the task table can use different MySQL collations.
    // Bind both identifiers as parameters, then require exact case even on case-insensitive columns.
    private Long periodEnd(Alert alert) {
        if (alert.subscription() == null || !alert.pending()) return null;
        return jdbc.query("""
                SELECT clerk_user_id, stripe_subscription_id, current_period_end, current_period_time_zone
                FROM user_subscriptions WHERE clerk_user_id=? AND stripe_subscription_id=?
                """, rs -> {
            if (!rs.next() || !alert.user().equals(rs.getString("clerk_user_id"))
                    || !alert.subscription().equals(rs.getString("stripe_subscription_id"))) return null;
            LocalDateTime end = rs.getObject("current_period_end", LocalDateTime.class);
            var zone = BillingPeriodTimes.zoneOrNull(rs.getString("current_period_time_zone"));
            return end == null || zone == null ? null : BillingPeriodTimes.epoch(end, zone);
        }, alert.user(), alert.subscription());
    }

    private void dispatch(long id, String token, long now, Predicate<Notice> deliver) {
        var rows = jdbc.query("""
                SELECT a.invoice_id,a.opened_at,a.stage,a.urgent_sent,a.failures,
                       t.clerk_user_id,t.subscription_id,t.attempts,t.next_run_at
                FROM renewal_cancellation_alerts a
                LEFT JOIN renewal_cancellation_tasks t
                  ON a.invoice_id=t.invoice_id AND a.task_created_at=t.created_at
                WHERE a.id=? AND a.lease_token=?
                """, (rs,n) -> new Alert(id, rs.getString("invoice_id"), rs.getLong("opened_at"), rs.getInt("stage"),
                    rs.getBoolean("urgent_sent"), rs.getInt("failures"), rs.getString("clerk_user_id"),
                    rs.getString("subscription_id"), rs.getInt("attempts"),
                    rs.getInt("attempts") >= 10 && rs.getTimestamp("next_run_at") == null), id, token);
        if (rows.isEmpty()) return;
        Alert a = rows.get(0);
        Long periodEnd = periodEnd(a);
        Kind kind = a.due(now, periodEnd);
        if (kind == null) {
            jdbc.update("UPDATE renewal_cancellation_alerts SET lease_token=NULL,next_check=? WHERE id=? AND lease_token=?",
                    now + 60, id, token);
            return;
        }

        // Do not announce closure for a case the group never saw.
        if (kind != Kind.CLOSED || a.stage() > 0) {
            Notice notice = new Notice(id, kind, a.user(), a.subscription(), a.invoice(), a.attempts(), periodEnd);
            boolean accepted;
            try {
                accepted = deliver.test(notice);
            } catch (RuntimeException failure) {
                accepted = false;
            }
            if (!accepted) {
                long delay = a.failures() == 0 ? 60 : a.failures() == 1 ? 300 : 900;
                jdbc.update("""
                        UPDATE renewal_cancellation_alerts SET failures=failures+1, last_error=?,
                            lease_token=NULL, next_check=? WHERE id=? AND lease_token=?
                        """, kind.name() + "_UNCONFIRMED", now + delay, id, token);
                log.error("Feishu cancellation alert unconfirmed: id={}, kind={}, retrySeconds={}", id, kind, delay);
                return;
            }
        }
        int stage = switch (kind) {
            case FIRST -> 1;
            // One urgent card is enough if the two-hour reminder is due in the same scan.
            case URGENT -> Math.max(a.stage(), now >= a.opened() + 7200 ? 2 : 1);
            case REMINDER -> 2;
            case ESCALATION -> 3;
            case CLOSED -> 4;
        };
        jdbc.update("""
                UPDATE renewal_cancellation_alerts SET stage=?, urgent_sent=?, failures=0,
                    last_error=NULL, lease_token=NULL, next_check=? WHERE id=? AND lease_token=?
                """, stage, a.urgentSent() || kind == Kind.URGENT, kind == Kind.CLOSED ? null : now + 60, id, token);
    }
}
