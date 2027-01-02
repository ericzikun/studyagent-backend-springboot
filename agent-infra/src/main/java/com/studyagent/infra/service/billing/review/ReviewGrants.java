package com.studyagent.infra.service.billing.review;

import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.Grants;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Semaphore;

@Repository
class ReviewGrants implements Grants {
    private final JdbcTemplate db;
    private final Semaphore slots = new Semaphore(2);

    ReviewGrants(JdbcTemplate main) {
        // Bound concurrent connection checkouts without changing the billing template's timeout.
        db = new JdbcTemplate(Objects.requireNonNull(main.getDataSource()));
        db.setQueryTimeout(2);
    }

    /** No cache. Evaluate expiration in the DB after acquiring a connection. */
    @Override
    public Set<String> activeRoles(Environment env, String issuer, String subject, String user) {
        if (!slots.tryAcquire()) throw new IllegalStateException("Review authorization busy");
        try {
            return Set.copyOf(db.queryForList("""
                    SELECT g.role_code FROM billing_review_role_grants g
                    JOIN user_profiles u ON u.clerk_user_id = ? AND u.is_active = TRUE
                    WHERE g.environment = ? AND g.access_issuer = ? AND g.access_subject = ?
                      AND g.clerk_user_id = ? AND g.revoked_at_epoch IS NULL
                      AND g.valid_from_epoch <= UNIX_TIMESTAMP()
                      AND (g.valid_until_epoch IS NULL OR g.valid_until_epoch > UNIX_TIMESTAMP())
                    """, String.class, user, env.name(), issuer, subject, user));
        } finally {
            slots.release();
        }
    }
}
