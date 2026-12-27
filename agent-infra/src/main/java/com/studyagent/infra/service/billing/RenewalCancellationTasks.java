package com.studyagent.infra.service.billing;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/** One invoice per cancellation. Only the original user and subscription can consume a task. */
@Component
@RequiredArgsConstructor
@Slf4j
public class RenewalCancellationTasks {
    private final JdbcTemplate jdbc;
    private final ObjectProvider<BillingDomainServiceImpl> billing;

    record Task(String user, String subscription, String invoice, int attempts) {}

    // The caller holds the membership lock. Commit this insert before the first Stripe write.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void remember(String user, String subscription, String invoice) {
        jdbc.update("""
                INSERT INTO renewal_cancellation_tasks (clerk_user_id, subscription_id, invoice_id, next_run_at)
                VALUES (?, ?, ?, TIMESTAMPADD(MINUTE, 1, CURRENT_TIMESTAMP))
                ON DUPLICATE KEY UPDATE invoice_id = invoice_id
                """, user, subscription, invoice);
    }

    // Called in the membership transaction, so a quota or database rollback keeps the task.
    void finished(String user, String subscription, String invoice) {
        jdbc.update("""
                DELETE FROM renewal_cancellation_tasks
                WHERE invoice_id = ? AND subscription_id = ? AND clerk_user_id = ?
                """, invoice, subscription, user);
    }

    // The user lock serializes intent changes. A remote resume may succeed even if its response is lost.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void supersede(String user, String subscription, String invoice) {
        finished(user, subscription, invoice);
    }

    // A worker may have claimed this invoice before a newer preference acquired the user lock.
    boolean lockClaim(Task task) {
        return !jdbc.queryForList("""
                SELECT invoice_id FROM renewal_cancellation_tasks
                WHERE invoice_id = ? AND subscription_id = ? AND clerk_user_id = ?
                  AND attempts = ? AND next_run_at IS NOT NULL FOR UPDATE
                """, String.class, task.invoice(), task.subscription(), task.user(), task.attempts() + 1).isEmpty();
    }

    @Scheduled(cron = "${billing.renewal-cancellation.cron:0 * * * * ?}")
    public void reconcile() {
        var due = jdbc.query("""
                SELECT clerk_user_id, subscription_id, invoice_id, attempts
                FROM renewal_cancellation_tasks WHERE next_run_at <= NOW() ORDER BY next_run_at LIMIT 25
                """, (rs, n) -> new Task(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4)));
        for (Task task : due) {
            int claimed = jdbc.update("""
                    UPDATE renewal_cancellation_tasks
                    SET next_run_at = TIMESTAMPADD(MINUTE, 2, CURRENT_TIMESTAMP), attempts = attempts + 1
                    WHERE invoice_id = ? AND attempts = ? AND next_run_at <= NOW()
                    """, task.invoice(), task.attempts());
            if (claimed != 1) continue;
            try {
                billing.getObject().reconcileRenewalCancellation(task);
                jdbc.update("""
                        DELETE FROM renewal_cancellation_tasks
                        WHERE invoice_id = ? AND subscription_id = ? AND clerk_user_id = ? AND attempts = ?
                        """, task.invoice(), task.subscription(), task.user(), task.attempts() + 1);
            } catch (RuntimeException failure) {
                int attempts = task.attempts() + 1;
                String reason = failure.getClass().getSimpleName();
                int changed = jdbc.update("""
                        UPDATE renewal_cancellation_tasks SET last_error = ?,
                            next_run_at = CASE WHEN attempts >= 10 THEN NULL ELSE TIMESTAMPADD(MINUTE, 1, CURRENT_TIMESTAMP) END
                        WHERE invoice_id = ? AND attempts = ?
                        """, reason, task.invoice(), attempts);
                if (changed == 1 && attempts >= 10)
                    log.error("Renewal cancellation requires review: invoice={}, error={}", task.invoice(), reason);
                else if (changed == 1)
                    log.warn("Renewal cancellation pending: invoice={}, attempt={}, error={}", task.invoice(), attempts, reason);
            }
        }
    }
}
