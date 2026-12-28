package com.studyagent.infra.service.billing;

import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import com.studyagent.service.domain.billing.BillingDomainException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Objects;

/** The marker commits before contacting Stripe. Its deletion commits with the order. */
@Component
public class CheckoutCreationGuard {
    public interface Create { Session run() throws StripeException; }
    public interface Lookup { Session find(String customer, String attempt, String session) throws StripeException; }
    private record Attempt(String id, String customer, String session) {}

    private final JdbcTemplate db;
    private final TransactionTemplate independent;

    CheckoutCreationGuard(JdbcTemplate db, PlatformTransactionManager manager) {
        this.db = db;
        independent = new TransactionTemplate(manager);
        independent.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    private Attempt current(String user, String scope) {
        // Do not rely on the caller's repeatable-read snapshot.
        return independent.execute(tx -> db.query("""
                SELECT attempt_id, customer_id, session_id FROM billing_checkout_attempts
                 WHERE clerk_user_id=? AND purchase_scope=?
                """, (rs, row) -> new Attempt(rs.getString(1), rs.getString(2), rs.getString(3)),
                user, scope).stream().findFirst().orElse(null));
    }

    // Call with the user row locked. The follow-up read has to see the last lock holder's commit,
    // including a recovery belonging to a different Stripe subscription.
    void checkMembership(String user, Long allowedRecovery) {
        var active = independent.execute(tx -> db.query("""
                SELECT recovery_id FROM subscription_payment_recovery_replacements
                 WHERE clerk_user_id=? AND active_subscription_key IS NOT NULL
                """, (rs, row) -> rs.getLong(1), user));
        if (active.stream().anyMatch(id -> !id.equals(allowedRecovery))) throw pending();
        verifyPrevious(user, "membership", BillingDomainServiceImpl::findUnconfirmedCheckout);
    }

    private Session verifyPrevious(String user, String scope, Lookup lookup) {
        Attempt prior = current(user, scope);
        if (prior == null) return null;
        Session page;
        try {
            page = lookup.find(prior.customer(), prior.id(), prior.session());
        } catch (StripeException e) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Previous checkout is unverified", e);
        }
        if (page == null || page.getId() == null || page.getId().isBlank()
                || (prior.session() != null && !prior.session().equals(page.getId()))
                || !user.equals(page.getClientReferenceId()) || (!prior.customer().isEmpty() && !prior.customer().equals(page.getCustomer()))
                || page.getMetadata() == null || !prior.id().equals(page.getMetadata().get("checkout_attempt_id"))
                || !"unpaid".equals(page.getPaymentStatus())) {
            throw pending();
        }
        if ("simulation_lab_pass".equals(scope) && "open".equals(page.getStatus())
                && page.getExpiresAt() != null && page.getExpiresAt() > java.time.Instant.now().getEpochSecond()
                && page.getUrl() != null && !page.getUrl().isBlank()) return page;
        if (!"expired".equals(page.getStatus())) throw pending();
        independent.executeWithoutResult(tx -> release(prior.id()));
        return null;
    }

    public Session create(String user, String scope, String customer, String attempt, String key,
                   Create create, Lookup lookup) throws StripeException {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("A writable order transaction is required");
        }
        Session reusable = verifyPrevious(user, scope, lookup);
        if (reusable != null) return reusable;
        try {
            independent.executeWithoutResult(tx -> db.update("""
                    INSERT INTO billing_checkout_attempts
                    (clerk_user_id,purchase_scope,customer_id,attempt_id,request_key) VALUES (?,?,?,?,?)
                    """, user, scope, customer, attempt, key));
        } catch (DuplicateKeyException conflict) {
            throw pending();
        }
        Session page;
        try {
            page = create.run();
        } catch (InvalidRequestException rejected) {
            // An explicit validation rejection creates no page. Timeouts and server errors are uncertain.
            if (Objects.equals(rejected.getStatusCode(), 400) || Objects.equals(rejected.getStatusCode(), 404)) {
                independent.executeWithoutResult(tx -> release(attempt));
            }
            throw rejected;
        } catch (StripeException unknown) {
            throw new BillingDomainException("PAYMENT_PROCESSING", "Checkout creation is unverified", unknown);
        }
        if (page == null || page.getId() == null || page.getId().isBlank()) throw pending();
        independent.executeWithoutResult(tx -> {
            if (db.update("UPDATE billing_checkout_attempts SET session_id=? WHERE attempt_id=?",
                    page.getId(), attempt) != 1) throw pending();
        });
        if (page.getUrl() == null || page.getUrl().isBlank()) throw pending();
        // Simulation has no recharge order. Keep its marker until fulfillment or proven expiry.
        if (!"simulation_lab_pass".equals(scope)) release(attempt);
        return page;
    }

    // An expiry may be the first event that gives us a session id after a lost create response.
    void confirmExpiry(Session page) {
        db.update("""
                DELETE FROM billing_checkout_attempts
                 WHERE clerk_user_id=? AND attempt_id=? AND (session_id IS NULL OR session_id=?)
                   AND (customer_id=? OR (customer_id='' AND purchase_scope='simulation_lab_pass'))
                """, page.getClientReferenceId(), page.getMetadata().get("checkout_attempt_id"),
                page.getId(), page.getCustomer());
    }

    public void finishSimulation(String user, Session page) {
        if (page.getMetadata() == null || page.getMetadata().get("checkout_attempt_id") == null) return;
        db.update("""
                DELETE FROM billing_checkout_attempts
                 WHERE clerk_user_id=? AND purchase_scope='simulation_lab_pass' AND attempt_id=?
                   AND (session_id IS NULL OR session_id=?)
                """, user, page.getMetadata().get("checkout_attempt_id"), page.getId());
    }

    private void release(String attempt) {
        if (db.update("DELETE FROM billing_checkout_attempts WHERE attempt_id=?", attempt) != 1) throw pending();
    }

    private BillingDomainException pending() {
        return new BillingDomainException("PAYMENT_PROCESSING", "The existing checkout must be verified first");
    }
}
