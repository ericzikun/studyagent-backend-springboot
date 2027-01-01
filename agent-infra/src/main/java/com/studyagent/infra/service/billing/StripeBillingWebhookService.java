package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.stripe.Stripe;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.common.datetime.DateTimeFormats;
import com.stripe.exception.StripeException;
import com.stripe.model.Event;
import com.stripe.model.Charge;
import com.stripe.model.Dispute;
import com.stripe.model.CreditNote;
import com.stripe.model.Invoice;
import com.stripe.model.InvoiceLineItem;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Refund;
import com.stripe.model.StripeObject;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.checkout.Session;
import com.stripe.model.testhelpers.TestClock;
import com.stripe.net.RequestOptions;
import com.stripe.param.SubscriptionScheduleReleaseParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.RefundCreateParams;
import com.studyagent.infra.entity.AddonPackageDefEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.StripeWebhookEventEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.StripeWebhookEventMapper;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.service.domain.billing.BillingCheckoutNotifyRequest;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingPaymentFailedNotifyRequest;
import com.studyagent.service.domain.billing.BillingReviewNotifyRequest;
import com.studyagent.service.domain.billing.BillingQuotaGateway;
import com.studyagent.service.domain.billing.BillingRobotNotifyGateway;
import com.studyagent.service.domain.billing.BillingEntitlementPolicy;
import com.studyagent.service.domain.billing.IntroTrialPlans;
import com.studyagent.service.domain.quota.AddonGrantSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;

@Slf4j
@Service
@RequiredArgsConstructor
public class StripeBillingWebhookService {
    enum ManualUpgradeSwitchMode {
        KEEP_BILLING_CYCLE,
        RESET_CYCLE_WITH_TRIAL
    }

    record ManualUpgradeSwitchStrategy(
            ManualUpgradeSwitchMode mode,
            Long trialEndEpoch,
            Long annualStartEpoch
    ) {
        ManualUpgradeSwitchStrategy(ManualUpgradeSwitchMode mode, Long trialEndEpoch) {
            this(mode, trialEndEpoch, null);
        }
    }

    private static final String UPGRADE_ORDER = "manual_upgrade_order_no";
    private static final String ANNUAL_START = "paid_annual_upgrade_start";

    record ManualUpgradeQuoteSnapshot(
            int snapshotVersion,
            String sourceType,
            String sourceInvoiceId,
            String sourceOrderNo,
            String sourcePaymentIntentId,
            String subscriptionLatestInvoiceId,
            Integer currentNetPaidCents,
            Integer carriedCreditCents,
            Integer targetPriceCents,
            Integer creditCents,
            String switchStrategy,
            Integer remainingAnnualMonthsExcludingCurrent,
            String oldPeriodTimeZone,
            LocalDateTime oldPeriodStart,
            LocalDateTime oldPeriodEnd
    ) {
        boolean legacy() {
            return snapshotVersion < 2;
        }
    }

    enum ManualUpgradeValidationKind {
        CONSISTENT,
        CONFIRMED_CHANGED,
        RETRYABLE,
        REVIEW_REQUIRED
    }

    record ManualUpgradeValidation(ManualUpgradeValidationKind kind, String reason) {
        static ManualUpgradeValidation consistent() {
            return new ManualUpgradeValidation(ManualUpgradeValidationKind.CONSISTENT, null);
        }

        static ManualUpgradeValidation changed(String reason) {
            return new ManualUpgradeValidation(ManualUpgradeValidationKind.CONFIRMED_CHANGED, reason);
        }

        static ManualUpgradeValidation retryable(String reason) {
            return new ManualUpgradeValidation(ManualUpgradeValidationKind.RETRYABLE, reason);
        }

        static ManualUpgradeValidation review(String reason) {
            return new ManualUpgradeValidation(ManualUpgradeValidationKind.REVIEW_REQUIRED, reason);
        }
    }

    private static final Set<String> PAID_INVOICE_EVENTS = Set.of(
            "invoice.paid", "invoice.payment_succeeded", "invoice_payment.paid");
    private static final Set<String> SUBSCRIPTION_EVENTS = Set.of(
            "customer.subscription.created",
            "customer.subscription.updated",
            "customer.subscription.deleted",
            "invoice.payment_failed",
            "invoice.payment_action_required"
    );
    private static final Set<String> SUBSCRIPTION_SCHEDULE_EVENTS = Set.of(
            "subscription_schedule.updated",
            "subscription_schedule.released",
            "subscription_schedule.canceled",
            "subscription_schedule.aborted",
            "subscription_schedule.completed"
    );
    private static final Set<String> CHECKOUT_EVENTS = Set.of(
            "checkout.session.completed",
            "checkout.session.expired",
            "checkout.session.async_payment_succeeded",
            "checkout.session.async_payment_failed"
    );
    private static final Set<String> PAYMENT_REVERSAL_EVENTS = Set.of(
            "refund.created", "refund.updated", "refund.failed", "charge.refund.updated",
            "charge.refunded",
            "charge.dispute.created",
            "charge.dispute.funds_withdrawn",
            "charge.dispute.funds_reinstated",
            "charge.dispute.closed",
            "credit_note.created",
            "credit_note.updated",
            "credit_note.voided"
    );
    @org.springframework.beans.factory.annotation.Autowired
    private SubscriptionPaymentRecoveryService paymentRecoveryService;

    @org.springframework.beans.factory.annotation.Autowired
    private SubscriptionRecoveryStripeGateway refundGateway;

    @org.springframework.beans.factory.annotation.Autowired
    private CheckoutCreationGuard checkoutGuard;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SubscriptionPaymentRecoveryMapper subscriptionPaymentRecoveryMapper;

    private final StripeWebhookEventMapper webhookEventMapper;
    private final UserSubscriptionMapper userSubscriptionMapper;
    private final SubscriptionPlanMapper subscriptionPlanMapper;
    private final AddonPackageDefMapper addonPackageDefMapper;
    private final RechargeOrderMapper rechargeOrderMapper;
    private final AnalyticsService analyticsService;
    private final ObjectProvider<BillingQuotaGateway> quotaGatewayProvider;
    private final ObjectProvider<BillingRobotNotifyGateway> billingRobotNotifyGatewayProvider;
    private final ObjectProvider<BillingDomainService> billingDomainServiceProvider;
    private final PlatformTransactionManager transactionManager;
    private final BillingPricingService pricingService;
    private final ZonePricingSelectionService zonePricing;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.studyagent.infra.service.simulation.SimulationPassService simulationPassService;

    @Value("${billing.payment-grace-days:3}")
    private int paymentGraceDays = 3;

    @Value("${billing.webhook-retry.max-attempts:8}")
    private int webhookRetryMaxAttempts = 8;

    @Value("${billing.webhook-retry.processing-timeout-minutes:5}")
    private long webhookProcessingTimeoutMinutes = 5L;

    public boolean supports(Event event) {
        if (Set.of("invoice.finalized","invoice.voided","invoice.marked_uncollectible","customer.updated","customer.subscription.trial_will_end").contains(event.getType())) return true;
        if (PAID_INVOICE_EVENTS.contains(event.getType()) || SUBSCRIPTION_EVENTS.contains(event.getType())) {
            return true;
        }
        if (SUBSCRIPTION_SCHEDULE_EVENTS.contains(event.getType())) {
            return true;
        }
        if (PAYMENT_REVERSAL_EVENTS.contains(event.getType())) {
            return true;
        }
        if (!CHECKOUT_EVENTS.contains(event.getType())) {
            return false;
        }
        Session session = resolve(event, Session.class);
        if (session == null || session.getMetadata() == null) {
            return false;
        }
        String purchaseType = session.getMetadata().get("purchase_type");
        return "subscription".equals(purchaseType)
                || IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(purchaseType)
                || IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE.equals(purchaseType)
                || "addon".equals(purchaseType)
                || "study_pass".equals(purchaseType)
                || com.studyagent.infra.service.simulation.SimulationPassService.PURCHASE_TYPE.equals(purchaseType)
                || "subscription_upgrade_manual".equals(purchaseType)
                || "subscription_replacement".equals(purchaseType);
    }

    public boolean process(Event event) {
        receive(event);
        var row = webhookEventMapper.selectById(event.getId());
        return row != null && processInbox(row, event);
    }

    private boolean processInbox(StripeWebhookEventEntity row, Event delivery) {
        if (!claim(row)) return false;
        int attempt = row.getAttemptCount() + 1;
        try {
            Event event = validatedDelivery(row, delivery);
            if (paymentRecoveryService == null || !paymentRecoveryService.tryProcessEvent(event)) {
                VerifiedRefund refund = prepareRefund(event);
                DisputeReceipt dispute = event.getType().startsWith("charge.dispute.") ? verifyDisputeDelivery(event) : null;
                verifySimulationPayment(event);
                checkTrialCheckout(event);
                var verifiedPayment = verifyUnissuedPayment(event);
                TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                if (refund != null || event.getType().startsWith("charge.dispute.")
                        || "customer.subscription.updated".equals(event.getType())
                        || "customer.subscription.created".equals(event.getType())
                        || "checkout.session.completed".equals(event.getType())
                        || "checkout.session.async_payment_succeeded".equals(event.getType())
                        || PAID_INVOICE_EVENTS.contains(event.getType()) || "invoice.payment_failed".equals(event.getType())
                        || "invoice.payment_action_required".equals(event.getType()) || "checkout.session.expired".equals(event.getType())) {
                    // Invoices must see the order, quota and ledger committed during a user lock wait.
                    // On expiry, deleting an absent attempt under REPEATABLE READ can gap-lock
                    // a different checkout's independent INSERT, even for an unrelated user.
                    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
                }
                try {
                    if (refund != null) transaction.executeWithoutResult(status -> applyVerifiedRefund(event.getId(), refund));
                    else handleChecked(transaction, event, null, verifiedPayment, dispute);
                } catch (BillingDomainServiceImpl.StudyPaymentCheckRequired needed) {
                    // The first transaction rolled back before granting or canceling anything.
                    verifyNoRefund(needed.invoiceId, needed.payment);
                    checkProductDisputes(needed.payment);
                    transaction.executeWithoutResult(status -> {
                        recheckProductPayment(needed.invoiceId, needed.payment);
                        var service = billingDomainServiceProvider.getIfAvailable();
                        if (service == null || !service.syncStudyPassSubscription(
                                needed.subscriptionId, needed.invoiceId, needed.payment))
                            throw new ReviewRequiredException("Study Pass binding changed: " + needed.invoiceId);
                        recheckProductPayment(needed.invoiceId, needed.payment);
                    });
                } catch (NeedFinalPaymentCheck needed) {
                    // The invoice acquired a payment while waiting for the membership lock.
                    // Roll back, check that exact receipt outside the transaction and bind
                    // the second pass to it. A second change cannot authorize a grant.
                    CheckedInvoice checked = needed.receipt;
                    verifyNoRefund(checked.invoice(), checked.payment());
                    handleChecked(transaction, event, null, checked, dispute);
                } catch (NeedInvoiceCheck needed) {
                    // No external mutation precedes this signal. Release the user lock
                    // for the Stripe read, then re-lock and compare the actual invoice.
                    var checked = checkRemoteInvoice(needed.invoice, needed.subscription, true);
                    try {
                        handleChecked(transaction, event, checked, verifiedPayment, dispute);
                    } catch (UnsettledProjection pending) {
                        // An active contract can lead settlement. Roll back any tentative
                        // link. A paid Checkout still needs its own side effects on retry.
                        if (!event.getType().startsWith("customer.subscription.")) throw pending;
                        log.info("Keep prior membership until settlement: event={}, invoice={}",
                                event.getId(), checked.invoice());
                    }
                }
                if (dispute != null && "lost".equals(dispute.live().getStatus())) {
                    throw new ReviewRequiredException("Lost dispute needs settlement review: " + dispute.live().getId());
                }
            }
            return markSucceeded(row, attempt);
        } catch (ReviewRequiredException | SubscriptionPaymentRecoveryService.ReplacementReviewRequiredException
                 | SubscriptionPaymentRecoveryService.FinancialReviewRequiredException
                 | com.studyagent.infra.service.AddonGrantServiceImpl.DisputeReviewRequiredException
                 | BillingDomainServiceImpl.TrialConflictReviewRequired
                 | BillingDomainServiceImpl.StudyPaymentReviewRequired e) {
            markReviewRequired(row, attempt, e.getMessage());
            return false;
        } catch (RuntimeException e) {
            markFailed(row, attempt, e);
            throw e;
        }
    }

    private Event validatedDelivery(StripeWebhookEventEntity row, Event delivery) {
        Event event = delivery == null ? storedEvent(row) : delivery;
        String objectId = verifiedObjectId(row, event);
        // Older inbox rows often lack the index. Compare a redelivery with the retained
        // object before dispatch, without rewriting the original payload or history.
        String expected = row.getObjectId();
        if (delivery != null && !hasText(expected) && row.getPayloadJson() != null) {
            expected = verifiedObjectId(row, storedEvent(row));
        }
        if (hasText(expected) && !expected.equals(objectId)) {
            throw new ReviewRequiredException("Stripe object changed for the same event");
        }
        return event;
    }

    private Event storedEvent(StripeWebhookEventEntity row) {
        try {
            return com.stripe.net.ApiResource.GSON.fromJson(row.getPayloadJson(), Event.class);
        } catch (RuntimeException malformed) {
            throw new ReviewRequiredException("Invalid stored Stripe event payload");
        }
    }

    private String verifiedObjectId(StripeWebhookEventEntity row, Event event) {
        if (event == null || !Objects.equals(row.getEventId(), event.getId())
                || !Objects.equals(row.getEventType(), event.getType())) {
            throw new ReviewRequiredException("Stripe event does not match its inbox record");
        }
        String id = resolveObjectId(event);
        if (id == null) throw new ReviewRequiredException("Missing or conflicting Stripe event object");
        return id;
    }

    private void handleChecked(TransactionTemplate transaction, Event event, CheckedInvoice projection,
                               CheckedInvoice payment, DisputeReceipt dispute) {
        if (dispute != null && dispute.orderId() == null) {
            fulfillWonInvoice(transaction, dispute);
            return;
        }
        try {
            runChecked(transaction, event, projection, payment, dispute);
        } catch (NewDisputeDuringGrant retry) {
            // The first transaction rolled back. Resolve the new evidence outside all locks.
            runChecked(transaction, event, projection, payment, dispute);
        } catch (NeedHistoricalReceipt needed) {
            // Re-read outside the membership transaction. Then repeat classification
            // under the lock, including ownership, period, refund and dispute checks.
            Invoice settled = refundGateway.readInvoiceHeader(needed.invoice);
            if (settled == null || !needed.invoice.equals(settled.getId())
                    || !"paid".equals(settled.getStatus()) || hasUnsettledEvidence(settled)
                    || Boolean.TRUE.equals(settled.getPaidOutOfBand())
                    || !"subscription_cycle".equals(settled.getBillingReason())
                    || !needed.payment.equals(settled.getPaymentIntent())
                    || !needed.subscription.equals(resolveInvoiceSubscriptionId(settled)))
                throw new ReviewRequiredException("Historical invoice not settled: " + needed.invoice);
            verifyNoRefund(needed.invoice, needed.payment);
            runChecked(transaction, event, projection,
                    new CheckedInvoice(settled, needed.subscription, false).verifiedHistory(settled), dispute);
        }
    }

    private void runChecked(TransactionTemplate transaction, Event event, CheckedInvoice projection,
                            CheckedInvoice payment, DisputeReceipt dispute) {
        var receipt = projection != null ? projection : payment;
        var clearance = checkInvoiceDisputes(receipt, event);
        String review = transaction.execute(status -> {
            try {
                recheckReversals(receipt, clearance);
                handle(event, subscription -> {
                    if (projection != null) requireOrdinaryWin(clearance.checked(), subscription);
                    checkProjection(subscription, projection);
                }, projection == null ? clearance.checked() : payment, dispute);
                recheckReversals(receipt, clearance);
                return null;
            } catch (HistoricalRenewalRecorded recorded) {
                // Only the receipt was persisted. Commit it before marking the inbox for review.
                recheckReversals(receipt, clearance);
                return recorded.getMessage();
            }
        });
        if (review != null) throw new ReviewRequiredException(review);
    }

    private static final class NeedHistoricalReceipt extends RuntimeException {
        final String invoice, payment, subscription;
        NeedHistoricalReceipt(Invoice bill, String subscription) {
            this.invoice = bill.getId();
            this.payment = bill.getPaymentIntent();
            this.subscription = subscription;
        }
    }

    static final String HISTORICAL_RENEWAL_REVIEW = "historical_renewal_unverified_grant";

    private static final class HistoricalRenewalRecorded extends RuntimeException {
        HistoricalRenewalRecorded(String id) { super("Historical renewal needs fulfillment review: " + id); }
    }

    private void handle(Event event, Consumer<Subscription> guard) {
        handle(event, guard, null, null);
    }

    private void handle(Event event, Consumer<Subscription> guard, CheckedInvoice verifiedPayment, DisputeReceipt receipt) {
        switch (event.getType()) {
            case "checkout.session.completed", "checkout.session.async_payment_succeeded" -> handleCheckoutCompleted(
                    event.getId(), event.getType(), resolveRequired(event, Session.class), guard);
            case "checkout.session.async_payment_failed" -> handleCheckoutAsyncPaymentFailed(
                    event.getType(), resolveRequired(event, Session.class));
            case "checkout.session.expired" -> handleCheckoutExpired(
                    event.getId(), event.getType(), resolveRequired(event, Session.class));
            case "customer.subscription.created", "customer.subscription.updated" ->
                    syncSubscription(event, false, false, guard);
            case "customer.subscription.deleted" -> syncSubscription(event, true, false, guard);
            case "subscription_schedule.updated", "subscription_schedule.released",
                    "subscription_schedule.canceled", "subscription_schedule.aborted",
                    "subscription_schedule.completed" ->
                    handleSubscriptionScheduleEvent(resolveRequired(event, SubscriptionSchedule.class));
            case "invoice.paid", "invoice.payment_succeeded" -> {
                JsonObject raw = invoiceEventData(event);
                Invoice invoice = resolveRequired(event, Invoice.class);
                String subscriptionId = resolveInvoiceSubscriptionId(raw);
                // Older event versions can omit settlement flags. A contradictory snapshot
                // cannot become current by retrying the same immutable payload.
                if (hasUnsettledEvidence(invoice)) {
                    Invoice settled = readSettledInvoice(invoice.getId());
                    if ((hasText(subscriptionId) && !subscriptionId.equals(resolveInvoiceSubscriptionId(settled)))
                            || (hasText(invoice.getCustomer()) && !invoice.getCustomer().equals(settled.getCustomer()))
                            || (hasText(invoice.getCurrency()) && !invoice.getCurrency().equalsIgnoreCase(settled.getCurrency()))) {
                        throw new ReviewRequiredException("Conflicting settled invoice: " + invoice.getId());
                    }
                    rejectLostCashEvidence(settled, invoice.getAmountPaid(), invoice.getPaymentIntent());
                    handleInvoicePaid(settled, subscriptionId, event.getCreated(), settled.getRawJsonObject(), verifiedPayment);
                } else {
                    handleInvoicePaid(invoice, subscriptionId, event.getCreated(), raw, verifiedPayment);
                }
            }
            case "invoice_payment.paid" -> handleInvoicePaymentPaid(event, verifiedPayment);
            case "invoice.payment_failed", "invoice.payment_action_required" ->
                    handleInvoiceFailed(
                            event.getId(),
                            resolveRequired(event, Invoice.class),
                            event.getType(),
                            resolveInvoiceSubscriptionId(event),
                            event.getCreated());
            case "refund.created", "refund.updated", "refund.failed", "charge.refund.updated" -> {
                // Recovery already handled its own receipts. A failed transfer outside
                // that flow needs review, never a second refund or automatic re-grant.
                String status = readString(invoiceEventData(event), "status");
                if ("refund.failed".equals(event.getType()) || "failed".equals(status) || "canceled".equals(status)) {
                    throw new ReviewRequiredException("Verify unsuccessful refund: " + resolveObjectId(event));
                }
            }
            case "charge.refunded" -> throw new IllegalStateException("Missing verified refund");
            case "charge.dispute.created", "charge.dispute.funds_withdrawn",
                    "charge.dispute.funds_reinstated", "charge.dispute.closed" ->
                    handleChargeDispute(
                            event.getId(),
                            event.getType(),
                            resolveRequired(event, Dispute.class), receipt);
            case "credit_note.created", "credit_note.updated", "credit_note.voided" ->
                    handleCreditNote(
                            event.getId(),
                            event.getType(),
                            resolveRequired(event, CreditNote.class));
            default -> log.info("Ignored Stripe billing event: {}", event.getType());
        }
    }

    private record VerifiedRefund(Charge charge, RechargeOrderEntity order, Set<String> receipts) {}

    // A pending transfer can already set charge.refunded=true. Never decide entitlement
    // from that counter alone. Read all receipts before opening the local transaction.
    private VerifiedRefund prepareRefund(Event event) {
        boolean primary = "charge.refunded".equals(event.getType());
        if (!primary && !"refund.updated".equals(event.getType()) && !"refund.created".equals(event.getType())
                && !"refund.failed".equals(event.getType()) && !"charge.refund.updated".equals(event.getType())) return null;
        JsonObject raw = invoiceEventData(event);
        boolean failed = "refund.failed".equals(event.getType()) || "failed".equals(readString(raw, "status"));
        if (!primary && !failed && ("refund.created".equals(event.getType())
                || !"succeeded".equals(readString(raw, "status")))) return null;
        String id = readString(raw, primary ? "id" : "charge");
        String payment = readString(raw, "payment_intent");
        String currency = readString(raw, "currency");
        if (!hasText(id) || !hasText(payment)) throw new ReviewRequiredException("Unbound refund event");
        Charge original = primary ? resolveRequired(event, Charge.class) : null;
        RechargeOrderEntity sale = primary ? resolveRefundOrder(original) : null;
        if (!hasText(currency)) throw new ReviewRequiredException("Refund currency missing: " + id);
        Charge charge = refundGateway.readCharge(id);
        if (charge == null || !id.equals(charge.getId()) || !payment.equals(charge.getPaymentIntent())
                || !currency.equalsIgnoreCase(charge.getCurrency()) || !"succeeded".equals(charge.getStatus())
                || !Boolean.TRUE.equals(charge.getCaptured()) || !Boolean.TRUE.equals(charge.getPaid())
                || charge.getAmount() == null || charge.getAmount() <= 0
                || !charge.getAmount().equals(charge.getAmountCaptured())
                || (primary && (!charge.getAmount().equals(original.getAmount())
                    || original.getAmountRefunded() == null || original.getAmountRefunded() <= 0
                    || original.getAmountRefunded() > charge.getAmount()
                    || (hasText(original.getInvoice()) && !original.getInvoice().equals(charge.getInvoice()))
                    || !Objects.equals(charge.getCustomer(), original.getCustomer())))) {
            throw new ReviewRequiredException("Refund charge mismatch: " + id);
        }
        if (!primary) sale = resolveRefundOrder(charge);
        if (sale.getId() == null || !hasText(sale.getClerkUserId()) || !matchesCharge(sale, charge)) {
            throw new ReviewRequiredException("Refund sale mismatch: " + id);
        }
        var receipts = refundGateway.listChargeRefunds(id);
        String expected = primary ? null : resolveObjectId(event);
        SubscriptionPaymentRecoveryService.RefundTotals totals;
        try {
            totals = SubscriptionPaymentRecoveryService.confirmedRefunds(charge, expected, receipts);
        } catch (IllegalStateException inconsistent) {
            throw new ReviewRequiredException("Conflicting refund receipts: " + id);
        }
        if (failed || !totals.failed().isEmpty() || (!primary && !Objects.equals(
                totals.succeeded().get(expected), readLong(raw,"amount")))) {
            reviewReturnedAddon(sale, charge, receipts, expected, primary ? null : readLong(raw, "amount"));
            throw new ReviewRequiredException("Verify failed or changed refund: " + id);
        }
        if ("PENDING".equals(totals.state())) {
            throw new IllegalStateException("Refund still pending: " + id);
        }
        if (totals.confirmed() <= 0 || !Objects.equals(charge.getAmountRefunded(), totals.confirmed())
                || !Objects.equals(charge.getRefunded(), "FULL".equals(totals.state()))) {
            throw new ReviewRequiredException("Unverified refund total: " + id);
        }
        return new VerifiedRefund(charge, sale, Set.copyOf(totals.succeeded().keySet()));
    }

    // The first full refund already reversed this grant. A later return changes
    // the financial review state only; it must never grant quota or send money.
    private void reviewReturnedAddon(RechargeOrderEntity sale, Charge charge, List<Refund> receipts,
                                     String refundId, Long refundAmount) {
        if (!"addon".equals(sale.getOrderType()) || receipts.size() != 1
                || !Long.valueOf(0).equals(charge.getAmountRefunded()) || !Boolean.FALSE.equals(charge.getRefunded())
                || !hasText(charge.getCustomer()) || !hasText(charge.getInvoice())) return;
        Refund receipt = receipts.get(0);
        if (!"failed".equals(receipt.getStatus()) || !hasText(receipt.getFailureBalanceTransaction())
                || !receipt.getAmount().equals(charge.getAmount())
                || (refundId != null && (!refundId.equals(receipt.getId()) || !receipt.getAmount().equals(refundAmount)))) return;

        // Commit the order hold before processInbox records the event as review_required.
        // Throwing the review exception inside this transaction would roll the hold back.
        var tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            var owner = userSubscriptionMapper.selectByUserForUpdate(sale.getClerkUserId());
            if (owner == null || !charge.getCustomer().equals(owner.getStripeCustomerId())) return;
            var locked = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, sale.getId()).last("FOR UPDATE"));
            if (locked == null || !"addon".equals(locked.getOrderType()) || !"refunded".equals(locked.getStatus())
                    || !charge.getId().equals(locked.getFailureReason()) || !matchesCharge(locked, charge)
                    || !charge.getInvoice().equals(locked.getStripeInvoiceId()) || locked.getPaidAt() == null
                    || !sale.getClerkUserId().equals(locked.getClerkUserId()) || !hasText(locked.getAddonCode())
                    || !Objects.equals(sale.getAddonCode(), locked.getAddonCode())
                    || !Objects.equals(sale.getStripeSessionId(), locked.getStripeSessionId())
                    || !locked.getId().equals(resolveRefundOrder(charge).getId())) return;
            String adjustment = "charge:" + charge.getId() + ":" + charge.getAmount();
            if (rechargeOrderMapper.countReversedAddonReceipts(locked.getId(), adjustment, "addon-refund:" + adjustment) != 1) return;
            int updated = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, locked.getId())
                    .eq(RechargeOrderEntity::getStatus, "refunded")
                    .eq(RechargeOrderEntity::getFailureReason, charge.getId())
                    .set(RechargeOrderEntity::getStatus, "review_required")
                    .set(RechargeOrderEntity::getFailureReason, RETURNED_ADDON + receipt.getId())
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
            if (updated != 1) throw new IllegalStateException("Returned add-on refund review was not recorded");
        });
    }

    private static final String RETURNED_ADDON = "checkout_refund_returned:";

    // Some older deliveries have no object_id index. Match their retained object
    // exactly, without treating malformed payloads or a different refund as proof.
    private void matchRefundObject(LambdaQueryWrapper<StripeWebhookEventEntity> query, Set<String> ids) {
        String placeholders = java.util.stream.IntStream.range(0, ids.size())
                .mapToObj(i -> "{" + i + "}").collect(java.util.stream.Collectors.joining(","));
        query.and(q -> q.in(StripeWebhookEventEntity::getObjectId, ids)
                        .or().isNull(StripeWebhookEventEntity::getObjectId)
                        .or().eq(StripeWebhookEventEntity::getObjectId, ""))
                .apply("CAST(COALESCE(NULLIF(object_id,''),JSON_UNQUOTE(JSON_EXTRACT("
                        + "IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.id'))) AS BINARY)"
                        + " IN (" + placeholders + ")", ids.toArray());
    }

    private void applyVerifiedRefund(String eventId, VerifiedRefund evidence) {
        var sale = evidence.order();
        var charge = evidence.charge();
        var owner = userSubscriptionMapper.selectByUserForUpdate(sale.getClerkUserId());
        var current = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, sale.getId()).last("LIMIT 1 FOR UPDATE"));
        if (current == null || !Objects.equals(current.getClerkUserId(), sale.getClerkUserId())
                || !Objects.equals(current.getOrderType(), sale.getOrderType())
                || !matchesCharge(current, charge)
                || (owner != null && hasText(owner.getStripeCustomerId()) && hasText(charge.getCustomer())
                    && !owner.getStripeCustomerId().equals(charge.getCustomer()))
                || (hasText(current.getStripeInvoiceId()) && hasText(charge.getInvoice())
                    && !current.getStripeInvoiceId().equals(charge.getInvoice()))
                || !Objects.equals(current.getStripeSubscriptionId(), sale.getStripeSubscriptionId())
                || !Objects.equals(current.getStripeInvoiceId(), sale.getStripeInvoiceId())
                || !Objects.equals(resolveRefundOrder(charge).getId(), current.getId())) {
            throw new ReviewRequiredException("Refund order changed: " + charge.getId());
        }
        // Stripe was read before taking this lock. A failure for one of the very
        // same refunds may have arrived since, even while this event was in flight.
        var conflicts = webhookEventMapper.selectList(new LambdaQueryWrapper<StripeWebhookEventEntity>()
                .ne(StripeWebhookEventEntity::getEventId, eventId)
                .and(scope -> scope
                        .and(q -> q.and(ids -> matchRefundObject(ids, evidence.receipts()))
                                .in(StripeWebhookEventEntity::getEventType, "refund.failed", "refund.created",
                                        "refund.updated", "charge.refund.updated")
                                .and(s -> s.eq(StripeWebhookEventEntity::getEventType, "refund.failed")
                                        .or().eq(StripeWebhookEventEntity::getStatus, "review_required")
                                        // A signed update is durable before the worker releases the user
                                        // lock and marks its inbox row for review.
                                        .or().apply("JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),"
                                                + " payload_json, NULL), '$.data.object.status')) IN ('failed','canceled')")))
                        .or(q -> q.and(ids -> matchRefundObject(ids, Set.of(charge.getId())))
                                .eq(StripeWebhookEventEntity::getEventType, "charge.refunded")
                                .eq(StripeWebhookEventEntity::getStatus, "review_required")))
                .last("LIMIT 1 FOR UPDATE"));
        if (!conflicts.isEmpty()) {
            throw new ReviewRequiredException("Newer refund conflict: " + charge.getId());
        }
        if ("refunded".equals(current.getStatus())) return;
        if ("disputed".equals(current.getStatus())) {
            throw new ReviewRequiredException("Refund during open dispute: " + charge.getId());
        }
        handleChargeRefunded(eventId, charge);
    }

    private void handleChargeRefunded(String stripeEventId, Charge charge) {
        if (!hasText(charge.getPaymentIntent())
                || charge.getAmount() == null
                || charge.getAmountRefunded() == null
                || charge.getAmountRefunded() <= 0) {
            throw new IllegalStateException("Invalid charge.refunded payload: " + charge.getId());
        }
        RechargeOrderEntity order = resolveRefundOrder(charge);
        if (isOrderType(order,"addon","study_pass")) {
            if (hasText(order.getClerkUserId())) userSubscriptionMapper.selectByUserForUpdate(order.getClerkUserId());
            var locked = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId,order.getId()).last("LIMIT 1 FOR UPDATE"));
            if (locked == null || !Objects.equals(locked.getClerkUserId(),order.getClerkUserId())
                    || !Objects.equals(locked.getOrderType(),order.getOrderType())
                    || !charge.getPaymentIntent().equals(locked.getStripePaymentIntentId()))
                throw new ReviewRequiredException("Refund order changed: " + charge.getId());
            if (CheckoutRefundEvidence.protectedReceipt(locked)) return;
            order = locked;
        }
        if ("refunded".equals(order.getStatus()) && isOrderType(order, "subscription_upgrade_manual",
                "subscription_initial", "subscription_renewal", "subscription_upgrade", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)) {
            // The event contains the cumulative total at creation, which can be stale.
            return;
        }
        long cumulativeRefund = Math.min(charge.getAmountRefunded(), charge.getAmount());
        boolean fullRefund = cumulativeRefund >= charge.getAmount();
        if ("study_pass".equals(order.getOrderType())) {
            if (!fullRefund) {
                if (!"review_required".equals(order.getStatus())) {
                    markOrderReviewRequired(order, stripeEventId, "charge.refunded", charge.getId(),
                            "study_pass_partial_refund:" + charge.getId());
                }
                return;
            }
            BillingDomainService service = billingDomainServiceProvider.getIfAvailable();
            if (service == null) throw new IllegalStateException("Study Pass billing service unavailable");
            service.revokeStudyPassPayment(charge.getPaymentIntent());
            updateOrderRefundState(order, "refunded", charge.getId());
            return;
        }
        if ("addon".equals(order.getOrderType())) {
            quotaGateway().adjustAddonForRefund(
                    charge.getPaymentIntent(),
                    "charge:" + charge.getId() + ":" + cumulativeRefund,
                    cumulativeRefund,
                    charge.getAmount());
            updateOrderRefundState(order, fullRefund ? "refunded" : "partially_refunded", charge.getId());
            return;
        }
        // A partial refund must not replace a different open review or re-notify on sibling events.
        if (!fullRefund && "review_required".equals(order.getStatus())) return;
        if (fullRefund && cancelCurrentSubscriptionForRefund(order, charge)) {
            updateOrderRefundState(order, "refunded", "subscription_full_refund:" + charge.getId());
            return;
        }
        markOrderReviewRequired(
                order,
                stripeEventId,
                "charge.refunded",
                charge.getId(),
                "subscription_refund:" + charge.getId());
    }

    private RechargeOrderEntity resolveRefundOrder(Charge charge) {
        List<RechargeOrderEntity> matches = rechargeOrderMapper.selectList(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripePaymentIntentId, charge.getPaymentIntent())
                        .last("LIMIT 3"));
        if (matches.size() == 1 && !"failed".equals(matches.get(0).getStatus())) return matches.get(0);
        // The old recharge handler also inserted a failure for a declined upgrade.
        // Only ignore that exact non-payment. Never pick the first of multiple sales.
        if (matches.size() == 2) {
            int failedIndex = isUnpaidLegacyFailure(matches.get(0)) ? 0 : 1;
            RechargeOrderEntity failed = matches.get(failedIndex);
            RechargeOrderEntity upgrade = matches.get(1 - failedIndex);
            if (isOrderType(upgrade, "subscription_upgrade_manual")
                    && ("completed".equals(upgrade.getStatus()) || "refunded".equals(upgrade.getStatus()))
                    && upgrade.getPaidAt() != null && hasText(upgrade.getStripeSubscriptionId())
                    && isUnpaidLegacyFailure(failed)
                    && hasText(upgrade.getClerkUserId()) && upgrade.getClerkUserId().equals(failed.getClerkUserId())
                    && matchesCharge(upgrade, charge) && matchesCharge(failed, charge)) {
                return upgrade;
            }
        }
        throw new ReviewRequiredException("Expected one billing order for refunded charge: " + charge.getId());
    }

    private boolean isUnpaidLegacyFailure(RechargeOrderEntity order) {
        return isOrderType(order, "legacy_recharge") && "failed".equals(order.getStatus())
                && order.getPaidAt() == null && !hasText(order.getStripeSessionId())
                && !hasText(order.getStripeInvoiceId()) && !hasText(order.getStripeSubscriptionId())
                && "unknown".equals(order.getPackageCode()) && Long.valueOf(0L).equals(order.getQuotaAmount());
    }

    private boolean matchesCharge(RechargeOrderEntity order, Charge charge) {
        return charge.getPaymentIntent().equals(order.getStripePaymentIntentId())
                && order.getPriceCents() != null && order.getPriceCents().longValue() == charge.getAmount()
                && hasText(charge.getCurrency()) && charge.getCurrency().equalsIgnoreCase(order.getCurrency());
    }

    private boolean cancelCurrentSubscriptionForRefund(
            RechargeOrderEntity order,
            Charge charge) {
        boolean manualUpgrade = "subscription_upgrade_manual".equals(order.getOrderType());
        if (!hasText(order.getStripeSubscriptionId())
                || (!manualUpgrade && !hasText(order.getStripeInvoiceId()))) {
            return false;
        }
        UserSubscriptionEntity current = userSubscriptionMapper.selectByUserForUpdate(order.getClerkUserId());
        if (current == null
                || !order.getStripeSubscriptionId().equals(current.getStripeSubscriptionId())) {
            return false;
        }
        if (!ownsCurrentPayment(order, current, charge)
                || (manualUpgrade && !ownsCurrentUpgrade(order, current))
                || (!manualUpgrade && !ownsCurrentInvoice(order, current))) {
            return false;
        }
        try {
            Subscription remote = retrieveStripeSubscription(order.getStripeSubscriptionId());
            if (remote == null
                    || !matchesRemotePayment(current, remote, charge)
                    || (!manualUpgrade && !order.getStripeInvoiceId().equals(remote.getLatestInvoice()))) {
                return false;
            }
            Subscription canceled = "canceled".equals(remote.getStatus())
                    ? remote
                    : cancelStripeSubscription(remote);
            if (canceled == null || !"canceled".equals(canceled.getStatus())) {
                throw new IllegalStateException(
                        "Stripe subscription was not canceled after full refund: " + remote.getId());
            }
        } catch (StripeException e) {
            throw new IllegalStateException(
                    "Cancel current subscription for refund failed: " + charge.getId(), e);
        }
        quotaGateway().clearPlanQuota(
                order.getClerkUserId(),
                order.getStripeSubscriptionId(),
                manualUpgrade ? order.getTargetPlanCode() : order.getPlanCode(),
                "refund:" + charge.getId() + ":plan");
        quotaGateway().pauseAddons(
                order.getClerkUserId(),
                order.getStripeSubscriptionId(),
                "refund:" + charge.getId() + ":addons");
        current.setStatus("canceled");
        current.setUpdatedAt(LocalDateTime.now());
        normalizeDeletedSubscriptionState(current);
        updateSubscriptionEntity(current, true);
        return true;
    }

    private boolean ownsCurrentPayment(RechargeOrderEntity order, UserSubscriptionEntity current, Charge charge) {
        return "completed".equals(order.getStatus())
                && hasText(order.getClerkUserId()) && order.getClerkUserId().equals(current.getClerkUserId())
                && hasText(charge.getCustomer()) && charge.getCustomer().equals(current.getStripeCustomerId())
                && charge.getPaymentIntent().equals(order.getStripePaymentIntentId())
                && Boolean.TRUE.equals(charge.getRefunded()) && charge.getAmount() > 0
                && charge.getAmount().equals(charge.getAmountRefunded())
                && order.getPriceCents() != null && order.getPriceCents().longValue() == charge.getAmount()
                && hasText(order.getCurrency()) && order.getCurrency().equalsIgnoreCase(charge.getCurrency())
                && current.getPaymentRecoveryId() == null && !hasText(current.getPendingUpgradeOrderNo())
                && ("active".equals(current.getStatus()) || "trialing".equals(current.getStatus()))
                && current.getCurrentPeriodStart() != null && current.getCurrentPeriodEnd() != null;
    }

    private boolean ownsCurrentInvoice(RechargeOrderEntity order, UserSubscriptionEntity current) {
        // latest_invoice may still point at the original invoice after a standalone Checkout.
        return isOrderType(order, "subscription_initial", "subscription_renewal", "subscription_upgrade",
                        IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)
                && hasText(order.getPlanCode()) && order.getPlanCode().equals(current.getPlanCode())
                && ownsGrantSource(order, current)
                && rechargeOrderMapper.countOtherTransfers(order.getClerkUserId(), order.getStripeSubscriptionId(),
                        Objects.toString(order.getOrderNo(), ""), order.getStripeInvoiceId()) == 0;
    }

    private boolean ownsGrantSource(RechargeOrderEntity order, UserSubscriptionEntity current) {
        if (hasText(order.getBizContext()) && order.getBizContext().contains("\"refresh_grant\"")) {
            return RefreshGrantReceipt.owns(rechargeOrderMapper, order, current);
        }
        return order.getStripeInvoiceId().equals(rechargeOrderMapper.selectCurrentGrantInvoiceId(
                order.getClerkUserId(), order.getStripeSubscriptionId()));
    }

    private boolean ownsCurrentUpgrade(RechargeOrderEntity order, UserSubscriptionEntity current) {
        return hasText(order.getOrderNo())
                && hasText(order.getTargetPlanCode()) && order.getTargetPlanCode().equals(current.getPlanCode())
                && "UTC".equals(current.getCurrentPeriodTimeZone())
                && order.getUpgradeEffectiveAt() != null && order.getUpgradeEffectiveAt().equals(current.getCurrentPeriodStart())
                && current.getCurrentPeriodEnd().isAfter(current.getCurrentPeriodStart())
                && order.getOrderNo().equals(rechargeOrderMapper.selectCurrentUpgradeOrderNo(
                        order.getClerkUserId(), order.getStripeSubscriptionId()));
    }

    private boolean matchesRemotePayment(UserSubscriptionEntity current, Subscription remote, Charge charge) {
        if (!current.getStripeSubscriptionId().equals(remote.getId())
                || !current.getStripeCustomerId().equals(remote.getCustomer())
                || !charge.getCurrency().equalsIgnoreCase(remote.getCurrency())
                // A prior attempt may have canceled remotely and rolled back locally.
                || !("active".equals(remote.getStatus()) || "trialing".equals(remote.getStatus())
                    || "canceled".equals(remote.getStatus()))
                || BillingPeriodTimes.verifiedZone(current, resolveSubscriptionPeriodStart(remote),
                        resolveSubscriptionPeriodEnd(remote)) == null
                || remote.getItems() == null || remote.getItems().getData() == null
                || remote.getItems().getData().size() != 1 || Boolean.TRUE.equals(remote.getItems().getHasMore())) {
            return false;
        }
        var item = remote.getItems().getData().get(0);
        if (item == null || item.getPrice() == null || !hasText(item.getPrice().getId())) return false;
        try {
            return current.getPlanCode().equals(resolveSubscriptionPlan(remote).plan().getPlanCode());
        } catch (IllegalStateException unknownPrice) {
            return false;
        }
    }

    private void updateOrderRefundState(RechargeOrderEntity order, String status, String reason) {
        updateOrderRefundState(order, status, reason, false);
    }

    private int updateOrderRefundState(RechargeOrderEntity order, String status, String reason, boolean guardFullRefund) {
        return rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .ne(guardFullRefund, RechargeOrderEntity::getStatus, "refunded")
                .and("addon".equals(order.getOrderType()), q -> q
                        .isNull(RechargeOrderEntity::getFailureReason).or()
                        .notLikeRight(RechargeOrderEntity::getFailureReason, RETURNED_ADDON))
                // A concurrent refund attempt can commit after the initial PI lookup.
                // Its response or retry marker owns the outcome, not a cumulative charge event.
                .and(guardFullRefund && isOrderType(order, "subscription_upgrade_manual"), q -> q
                        .isNull(RechargeOrderEntity::getFailureReason).or()
                        .notLikeRight(RechargeOrderEntity::getFailureReason, UPGRADE_REFUND_RETRY)
                        .notLikeRight(RechargeOrderEntity::getFailureReason, "Refund Checkout failed: ")
                        .notLikeRight(RechargeOrderEntity::getFailureReason, "upgrade_refund_"))
                .set(RechargeOrderEntity::getStatus, status)
                .set(RechargeOrderEntity::getFailureReason, reason)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private void markOrderReviewRequired(
            RechargeOrderEntity order,
            String stripeEventId,
            String stripeEventType,
            String objectId,
            String reason) {
        boolean guardFullRefund = "charge.refunded".equals(stripeEventType);
        int updated = updateOrderRefundState(order, "review_required", reason, guardFullRefund);
        if (guardFullRefund && updated == 0) return;
        notifyBillingReviewRequired(BillingReviewNotifyRequest.builder()
                .stripeEventId(stripeEventId)
                .stripeEventType(stripeEventType)
                .objectId(objectId)
                .status("review_required")
                .reason(reason)
                .attemptCount(1)
                .build());
    }

    private record CheckedInvoice(String invoice, String subscription, String payment,
                                  Long amountPaid, String customer, String currency, boolean unsettled,
                                  Invoice historical, String wonDispute) {
        CheckedInvoice(String invoice, String subscription, String payment, Long amountPaid,
                       String customer, String currency, boolean unsettled) {
            this(invoice, subscription, payment, amountPaid, customer, currency, unsettled, null, null);
        }

        CheckedInvoice verifiedHistory(Invoice settled) {
            return new CheckedInvoice(invoice, subscription, payment, amountPaid, customer, currency, unsettled, settled, wonDispute);
        }

        CheckedInvoice withWin(Invoice settled, String dispute) {
            return new CheckedInvoice(invoice, subscription, payment, settled.getAmountPaid(), settled.getCustomer(),
                    settled.getCurrency(), false, historical, dispute);
        }

        CheckedInvoice(String invoice, String subscription, String payment) {
            this(invoice, subscription, payment, null, null, null, false);
        }

        // Capture immutable values, not the SDK object that a subsequent read may replace.
        CheckedInvoice(Invoice receipt, String subscription, boolean unsettled) {
            this(receipt.getId(), subscription, receipt.getPaymentIntent(), receipt.getAmountPaid(),
                    receipt.getCustomer(), receipt.getCurrency(), unsettled);
        }
    }

    private static final class NeedFinalPaymentCheck extends RuntimeException {
        private final CheckedInvoice receipt;

        NeedFinalPaymentCheck(CheckedInvoice receipt) {
            super("Recheck final payment for invoice " + receipt.invoice());
            this.receipt = receipt;
        }
    }

    private static final class UnsettledProjection extends RuntimeException {
        UnsettledProjection(String invoice) { super("Awaiting settled subscription invoice: " + invoice); }
    }

    private static final class NeedInvoiceCheck extends RuntimeException {
        final String invoice;
        final String subscription;
        NeedInvoiceCheck(Subscription live) {
            super("Recheck changed invoice: " + live.getLatestInvoice());
            invoice = live.getLatestInvoice();
            subscription = live.getId();
        }
    }

    // A stale Checkout, subscription event or dispute win may project a different
    // invoice than the event carries. Check the authoritative period before any grant.
    private void checkProjection(Subscription live, CheckedInvoice checked) {
        String id = live.getLatestInvoice();
        if (!BillingEntitlementPolicy.allowsPlanRefresh(live.getStatus())) return;
        if (!hasText(id)) {
            if ("trialing".equals(live.getStatus())) return;
            var bound = userSubscriptionMapper.selectByStripeSubscriptionId(live.getId());
            if (bound != null && BillingEntitlementPolicy.allowsPlanRefresh(bound.getStatus())
                    && BillingPeriodTimes.verifiedZone(bound, resolveSubscriptionPeriodStart(live),
                            resolveSubscriptionPeriodEnd(live)) != null
                    && Objects.equals(bound.getPlanCode(), requirePlanBySubscription(live).getPlanCode())) return;
            throw new ReviewRequiredException("Missing invoice for subscription activation: " + live.getId());
        }
        var booked = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId, id).last("LIMIT 1"));
        if (booked != null) {
            if (!live.getId().equals(booked.getStripeSubscriptionId()) || protectedInvoiceOrder(booked))
                throw new ReviewRequiredException("Protected subscription invoice: " + id);
            if ("completed".equals(booked.getStatus()) && (hasText(booked.getStripePaymentIntentId())
                    || Integer.valueOf(0).equals(booked.getPriceCents()))) return;
        }
        if (checked == null || !id.equals(checked.invoice()) || !live.getId().equals(checked.subscription()))
            throw new NeedInvoiceCheck(live);
        if (checked.unsettled()) throw new UnsettledProjection(id);
        if (webhookEventMapper.hasInvoiceRefund(id, checked.payment()))
            throw new ReviewRequiredException("Refund during activation: " + id);
    }

    private CheckedInvoice checkRemoteInvoice(String id, String subscription, boolean projection) {
        Invoice invoice = refundGateway.readInvoiceHeader(id);
        if (invoice == null) throw new IllegalStateException("Cannot verify invoice " + id);
        String actualSubscription = resolveInvoiceSubscriptionId(invoice);
        if (!id.equals(invoice.getId()) || (hasText(subscription) && !subscription.equals(actualSubscription)))
            throw new ReviewRequiredException("Mismatched invoice: " + id);
        // A standalone invoice cannot authorize a later membership projection.
        if (!hasText(actualSubscription)) return new CheckedInvoice(id, null, null, invoice.getAmountPaid(),
                invoice.getCustomer(), invoice.getCurrency(), hasUnsettledEvidence(invoice));
        String pi = invoice.getPaymentIntent();
        if (hasText(pi)) verifyNoRefund(id, pi);
        // A subscription/Checkout projection has no later invoice read to fill in missing cash proof.
        else if (projection && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0)
            throw new ReviewRequiredException("Unverified cash before subscription activation: " + id);
        if (projection && (!hasText(invoice.getStatus()) || invoice.getAmountPaid() == null
                || invoice.getAmountPaid() < 0 || Boolean.TRUE.equals(invoice.getPaidOutOfBand())))
            throw new ReviewRequiredException("Unverified activation settlement: " + id);
        boolean unsettled = hasUnsettledEvidence(invoice)
                || (Long.valueOf(0L).equals(invoice.getAmountPaid()) && !"paid".equals(invoice.getStatus()));
        return new CheckedInvoice(invoice, actualSubscription, unsettled);
    }

    private void checkTrialCheckout(Event event) {
        if (!"checkout.session.completed".equals(event.getType())
                && !"checkout.session.async_payment_succeeded".equals(event.getType())) return;
        var page = resolveRequired(event, Session.class);
        if (page.getMetadata() == null || !"paid".equals(page.getPaymentStatus())
                || !IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE.equals(page.getMetadata().get("purchase_type"))) return;
        if (!hasText(page.getPaymentIntent()))
            throw new ReviewRequiredException("Missing Pro Trial payment: " + page.getId());
        verifyNoRefund(page.getInvoice(), page.getPaymentIntent());
        checkProductDisputes(page.getPaymentIntent());
    }

    // These products have no automatic win/re-grant policy. Even a won dispute
    // requires review. Only hold the new grant tied to this exact payment.
    private void checkProductDisputes(String payment) {
        if (!webhookEventMapper.invoiceDisputes(payment).isEmpty()
                || !refundGateway.paymentDisputes(payment).isEmpty())
            throw new ReviewRequiredException("Product payment dispute requires review: " + payment);
    }

    private void recheckProductPayment(String invoice, String payment) {
        if (!webhookEventMapper.invoiceDisputes(payment).isEmpty()
                || webhookEventMapper.hasInvoiceRefund(invoice, payment))
            throw new ReviewRequiredException("Product payment reversal during fulfillment: " + payment);
    }

    private void verifySimulationPayment(Event event) {
        if (!"checkout.session.completed".equals(event.getType())
                && !"checkout.session.async_payment_succeeded".equals(event.getType())) return;
        var page = resolveRequired(event, Session.class);
        var meta = page.getMetadata();
        if (meta == null || !com.studyagent.infra.service.simulation.SimulationPassService.PURCHASE_TYPE
                .equals(meta.get("purchase_type")) || !"paid".equals(page.getPaymentStatus())) return;
        if (simulationPassService == null) throw new IllegalStateException("SimulationPassService unavailable");
        String price = meta.get("stripe_price_id");
        if (!hasText(price) && !meta.containsKey("checkout_attempt_id"))
            price = simulationPassService.configuredPriceId();
        String user = meta.get("clerk_user_id");
        if (!hasText(user) || !user.equals(page.getClientReferenceId()) || !hasText(price)
                || !com.studyagent.infra.service.simulation.SimulationPassService.PASS_CODE.equals(meta.get("pass_code"))
                || !hasText(page.getId()) || !hasText(page.getPaymentIntent()) || !hasText(page.getCurrency())
                || !"payment".equals(page.getMode()) || !"complete".equals(page.getStatus())
                || page.getAmountTotal() == null || page.getAmountTotal() <= 0
                || page.getAmountTotal() > Integer.MAX_VALUE)
            throw new ReviewRequiredException("Incomplete Simulation Pass receipt: " + page.getId());
        verifyNoRefund(page.getInvoice(), page.getPaymentIntent());
        if (refundGateway.hasSimulationPaymentConflict(page, price))
            throw new ReviewRequiredException("Conflicting Simulation Pass payment: " + page.getId());
    }

    private CheckedInvoice verifyUnissuedPayment(Event event) {
        if (!PAID_INVOICE_EVENTS.contains(event.getType())) return null;
        JsonObject raw = invoiceEventData(event);
        boolean invoicePayment = "invoice_payment.paid".equals(event.getType());
        String id = referenceId(raw, invoicePayment ? "invoice" : "id");
        // Every paid delivery carries an explicit preflight result, even when the
        // initial read did not require a check. A later positive grant must not
        // acquire a subscription or an unverified payment from that earlier skip.
        CheckedInvoice noGrant = new CheckedInvoice(id, null, null);
        if (!hasText(id)) return noGrant;
        String subscription = invoicePayment ? null : resolveInvoiceSubscriptionId(raw);
        if (!invoicePayment && !hasText(subscription)) return noGrant;
        Long paid = readLong(raw, "amount_paid");
        if (!invoicePayment && (paid == null || paid <= 0)) {
            // A real zero-value technical invoice needs no extra remote lookup.
            // A credit offset on a priced invoice must agree with the settled receipt,
            // including when the event already names a payment.
            if (Long.valueOf(0L).equals(paid) && Long.valueOf(0L).equals(readLong(raw, "total"))
                    && !hasText(referenceId(raw, "payment_intent"))) return noGrant;
            return checkRemoteInvoice(id, subscription, false);
        }
        if (rechargeOrderMapper.selectCount(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeInvoiceId, id)
                .eq(RechargeOrderEntity::getStatus, "completed")
                .isNotNull(RechargeOrderEntity::getStripePaymentIntentId)
                .ne(RechargeOrderEntity::getStripePaymentIntentId, "")) > 0) return noGrant;
        String pi = invoicePayment ? null : referenceId(raw, "payment_intent");
        if (hasText(pi)) {
            verifyNoRefund(id, pi);
            return new CheckedInvoice(id, subscription, pi);
        }
        // A legacy event may be open and omit its PI. A later paid snapshot
        // must not acquire a payment we never checked for refunds.
        return checkRemoteInvoice(id, subscription, false);
    }

    private void verifyNoRefund(String id, String pi) {
        if (webhookEventMapper.hasInvoiceRefund(id, pi) || refundGateway.hasPaymentRefund(pi)) {
            throw new ReviewRequiredException("Refund before activation: " + id + ", payment=" + pi);
        }
    }

    // A dispute can be recorded before the corresponding order exists. Never infer
    // settlement from webhook order or a completed checkout alone.
    private static String disputeHold(String invoice, String payment, String dispute) {
        return "Invoice held for dispute: " + invoice + "/" + payment + "/" + dispute;
    }

    private record Clearance(CheckedInvoice checked, Set<String> notices) {}

    private String referenceId(JsonObject data, String... path) {
        JsonElement value = data;
        for (String key : path) {
            if (value == null || value.isJsonNull()) return null;
            if (!value.isJsonObject()) throw new ReviewRequiredException("Invalid reference path: " + key);
            value = value.getAsJsonObject().get(key);
        }
        if (value == null || value.isJsonNull()) return null;
        if (value.isJsonObject()) value = value.getAsJsonObject().get("id");
        if (value == null || !value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString())
            throw new ReviewRequiredException("Invalid reference: " + path[path.length - 1]);
        return hasText(value.getAsString()) ? value.getAsString() : null;
    }

    private Clearance checkInvoiceDisputes(CheckedInvoice checked, Event delivery) {
        if (checked == null || !hasText(checked.payment())) return new Clearance(checked, Set.of());
        var notices = webhookEventMapper.invoiceDisputes(checked.payment());
        var remote = refundGateway.paymentDisputes(checked.payment());
        if (remote.size() > 1) throw new ReviewRequiredException("Multiple disputes on invoice " + checked.invoice());
        if (notices.isEmpty() && remote.isEmpty()) return new Clearance(checked, Set.of());
        var invoice = refundGateway.readInvoiceHeader(checked.invoice());
        if (invoice == null || !Objects.equals(checked.invoice(), invoice.getId())
                || !checked.payment().equals(invoice.getPaymentIntent()) || !"paid".equals(invoice.getStatus())
                || !Objects.equals(checked.subscription(), resolveInvoiceSubscriptionId(invoice))
                || hasUnsettledEvidence(invoice) || Boolean.TRUE.equals(invoice.getPaidOutOfBand()) || !hasText(invoice.getCustomer())
                || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0 || !hasText(invoice.getCurrency()))
            throw new ReviewRequiredException("Unverified disputed invoice: " + checked.invoice());
        if (delivery != null && PAID_INVOICE_EVENTS.contains(delivery.getType())) {
            var raw = invoiceEventData(delivery);
            boolean allocation = "invoice_payment.paid".equals(delivery.getType());
            var value = allocation && raw.has("payment") && raw.get("payment").isJsonObject()
                    ? raw.getAsJsonObject("payment") : raw;
            String payment = referenceId(value,"payment_intent");
            Long amount = readLong(raw,"amount_paid");
            String currency = readString(raw,"currency");
            String customer = referenceId(raw,"customer");
            if (hasText(payment) && !checked.payment().equals(payment)
                    || amount != null && !amount.equals(invoice.getAmountPaid())
                    || hasText(currency) && !currency.equalsIgnoreCase(invoice.getCurrency())
                    || hasText(customer) && !customer.equals(invoice.getCustomer())
                    || !allocation && raw.has("paid_out_of_band") && "true".equals(readString(raw,"paid_out_of_band")))
                throw new ReviewRequiredException("Conflicting payment before dispute hold: " + invoice.getId());
        }
        var ids = new java.util.HashSet<String>();
        String disputeId = remote.isEmpty() ? null : remote.get(0).getId();
        String chargeId = remote.isEmpty() ? null : remote.get(0).getCharge();
        if (!remote.isEmpty() && (!hasText(disputeId) || !hasText(chargeId)
                || !formalDispute(remote.get(0).getStatus()) || "lost".equals(remote.get(0).getStatus())
                || !invoice.getAmountPaid().equals(remote.get(0).getAmount())
                || !invoice.getCurrency().equalsIgnoreCase(remote.get(0).getCurrency())
                || !checked.payment().equals(remote.get(0).getPaymentIntent())))
            throw new ReviewRequiredException("Conflicting dispute list: " + checked.invoice());
        for (var notice : notices) {
            JsonObject data = com.google.gson.JsonParser.parseString(notice.getPayloadJson()).getAsJsonObject()
                    .getAsJsonObject("data").getAsJsonObject("object");
            String id = readString(data, "id");
            String charge = referenceId(data,"charge");
            String state = readString(data,"status");
            boolean terminal = "won".equals(state) || "lost".equals(state);
            if (!hasText(charge) || chargeId != null && !chargeId.equals(charge)
                    || !hasText(id) || hasText(notice.getObjectId()) && !id.equals(notice.getObjectId())
                    || disputeId != null && !id.equals(disputeId)
                    || !formalDispute(state) || "lost".equals(state)
                    || "charge.dispute.closed".equals(notice.getEventType()) && !terminal
                    || "charge.dispute.funds_reinstated".equals(notice.getEventType()) && !"won".equals(state)
                    || !invoice.getAmountPaid().equals(readLong(data,"amount"))
                    || !invoice.getCurrency().equalsIgnoreCase(readString(data,"currency")))
                throw new ReviewRequiredException("Ambiguous dispute before invoice grant: " + invoice.getId());
            disputeId = id;
            chargeId = charge;
            ids.add(notice.getEventId());
        }
        var live = refundGateway.readDispute(disputeId);
        if (live == null || !disputeId.equals(live.getId()) || !checked.payment().equals(live.getPaymentIntent())
                || !invoice.getAmountPaid().equals(live.getAmount()) || !invoice.getCurrency().equalsIgnoreCase(live.getCurrency())
                || !Objects.equals(chargeId,live.getCharge()) || !formalDispute(live.getStatus()))
            throw new ReviewRequiredException("Unverified dispute before invoice grant: " + invoice.getId());
        var charge = refundGateway.readCharge(live.getCharge());
        if (charge == null || !live.getCharge().equals(charge.getId()) || !checked.payment().equals(charge.getPaymentIntent())
                || !invoice.getCustomer().equals(charge.getCustomer()) || !invoice.getId().equals(charge.getInvoice())
                || !live.getAmount().equals(charge.getAmount()) || !live.getAmount().equals(charge.getAmountCaptured())
                || !live.getCurrency().equalsIgnoreCase(charge.getCurrency()) || !"succeeded".equals(charge.getStatus())
                || !Boolean.TRUE.equals(charge.getPaid()) || !Boolean.TRUE.equals(charge.getCaptured())
                || !Boolean.FALSE.equals(charge.getRefunded()) || !Long.valueOf(0L).equals(charge.getAmountRefunded()))
            throw new ReviewRequiredException("Unverified disputed charge: " + invoice.getId());
        if ("lost".equals(live.getStatus()))
            throw new ReviewRequiredException("Lost dispute before invoice grant: " + invoice.getId());
        if (!"won".equals(live.getStatus()))
            throw new ReviewRequiredException(disputeHold(invoice.getId(),checked.payment(),disputeId));
        return new Clearance(checked.withWin(invoice,disputeId),Set.copyOf(ids));
    }

    private void recheckReversals(CheckedInvoice checked, Clearance cleared) {
        if (checked == null || !hasText(checked.payment())) return;
        if (webhookEventMapper.hasInvoiceRefund(checked.invoice(), checked.payment()))
            throw new ReviewRequiredException("Refund during invoice grant: " + checked.invoice());
        if (webhookEventMapper.invoiceDisputes(checked.payment()).stream()
                .anyMatch(notice -> !cleared.notices().contains(notice.getEventId())))
            throw new NewDisputeDuringGrant(checked.invoice());
    }

    private static final class NewDisputeDuringGrant extends RuntimeException {
        NewDisputeDuringGrant(String id) { super("Recheck dispute after invoice rollback: " + id); }
    }

    private record DisputeReceipt(Dispute live, Charge charge, Session checkout, Long orderId) {}

    private DisputeReceipt verifyDisputeDelivery(Event event) {
        var sent = resolveRequired(event, Dispute.class);
        if (!hasText(sent.getId()) || !hasText(sent.getCharge()) || !hasText(sent.getPaymentIntent())
                || !PAYMENT_REVERSAL_EVENTS.contains(event.getType()))
            throw new ReviewRequiredException("Unbound dispute: " + sent.getId());
        var live = refundGateway.readDispute(sent.getId());
        boolean restore = "charge.dispute.funds_reinstated".equals(event.getType())
                || ("charge.dispute.closed".equals(event.getType()) && "won".equals(sent.getStatus()));
        if (live == null || !sent.getId().equals(live.getId())
                || !sent.getCharge().equals(live.getCharge()) || !sent.getPaymentIntent().equals(live.getPaymentIntent())
                || !formalDispute(sent.getStatus()) || !formalDispute(live.getStatus())
                || restore != "won".equals(live.getStatus())
                || !Objects.equals(sent.getStatus(),live.getStatus())
                || ("charge.dispute.closed".equals(event.getType()) && !restore && !"lost".equals(live.getStatus())))
            throw new ReviewRequiredException("Conflicting or stale dispute: " + sent.getId());
        var charge = refundGateway.readCharge(live.getCharge());
        if (charge==null || !live.getCharge().equals(charge.getId()) || !live.getPaymentIntent().equals(charge.getPaymentIntent())
                || !hasText(charge.getCustomer()) || !"succeeded".equals(charge.getStatus())
                || !Boolean.TRUE.equals(charge.getPaid()) || !Boolean.TRUE.equals(charge.getCaptured())
                || charge.getAmount()==null || charge.getAmount()<=0 || !charge.getAmount().equals(charge.getAmountCaptured())
                || !charge.getAmount().equals(live.getAmount()) || !charge.getAmount().equals(sent.getAmount())
                || !hasText(charge.getCurrency()) || !charge.getCurrency().equalsIgnoreCase(live.getCurrency())
                || !charge.getCurrency().equalsIgnoreCase(sent.getCurrency()) || Boolean.TRUE.equals(charge.getRefunded())
                || !Long.valueOf(0).equals(charge.getAmountRefunded()) || refundGateway.hasPaymentRefund(sent.getPaymentIntent()))
            throw new ReviewRequiredException("Dispute amount or charge mismatch: " + sent.getId());
        var orders = rechargeOrderMapper.selectList(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripePaymentIntentId, live.getPaymentIntent()).last("LIMIT 2"));
        boolean unissued = orders.isEmpty() || orders.size() == 1 && unissuedMembership(orders.get(0),charge);
        // An uncommitted grant cannot be found by PI yet. Let the ordinary inbox retry
        // after the payment either commits its order or persists its dispute hold.
        if (unissued && hasText(charge.getInvoice()) && webhookEventMapper.processingInvoice(charge.getInvoice()))
            throw new IllegalStateException("Wait for concurrent paid invoice: " + charge.getInvoice());
        if (restore && unissued && hasText(charge.getInvoice())
                && webhookEventMapper.hasHeldInvoice(disputeHold(charge.getInvoice(), live.getPaymentIntent(), live.getId())))
            return new DisputeReceipt(live, charge, null, null);
        if (orders.isEmpty() && hasText(charge.getInvoice())
                && rechargeOrderMapper.selectCount(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getStripePaymentIntentId, live.getPaymentIntent())) > 0)
            throw new IllegalStateException("Re-read concurrent order: " + charge.getInvoice());
        if (orders.size()!=1 || !matchesCharge(orders.get(0),charge))
            throw new ReviewRequiredException("Ambiguous disputed payment: " + sent.getId());
        var candidate=orders.get(0);
        Session checkout = isOrderType(candidate,"addon","subscription_upgrade_manual") && hasText(candidate.getStripeSessionId())
                ? refundGateway.readCheckout(candidate.getStripeSessionId()) : null;
        return new DisputeReceipt(live,charge,checkout,candidate.getId());
    }

    private boolean unissuedMembership(RechargeOrderEntity order, Charge charge) {
        return isOrderType(order,"subscription_renewal","subscription_initial") && order.getPaidAt() == null
                && Set.of("failed","pending","payment_failed","pending_checkout","checkout_created").contains(Objects.toString(order.getStatus(),""))
                && (Objects.equals(order.getStripeInvoiceId(),charge.getInvoice())
                    || isOrderType(order,"subscription_initial") && order.getStripeInvoiceId()==null)
                && (!hasText(order.getStripePaymentIntentId()) || charge.getPaymentIntent().equals(order.getStripePaymentIntentId()));
    }

    // A win can arrive after the paid delivery was held, with no order to restore.
    // Only a known, fully settled, still-current ordinary subscription invoice can be issued here.
    private void fulfillWonInvoice(TransactionTemplate tx, DisputeReceipt proof) {
        var charge = proof.charge();
        var invoice = readSettledInvoice(charge.getInvoice());
        String subscription = resolveInvoiceSubscriptionId(invoice);
        boolean initial = "subscription_create".equals(invoice.getBillingReason());
        if (!hasText(subscription) || (!initial && !"subscription_cycle".equals(invoice.getBillingReason()))
                || !charge.getPaymentIntent().equals(invoice.getPaymentIntent())
                || !charge.getCustomer().equals(invoice.getCustomer())
                || !charge.getAmountCaptured().equals(invoice.getAmountPaid())
                || !charge.getCurrency().equalsIgnoreCase(invoice.getCurrency()))
            throw new ReviewRequiredException("Dispute win requires invoice review: " + invoice.getId());
        verifyNoRefund(invoice.getId(), invoice.getPaymentIntent());
        var checked = new CheckedInvoice(invoice, subscription, false);
        var clearance = checkInvoiceDisputes(checked, null);
        if (!proof.live().getId().equals(clearance.checked().wonDispute())) throw new ReviewRequiredException("Missing dispute receipts: " + invoice.getId());
        var target = readMembershipSubscription(subscription);
        requireOrdinaryWin(clearance.checked(), target);
        String owner = resolveUserId(target);
        tx.executeWithoutResult(status -> {
            var user = userSubscriptionMapper.selectByUserForUpdate(owner);
            if (user == null || !initial && !subscription.equals(user.getStripeSubscriptionId())
                    || !invoice.getCustomer().equals(user.getStripeCustomerId()) || user.getPaymentRecoveryId() != null
                    || hasText(user.getPendingUpgradeOrderNo()) || !initial && hasText(user.getPendingPlanCode())
                    || hasText(user.getStripeScheduleId()))
                throw new ReviewRequiredException("Subscription changed during dispute: " + invoice.getId());
            recheckReversals(checked, clearance);
            var booked = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId()).last("LIMIT 1"));
            if (booked != null && !unissuedMembership(booked,charge)) {
                verifyInvoiceBinding(booked, invoice, user.getClerkUserId(), subscription);
                if ("completed".equals(booked.getStatus()) && checked.payment().equals(booked.getStripePaymentIntentId())) return;
                throw new ReviewRequiredException("Existing invoice requires dispute review: " + invoice.getId());
            }
            handleInvoicePaid(invoice, subscription, invoice.getCreated(), invoice.getRawJsonObject(), clearance.checked());
            if (rechargeOrderMapper.selectCount(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getStripeInvoiceId,invoice.getId())
                    .eq(RechargeOrderEntity::getStripePaymentIntentId,checked.payment())
                    .eq(RechargeOrderEntity::getStatus,"completed")
                    .eq(RechargeOrderEntity::getFailureReason,"dispute_won:" + proof.live().getId())) != 1)
                throw new ReviewRequiredException("Dispute win could not confirm fulfillment: " + invoice.getId());
            recheckReversals(checked, clearance);
        });
    }

    private static boolean formalDispute(String status) {
        return "needs_response".equals(status) || "under_review".equals(status) || "won".equals(status) || "lost".equals(status);
    }

    private Subscription verifyDisputedOrder(DisputeReceipt proof, RechargeOrderEntity order, UserSubscriptionEntity user) {
        Charge charge=proof.charge();
        if (!proof.orderId().equals(order.getId()) || user==null || order.getPaidAt()==null
                || !hasText(order.getClerkUserId()) || !order.getClerkUserId().equals(user.getClerkUserId())
                || !charge.getCustomer().equals(user.getStripeCustomerId()) || !matchesCharge(order,charge)
                || webhookEventMapper.hasInvoiceRefund(order.getStripeInvoiceId(),charge.getPaymentIntent()))
            throw new ReviewRequiredException("Disputed payment owner or refund conflict: " + charge.getId());
        boolean manual = isOrderType(order,"subscription_upgrade_manual");
        if (manual || isOrderType(order,"addon")) {
            Session page = proof.checkout();
            if (page==null || !hasText(page.getId()) || !page.getId().equals(order.getStripeSessionId())
                    || !"complete".equals(page.getStatus()) || !"paid".equals(page.getPaymentStatus())
                    || !charge.getCustomer().equals(page.getCustomer()) || !charge.getAmount().equals(page.getAmountTotal())
                    || !charge.getCurrency().equalsIgnoreCase(page.getCurrency()) || !charge.getPaymentIntent().equals(page.getPaymentIntent())
                    || page.getMetadata()==null || !order.getClerkUserId().equals(page.getMetadata().get("clerk_user_id"))
                    || !order.getOrderType().equals(page.getMetadata().get("purchase_type"))
                    || (manual ? !hasText(order.getOrderNo()) || !order.getOrderNo().equals(page.getMetadata().get("upgrade_order_no"))
                            || !hasText(order.getStripeSubscriptionId()) || !order.getStripeSubscriptionId().equals(page.getMetadata().get("current_subscription_id"))
                        : !hasText(order.getAddonCode()) || !order.getAddonCode().equals(page.getMetadata().get("addon_code"))))
                throw new ReviewRequiredException("Disputed Checkout mismatch: " + charge.getId());
            if (!manual) return null;
        } else if (!hasText(order.getStripeInvoiceId()) || !order.getStripeInvoiceId().equals(charge.getInvoice())) {
            throw new ReviewRequiredException("Disputed invoice mismatch: " + charge.getId());
        }
        if (!hasText(order.getStripeSubscriptionId()) || !order.getStripeSubscriptionId().equals(user.getStripeSubscriptionId())
                || user.getPaymentRecoveryId()!=null || hasText(user.getPendingUpgradeOrderNo()))
            throw new ReviewRequiredException("Disputed subscription changed: " + charge.getId());
        Subscription remote;
        try {
            remote = retrieveStripeSubscription(order.getStripeSubscriptionId());
        } catch (StripeException e) {
            throw new IllegalStateException("Dispute contract unavailable", e);
        }
        if (!manual && remote!=null && !order.getStripeInvoiceId().equals(remote.getLatestInvoice()))
            throw new ReviewRequiredException("Dispute no longer owns latest invoice: " + remote.getLatestInvoice());
        if (remote==null || !matchesRemotePayment(user,remote,charge)
                || !BillingEntitlementPolicy.allowsPlanRefresh(remote.getStatus()))
            throw new ReviewRequiredException("Disputed benefits changed: " + charge.getId());
        return remote;
    }

    private void handleChargeDispute(
            String stripeEventId,
            String eventType,
            Dispute dispute, DisputeReceipt receipt) {
        if (!hasText(dispute.getPaymentIntent())) {
            throw new IllegalStateException("Dispute has no PaymentIntent: " + dispute.getId());
        }
        var matches = rechargeOrderMapper.selectList(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripePaymentIntentId, dispute.getPaymentIntent())
                .last("LIMIT 2"));
        if (matches.size() != 1 || "failed".equals(matches.get(0).getStatus())) {
            throw new ReviewRequiredException("Expected one billing order for dispute: " + dispute.getId());
        }
        var candidate = matches.get(0);
        var current = userSubscriptionMapper.selectByUserForUpdate(candidate.getClerkUserId());
        var order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, candidate.getId()).last("LIMIT 1 FOR UPDATE"));
        if (order == null || !Objects.equals(candidate.getClerkUserId(), order.getClerkUserId())
                || !dispute.getPaymentIntent().equals(order.getStripePaymentIntentId())
                || !Objects.equals(candidate.getOrderType(), order.getOrderType())
                || !Objects.equals(candidate.getStripeSubscriptionId(), order.getStripeSubscriptionId())) {
            throw new ReviewRequiredException("Order changed during dispute: " + dispute.getId());
        }
        Subscription verifiedContract = receipt == null ? null : verifyDisputedOrder(receipt,order,current);
        boolean fundsRestored = "charge.dispute.funds_reinstated".equals(eventType)
                || ("charge.dispute.closed".equals(eventType) && "won".equals(dispute.getStatus()));
        if (fundsRestored && webhookEventMapper.hasInvoiceRefund(order.getStripeInvoiceId(),dispute.getPaymentIntent()))
            throw new ReviewRequiredException("Refund conflicts with dispute resolution: " + dispute.getId());
        if (fundsRestored && "completed".equals(order.getStatus())
                && ("dispute_won:" + dispute.getId()).equals(order.getFailureReason())) return;
        boolean frozen = "disputed".equals(order.getStatus());
        if (frozen) {
            if (!Objects.toString(order.getFailureReason(), "").endsWith(":" + dispute.getId()))
                throw new ReviewRequiredException("Different open dispute: " + dispute.getId());
            if (!fundsRestored) return;
        } else if (!"completed".equals(order.getStatus()) || fundsRestored
                || ("dispute_won:" + dispute.getId()).equals(order.getFailureReason())) {
            throw new ReviewRequiredException("Dispute conflicts with payment state: " + dispute.getId());
        }
        if ("addon".equals(order.getOrderType())) {
            if (CheckoutRefundEvidence.protectedReceipt(order))
                throw new ReviewRequiredException("Dispute on protected add-on: " + dispute.getId());
            if (fundsRestored) {
                quotaGateway().restoreAddonAfterDispute(dispute.getPaymentIntent(), dispute.getId());
                updateOrderRefundState(order, "completed", "dispute_won:" + dispute.getId());
            } else {
                quotaGateway().freezeAddonForDispute(dispute.getPaymentIntent(), dispute.getId());
                updateOrderRefundState(order, "disputed", eventType + ":" + dispute.getId());
            }
            return;
        }
        if (order.getOrderType() == null || !order.getOrderType().startsWith("subscription")) {
            markOrderReviewRequired(
                    order,
                    stripeEventId,
                    eventType,
                    dispute.getId(),
                    eventType + ":" + dispute.getId());
            return;
        }
        if (current == null || !hasText(order.getStripeSubscriptionId())
                || !order.getStripeSubscriptionId().equals(current.getStripeSubscriptionId())
                || current.getPaymentRecoveryId() != null
                || !("subscription_upgrade_manual".equals(order.getOrderType())
                    ? ownsCurrentUpgrade(order, current)
                    : hasText(order.getStripeInvoiceId()) && ownsCurrentInvoice(order, current))) {
            throw new ReviewRequiredException("Dispute is not for current benefits: " + dispute.getId());
        }
        if (fundsRestored) {
            restoreSubscriptionAfterDispute(order, dispute, current, verifiedContract);
            return;
        }
        if (!BillingEntitlementPolicy.allowsPlanRefresh(current.getStatus()))
            throw new ReviewRequiredException("Membership already on hold: " + dispute.getId());
        LocalDateTime now = LocalDateTime.now();
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getStatus, "unpaid")
                .set(UserSubscriptionEntity::getGraceEndAt, null)
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        quotaGateway().pauseAddons(
                order.getClerkUserId(),
                order.getStripeSubscriptionId(),
                "dispute:" + dispute.getId() + ":pause-addons");
        updateOrderRefundState(order, "disputed", eventType + ":" + dispute.getId());
    }

    private void restoreSubscriptionAfterDispute(
            RechargeOrderEntity order, Dispute dispute, UserSubscriptionEntity current, Subscription verifiedContract) {
        // The original grant belongs to this invoice. Re-running settlement would also
        // reuse its old add-on resume key and could overwrite intervening consumption.
        var authoritative = verifiedContract != null ? verifiedContract : readMembershipSubscription(order.getStripeSubscriptionId());
        if (authoritative == null || !order.getStripeSubscriptionId().equals(authoritative.getId())
                || !hasText(current.getStripeCustomerId()) || !current.getStripeCustomerId().equals(authoritative.getCustomer())
                || !"unpaid".equals(current.getStatus())
                || !BillingEntitlementPolicy.allowsPlanRefresh(authoritative.getStatus())
                || (!"subscription_upgrade_manual".equals(order.getOrderType())
                    && !Objects.equals(order.getStripeInvoiceId(),authoritative.getLatestInvoice()))) {
            throw new ReviewRequiredException("Dispute subscription mismatch: " + dispute.getId());
        }
        updateOrderRefundState(order, "completed", "dispute_won:" + dispute.getId());
        order.setStatus("completed");
        if (hasOpenSubscriptionDispute(order.getClerkUserId(),order.getStripeSubscriptionId()))
            throw new ReviewRequiredException("Another dispute remains open: " + dispute.getId());
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getStatus, authoritative.getStatus())
                .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
        if (BillingEntitlementPolicy.allowsAddonPurchase(authoritative.getStatus()))
            quotaGateway().resumeEligibleAddons(order.getClerkUserId(),order.getStripeSubscriptionId(),
                    "dispute:" + dispute.getId() + ":resume-addons");
    }

    private void handleCreditNote(
            String stripeEventId,
            String eventType,
            CreditNote creditNote) {
        if (!hasText(creditNote.getInvoice())) {
            throw new ReviewRequiredException("Credit note has no Invoice: " + creditNote.getId());
        }
        RechargeOrderEntity order = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId, creditNote.getInvoice())
                        .last("LIMIT 1 FOR UPDATE"));
        if (order == null || !creditNote.getInvoice().equals(order.getStripeInvoiceId())
                || !"completed".equals(order.getStatus())) {
            throw new ReviewRequiredException("Credit note requires independent review: " + creditNote.getId());
        }
        markOrderReviewRequired(
                order,
                stripeEventId,
                eventType,
                creditNote.getId(),
                eventType + ":" + creditNote.getId());
    }

    private void handleInvoicePaymentPaid(Event event, CheckedInvoice verifiedPayment) {
        String invoiceId = resolveInvoiceIdFromInvoicePayment(event);
        if (invoiceId == null) {
            log.info("invoice_payment.paid has no invoice id, ignored: event={}", event.getId());
            return;
        }
        var settled = readSettledInvoice(invoiceId);
        var raw = invoiceEventData(event);
        String notified = referenceId(raw, "payment", "payment_intent");
        rejectLostCashEvidence(settled, readLong(raw, "amount_paid"), notified);
        if (hasText(notified) && !notified.equals(settled.getPaymentIntent()))
            throw new ReviewRequiredException("Conflicting invoice payment: " + invoiceId);
        handleInvoicePaid(settled, null, event.getCreated(), settled.getRawJsonObject(), verifiedPayment);
    }

    // An allocation or a partial snapshot need not equal the whole invoice, but
    // positive payment evidence cannot disappear into a zero-cash settlement.
    private void rejectLostCashEvidence(Invoice settled, Long amount, String payment) {
        if (Long.valueOf(0L).equals(settled.getAmountPaid()) && ((amount != null && amount > 0) || hasText(payment)))
            throw new ReviewRequiredException("Payment evidence conflicts with zero settlement: " + settled.getId());
    }

    private boolean hasUnsettledEvidence(Invoice invoice) {
        return (hasText(invoice.getStatus()) && !"paid".equals(invoice.getStatus()))
                || Boolean.FALSE.equals(invoice.getPaid())
                || (invoice.getAmountRemaining() != null && invoice.getAmountRemaining() > 0);
    }

    // A single paid payment need not settle the invoice. Re-read on each inbox retry.
    private Invoice readSettledInvoice(String invoiceId) {
        if (!hasText(invoiceId)) throw new ReviewRequiredException("Missing invoice ID on payment");
        try {
            Invoice invoice = retrieveStripeInvoice(invoiceId);
            if (invoice != null && hasText(invoice.getId()) && !invoiceId.equals(invoice.getId())) {
                throw new ReviewRequiredException("Invoice payment returned a different invoice: " + invoiceId);
            }
            if (invoice == null || !invoiceId.equals(invoice.getId()) || !"paid".equals(invoice.getStatus())
                    || hasUnsettledEvidence(invoice)) {
                throw new IllegalStateException("Awaiting full settlement of invoice: " + invoiceId);
            }
            return invoice;
        } catch (StripeException e) {
            throw new IllegalStateException("Cannot confirm invoice settlement: " + invoiceId, e);
        }
    }

    private void handleCheckoutCompleted(String stripeEventId, String stripeEventType, Session session, Consumer<Subscription> guard) {
        Map<String, String> metadata = session.getMetadata();
        String purchaseType = metadata.get("purchase_type");
        String clerkUserId = firstNonBlank(metadata.get("clerk_user_id"), session.getClientReferenceId());
        if (com.studyagent.infra.service.simulation.SimulationPassService.PURCHASE_TYPE.equals(purchaseType)) {
            if (!"paid".equals(session.getPaymentStatus())) {
                log.info("Simulation Lab pass checkout is not paid yet: session={}, payment_status={}",
                        session.getId(), session.getPaymentStatus());
                return;
            }
            if (metadata.containsKey("checkout_attempt_id")
                    && (!hasText(clerkUserId) || !clerkUserId.equals(session.getClientReferenceId())
                        || !com.studyagent.infra.service.simulation.SimulationPassService.PASS_CODE.equals(metadata.get("pass_code"))))
                throw new ReviewRequiredException("Simulation Pass checkout binding mismatch");
            if (simulationPassService == null) {
                throw new IllegalStateException("SimulationPassService unavailable for pass fulfill");
            }
            // Recheck local events that may have arrived while Stripe was being queried.
            if (!hasText(session.getPaymentIntent())
                    || webhookEventMapper.hasInvoiceRefund(session.getInvoice(), session.getPaymentIntent())
                    || webhookEventMapper.hasPaymentDispute(session.getPaymentIntent()))
                throw new ReviewRequiredException("Simulation Pass reversal before grant: " + session.getId());
            simulationPassService.fulfillCheckout(clerkUserId, session);
            // Under READ COMMITTED a reversal can arrive during fulfillment or while
            // waiting for the checkout attempt. Roll back the grant and release together.
            if (webhookEventMapper.hasInvoiceRefund(session.getInvoice(), session.getPaymentIntent())
                    || webhookEventMapper.hasPaymentDispute(session.getPaymentIntent()))
                throw new ReviewRequiredException("Simulation Pass reversal during grant: " + session.getId());
            return;
        }
        if (IntroTrialPlans.PURCHASE_TYPE_PRO_TRIAL_ONCE.equals(purchaseType)) {
            if (!"paid".equals(session.getPaymentStatus())) {
                log.info("Pro Trial Checkout is not paid yet: session={}, payment_status={}",
                        session.getId(), session.getPaymentStatus());
                return;
            }
            String planCode = firstNonBlank(
                    metadata.get("plan_code"), IntroTrialPlans.PRO_TRIAL_ONCE_PLAN_CODE);
            BillingDomainService billingDomainService = billingDomainServiceProvider.getIfAvailable();
            if (billingDomainService == null) {
                throw new IllegalStateException("BillingDomainService unavailable for Pro Trial fulfill");
            }
            userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
            recheckProductPayment(session.getInvoice(), session.getPaymentIntent());
            billingDomainService.fulfillProTrialPayment(
                    clerkUserId,
                    session.getCustomer(),
                    session.getId(),
                    session.getPaymentIntent(),
                    planCode);
            completeOrderBySession(session, planCode, planCode);
            recheckProductPayment(session.getInvoice(), session.getPaymentIntent());
            capturePaymentSucceeded(
                    clerkUserId,
                    session,
                    planCode,
                    "subscription",
                    "subscription",
                    0L,
                    null);
            notifyCheckoutSucceeded(
                    stripeEventId,
                    stripeEventType,
                    session,
                    metadata,
                    purchaseType,
                    "subscription",
                    0L);
            return;
        }

        if ("addon".equals(purchaseType)) {
            if (!"paid".equals(session.getPaymentStatus())) {
                log.info("Add-on Checkout is not paid yet: session={}, payment_status={}",
                        session.getId(), session.getPaymentStatus());
                return;
            }
            String addonCode = metadata.get("addon_code");
            if (!hasText(clerkUserId)) throw new ReviewRequiredException("Missing add-on owner");
            var subscription = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
            RechargeOrderEntity order = requireAddonOrderSnapshot(session, clerkUserId, addonCode);
            if (order == null) {
                return;
            }
            if (subscription == null
                    || !BillingEntitlementPolicy.allowsAddonPurchase(subscription.getStatus())) {
                resolveCheckoutRefund(session, "addon", "subscription_ineligible_at_fulfillment", true);
                capturePaymentFailed(
                        clerkUserId,
                        session,
                        addonCode,
                        "addon",
                        order.getFeatureCode(),
                        order.getQuotaAmount(),
                        "subscription_ineligible_at_fulfillment");
                return;
            }
            if (!availableForGrant(session, order)) return;
            AddonGrantSnapshot snapshot = new AddonGrantSnapshot(
                    order.getId(),
                    order.getAddonCode(),
                    order.getFeatureCode(),
                    order.getQuotaAmount(),
                    order.getValidityMonthsSnapshot());
            quotaGateway().grantAddonFromCheckout(
                    clerkUserId,
                    snapshot,
                    session.getId(),
                    session.getPaymentIntent(),
                    resolveAddonPaidAt(clerkUserId, session, order));
            completeOrderBySession(session, addonCode, null);
            capturePaymentSucceeded(
                    clerkUserId,
                    session,
                    addonCode,
                    "addon",
                    snapshot.featureCode(),
                    snapshot.quotaAmount(),
                    addonCode
            );
            notifyCheckoutSucceeded(
                    stripeEventId,
                    stripeEventType,
                    session,
                    metadata,
                    purchaseType,
                    snapshot.featureCode(),
                    snapshot.quotaAmount());
            return;
        }

        if ("study_pass".equals(purchaseType)) {
            if (!"paid".equals(session.getPaymentStatus())) {
                log.info("Study Pass Checkout is not paid yet: session={}, payment_status={}",
                        session.getId(), session.getPaymentStatus());
                return;
            }
            if (clerkUserId == null || clerkUserId.isBlank()) {
                throw new ReviewRequiredException(
                        "Study Pass Checkout without clerk user: " + session.getId());
            }
            String passCode = metadata.get("pass_code");
            if (!hasText(session.getSubscription())) {
                userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
                var receipt = lockCheckoutReceipt(session, clerkUserId, "study_pass");
                if (closedCheckout(receipt)) return;
                if (receipt == null || !Objects.equals(passCode, receipt.getPackageCode()))
                    throw new ReviewRequiredException("Study Pass order mismatch: " + session.getId());
                if (!availableForGrant(session, receipt)) return;
            }
            BillingDomainService billingDomainService = billingDomainServiceProvider.getIfAvailable();
            if (billingDomainService == null) {
                throw new IllegalStateException("BillingDomainService unavailable for Study Pass fulfill");
            }
            // Recurring Pass invoices are handled separately from membership quota grants.
            // Historical one-time sessions keep their existing idempotent fulfillment.
            if (hasText(session.getSubscription())) {
                if (!hasText(session.getInvoice()))
                    throw new ReviewRequiredException("Study Pass payment missing invoice: " + session.getId());
                if (!billingDomainService.syncStudyPassSubscription(session.getSubscription(), session.getInvoice())) {
                    throw new IllegalStateException("Study Pass Checkout subscription mismatch");
                }
                return;
            }
            boolean fulfilled = billingDomainService.fulfillStudyPassPayment(
                    clerkUserId,
                    passCode,
                    session.getId(),
                    session.getPaymentIntent());
            if (!fulfilled) {
                resolveCheckoutRefund(session, "study_pass", "study_pass_already_active", true);
                return;
            }
            completeOrderBySession(session, passCode, null);
            capturePaymentSucceeded(
                    clerkUserId,
                    session,
                    passCode,
                    "study_pass",
                    "study_pass",
                    0L,
                    null);
            notifyCheckoutSucceeded(
                    stripeEventId,
                    stripeEventType,
                    session,
                    metadata,
                    purchaseType,
                    "study_pass",
                    0L);
            return;
        }

        if ("subscription".equals(purchaseType)
                || IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(purchaseType)) {
            boolean paymentSettled = "paid".equals(session.getPaymentStatus());
            Subscription subscription = updateCheckoutSubscriptionLink(
                    session, clerkUserId, metadata.get("plan_code"), paymentSettled);
            if (subscription != null) {
                guard.accept(subscription);
                capturePaymentSucceeded(
                        clerkUserId,
                        session,
                        metadata.get("plan_code"),
                        "subscription",
                        "subscription",
                        0L,
                        null
                );
                notifyCheckoutSucceeded(stripeEventId, stripeEventType, session, metadata, purchaseType, "subscription", 0L);
                consumeStudyPassUpgradeCredit(metadata);
                BillingDomainService passBilling = billingDomainServiceProvider.getIfAvailable();
                if (passBilling != null) passBilling.supersedeStudyPasses(clerkUserId);
                syncSubscription(subscription, false, false);
                if (IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(purchaseType)
                        || IntroTrialPlans.isIntroTrialPlanCode(metadata.get("plan_code"))) {
                    BillingDomainService billingDomainService = billingDomainServiceProvider.getIfAvailable();
                    if (billingDomainService != null) {
                        billingDomainService.fulfillIntroTrialSubscription(
                                clerkUserId,
                                session.getCustomer(),
                                session.getSubscription());
                    }
                }
            }
            return;
        }

        if ("subscription_upgrade_manual".equals(purchaseType)) {
            if (!handleManualUpgradeCheckoutCompleted(session, clerkUserId)) {
                return;
            }
            capturePaymentSucceeded(
                    clerkUserId,
                    session,
                    metadata.get("target_plan_code"),
                    "subscription",
                    "subscription",
                    0L,
                    null
            );
            if ("paid".equals(session.getPaymentStatus())) {
                notifyCheckoutSucceeded(stripeEventId, stripeEventType, session, metadata, purchaseType, "subscription", 0L);
            }
        }
    }

    Instant resolveAddonPaidAt(String clerkUserId, Session session, RechargeOrderEntity order) {
        Invoice original = session.getInvoiceObject();
        if (original == null && hasText(session.getInvoice())) {
            try {
                original = retrieveStripeInvoice(session.getInvoice());
            } catch (StripeException unavailable) {
                // The actual payment was checked independently before the grant.
                log.warn("No invoice time for add-on order {}", order.getId());
            }
        }
        Long paid = CheckoutPaymentTime.verifiedSeconds(session.getId(), session, order, original);
        Instant fallbackPaidAt = paid == null ? Instant.now() : Instant.ofEpochSecond(paid);
        if (clerkUserId == null || clerkUserId.isBlank()) {
            return fallbackPaidAt;
        }

        UserSubscriptionEntity subscription = userSubscriptionMapper.selectByUser(clerkUserId);
        if (!shouldUseStripeSimulationTime(subscription)) {
            return fallbackPaidAt;
        }

        try {
            Subscription stripeSubscription = retrieveStripeSubscription(subscription.getStripeSubscriptionId());
            if (stripeSubscription == null) {
                return fallbackPaidAt;
            }
            String testClockId = stripeSubscription.getTestClock();
            if (testClockId == null || testClockId.isBlank()) {
                return fallbackPaidAt;
            }
            Long frozenTime = retrieveTestClockFrozenTime(testClockId);
            if (frozenTime == null) {
                return fallbackPaidAt;
            }
            Instant simulatedPaidAt = Instant.ofEpochSecond(frozenTime);
            return paid == null || simulatedPaidAt.isAfter(fallbackPaidAt)
                    ? simulatedPaidAt
                    : fallbackPaidAt;
        } catch (StripeException e) {
            log.warn("Resolve Stripe test clock time failed for add-on checkout user {}", clerkUserId, e);
            return fallbackPaidAt;
        }
    }

    Subscription retrieveStripeSubscription(String subscriptionId) throws StripeException {
        return Subscription.retrieve(subscriptionId);
    }

    private Subscription readMembershipSubscription(String subscriptionId) {
        try {
            Subscription remote = retrieveStripeSubscription(subscriptionId);
            if (remote == null || !subscriptionId.equals(remote.getId())) {
                throw new IllegalStateException("Cannot verify subscription: " + subscriptionId);
            }
            return remote;
        } catch (StripeException e) {
            throw new IllegalStateException("Retrieve subscription failed: " + subscriptionId, e);
        }
    }

    Subscription cancelStripeSubscription(Subscription subscription) throws StripeException {
        return subscription.cancel();
    }

    Long retrieveTestClockFrozenTime(String testClockId) throws StripeException {
        return TestClock.retrieve(testClockId).getFrozenTime();
    }

    boolean shouldUseStripeSimulationTime(UserSubscriptionEntity subscription) {
        if (subscription == null
                || subscription.getStripeSubscriptionId() == null
                || subscription.getStripeSubscriptionId().isBlank()) {
            return false;
        }
        String apiKey = Stripe.apiKey;
        return apiKey != null && apiKey.startsWith("sk_test_");
    }

    private void handleCheckoutExpired(String stripeEventId, String stripeEventType, Session session) {
        Map<String, String> metadata = session.getMetadata();
        boolean tracked = metadata.get("checkout_attempt_id") != null;
        if (!hasText(session.getId()) || (tracked && (!"expired".equals(session.getStatus())
                || !"unpaid".equals(session.getPaymentStatus()) || !hasText(session.getClientReferenceId())
                || !session.getClientReferenceId().equals(metadata.get("clerk_user_id"))))) {
            throw new ReviewRequiredException("Unconfirmed Checkout expiry: " + session.getId());
        }
        if (!com.studyagent.infra.service.simulation.SimulationPassService.PURCHASE_TYPE.equals(metadata.get("purchase_type"))) {
            expireCheckoutOrder(session, firstNonBlank(metadata.get("clerk_user_id"), session.getClientReferenceId()));
        }
        if (tracked) {
            // Last database operation, in the order transaction. A lost create response may
            // have left only a marker, with no local order to update.
            checkoutGuard.confirmExpiry(session);
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    publishCheckoutExpiry(stripeEventId, stripeEventType, session);
                }
            });
        } else {
            publishCheckoutExpiry(stripeEventId, stripeEventType, session);
        }
    }

    private void expireCheckoutOrder(Session session, String owner) {
        // Legacy pages may lack a user reference. Discover the owner without locking the order.
        if (!hasText(owner)) {
            var legacy = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .select(RechargeOrderEntity::getClerkUserId)
                    .eq(RechargeOrderEntity::getStripeSessionId, session.getId()));
            if (legacy == null) return;
            owner = legacy.getClerkUserId();
        }
        if (!hasText(owner)) throw new ReviewRequiredException("Missing Checkout owner: " + session.getId());
        // Same lock order as purchase, payment and cancellation. Never take a subscription
        // lock through the pending-upgrade index while already holding an order lock.
        UserSubscriptionEntity user = userSubscriptionMapper.selectByUserForUpdate(owner);
        if (user != null && !owner.equals(user.getClerkUserId())) {
            throw new ReviewRequiredException("Conflicting Checkout user: " + session.getId());
        }
        var order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .select(RechargeOrderEntity::getId, RechargeOrderEntity::getClerkUserId,
                        RechargeOrderEntity::getStripeSessionId, RechargeOrderEntity::getOrderNo, RechargeOrderEntity::getOrderType)
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId()));
        if (order == null) return;
        if (!owner.equals(order.getClerkUserId()) || !session.getId().equals(order.getStripeSessionId())) {
            throw new ReviewRequiredException("Conflicting Checkout owner or session: " + session.getId());
        }
        int expired = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .eq(RechargeOrderEntity::getClerkUserId, owner)
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .isNull(RechargeOrderEntity::getPaidAt)
                .in(RechargeOrderEntity::getStatus, List.of("pending", "pending_checkout", "checkout_created"))
                .set(RechargeOrderEntity::getStatus, "checkout_expired")
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        if ("subscription_upgrade_manual".equals(order.getOrderType()) && user != null
                && hasText(order.getOrderNo()) && order.getOrderNo().equals(user.getPendingUpgradeOrderNo())) {
            // A competing checkout may already have expired the old order. Recheck by PK
            // under the user lock before clearing its pointer, never a paid/reviewed order.
            if (expired == 0 && rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .select(RechargeOrderEntity::getId)
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .eq(RechargeOrderEntity::getClerkUserId, owner)
                    .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                    .eq(RechargeOrderEntity::getOrderNo, order.getOrderNo())
                    .eq(RechargeOrderEntity::getStatus, "checkout_expired")
                    .isNull(RechargeOrderEntity::getPaidAt)
                    .last("FOR UPDATE")) == null) return;
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, user.getId())
                    .eq(UserSubscriptionEntity::getPendingUpgradeOrderNo, order.getOrderNo())
                    .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                    .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                    .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
        }
    }

    private void publishCheckoutExpiry(String stripeEventId, String stripeEventType, Session session) {
        var metadata = session.getMetadata();
        // The transaction has committed. A failed observer must not cause another webhook attempt.
        try {
            capturePaymentFailed(
                    firstNonBlank(metadata.get("clerk_user_id"), session.getClientReferenceId()),
                    session,
                    resolveAnalyticsPlanId(metadata),
                    resolveAnalyticsPackageType(metadata),
                    resolveAnalyticsFeatureCode(metadata),
                    0L,
                    "expired"
            );
        } catch (RuntimeException error) {
            log.warn("Checkout expiry analytics failed for event {}", stripeEventId, error);
        }
        try {
            notifyCheckoutExpired(stripeEventId, stripeEventType, session, metadata);
        } catch (RuntimeException error) {
            log.warn("Checkout expiry notification failed for event {}", stripeEventId, error);
        }
    }

    private boolean confirmedAsyncFailure(Session event, String type) {
        String user = event.getClientReferenceId();
        String attempt = event.getMetadata().get("checkout_attempt_id");
        if (!hasText(user) || !user.equals(event.getMetadata().get("clerk_user_id")) || !hasText(attempt)
                || !hasText(event.getId()) || !hasText(event.getPaymentIntent())
                || !"complete".equals(event.getStatus()) || !"unpaid".equals(event.getPaymentStatus())) return false;
        try {
            var page = retrieveStripeCheckoutSession(event.getId());
            if (page == null || !event.getId().equals(page.getId()) || !user.equals(page.getClientReferenceId())
                    || !Objects.equals(event.getCustomer(),page.getCustomer()) || !"payment".equals(page.getMode())
                    || !"complete".equals(page.getStatus()) || !"unpaid".equals(page.getPaymentStatus())
                    || !event.getPaymentIntent().equals(page.getPaymentIntent()) || page.getMetadata() == null
                    || !user.equals(page.getMetadata().get("clerk_user_id"))
                    || !type.equals(page.getMetadata().get("purchase_type"))
                    || !Objects.equals(event.getMetadata().get("pass_code"),page.getMetadata().get("pass_code"))
                    || !Objects.equals(event.getMetadata().get("addon_code"),page.getMetadata().get("addon_code"))
                    || !attempt.equals(page.getMetadata().get("checkout_attempt_id"))) return false;
            if ("subscription_upgrade_manual".equals(type)
                    && (!Objects.equals(event.getMetadata().get("upgrade_order_no"), page.getMetadata().get("upgrade_order_no"))
                        || !Objects.equals(event.getMetadata().get("current_subscription_id"),
                                page.getMetadata().get("current_subscription_id")))) return false;
            var intent = retrieveStripePaymentIntent(page.getPaymentIntent());
            if (intent == null || !page.getPaymentIntent().equals(intent.getId())
                    || !Long.valueOf(0).equals(intent.getAmountReceived())
                    || !("canceled".equals(intent.getStatus())
                        || ("requires_payment_method".equals(intent.getStatus()) && intent.getLastPaymentError() != null))) return false;
            if (!hasText(intent.getLatestCharge())) return true;
            var charge = retrieveStripeCharge(intent.getLatestCharge());
            return charge != null && intent.getLatestCharge().equals(charge.getId())
                    && intent.getId().equals(charge.getPaymentIntent()) && "failed".equals(charge.getStatus())
                    && Boolean.FALSE.equals(charge.getPaid()) && charge.getBalanceTransaction() == null;
        } catch (StripeException e) {
            throw new IllegalStateException("Cannot verify failed Checkout", e);
        }
    }

    private void handleCheckoutAsyncPaymentFailed(String stripeEventType, Session session) {
        Map<String, String> metadata = session.getMetadata();
        String type = metadata.get("purchase_type");
        if (com.studyagent.infra.service.simulation.SimulationPassService.PURCHASE_TYPE.equals(type)) {
            if (confirmedAsyncFailure(session,type)) checkoutGuard.finishSimulation(session.getClientReferenceId(), session);
            return;
        }
        // Recurring passes can still be collectible. Their checkout scan verifies termination.
        if ("study_pass".equals(type) && (hasText(session.getSubscription()) || "subscription".equals(session.getMode()))) return;
        String orderType = "subscription".equals(type) ? "subscription_initial" : type;
        String owner = firstNonBlank(metadata.get("clerk_user_id"), session.getClientReferenceId());
        if (!hasText(owner) || !hasText(session.getId()) || !"unpaid".equals(session.getPaymentStatus())
                || (hasText(session.getClientReferenceId()) && !owner.equals(session.getClientReferenceId()))) return;

        // A failed manual upgrade leaves the set of open membership orders. Do not
        // free that slot based on a stale event or an unverified payment attempt.
        boolean upgrade = "subscription_upgrade_manual".equals(type);
        String orderNo = metadata.get("upgrade_order_no");
        String subscriptionId = metadata.get("current_subscription_id");
        if (upgrade) {
            if (!hasText(orderNo) || !hasText(subscriptionId) || !hasText(session.getCustomer())
                    || !"payment".equals(session.getMode()) || !confirmedAsyncFailure(session, type)) {
                throw new ReviewRequiredException("Unverified upgrade payment failure: " + session.getId());
            }
        } else if (("addon".equals(type) || "study_pass".equals(type))
                && metadata.containsKey("checkout_attempt_id") && !confirmedAsyncFailure(session, type)) return;

        // Same lock order as successful fulfillment. A late failure can close its
        // own attempt, but must never clear a newer order or another contract.
        var member = upgrade ? userSubscriptionMapper.selectByUserForUpdate(owner) : null;
        int changed = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .eq(RechargeOrderEntity::getOrderType, orderType)
                .eq(RechargeOrderEntity::getClerkUserId, owner)
                .eq(upgrade, RechargeOrderEntity::getOrderNo, orderNo)
                .eq(upgrade, RechargeOrderEntity::getStripeSubscriptionId, subscriptionId)
                .isNull(RechargeOrderEntity::getPaidAt)
                .and(q -> q.isNull(RechargeOrderEntity::getStripePaymentIntentId)
                        .or().eq(RechargeOrderEntity::getStripePaymentIntentId, session.getPaymentIntent()))
                .in(RechargeOrderEntity::getStatus, List.of("pending", "pending_checkout", "checkout_created"))
                .set(RechargeOrderEntity::getStatus, "failed")
                .set(RechargeOrderEntity::getFailureReason, stripeEventType)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        if (changed == 1) {
            if (member != null && owner.equals(member.getClerkUserId())
                    && subscriptionId.equals(member.getStripeSubscriptionId())
                    && session.getCustomer().equals(member.getStripeCustomerId())
                    && orderNo.equals(member.getPendingUpgradeOrderNo())) {
                int cleared = userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                        .eq(UserSubscriptionEntity::getId, member.getId())
                        .eq(UserSubscriptionEntity::getClerkUserId, owner)
                        .eq(UserSubscriptionEntity::getStripeSubscriptionId, subscriptionId)
                        .eq(UserSubscriptionEntity::getPendingUpgradeOrderNo, orderNo)
                        .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                        .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                        .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
                if (cleared != 1) throw new IllegalStateException("Upgrade reservation changed during failure");
            }
            capturePaymentFailed(owner, session, resolveAnalyticsPlanId(metadata),
                    resolveAnalyticsPackageType(metadata), resolveAnalyticsFeatureCode(metadata), 0L, stripeEventType);
        }
    }

    private boolean handleManualUpgradeCheckoutCompleted(Session session, String clerkUserId) {
        if (!"paid".equals(session.getPaymentStatus())) {
            log.info("Manual subscription upgrade checkout is not paid yet: session={}, payment_status={}",
                    session.getId(), session.getPaymentStatus());
            return false;
        }
        String orderNo = session.getMetadata().get("upgrade_order_no");
        if (!hasText(orderNo) || !hasText(clerkUserId) || !hasText(session.getId())) {
            throw new ReviewRequiredException("Missing paid upgrade binding");
        }
        userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        var order = lockManualUpgrade(orderNo, clerkUserId);
        if (order == null || (hasText(order.getStripeSessionId()) && !order.getStripeSessionId().equals(session.getId()))
                || (hasText(order.getStripePaymentIntentId()) && !order.getStripePaymentIntentId().equals(session.getPaymentIntent()))) {
            throw new ReviewRequiredException("Paid upgrade does not match the original checkout: " + orderNo);
        }
        if ("completed".equals(order.getStatus())) return false;
        return attemptManualUpgradeSwitch(order, clerkUserId, session.getId(), session.getPaymentIntent());
    }

    private RechargeOrderEntity lockManualUpgrade(String orderNo, String userId) {
        return rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getOrderNo, orderNo)
                .eq(RechargeOrderEntity::getClerkUserId, userId)
                .eq(RechargeOrderEntity::getOrderType, "subscription_upgrade_manual")
                .last("LIMIT 1 FOR UPDATE"));
    }

    public void retryManualUpgradeSwitch(String orderNo) {
        if (!hasText(orderNo)) return;
        var candidate = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getOrderNo, orderNo)
                .eq(RechargeOrderEntity::getOrderType, "subscription_upgrade_manual")
                .eq(RechargeOrderEntity::getStatus, "switch_failed")
                .last("LIMIT 1"));
        if (candidate == null || !hasText(candidate.getClerkUserId())) return;
        // Keep the same lock order as a paid webhook. A callback or a new cancellation
        // can commit between the scheduler scan and acquisition of the member lock.
        var tx = new TransactionTemplate(transactionManager);
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.executeWithoutResult(status -> {
            String userId = candidate.getClerkUserId();
            userSubscriptionMapper.selectByUserForUpdate(userId);
            var order = lockManualUpgrade(orderNo, userId);
            if (order == null || !"switch_failed".equals(order.getStatus())) return;
            if (order.getPaidAt() == null || !hasText(order.getStripeSessionId()) || !hasText(order.getStripePaymentIntentId())) {
                markManualUpgradeReviewRequired(order, "manual_upgrade_retry_payment_unverified");
                return;
            }
            attemptManualUpgradeSwitch(order, userId, order.getStripeSessionId(), order.getStripePaymentIntentId());
        });
    }

    String annualResetEvidence(RechargeOrderEntity order, Subscription subscription, SubscriptionItem item) {
        if (!hasText(order.getBizContext())
                || item.getPrice() == null || !hasText(item.getPrice().getId())
                || !hasText(subscription.getLatestInvoice())) return null;
        var snapshot = com.stripe.net.ApiResource.GSON.fromJson(order.getBizContext(), JsonObject.class);
        if (snapshot == null || !snapshot.has("old_period_time_zone")) return null;
        if (!"annual_full".equals(order.getUpgradeChargeType()) && !snapshot.has(ANNUAL_START)) return null;
        String quoted = readString(snapshot, "subscription_latest_invoice_id");
        if (hasText(quoted) && !"null".equals(quoted) && !quoted.equals(subscription.getLatestInvoice())) return null;
        snapshot.addProperty("subscription_latest_invoice_id", subscription.getLatestInvoice());
        snapshot.addProperty("old_price_id", item.getPrice().getId());
        return snapshot.toString();
    }

    private static final String UPGRADE_REFUND_RETRY = "manual_upgrade_refund_retry:";

    private String pendingRefundReason(RechargeOrderEntity order) {
        if (!"switch_failed".equals(order.getStatus()) || !hasText(order.getFailureReason())) return null;
        String failure = order.getFailureReason();
        if (failure.startsWith(UPGRADE_REFUND_RETRY)) return failure.substring(UPGRADE_REFUND_RETRY.length());
        // Compatibility with switch failures written before refund retries were distinguished.
        return failure.startsWith("Refund Checkout failed: ") ? "previous_refund_unconfirmed" : null;
    }

    // Only a positive match to the paid Checkout proves a full refund. The catalog
    // price and the frozen quote can both exceed the amount collected after a coupon.
    String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId)
            throws StripeException {
        if (!hasText(sessionId) || !sessionId.equals(order.getStripeSessionId()) || !hasText(paymentIntentId)
                || (hasText(order.getStripePaymentIntentId()) && !paymentIntentId.equals(order.getStripePaymentIntentId())))
            return "upgrade_refund_binding_unverified";
        var session = retrieveStripeCheckoutSession(sessionId);
        if (session == null || !sessionId.equals(session.getId()) || !"paid".equals(session.getPaymentStatus())
                || !paymentIntentId.equals(session.getPaymentIntent()) || !hasText(session.getCurrency())
                || !session.getCurrency().equalsIgnoreCase(order.getCurrency())
                || session.getAmountTotal() == null || session.getAmountTotal() <= 0
                || session.getMetadata() == null || !"subscription_upgrade_manual".equals(session.getMetadata().get("purchase_type"))
                || !Objects.equals(order.getOrderNo(), session.getMetadata().get("upgrade_order_no"))
                || !Objects.equals(order.getClerkUserId(), session.getMetadata().get("clerk_user_id"))
                || !Objects.equals(order.getStripeSubscriptionId(), session.getMetadata().get("current_subscription_id")))
            return "upgrade_refund_checkout_unverified";
        Refund refund = createCheckoutRefund(paymentIntentId, sessionId, "manual-upgrade-refund");
        if (refund == null || !hasText(refund.getId())) return "upgrade_refund_missing_receipt";
        if (!paymentIntentId.equals(refund.getPaymentIntent()) || !session.getAmountTotal().equals(refund.getAmount())
                || !session.getCurrency().equalsIgnoreCase(refund.getCurrency()))
            return "upgrade_refund_receipt_mismatch:" + refund.getId();
        return "succeeded".equals(refund.getStatus()) ? null
                : "upgrade_refund_" + Objects.toString(refund.getStatus(),"unknown") + ":" + refund.getId();
    }

    // A refund may have reached Stripe before a local rollback. A redelivered
    // paid Checkout alone must not switch the contract in that case.
    boolean upgradePaymentAvailable(String paymentIntentId, String currency) throws StripeException {
        return unrefundedPayment(paymentIntentId, currency, null);
    }

    private boolean availableForGrant(Session session, RechargeOrderEntity order) {
        try {
            if (session.getAmountTotal() != null && session.getAmountTotal() > 0
                    && unrefundedPayment(session.getPaymentIntent(),session.getCurrency(),session.getAmountTotal()))
                return true;
        } catch (StripeException unavailable) {
            throw new IllegalStateException("Cannot verify paid Checkout: " + session.getId(), unavailable);
        }
        if (rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .set(RechargeOrderEntity::getStatus, "review_required")
                .set(RechargeOrderEntity::getStripePaymentIntentId, session.getPaymentIntent())
                .set(RechargeOrderEntity::getFailureReason, "checkout_payment_unverified")
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now())) != 1)
            throw new IllegalStateException("Cannot save Checkout review");
        return false;
    }

    boolean unrefundedPayment(String paymentIntentId, String currency, Long total) throws StripeException {
        if (!hasText(paymentIntentId)) return false;
        var payment = retrieveStripePaymentIntent(paymentIntentId);
        if (payment == null || !paymentIntentId.equals(payment.getId()) || !"succeeded".equals(payment.getStatus())
                || payment.getAmountReceived() == null || payment.getAmountReceived() <= 0
                || (total != null && !total.equals(payment.getAmountReceived()))
                || !hasText(payment.getLatestCharge())) return false;
        var charge = retrieveStripeCharge(payment.getLatestCharge());
        return charge != null && payment.getLatestCharge().equals(charge.getId())
                && paymentIntentId.equals(charge.getPaymentIntent())
                && hasText(currency) && currency.equalsIgnoreCase(payment.getCurrency())
                && currency.equalsIgnoreCase(charge.getCurrency())
                && payment.getAmountReceived().equals(charge.getAmountCaptured())
                && Boolean.TRUE.equals(charge.getPaid()) && Boolean.TRUE.equals(charge.getCaptured())
                && Boolean.FALSE.equals(charge.getRefunded()) && Long.valueOf(0L).equals(charge.getAmountRefunded())
                && Boolean.FALSE.equals(charge.getDisputed());
    }

    boolean attemptManualUpgradeSwitch(
            RechargeOrderEntity order,
            String clerkUserId,
            String stripeSessionId,
            String stripePaymentIntentId) {
        if (!hasText(clerkUserId)) {
            throw new IllegalStateException("Manual subscription upgrade order has no clerk user id: " + order.getOrderNo());
        }
        UserSubscriptionEntity current =
                userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (!markManualUpgradeOrderSwitching(order, stripeSessionId, stripePaymentIntentId)) {
            return false;
        }
        Subscription subscription;
        String refundReason = pendingRefundReason(order);
        try {
            subscription = retrieveStripeSubscription(order.getStripeSubscriptionId());
            Long frozen = frozenAnnualStart(order);
            if (frozen != null && subscription != null && subscription.getMetadata() != null
                    && frozen.toString().equals(subscription.getMetadata().get(ANNUAL_START))) {
                // The first request reached Stripe but local completion was lost. Avoid both a
                // second switch and refunding a checkout that may already be in use.
                markManualUpgradeReviewRequired(order, "annual_upgrade_outcome_unverified");
                return false;
            }
            // This marker commits with the remote price even if the entire local webhook
            // transaction (including the frozen annual start) rolls back.
            String appliedOrder = subscription == null || subscription.getMetadata() == null
                    ? null : subscription.getMetadata().get(UPGRADE_ORDER);
            if (hasText(appliedOrder) && appliedOrder.equals(order.getOrderNo())) {
                markManualUpgradeReviewRequired(order, "manual_upgrade_outcome_unverified");
                return false;
            }
            // An unanswered refund must not become a plan switch when eligibility changes.
            ManualUpgradeValidation validation = refundReason == null
                    ? validateManualUpgradeForSwitch(order, current, subscription)
                    : ManualUpgradeValidation.changed(refundReason);
            if (validation.kind() == ManualUpgradeValidationKind.REVIEW_REQUIRED) {
                markManualUpgradeReviewRequired(order, validation.reason());
                clearPendingUpgradeCheckoutByOrderNo(order.getOrderNo());
                return false;
            }
            if (validation.kind() == ManualUpgradeValidationKind.RETRYABLE) {
                throw new IllegalStateException(validation.reason());
            }
            if (validation.kind() == ManualUpgradeValidationKind.CONFIRMED_CHANGED) {
                // A previous timed-out update may itself have changed the remote price/period.
                if (frozen != null || (!hasText(appliedOrder) && mayHaveAppliedLegacyAnnualSwitch(subscription, order))) {
                    markManualUpgradeReviewRequired(order, "annual_upgrade_outcome_unverified");
                    return false;
                }
                refundReason = validation.reason();
                String review = manualUpgradeRefundReview(order,
                        firstNonBlank(stripePaymentIntentId, order.getStripePaymentIntentId()),
                        firstNonBlank(stripeSessionId, order.getStripeSessionId()));
                if (review == null) markManualUpgradeRefunded(order, refundReason);
                else markManualUpgradeReviewRequired(order, review);
                clearPendingUpgradeCheckoutByOrderNo(order.getOrderNo());
                return false;
            }
            // Legacy and non-credit quotes do not all pass through credit-basis validation.
            // An out-of-date local membership cannot authorize a remote switch.
            if (!BillingEntitlementPolicy.allowsPlanRefresh(subscription.getStatus())) {
                throw new IllegalStateException("upgrade_source_status_unverified");
            }
            if (!upgradePaymentAvailable(firstNonBlank(stripePaymentIntentId, order.getStripePaymentIntentId()), order.getCurrency())) {
                markManualUpgradeReviewRequired(order, "manual_upgrade_payment_unavailable");
                clearPendingUpgradeCheckoutByOrderNo(order.getOrderNo());
                return false;
            }
            if (subscription.getItems() == null
                    || subscription.getItems().getData() == null
                    || subscription.getItems().getData().size() != 1) {
                throw new IllegalStateException("Subscription must contain one item");
            }
            SubscriptionItem item = subscription.getItems().getData().get(0);
            SubscriptionPlanEntity currentPlan;
            SubscriptionPlanEntity targetPlan;
            if (current != null && hasText(current.getPricingZone())) {
                // 会员合同动作（路径②）：区价/币种取自合同三列，与下单时报价同源；
                // 切换目标必须落在区价 Price 上，绝不静默换回目录价。
                currentPlan = applyZoneMemberPlan(
                        requirePlan(order.getPlanCode()),
                        zonePricing.memberSelection(current, order.getPlanCode(),
                                ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN));
                targetPlan = applyZoneMemberPlan(
                        requirePlan(order.getTargetPlanCode()),
                        zonePricing.memberSelection(current, order.getTargetPlanCode(),
                                ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN));
            } else {
                String currency = BillingPricingService.subscriptionCurrency(subscription);
                currentPlan = pricedWebhookPlan(requirePlan(order.getPlanCode()), currency);
                targetPlan = pricedWebhookPlan(requirePlan(order.getTargetPlanCode()), currency);
            }
            boolean temporaryStop = false;
            if (IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())
                    && !IntroTrialPlans.isOneTimeProTrialPlanCode(current.getPlanCode())) {
                try {
                    temporaryStop = protectPaidTrialSwitch(order, current, subscription, targetPlan);
                } catch (BillingDomainException | TrialSwitchConflict conflict) {
                    markManualUpgradeReviewRequired(order, "trial_upgrade_protection_unverified");
                    return false;
                }
            } else {
                if (BillingDomainServiceImpl.isWeeklyPrice(subscription)) {
                    markManualUpgradeReviewRequired(order, "unmatched_weekly_upgrade_source");
                    return false;
                }
                releasePendingScheduleIfPresent(current, subscription);
            }

            ManualUpgradeSwitchStrategy strategy = resolveManualUpgradeSwitchStrategy(order, currentPlan, targetPlan,
                    frozen == null ? resolveStripeSubscriptionNow(subscription, LocalDateTime.now(ZoneOffset.UTC))
                            : fromEpoch(frozen));
            if (strategy.annualStartEpoch() != null && frozen == null && hasText(order.getBizContext())) {
                // The Stripe idempotency key is per order. Its trial_end must not drift on a scheduler retry.
                var context = com.google.gson.JsonParser.parseString(order.getBizContext()).getAsJsonObject();
                context.addProperty(ANNUAL_START, strategy.annualStartEpoch());
                if (rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getId, order.getId())
                        .eq(RechargeOrderEntity::getStatus, "switching")
                        .set(RechargeOrderEntity::getBizContext, context.toString())) != 1) {
                    throw new IllegalStateException("Cannot persist annual upgrade period");
                }
                order.setBizContext(context.toString());
            }
            // Freeze the actual pre-switch invoice even for non-credit monthly to yearly orders.
            String resetEvidence = annualResetEvidence(order, subscription, item);
            Subscription updated = updateStripeSubscription(
                    subscription,
                    buildManualUpgradeUpdateParams(item, targetPlan, clerkUserId, order.getOrderNo(), strategy,
                            !temporaryStop && shouldResumePaidUpgrade(order, subscription), temporaryStop),
                    RequestOptions.builder()
                            .setIdempotencyKey("manual-upgrade-switch:" + order.getOrderNo())
                            .build());
            if (temporaryStop && (updated == null || !subscription.getId().equals(updated.getId())
                    || updated.getSchedule() != null || updated.getCancelAt() != null
                    || !Boolean.FALSE.equals(updated.getCancelAtPeriodEnd())
                    || !BillingPricingService.canResumeWithoutSchedule(updated)
                    || updated.getMetadata() == null || !order.getOrderNo().equals(updated.getMetadata().get(UPGRADE_ORDER))
                    || !targetPlan.getBillingInterval().equals(updated.getItems().getData().get(0).getPrice().getRecurring().getInterval())
                    || !Long.valueOf(1).equals(updated.getItems().getData().get(0).getPrice().getRecurring().getIntervalCount())
                    || !targetPlan.getStripePriceId().equals(updated.getItems().getData().get(0).getPrice().getId()))) {
                markManualUpgradeReviewRequired(order, "trial_upgrade_outcome_unverified");
                return false;
            }
            clearPaidTrialPendingConversionTarget(current);
            Long periodStartEpoch = resolvePeriodEpoch(null, resolveSubscriptionPeriodStart(updated));
            Long periodEndEpoch = resolvePeriodEpoch(null, resolveSubscriptionPeriodEnd(updated));
            if (strategy.annualStartEpoch() != null && (!strategy.trialEndEpoch().equals(periodEndEpoch)
                    || !strategy.annualStartEpoch().equals(annualQuotaStart(updated, targetPlan, periodEndEpoch))
                    || periodStartEpoch == null || periodStartEpoch >= periodEndEpoch
                    || !order.getStripeSubscriptionId().equals(updated.getId())
                    || !targetPlan.getPlanCode().equals(resolveSubscriptionPlan(updated).plan().getPlanCode()))) {
                markManualUpgradeReviewRequired(order, "annual_upgrade_period_unverified");
                return false;
            }
            // Keep the provider's period for subsequent receipt checks. Stripe may retain its
            // old start across upgrades, while the first quota month starts at the new switch.
            Instant quotaStart = instant(strategy.annualStartEpoch() == null ? periodStartEpoch : strategy.annualStartEpoch());
            Instant quotaPeriodEnd = "year".equals(targetPlan.getBillingInterval())
                    ? quotaStart.atZone(strategy.annualStartEpoch() == null ? ZoneOffset.UTC : DateTimeFormats.APP_ZONE)
                            .plusMonths(1).toInstant()
                    : instant(periodEndEpoch);

            syncSubscription(updated, false, false, periodStartEpoch, periodEndEpoch);
            rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .set(RechargeOrderEntity::getStatus, "switched")
                    .set(resetEvidence != null, RechargeOrderEntity::getBizContext, resetEvidence)
                    .set(RechargeOrderEntity::getUpgradeEffectiveAt, fromEpoch(periodStartEpoch))
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
            // The checkout upgrade grant is additive. That preserves leftover quota when moving
            // up a tier, but a lower-tier purchase has to replace it, otherwise the new plan's
            // allowance would stack on top of the previous (higher) one.
            if (tierRank(targetPlan.getTier()) < tierRank(currentPlan.getTier())) {
                quotaGateway().clearPlanQuota(
                        clerkUserId,
                        updated.getId(),
                        targetPlan.getPlanCode(),
                        "manual-upgrade-lower-tier:" + order.getOrderNo());
            }
            quotaGateway().grantUpgradeFromCheckout(
                    clerkUserId,
                    updated.getId(),
                    targetPlan.getPlanCode(),
                    quotaStart,
                    quotaPeriodEnd,
                    order.getOrderNo());
            completeManualUpgradeOrder(order, updated, stripeSessionId, stripePaymentIntentId, periodStartEpoch);
            return true;
        } catch (StripeException | IllegalStateException e) {
            rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .set(RechargeOrderEntity::getStatus, "switch_failed")
                    .set(RechargeOrderEntity::getFailureReason, refundReason == null
                            ? e.getMessage() : UPGRADE_REFUND_RETRY + refundReason)
                    .setSql("switch_attempts = COALESCE(switch_attempts, 0) + 1")
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
            log.warn("Manual subscription upgrade switch deferred for order {}: {}",
                    order.getOrderNo(), e.getMessage());
            return false;
        } catch (RuntimeException e) {
            rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .set(RechargeOrderEntity::getStatus, "quota_failed")
                    .set(RechargeOrderEntity::getFailureReason, e.getMessage())
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
            throw e;
        }
    }

    private boolean mayHaveAppliedLegacyAnnualSwitch(Subscription subscription, RechargeOrderEntity order) {
        if (subscription == null || subscription.getMetadata() == null
                || !hasText(subscription.getMetadata().get(ANNUAL_START))) return false;
        // Pre-marker orders cannot prove ownership of an already switched annual price.
        var items = subscription.getItems();
        if (items == null || items.getData() == null || items.getData().size() != 1
                || Boolean.TRUE.equals(items.getHasMore())) return true;
        var item = items.getData().get(0);
        return item == null || item.getPrice() == null || !hasText(item.getPrice().getId())
                || subscriptionPriceStillMatchesPlan(item.getPrice().getId(), order.getTargetPlanCode());
    }

    private ManualUpgradeValidation validateManualUpgradeForSwitch(
            RechargeOrderEntity order,
            UserSubscriptionEntity current,
            Subscription subscription) throws StripeException {
        String bizContext = order.getBizContext();
        ManualUpgradeQuoteSnapshot snapshot;
        try {
            snapshot = parseManualUpgradeQuoteSnapshot(bizContext);
        } catch (IllegalStateException e) {
            return ManualUpgradeValidation.changed("upgrade_quote_snapshot_invalid");
        }
        if (snapshot == null && hasText(bizContext)) {
            return ManualUpgradeValidation.changed("upgrade_quote_snapshot_invalid");
        }
        if (current == null
                || !Objects.equals(order.getClerkUserId(), current.getClerkUserId())) {
            return ManualUpgradeValidation.changed("upgrade_source_owner_changed");
        }
        if (!BillingEntitlementPolicy.allowsPlanRefresh(current.getStatus())) {
            return ManualUpgradeValidation.changed("upgrade_source_subscription_ineligible");
        }
        if (!Objects.equals(order.getStripeSubscriptionId(), current.getStripeSubscriptionId())
                || subscription == null
                || !Objects.equals(order.getStripeSubscriptionId(), subscription.getId())) {
            return ManualUpgradeValidation.changed("upgrade_source_subscription_changed");
        }
        if (!Objects.equals(order.getPlanCode(), current.getPlanCode())) {
            return ManualUpgradeValidation.changed("upgrade_source_plan_changed");
        }
        if (snapshot == null) {
            // Orders created before quote snapshots were introduced still
            // receive owner, subscription, eligibility and plan validation.
            return ManualUpgradeValidation.consistent();
        }
        Long remotePeriodStart = resolveSubscriptionPeriodStart(subscription);
        Long remotePeriodEnd = resolveSubscriptionPeriodEnd(subscription);
        BillingPeriodTimes.Comparison period = BillingPeriodTimes.compareSnapshot(
                snapshot.oldPeriodStart(), snapshot.oldPeriodEnd(), snapshot.oldPeriodTimeZone(),
                current, remotePeriodStart, remotePeriodEnd);
        if (period == BillingPeriodTimes.Comparison.UNVERIFIED) {
            return ManualUpgradeValidation.retryable("upgrade_source_period_unverified");
        }
        if (period == BillingPeriodTimes.Comparison.CHANGED) {
            return ManualUpgradeValidation.changed("upgrade_source_period_changed");
        }
        SubscriptionPlanEntity currentPlanCatalog = requirePlan(order.getPlanCode());
        if (!hasText(currentPlanCatalog.getStripePriceId())
                || subscription.getItems() == null
                || subscription.getItems().getData() == null
                || subscription.getItems().getData().size() != 1
                || subscription.getItems().getData().get(0).getPrice() == null
                || !subscriptionPriceStillMatchesPlan(
                        subscription.getItems().getData().get(0).getPrice().getId(),
                        order.getPlanCode())) {
            return ManualUpgradeValidation.changed("upgrade_source_price_changed");
        }
        if (snapshot.legacy()) {
            return validateLegacyManualUpgradeSnapshot(order, snapshot, subscription);
        }
        return validateVersionedManualUpgradeSnapshot(order, current, subscription, snapshot);
    }

    private ManualUpgradeValidation validateLegacyManualUpgradeSnapshot(
            RechargeOrderEntity order,
            ManualUpgradeQuoteSnapshot snapshot,
            Subscription subscription) throws StripeException {
        boolean suspiciousZeroCredit = (snapshot.currentNetPaidCents() == null
                || snapshot.currentNetPaidCents() == 0)
                && ((snapshot.remainingAnnualMonthsExcludingCurrent() != null
                && snapshot.remainingAnnualMonthsExcludingCurrent() > 0)
                || "annual_diff".equals(order.getUpgradeChargeType()));
        if (suspiciousZeroCredit) {
            return ManualUpgradeValidation.review("legacy_zero_credit_quote_review");
        }
        if (hasText(snapshot.sourceInvoiceId())) {
            if (!snapshot.sourceInvoiceId().equals(subscription.getLatestInvoice())) {
                return ManualUpgradeValidation.changed("upgrade_source_invoice_changed");
            }
            Invoice invoice = retrieveStripeInvoice(snapshot.sourceInvoiceId());
            int currentNetPaid = resolveInvoiceNetPaidCents(invoice);
            if (snapshot.currentNetPaidCents() == null
                    || currentNetPaid != snapshot.currentNetPaidCents()) {
                return ManualUpgradeValidation.changed("upgrade_source_credit_changed");
            }
        }
        return ManualUpgradeValidation.consistent();
    }

    private ManualUpgradeValidation validateVersionedManualUpgradeSnapshot(
            RechargeOrderEntity order,
            UserSubscriptionEntity current,
            Subscription subscription,
            ManualUpgradeQuoteSnapshot snapshot) {
        SubscriptionPlanEntity currentPlan = resolvePlanForManualUpgrade(
                order.getPlanCode(), current, subscription);
        SubscriptionPlanEntity targetPlan = resolvePlanForManualUpgrade(
                order.getTargetPlanCode(), current, subscription);
        String expectedChargeType = resolveManualUpgradeChargeType(order, currentPlan, targetPlan);
        String nonCreditSourceType = UpgradeCreditBasisResolver.nonCreditSourceType(
                current, currentPlan, targetPlan);
        if (nonCreditSourceType != null) {
            if (!Objects.equals(snapshot.sourceType(), nonCreditSourceType)
                    || snapshot.sourceInvoiceId() != null
                    || snapshot.sourceOrderNo() != null
                    || snapshot.sourcePaymentIntentId() != null) {
                return ManualUpgradeValidation.changed("upgrade_source_invoice_changed");
            }
            if (snapshot.currentNetPaidCents() == null
                    || snapshot.currentNetPaidCents() != 0
                    || (snapshot.creditCents() != null && snapshot.creditCents() != 0)) {
                return ManualUpgradeValidation.changed("upgrade_source_credit_changed");
            }
            if (snapshot.switchStrategy() != null
                    && !snapshot.switchStrategy().equals(expectedChargeType)) {
                return ManualUpgradeValidation.changed("upgrade_switch_strategy_changed");
            }
            return ManualUpgradeValidation.consistent();
        }
        UpgradeCreditBasisResolver.Basis basis;
        try {
            UpgradeCreditBasisResolver resolver = new UpgradeCreditBasisResolver(
                    rechargeOrderMapper, subscriptionPaymentRecoveryMapper, upgradeCreditGateway(), snapshot.snapshotVersion());
            basis = resolver.resolve(
                    current.getClerkUserId(),
                    current,
                    currentPlan,
                    order.getOrderNo());
        } catch (StripeException e) {
            throw new IllegalStateException("Upgrade credit source read failed: " + e.getMessage(), e);
        } catch (BillingDomainException e) {
            if (snapshot.snapshotVersion() >= UpgradeChargeCalculator.TRANSFER_VERSION) {
                return ManualUpgradeValidation.review("upgrade_transfer_unverified");
            }
            return ManualUpgradeValidation.retryable("upgrade_source_unavailable:" + e.getMessage());
        }
        if (snapshot.snapshotVersion() >= UpgradeChargeCalculator.TRANSFER_VERSION) {
            Integer months = snapshot.remainingAnnualMonthsExcludingCurrent();
            Integer target = snapshot.targetPriceCents();
            if (snapshot.snapshotVersion() != UpgradeChargeCalculator.TRANSFER_VERSION
                    || !Objects.equals(snapshot.carriedCreditCents(), basis.carriedCreditCents())
                    || !Objects.equals(snapshot.currentNetPaidCents(), basis.netPaidCents())
                    || !Objects.equals(snapshot.sourceInvoiceId(), basis.sourceInvoiceId())
                    || !Objects.equals(snapshot.sourceOrderNo(), basis.sourceOrderNo())
                    || !Objects.equals(snapshot.sourcePaymentIntentId(), basis.sourcePaymentIntentId())
                    || !Objects.equals(snapshot.sourceType(), basis.sourceType())
                    || months == null || months < 0 || months > 11 || target == null || target <= 0
                    || !Objects.equals(snapshot.creditCents(), UpgradeChargeCalculator.annualCredit(
                            basis.netPaidCents(), basis.carriedCreditCents(), months, target))
                    || !Objects.equals(order.getQuotedAmountCents(), target - snapshot.creditCents())) {
                return ManualUpgradeValidation.review("upgrade_transfer_value_changed");
            }
        }
        if (!Objects.equals(snapshot.sourceType(), basis.sourceType())
                || !Objects.equals(snapshot.sourceInvoiceId(), basis.sourceInvoiceId())
                || !Objects.equals(snapshot.sourceOrderNo(), basis.sourceOrderNo())
                || !Objects.equals(snapshot.sourcePaymentIntentId(), basis.sourcePaymentIntentId())) {
            return ManualUpgradeValidation.changed("upgrade_source_invoice_changed");
        }
        if (snapshot.currentNetPaidCents() == null
                || snapshot.currentNetPaidCents() != basis.netPaidCents()) {
            return ManualUpgradeValidation.changed("upgrade_source_credit_changed");
        }
        if (snapshot.switchStrategy() != null
                && !snapshot.switchStrategy().equals(expectedChargeType)) {
            return ManualUpgradeValidation.changed("upgrade_switch_strategy_changed");
        }
        return ManualUpgradeValidation.consistent();
    }

    private SubscriptionPlanEntity resolvePlanForManualUpgrade(
            String planCode,
            UserSubscriptionEntity current,
            Subscription subscription) {
        if (current != null && hasText(current.getPricingZone())) {
            return applyZoneMemberPlan(
                    requirePlan(planCode),
                    zonePricing.memberSelection(current, planCode,
                            ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN));
        }
        String currency = BillingPricingService.subscriptionCurrency(subscription);
        return pricedWebhookPlan(requirePlan(planCode), currency);
    }

    private UpgradeCreditBasisResolver.Gateway upgradeCreditGateway() {
        return new UpgradeCreditBasisResolver.Gateway() {
            @Override
            public Subscription retrieveSubscription(String subscriptionId) throws StripeException {
                return retrieveStripeSubscription(subscriptionId);
            }

            @Override
            public Invoice retrieveInvoice(String invoiceId) throws StripeException {
                return retrieveStripeInvoice(invoiceId);
            }

            @Override
            public Charge retrieveCharge(String chargeId) throws StripeException {
                return retrieveStripeCharge(chargeId);
            }

            @Override
            public Session retrieveCheckoutSession(String sessionId) throws StripeException {
                return retrieveStripeCheckoutSession(sessionId);
            }

            @Override
            public PaymentIntent retrievePaymentIntent(String paymentIntentId) throws StripeException {
                return retrieveStripePaymentIntent(paymentIntentId);
            }

            @Override
            public List<Invoice> listCustomerInvoices(String customerId) throws StripeException {
                return listStripeCustomerInvoices(customerId);
            }
        };
    }

    private ManualUpgradeQuoteSnapshot parseManualUpgradeQuoteSnapshot(String bizContext) {
        if (!hasText(bizContext)) {
            return null;
        }
        try {
            JsonObject json = com.stripe.net.ApiResource.GSON.fromJson(bizContext, JsonObject.class);
            if (json == null) {
                return null;
            }
            int version = json.has("snapshot_version") && !json.get("snapshot_version").isJsonNull()
                    ? json.get("snapshot_version").getAsInt()
                    : 0;
            if (version >= 2) {
                if (!json.has("current_net_paid_cents")) {
                    throw new IllegalStateException("Invalid manual-upgrade quote snapshot");
                }
                return new ManualUpgradeQuoteSnapshot(
                        version,
                        normalizeSnapshotText(readString(json, "source_type")),
                        normalizeSnapshotText(readString(json, "source_invoice_id")),
                        normalizeSnapshotText(readString(json, "source_order_no")),
                        normalizeSnapshotText(readString(json, "source_payment_intent_id")),
                        normalizeSnapshotText(readString(json, "subscription_latest_invoice_id")),
                        readInteger(json, "current_net_paid_cents"),
                        readInteger(json, "carried_credit_cents"),
                        readInteger(json, "target_price_cents"),
                        readInteger(json, "credit_cents"),
                        normalizeSnapshotText(readString(json, "switch_strategy")),
                        readInteger(json, "remaining_annual_months_excluding_current"),
                        json.has("old_period_time_zone") && !json.get("old_period_time_zone").isJsonPrimitive()
                                ? null : normalizeSnapshotText(readString(json, "old_period_time_zone")),
                        parseSnapshotTime(json, "old_period_start"),
                        parseSnapshotTime(json, "old_period_end"));
            }
            if (!json.has("old_period_start")
                    || !json.has("old_period_end")
                    || !json.has("current_net_paid_cents")) {
                return null;
            }
            return new ManualUpgradeQuoteSnapshot(
                    0,
                    null,
                    normalizeSnapshotText(readString(json, "source_invoice_id")),
                    null,
                    null,
                    null,
                    readInteger(json, "current_net_paid_cents"),
                    null,
                    null,
                    readInteger(json, "credit_cents"),
                    null,
                    readInteger(json, "remaining_annual_months_excluding_current"),
                    null,
                    parseSnapshotTime(json, "old_period_start"),
                    parseSnapshotTime(json, "old_period_end"));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Invalid manual-upgrade quote snapshot", e);
        }
    }

    private static Integer readInteger(JsonObject json, String key) {
        if (json == null || !json.has(key) || json.get(key).isJsonNull()) {
            return null;
        }
        return json.get(key).getAsInt();
    }

    private void markManualUpgradeReviewRequired(RechargeOrderEntity order, String reason) {
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .set(RechargeOrderEntity::getStatus, "review_required")
                .set(RechargeOrderEntity::getFailureReason, reason)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private static String normalizeSnapshotText(String value) {
        return value == null || value.isBlank() || "null".equalsIgnoreCase(value)
                ? null
                : value;
    }

    private static LocalDateTime parseSnapshotTime(JsonObject json, String key) {
        if (!json.has(key) || !json.get(key).isJsonPrimitive()) {
            return null;
        }
        try {
            return LocalDateTime.parse(json.get(key).getAsString());
        } catch (java.time.format.DateTimeParseException invalidPeriod) {
            return null;
        }
    }


    private int resolveInvoiceNetPaidCents(Invoice invoice) throws StripeException {
        if (invoice == null) {
            throw new IllegalStateException("Upgrade source invoice is missing");
        }
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        Long subtotal = invoice.getSubtotalExcludingTax() != null
                ? invoice.getSubtotalExcludingTax()
                : invoice.getSubtotal();
        long netBeforeRefund = subtotal == null
                ? amountPaid
                : Math.min(amountPaid, Math.max(0L, subtotal));
        long refunded = 0L;
        if (hasText(invoice.getCharge())) {
            Charge charge = retrieveStripeCharge(invoice.getCharge());
            refunded = charge == null || charge.getAmountRefunded() == null
                    ? 0L
                    : charge.getAmountRefunded();
        }
        return (int) Math.min(Integer.MAX_VALUE, Math.max(0L, netBeforeRefund - refunded));
    }

    private void markManualUpgradeRefunded(RechargeOrderEntity order, String reason) {
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .set(RechargeOrderEntity::getStatus, "refunded")
                .set(RechargeOrderEntity::getFailureReason, reason)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    Subscription updateStripeSubscription(
            Subscription subscription,
            SubscriptionUpdateParams params,
            RequestOptions options) throws StripeException {
        return subscription.update(params, options);
    }

    static String resolveManualUpgradeChargeType(
            RechargeOrderEntity order,
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan) {
        String currentInterval = currentPlan == null ? null : currentPlan.getBillingInterval();
        String targetInterval = targetPlan == null ? null : targetPlan.getBillingInterval();
        String chargeType = order == null ? null : order.getUpgradeChargeType();
        Integer chargedAmount = order == null
                ? null
                : (order.getQuotedAmountCents() != null ? order.getQuotedAmountCents() : order.getPriceCents());
        if (chargeType == null || chargeType.isBlank()) {
            // 历史订单没有显式策略时才按金额/周期兼容推断；新订单已有明确策略，不能再仅凭金额相等重判。
            boolean targetAnnualFullAmount = "year".equals(currentInterval)
                    && "year".equals(targetInterval)
                    && targetPlan != null
                    && targetPlan.getPriceCents() != null
                    && chargedAmount != null
                    && chargedAmount.intValue() == targetPlan.getPriceCents();
            if (targetAnnualFullAmount) {
                chargeType = "annual_full";
            } else if ("month".equals(currentInterval) && "month".equals(targetInterval)) {
                chargeType = "monthly_full";
            } else if ("month".equals(currentInterval) && "year".equals(targetInterval)) {
                chargeType = "annual_full";
            } else {
                chargeType = "annual_diff";
            }
        }
        return chargeType;
    }

    private Long frozenAnnualStart(RechargeOrderEntity order) {
        if (!hasText(order.getBizContext()) || !order.getBizContext().contains(ANNUAL_START)) return null;
        var context = com.google.gson.JsonParser.parseString(order.getBizContext()).getAsJsonObject();
        return context.has(ANNUAL_START) ? context.get(ANNUAL_START).getAsLong() : null;
    }

    // Only the prepaid year uses the upgrade's quota anchor. Later years renew normally.
    private static Long annualQuotaStart(Subscription sub, SubscriptionPlanEntity plan, Long end) {
        return sub != null && end != null && end.equals(sub.getTrialEnd())
                ? verifiedAnnualUpgradeStart(sub, plan) : null;
    }

    private static Long verifiedAnnualUpgradeStart(Subscription sub, SubscriptionPlanEntity plan) {
        Long end = sub.getTrialEnd();
        if (end == null || sub.getMetadata() == null || !"year".equals(plan.getBillingInterval())) return null;
        String value = sub.getMetadata().get(ANNUAL_START);
        if (value == null) return null;
        try {
            long start = Long.parseLong(value);
            return start > 0 && Instant.ofEpochSecond(start).atOffset(ZoneOffset.UTC).plusYears(1).toEpochSecond() == end
                    ? start : null;
        } catch (NumberFormatException | java.time.DateTimeException invalid) {
            return null;
        }
    }

    static ManualUpgradeSwitchStrategy resolveManualUpgradeSwitchStrategy(
            RechargeOrderEntity order,
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan,
            LocalDateTime nowUtc) {
        String chargeType = resolveManualUpgradeChargeType(order, currentPlan, targetPlan);
        if ("monthly_full".equals(chargeType)) {
            return new ManualUpgradeSwitchStrategy(
                    ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL,
                    nowUtc.plusMonths(1).toEpochSecond(ZoneOffset.UTC));
        }
        if (("annual_diff".equals(chargeType) || "annual_full".equals(chargeType))
                && currentPlan != null && targetPlan != null && "year".equals(currentPlan.getBillingInterval())
                && "year".equals(targetPlan.getBillingInterval()) && currentPlan.getTier() != null && targetPlan.getTier() != null
                && tierRank(targetPlan.getTier()) > tierRank(currentPlan.getTier())
                && !IntroTrialPlans.isIntroTrialPlanCode(currentPlan.getPlanCode())) {
            return new ManualUpgradeSwitchStrategy(ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL,
                    nowUtc.plusYears(1).toEpochSecond(ZoneOffset.UTC), nowUtc.toEpochSecond(ZoneOffset.UTC));
        }
        if ("annual_full".equals(chargeType)) {
            return new ManualUpgradeSwitchStrategy(
                    ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL,
                    nowUtc.plusYears(1).toEpochSecond(ZoneOffset.UTC));
        }
        return new ManualUpgradeSwitchStrategy(ManualUpgradeSwitchMode.KEEP_BILLING_CYCLE, null);
    }

    LocalDateTime resolveStripeSubscriptionNow(
            Subscription subscription,
            LocalDateTime fallbackNow) {
        String apiKey = Stripe.apiKey;
        String testClockId = subscription == null ? null : subscription.getTestClock();
        if (apiKey == null
                || !apiKey.startsWith("sk_test_")
                || !hasText(testClockId)) {
            return fallbackNow;
        }
        try {
            Long frozenTime = retrieveTestClockFrozenTime(testClockId);
            return frozenTime == null
                    ? fallbackNow
                    : LocalDateTime.ofInstant(Instant.ofEpochSecond(frozenTime), ZoneOffset.UTC);
        } catch (StripeException e) {
            log.warn("Resolve Stripe test clock time failed for subscription {}",
                    subscription.getId(), e);
            return fallbackNow;
        }
    }

    // A cancellation made after checkout (including cancel → resume → cancel) must survive.
    // Old orders and missing timestamps provide no evidence that it is safe to clear it.
    private boolean shouldResumePaidUpgrade(RechargeOrderEntity order, Subscription subscription) {
        Long canceledAt = subscription.getCanceledAt();
        if (!Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd()) || canceledAt == null
                || canceledAt <= 0 || !hasText(order.getBizContext())) return false;
        JsonObject snapshot = com.stripe.net.ApiResource.GSON.fromJson(order.getBizContext(), JsonObject.class);
        return canceledAt.equals(readLong(snapshot, "checkout_canceled_at"));
    }

    static SubscriptionUpdateParams buildManualUpgradeUpdateParams(
            SubscriptionItem item,
            SubscriptionPlanEntity targetPlan,
            String clerkUserId,
            String orderNo,
            ManualUpgradeSwitchStrategy strategy,
            boolean resumeRenewal) {
        return buildManualUpgradeUpdateParams(item, targetPlan, clerkUserId, orderNo, strategy, resumeRenewal, false);
    }

    private static SubscriptionUpdateParams buildManualUpgradeUpdateParams(
            SubscriptionItem item, SubscriptionPlanEntity targetPlan, String clerkUserId, String orderNo,
            ManualUpgradeSwitchStrategy strategy, boolean resumeRenewal, boolean temporaryStop) {
        SubscriptionUpdateParams.Builder builder = SubscriptionUpdateParams.builder()
                .setProrationBehavior(SubscriptionUpdateParams.ProrationBehavior.NONE)
                .addItem(SubscriptionUpdateParams.Item.builder()
                        .setId(item.getId())
                        .setPrice(targetPlan.getStripePriceId())
                        .setQuantity(item.getQuantity() == null ? 1L : item.getQuantity())
                        .build())
                .putMetadata("clerk_user_id", clerkUserId)
                .putMetadata(UPGRADE_ORDER, orderNo)
                .putMetadata("change_type", "upgrade");
        if (temporaryStop) {
            // Change the price and clear only our own deadline in the SAME provider request.
            builder.setCancelAt(com.stripe.param.common.EmptyParam.EMPTY)
                    .putMetadata(BillingDomainServiceImpl.UPGRADE_TRIAL_STOP, "");
        } else if (resumeRenewal) builder.setCancelAtPeriodEnd(false);
        if (strategy != null
                && strategy.mode() == ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL
                && strategy.trialEndEpoch() != null) {
            builder.setTrialEnd(strategy.trialEndEpoch());
            if (strategy.annualStartEpoch() != null) {
                builder.putMetadata(ANNUAL_START, strategy.annualStartEpoch().toString());
            }
        }
        return builder.build();
    }

    // A held membership invoice must never fall through to a different product's
    // fulfillment path while the contract or the user lock is being re-read.
    private void requireOrdinaryWin(CheckedInvoice checked, Subscription subscription) {
        if (checked == null || checked.wonDispute() == null) return;
        String purchase = subscription.getMetadata() == null ? null : subscription.getMetadata().get("purchase_type");
        if (!Objects.equals(checked.subscription(), subscription.getId())
                || !Objects.equals(checked.customer(), subscription.getCustomer())
                || hasText(subscription.getSchedule())
                || hasText(purchase) && !"subscription".equals(purchase))
            throw new ReviewRequiredException("Dispute win outside ordinary membership: " + checked.invoice());
    }

    private boolean syncStudyPassIfNeeded(Subscription subscription, String invoiceId) {
        if (subscription.getMetadata() == null || !"study_pass".equals(subscription.getMetadata().get("purchase_type"))) return false;
        BillingDomainService service = billingDomainServiceProvider.getIfAvailable();
        if (service == null) throw new IllegalStateException("Study Pass billing service unavailable");
        return service.syncStudyPassSubscription(subscription.getId(), invoiceId);
    }

    private void handleInvoicePaid(Invoice invoice, String eventSubscriptionId, Long eventCreatedEpoch) {
        handleInvoicePaid(invoice, eventSubscriptionId, eventCreatedEpoch, invoice.getRawJsonObject(), null);
    }

    private void handleInvoicePaid(Invoice invoice, String eventSubscriptionId, Long eventCreatedEpoch,
            JsonObject rawInvoice, CheckedInvoice verifiedPayment) {
        String subscriptionId = firstNonBlank(resolveInvoiceSubscriptionId(invoice), eventSubscriptionId);
        if (subscriptionId == null) {
            log.info("Paid invoice has no subscription, ignored: invoice={}", invoice.getId());
            return;
        }
        verifyInvoiceAmount(invoice, subscriptionId, verifiedPayment);
        // Match subscription.updated: a cancellation can commit while we wait
        // for the user row. Never project a pre-lock Stripe snapshot over it.
        UserSubscriptionEntity bound = userSubscriptionMapper.selectByStripeSubscriptionId(subscriptionId);
        String clerkUserId;
        if (bound == null) {
            // An initial binding may still be uncommitted. Discover the owner only;
            // the checkout and a cancellation can both complete before we get the lock.
            Subscription probe = readMembershipSubscription(subscriptionId);
            requireOrdinaryWin(verifiedPayment, probe);
            if (syncStudyPassIfNeeded(probe, invoice.getId())) return;
            clerkUserId = resolveUserId(probe);
        } else {
            clerkUserId = bound.getClerkUserId();
        }
        UserSubscriptionEntity existing = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        Subscription subscription = readMembershipSubscription(subscriptionId);
        requireOrdinaryWin(verifiedPayment, subscription);
        if (bound != null && syncStudyPassIfNeeded(subscription, invoice.getId())) return;
        if (!hasText(subscription.getStatus())) {
            throw new IllegalStateException("Missing invoice subscription status: " + subscriptionId);
        }
        if (!clerkUserId.equals(resolveUserId(subscription))
                || (hasText(invoice.getCustomer()) && !invoice.getCustomer().equals(subscription.getCustomer()))) {
            throw new ReviewRequiredException("Invoice subscription owner mismatch: " + subscriptionId);
        }
        boolean sameBinding = existing != null && subscriptionId.equals(existing.getStripeSubscriptionId());
        boolean paidRenewal = "subscription_renewal".equals(resolveInvoiceOrderType(invoice));
        if (paidRenewal && verifiedPayment != null && !sameBinding)
            throw new ReviewRequiredException("Unbound paid renewal: " + invoice.getId());
        if (!sameBinding && isEndedSubscription(subscription)) return;
        boolean conflict = (bound != null && !sameBinding)
                || shouldIgnorePaidInvoiceSync(existing, subscriptionId, eventCreatedEpoch);
        boolean repurchaseCandidate = conflict && bound == null && !sameBinding
                && isRepurchaseInvoice(existing, subscription, invoice, rawInvoice, eventCreatedEpoch);
        if (repurchaseCandidate && "incomplete".equals(subscription.getStatus())) {
            // The old contract is terminal. Only defer a verifiable new Checkout.
            // On retry the active path still verifies the actual plan and original order.
            String planCode = subscription.getMetadata().get("plan_code");
            if (!hasText(planCode) || hasText(existing.getPendingPlanCode())
                    || hasText(existing.getPendingUpgradeOrderNo())
                    || hasText(existing.getStripeScheduleId())
                    || hasOpenSubscriptionDispute(clerkUserId, subscriptionId))
                throw new ReviewRequiredException("Cannot verify pending repurchase: " + invoice.getId());
            var order = initialCheckoutOrder(invoice, subscription, clerkUserId, planCode, null, true);
            if (order == null || hasText(order.getStripeInvoiceId()))
                throw new ReviewRequiredException("Cannot verify new Checkout for invoice: " + invoice.getId());
            throw new IllegalStateException("Paid invoice awaiting subscription activation: " + invoice.getId());
        }
        boolean repurchase = repurchaseCandidate && BillingEntitlementPolicy.allowsPlanRefresh(subscription.getStatus());
        if (conflict && !repurchase) {
            // A paid, non-terminal contract in conflict with our row is not proof of a replay.
            if (!isEndedSubscription(subscription) && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0) {
                throw new ReviewRequiredException("Conflicting paid invoice: " + invoice.getId()
                        + ", subscription=" + subscriptionId
                        + ", current_subscription=" + (existing == null ? null : existing.getStripeSubscriptionId())
                        + ", amount_minor=" + invoice.getAmountPaid() + ", currency=" + invoice.getCurrency()
                        + ". Verify both receipts and renewal settings before refund review.");
            }
            log.info("Ignore stale paid invoice sync: invoice={}, subscription={}, user={}",
                    invoice.getId(), subscriptionId, clerkUserId);
            return;
        }
        if (hasOpenSubscriptionDispute(clerkUserId, subscriptionId)) {
            if (invoice.getAmountPaid()!=null && invoice.getAmountPaid()>0)
                throw new ReviewRequiredException("Paid invoice during a dispute: " + invoice.getId());
            log.info(
                    "Keep subscription quota frozen while paid invoice arrives during "
                            + "an open dispute: invoice={}, subscription={}, user={}",
                    invoice.getId(),
                    subscriptionId,
                    clerkUserId);
            return;
        }
        // A paid initial invoice may precede the transition from incomplete to active.
        // The inbox retains the payment event. Retry it without charging or granting early.
        if ("incomplete".equals(subscription.getStatus())
                && "subscription_create".equals(invoice.getBillingReason())
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0) {
            throw new IllegalStateException("Paid invoice awaiting subscription activation: " + invoice.getId());
        }
        if (!BillingEntitlementPolicy.allowsPlanRefresh(subscription.getStatus())) {
            if (paidRenewal && verifiedPayment != null)
                throw new ReviewRequiredException("Inactive paid renewal: " + invoice.getId());
            log.info(
                    "Skip paid-invoice entitlement grant because authoritative subscription "
                            + "is ineligible: invoice={}, subscription={}, status={}",
                    invoice.getId(),
                    subscriptionId,
                    subscription.getStatus());
            syncSubscription(
                    subscription,
                    "canceled".equals(subscription.getStatus()),
                    false);
            return;
        }
        SubscriptionPlanEntity plan = requirePlanBySubscription(subscription);
        RechargeOrderEntity existingInvoiceOrder = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                        .last("LIMIT 1"));
        if (existingInvoiceOrder != null && HISTORICAL_RENEWAL_REVIEW.equals(existingInvoiceOrder.getFailureReason()))
            throw new ReviewRequiredException("Historical renewal needs fulfillment review: " + invoice.getId());
        if (protectedInvoiceOrder(existingInvoiceOrder)) return;
        if (existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus())
                || !hasText(existingInvoiceOrder.getStripePaymentIntentId())) {
            resolveInvoicePaymentReference(invoice, rawInvoice, subscriptionId, verifiedPayment);
        }
        verifyInvoiceBinding(existingInvoiceOrder, invoice, clerkUserId, subscriptionId);
        if ((existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus()))
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0) {
            if (webhookEventMapper.hasInvoiceRefund(invoice.getId(), invoice.getPaymentIntent()))
                throw new ReviewRequiredException("Refund before invoice grant: " + invoice.getId());
        }
        verifyInitialBackfill(existingInvoiceOrder,invoice,subscription);
        // Completed historical invoices can acquire their first PI long after fulfillment.
        // Reconcile it before any early return or quota projection, without re-granting.
        boolean firstBinding = verifiedPayment != null && existingInvoiceOrder != null
                && "completed".equals(existingInvoiceOrder.getStatus())
                && !hasText(existingInvoiceOrder.getStripePaymentIntentId())
                && (hasText(invoice.getPaymentIntent()) || (invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0));
        if (firstBinding) {
            String payment = invoice.getPaymentIntent();
            if (!hasText(payment) || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0
                    || existingInvoiceOrder.getPriceCents() == null
                    || invoice.getAmountPaid().longValue() != existingInvoiceOrder.getPriceCents().longValue()
                    || webhookEventMapper.hasInvoiceRefund(invoice.getId(), payment))
                throw new ReviewRequiredException("Unverified completed invoice payment: " + invoice.getId());
            verifyGrantReceipt(invoice, subscriptionId, verifiedPayment);
        }
        Long invoiceStart = resolveInvoicePeriodStart(invoice);
        Long currentStart = resolveSubscriptionPeriodStart(subscription);
        // Replays of a settled renewal must not project the period of a leading credit
        // line onto the contract after the original pending plan has been consumed.
        boolean bookedMultiLineRenewal = isOrderType(existingInvoiceOrder, "subscription_renewal")
                && invoice.getLines() != null && (Boolean.TRUE.equals(invoice.getLines().getHasMore())
                    || invoice.getLines().getData() != null && invoice.getLines().getData().size() > 1)
                && isSubscriptionUpdateBillingReason(invoice)
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0;
        if (existingInvoiceOrder != null && "completed".equals(existingInvoiceOrder.getStatus())
                && (bookedMultiLineRenewal || invoiceStart != null && currentStart != null && invoiceStart < currentStart
                    || "subscription_create".equals(invoice.getBillingReason())
                        && (hasText(subscription.getLatestInvoice()) && !invoice.getId().equals(subscription.getLatestInvoice())
                            || !Objects.equals(existingInvoiceOrder.getPlanCode(), plan.getPlanCode())))) {
            // The paid receipt is already accounted for. Its late sibling event can provide
            // a missing payment reference but cannot move a renewed or converted contract back.
            backfillInvoiceIntent(existingInvoiceOrder, invoice);
            return;
        }
        if (verifiedPayment != null && verifiedPayment.wonDispute() != null) {
            boolean initial = "subscription_create".equals(invoice.getBillingReason())
                    && "subscription".equals(subscription.getMetadata() == null ? null : subscription.getMetadata().get("purchase_type"));
            boolean pendingInitial = initial && sameBinding && existing.getPendingEffectiveAt() == null
                    && plan.getPlanCode().equals(existing.getPendingPlanCode());
            if (existing == null || !initial && (!sameBinding || !"subscription_cycle".equals(invoice.getBillingReason()))
                    || existing.getPaymentRecoveryId() != null || hasText(existing.getPendingUpgradeOrderNo())
                    || hasText(existing.getPendingPlanCode()) && !pendingInitial || hasText(existing.getStripeScheduleId())
                    || !Objects.equals(verifiedPayment.customer(),invoice.getCustomer())
                    || !Objects.equals(verifiedPayment.currency(),invoice.getCurrency())
                    || !Objects.equals(verifiedPayment.payment(),invoice.getPaymentIntent())
                    || !Objects.equals(verifiedPayment.customer(),existing.getStripeCustomerId())
                    || !invoice.getId().equals(subscription.getLatestInvoice())
                    || !matchesContractLine(invoice,rawInvoice,subscription,currentStart))
                throw new ReviewRequiredException("Dispute win requires current invoice: " + invoice.getId());
        }
        if (sameBinding && "subscription_renewal".equals(resolveInvoiceOrderType(invoice))) {
            if (verifiedPayment != null && paidRenewal && !"subscription_cycle".equals(invoice.getBillingReason())
                    && (existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus())))
                throw new ReviewRequiredException("Unknown paid renewal reason: " + invoice.getId());
            if (invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0
                    && (existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus())))
                verifyGrantReceipt(invoice, subscriptionId, verifiedPayment);
            if (alreadyBookedAnnualPeriod(existing, subscription, plan, invoice, existingInvoiceOrder)) {
                backfillInvoiceIntent(existingInvoiceOrder, invoice);
                return;
            }
            guardRenewalPeriod(existing, subscription, plan, invoice, rawInvoice, existingInvoiceOrder, verifiedPayment);
        }
        boolean paidUpdate = isSubscriptionUpdateBillingReason(invoice)
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0;
        // A proration line can precede the actual service period. Classify a
        // reserved annual renewal from the live start and verify the main line below.
        boolean annualReservation = paidUpdate && existingInvoiceOrder == null && existing != null
                && "year".equals(plan.getBillingInterval()) && hasText(plan.getTier())
                && plan.getTier().equals(existing.getTier())
                && plan.getPlanCode().equals(existing.getPendingPlanCode());
        Long periodStartEpoch = annualReservation ? currentStart
                : resolvePeriodEpoch(invoiceStart, subscription.getCurrentPeriodStart());
        // Replays arrive after syncSubscription clears the pending plan. Keep the original grant mode.
        boolean downgrade = existingInvoiceOrder == null && canDowngrade(existing, subscription, invoice)
                && isLowerFormalTier(existing, plan);
        boolean scheduledRenewal = existingInvoiceOrder != null
                ? isOrderType(existingInvoiceOrder, "subscription_renewal")
                : downgrade || (isSubscriptionUpdateBillingReason(invoice)
                    && isScheduledMonthlyToAnnual(existing, plan, subscriptionId, periodStartEpoch));
        RechargeOrderEntity selectedUpgradeOrder = isOrderType(existingInvoiceOrder, "subscription_upgrade")
                ? existingInvoiceOrder : null;
        RechargeOrderEntity selectedInitialOrder = isOrderType(existingInvoiceOrder,
                "subscription_initial", "subscription_renewal", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)
                ? existingInvoiceOrder : null;
        boolean upgrade = !scheduledRenewal && (isSubscriptionUpgradeInvoice(invoice, existingInvoiceOrder)
                || isPendingPlanActivationUpgrade(
                existing,
                plan.getPlanCode(),
                plan.getTier(),
                invoice,
                selectedUpgradeOrder));
        boolean technicalUpdate = (upgrade || downgrade) && isSubscriptionUpdateBillingReason(invoice)
                && Long.valueOf(0).equals(invoice.getAmountPaid())
                && (invoice.getSubtotal() == null || invoice.getSubtotal() == 0)
                && (invoice.getTotal() == null || invoice.getTotal() == 0);
        if (technicalUpdate && hasText(subscription.getLatestInvoice())
                && !subscription.getLatestInvoice().equals(invoice.getId()) && periodStartEpoch != null
                && subscription.getCurrentPeriodStart() != null && periodStartEpoch < subscription.getCurrentPeriodStart()) {
            log.info("Ignore prior-period technical invoice {} on {}", invoice.getId(), subscriptionId);
            return;
        }
        var details = invoice.getSubscriptionDetails();
        String eventUpgradeOrder = readString(rawInvoice, "parent", "subscription_details", "metadata", UPGRADE_ORDER);
        String snapshotOrder = firstNonBlank(eventUpgradeOrder, details == null || details.getMetadata() == null
                ? null : details.getMetadata().get(UPGRADE_ORDER));
        String liveOrder = subscription.getMetadata() == null ? null : subscription.getMetadata().get(UPGRADE_ORDER);
        String appliedOrder = technicalUpdate ? firstNonBlank(snapshotOrder, liveOrder) : null;
        // A previous Checkout on this plan cannot account for a different paid invoice.
        RechargeOrderEntity matchingManualUpgradeOrder = paidUpdate ? null : findMatchingManualUpgradeOrder(
                clerkUserId, subscriptionId, invoice.getPaymentIntent(), plan.getPlanCode(), appliedOrder);
        if (technicalUpdate && (hasText(appliedOrder) || matchingManualUpgradeOrder != null)) {
            // Checkout owns fulfillment. A technical invoice must not rewind the current
            // contract, complete unrelated orders, grant quota or resume add-ons.
            if (hasText(snapshotOrder) && hasText(liveOrder) && !snapshotOrder.equals(liveOrder)) {
                log.info("Ignore superseded upgrade invoice {}, order {}", invoice.getId(), snapshotOrder);
                return;
            }
            if (matchingManualUpgradeOrder == null) {
                throw new ReviewRequiredException("Unmatched upgrade on zero subscription update: "
                        + invoice.getId() + " order " + appliedOrder);
            }
            if (hasText(appliedOrder) || !shouldApplyQuotaGrantForInvoice(true, matchingManualUpgradeOrder)) {
                log.info("Leave technical invoice {} to Checkout order {}", invoice.getId(),
                        matchingManualUpgradeOrder.getOrderNo());
                return;
            }
        }

        // Checkout already paid for the entire upgrade year. Even after renewal,
        // a prior invoice cannot own that contract. Use the service period, not
        // the delivery timestamp or billing_reason. Technical updates exit above.
        if (verifiedAnnualUpgradeStart(subscription, plan) != null
                && (invoiceStart == null || invoiceStart < subscription.getTrialEnd())) {
            if (existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus())
                    || !hasText(invoice.getId()) || !invoice.getId().equals(existingInvoiceOrder.getStripeInvoiceId())
                    || !subscriptionId.equals(existingInvoiceOrder.getStripeSubscriptionId())
                    || !clerkUserId.equals(existingInvoiceOrder.getClerkUserId())) {
                throw new ReviewRequiredException("Unmatched invoice for paid annual upgrade: " + invoice.getId());
            }
            backfillInvoiceIntent(existingInvoiceOrder, invoice);
            return;
        }

        if (annualReservation && !scheduledRenewal)
            throw new ReviewRequiredException("Cannot confirm scheduled annual period: " + invoice.getId());
        if ((upgrade || annualReservation) && paidUpdate) {
            String id = invoice.getId();
            if (existingInvoiceOrder != null && "completed".equals(existingInvoiceOrder.getStatus())) {
                // A historical completed order may have skipped its original grant.
                // Never back-pay it as a side effect of a later webhook.
                if (!id.equals(rechargeOrderMapper.selectCurrentGrantInvoiceId(clerkUserId, subscriptionId)))
                    throw new ReviewRequiredException("Check prior paid upgrade grant: " + id);
                backfillInvoiceIntent(existingInvoiceOrder, invoice);
                return;
            }
            if (!hasText(invoice.getPaymentIntent())
                    || verifiedPayment == null || !id.equals(verifiedPayment.invoice())
                    || !subscriptionId.equals(verifiedPayment.subscription())
                    || !invoice.getPaymentIntent().equals(verifiedPayment.payment())
                    || !matchesPaidUpgrade(invoice, rawInvoice, subscription, plan, currentStart)) {
                throw new ReviewRequiredException("Cannot confirm independent upgrade payment: " + id);
            }
            // A credit line may precede the actual service line.
            periodStartEpoch = currentStart;
        }

        // Keep the existing historical upgrade and current-grant checks above.
        if (firstBinding) {
            backfillInvoiceIntent(existingInvoiceOrder, invoice);
            return;
        }
        if ("subscription_create".equals(invoice.getBillingReason())) {
            selectedInitialOrder = initialCheckoutOrder(invoice, subscription, clerkUserId,
                    plan.getPlanCode(), existingInvoiceOrder, repurchase);
        }
        // Existing invoice rows were checked before the early backfill paths. For an unbound
        // invoice the target is only known now, after matching the original Checkout.
        if (existingInvoiceOrder == null) verifyPaymentOwner(selectedInitialOrder, invoice);
        if (repurchase && (existingInvoiceOrder != null || selectedInitialOrder == null
                || !hasText(selectedInitialOrder.getStripeSessionId())
                || hasText(selectedInitialOrder.getStripeInvoiceId())
                || !hasText(invoice.getCurrency())
                || !invoice.getCurrency().equalsIgnoreCase(selectedInitialOrder.getCurrency()))) {
            throw new ReviewRequiredException("Cannot verify new Checkout for invoice: " + invoice.getId());
        }

        if ((existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus()))
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0) {
            verifyGrantReceipt(invoice, subscriptionId, verifiedPayment);
        }

        // Old technical updates belong to Checkout even when the live tier has since dropped.
        if (downgrade) {
            requireScheduledDowngrade(existing, plan, subscription, invoice, rawInvoice);
        }
        Long periodEndEpoch = (upgrade || annualReservation) && paidUpdate ? resolveSubscriptionPeriodEnd(subscription)
                : resolvePeriodEpoch(resolveInvoicePeriodEnd(invoice), subscription.getCurrentPeriodEnd());
        Instant periodStart = instant(periodStartEpoch);
        Instant quotaPeriodEnd = "year".equals(plan.getBillingInterval())
                && !IntroTrialPlans.isIntroTrialPlan(plan.getPlanCode(), plan.getOfferKind())
                ? periodStart.atZone(ZoneOffset.UTC).plusMonths(1).toInstant()
                : instant(periodEndEpoch);
        if (wasBackfilled(existingInvoiceOrder)) {
            // Historical receipts can predate the quota ledger. Only the contract
            // may be synced on subsequent deliveries of a backfilled invoice.
            log.debug("Skip quota for backfilled invoice {}", invoice.getId());
        } else if (!shouldApplyQuotaGrantForInvoice(upgrade, matchingManualUpgradeOrder)) {
            log.info("Skip duplicate manual-upgrade quota grant for invoice={}, subscription={}, orderNo={}",
                    invoice.getId(),
                    subscriptionId,
                    matchingManualUpgradeOrder == null ? null : matchingManualUpgradeOrder.getOrderNo());
        } else if (upgrade) {
            quotaGateway().addFullPlanForUpgrade(
                    clerkUserId,
                    subscription.getId(),
                    plan.getPlanCode(),
                    periodStart,
                    quotaPeriodEnd,
                    invoice.getId());
        } else {
            quotaGateway().resetFromPaidInvoice(
                    clerkUserId,
                    subscription.getId(),
                    plan.getPlanCode(),
                    periodStart,
                    quotaPeriodEnd,
                    invoice.getId(),
                    resolvePaidInvoiceGrantType(invoice, selectedInitialOrder));
        }

        syncSubscription(subscription, false, true, periodStartEpoch, periodEndEpoch);
        BillingDomainService membershipBilling = billingDomainServiceProvider.getIfAvailable();
        if (membershipBilling != null) membershipBilling.supersedeStudyPasses(clerkUserId);
        if (selectedUpgradeOrder != null) {
            completeSubscriptionOrder(selectedUpgradeOrder, invoice, subscriptionId);
        } else if (selectedInitialOrder != null) {
            completeSubscriptionOrder(selectedInitialOrder, invoice, subscriptionId);
        } else {
            String orderType = scheduledRenewal ? "subscription_renewal"
                    : upgrade ? "subscription_upgrade" : resolveInvoiceOrderType(invoice);
            markInvoicePaid(invoice, subscriptionId, clerkUserId, plan, orderType);
        }
        if (!upgrade && verifiedPayment != null && hasText(invoice.getPaymentIntent())
                && (existingInvoiceOrder == null || !"completed".equals(existingInvoiceOrder.getStatus()))
                && ("subscription_cycle".equals(invoice.getBillingReason())
                    || "subscription_create".equals(invoice.getBillingReason())
                    && !IntroTrialPlans.isIntroTrialPlanCode(plan.getPlanCode()))) {
            if (!RefreshGrantReceipt.bind(rechargeOrderMapper, clerkUserId, subscriptionId, invoice.getId(),
                    invoice.getPaymentIntent(), plan.getPlanCode(), periodStart, quotaPeriodEnd, instant(periodEndEpoch)))
                throw new ReviewRequiredException("Ambiguous refreshed quota: " + invoice.getId());
        }
        if (verifiedPayment != null && verifiedPayment.wonDispute() != null) {
            int tagged = rechargeOrderMapper.update(null,new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                    .eq(RechargeOrderEntity::getStripePaymentIntentId, verifiedPayment.payment())
                    .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                    .eq(RechargeOrderEntity::getStatus,"completed")
                    .set(RechargeOrderEntity::getFailureReason,"dispute_won:" + verifiedPayment.wonDispute()));
            if (tagged != 1) throw new ReviewRequiredException("Dispute win order changed: " + invoice.getId());
        }
        quotaGateway().resumeEligibleAddons(
                clerkUserId,
                subscription.getId(),
                "subscription:" + subscription.getId() + ":resume-addons:" + invoice.getId());
    }

    private void handleInvoiceFailed(
            String stripeEventId,
            Invoice invoice,
            String eventType,
            String eventSubscriptionId,
            Long eventCreatedAt) {
        String subscriptionId = firstNonBlank(resolveInvoiceSubscriptionId(invoice), eventSubscriptionId);
        if (subscriptionId == null) {
            return;
        }
        try {
            if (syncStudyPassIfNeeded(retrieveStripeSubscription(subscriptionId), null)) return;
        } catch (StripeException e) { throw new IllegalStateException("Retrieve failed-invoice subscription", e); }
        UserSubscriptionEntity entity = userSubscriptionMapper.selectOne(
                new LambdaQueryWrapper<UserSubscriptionEntity>()
                        .eq(UserSubscriptionEntity::getStripeSubscriptionId, subscriptionId)
                        .last("LIMIT 1"));
        boolean pendingDowngrade = false;
        if (entity != null) {
            UserSubscriptionEntity locked =
                    userSubscriptionMapper.selectByUserForUpdate(entity.getClerkUserId());
            if (locked == null || !subscriptionId.equals(locked.getStripeSubscriptionId())) return;
            entity = locked;
            if (isStaleSubscriptionEvent(entity, eventCreatedAt, stripeEventId)) {
                log.info("Ignore stale invoice failure event: event={}, invoice={}, subscription={}",
                        stripeEventId, invoice.getId(), subscriptionId);
                return;
            }
            if (hasOpenSubscriptionDispute(entity.getClerkUserId(), subscriptionId)) {
                advanceSubscriptionEventWatermark(entity, eventCreatedAt, stripeEventId);
                log.info(
                        "Keep subscription access frozen while invoice failure arrives during "
                                + "an open dispute: event={}, invoice={}, subscription={}",
                        stripeEventId,
                        invoice.getId(),
                        subscriptionId);
                return;
            }
            Subscription authoritative;
            try {
                authoritative = retrieveStripeSubscription(subscriptionId);
            } catch (StripeException e) {
                throw new IllegalStateException(
                        "Retrieve authoritative Stripe subscription failed: " + subscriptionId, e);
            }
            String authoritativeStatus = authoritative == null ? null : authoritative.getStatus();
            if (!isPaymentProblemStatus(authoritativeStatus)) {
                advanceSubscriptionEventWatermark(entity, eventCreatedAt, stripeEventId);
                log.info(
                        "Ignore historical invoice failure because Stripe subscription is {}: "
                                + "event={}, invoice={}, subscription={}",
                        authoritativeStatus,
                        stripeEventId,
                        invoice.getId(),
                        subscriptionId);
                return;
            }
            // A declined scheduled charge still needs its reservation when the same invoice is paid.
            pendingDowngrade = hasText(entity.getPendingPlanCode()) && canDowngrade(entity, authoritative, invoice)
                    && isLowerFormalTier(entity, requirePlanBySubscription(authoritative));
            LocalDateTime now = LocalDateTime.now();
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, entity.getId())
                    .set(UserSubscriptionEntity::getStatus, authoritativeStatus)
                    .set("past_due".equals(authoritativeStatus),
                            UserSubscriptionEntity::getGraceEndAt,
                            calculateGraceEnd(now, paymentGraceDays))
                    .set(!"past_due".equals(authoritativeStatus),
                            UserSubscriptionEntity::getGraceEndAt,
                            null)
                    .set(eventCreatedAt != null,
                            UserSubscriptionEntity::getLastStripeEventCreatedAt,
                            eventCreatedAt)
                    .set(hasText(stripeEventId),
                            UserSubscriptionEntity::getLastStripeEventId,
                            stripeEventId)
                    .set(UserSubscriptionEntity::getLastSyncedAt, now)
                    .set(UserSubscriptionEntity::getUpdatedAt, now));
        }
        RechargeOrderEntity order = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                        .last("LIMIT 1"));
        // A delayed failure or authentication request cannot reopen a verified terminal first invoice.
        if (order != null && "subscription_initial".equals(order.getOrderType())
                && "checkout_expired".equals(order.getStatus())
                && InitialPaymentCheck.RELEASE_REASON.equals(order.getFailureReason())) return;
        // A decline or authentication request can precede Checkout completion. Keep
        // the event, but never assign an invoice to a guessed pending order.
        if (protectedInvoiceOrder(order) || (order != null && "completed".equals(order.getStatus()))) return;
        if (order != null) {
            verifyInvoiceBinding(order, invoice, entity == null ? null : entity.getClerkUserId(), subscriptionId);
            rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .notIn(RechargeOrderEntity::getStatus, "refunded", "partially_refunded", "review_required", "completed")
                    .and("subscription_initial".equals(order.getOrderType()), q -> q
                            .ne(RechargeOrderEntity::getStatus, "checkout_expired")
                            .or().isNull(RechargeOrderEntity::getFailureReason)
                            .or().ne(RechargeOrderEntity::getFailureReason, InitialPaymentCheck.RELEASE_REASON))
                    .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                    .eq(RechargeOrderEntity::getStripeSubscriptionId, subscriptionId)
                    .set(hasText(invoice.getPaymentIntent()), RechargeOrderEntity::getStripePaymentIntentId, invoice.getPaymentIntent())
                    .set(RechargeOrderEntity::getStatus,
                            "invoice.payment_action_required".equals(eventType) ? "pending" : "failed")
                    .set(RechargeOrderEntity::getFailureReason, eventType)
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        }
        captureInvoicePaymentFailed(entity, order, invoice, eventType);
        notifyInvoicePaymentFailed(stripeEventId, eventType, entity, order, invoice);
        if ("invoice.payment_failed".equals(eventType) && entity != null && !pendingDowngrade
                && isSubscriptionUpgradeOrder(order)) {
            clearPendingUpgradeState(entity, order, eventType);
        }
    }

    private static boolean isPaymentProblemStatus(String status) {
        return status != null && Set.of(
                        "past_due",
                        "unpaid",
                        "incomplete",
                        "incomplete_expired",
                        "paused")
                .contains(status.trim().toLowerCase());
    }

    boolean markManualUpgradeOrderSwitching(
            RechargeOrderEntity order,
            String stripeSessionId,
            String stripePaymentIntentId) {
        LocalDateTime now = LocalDateTime.now();
        return rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .in(RechargeOrderEntity::getStatus, List.of(
                        "pending",
                        "pending_checkout",
                        "checkout_created",
                        "checkout_expired",
                        "payment_failed",
                        "paid",
                        "switch_failed"))
                .set(RechargeOrderEntity::getStatus, "switching")
                .set(hasText(stripeSessionId), RechargeOrderEntity::getStripeSessionId, stripeSessionId)
                .set(hasText(stripePaymentIntentId), RechargeOrderEntity::getStripePaymentIntentId, stripePaymentIntentId)
                .set(order.getPaidAt() == null, RechargeOrderEntity::getPaidAt, now)
                .set(RechargeOrderEntity::getFailureReason, null)
                .set(RechargeOrderEntity::getUpdatedAt, now)) == 1;
    }

    private void completeManualUpgradeOrder(
            RechargeOrderEntity order,
            Subscription updated,
            String stripeSessionId,
            String stripePaymentIntentId,
            Long periodStartEpoch) {
        LocalDateTime now = LocalDateTime.now();
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .set(RechargeOrderEntity::getStatus, "completed")
                .set(RechargeOrderEntity::getStripeSubscriptionId, updated.getId())
                .set(hasText(stripeSessionId), RechargeOrderEntity::getStripeSessionId, stripeSessionId)
                .set(hasText(stripePaymentIntentId), RechargeOrderEntity::getStripePaymentIntentId, stripePaymentIntentId)
                .set(RechargeOrderEntity::getUpgradeEffectiveAt, fromEpoch(periodStartEpoch))
                .set(RechargeOrderEntity::getFailureReason, null)
                .set(RechargeOrderEntity::getUpdatedAt, now));
        clearPendingUpgradeCheckoutByOrderNo(order.getOrderNo());
    }

    private void clearPendingUpgradeCheckoutByOrderNo(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return;
        }
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getPendingUpgradeOrderNo, orderNo)
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private void syncSubscription(Subscription subscription, boolean deleted, boolean activatePendingPlan) {
        syncSubscription(subscription, deleted, activatePendingPlan, null, null);
    }

    private void syncSubscription(Event event, boolean deleted, boolean activatePendingPlan, Consumer<Subscription> guard) {
        Subscription eventSubscription = resolveRequired(event, Subscription.class);
        if (syncStudyPassIfNeeded(eventSubscription, null)) return;
        // Cancel/resume holds this row across release and the final Stripe update.
        // Reading Stripe before waiting for it can persist the intermediate renewal flag.
        // Probe without a gap lock for new subscriptions that are not yet bound.
        UserSubscriptionEntity locked = null;
        Subscription subscription = eventSubscription;
        boolean authoritativeDeleted = deleted;
        try {
            if (!deleted) {
                String id = eventSubscription.getId();
                UserSubscriptionEntity bound = userSubscriptionMapper.selectByStripeSubscriptionId(id);
                String owner = bound != null ? bound.getClerkUserId() : subscriptionUserMetadata(eventSubscription);
                // With no visible binding or metadata the first read is for discovery only.
                // A concurrent first purchase and cancellation may commit while we wait.
                if (!hasText(owner)) owner = resolveUserId(retrieveStripeSubscription(id));
                locked = userSubscriptionMapper.selectByUserForUpdate(owner);
                if (bound != null && locked == null) return;
                if ((bound != null || BillingDomainServiceImpl.hasBlockingStripeSubscription(locked))
                        && !id.equals(locked.getStripeSubscriptionId())) return;
            }
            Subscription remote = retrieveStripeSubscription(eventSubscription.getId());
            if (remote != null) {
                subscription = remote;
                authoritativeDeleted = "canceled".equals(remote.getStatus());
            }
        } catch (StripeException e) {
            if (!deleted) {
                throw new IllegalStateException(
                        "Retrieve authoritative Stripe subscription failed: " + eventSubscription.getId(), e);
            }
            log.warn("Use subscription.deleted payload after Stripe retrieve failed: subscription={}",
                    eventSubscription.getId(), e);
        }
        String clerkUserId = resolveUserId(subscription);
        if (locked != null && !clerkUserId.equals(locked.getClerkUserId())) {
            throw new ReviewRequiredException("Subscription owner mismatch: " + subscription.getId());
        }
        UserSubscriptionEntity existing = locked != null ? locked : userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        // An ended contract can clean up its own binding, never recreate one or
        // move the cancellation timestamp past a new purchase on a detached row.
        if ((authoritativeDeleted || isEndedSubscription(subscription))
                && (existing == null || !subscription.getId().equals(existing.getStripeSubscriptionId()))) return;
        if (isStaleSubscriptionEvent(existing, event.getCreated(), event.getId())) {
            log.info("Ignore stale Stripe subscription event: event={}, subscription={}, user={}",
                    event.getId(), subscription.getId(), clerkUserId);
            return;
        }
        if (!authoritativeDeleted) {
            rejectEarlierProjection(existing, subscription);
            guard.accept(subscription);
        }
        syncSubscription(
                subscription,
                authoritativeDeleted,
                activatePendingPlan,
                null,
                null);
        if (event.getCreated() != null) {
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getClerkUserId, clerkUserId)
                    .and(wrapper -> wrapper.isNull(UserSubscriptionEntity::getLastStripeEventCreatedAt)
                            .or()
                            .lt(UserSubscriptionEntity::getLastStripeEventCreatedAt, event.getCreated())
                            .or(equalCreated -> equalCreated
                                    .eq(UserSubscriptionEntity::getLastStripeEventCreatedAt, event.getCreated())
                                    .and(eventId -> eventId
                                            .isNull(UserSubscriptionEntity::getLastStripeEventId)
                                            .or()
                                            .lt(UserSubscriptionEntity::getLastStripeEventId, event.getId()))))
                    .set(UserSubscriptionEntity::getLastStripeEventCreatedAt, event.getCreated())
                    .set(UserSubscriptionEntity::getLastStripeEventId, event.getId())
                    .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
        }
    }

    static boolean isStaleSubscriptionEvent(
            UserSubscriptionEntity existing,
            Long eventCreatedAt,
            String eventId) {
        if (existing == null
                || existing.getLastStripeEventCreatedAt() == null
                || eventCreatedAt == null) {
            return false;
        }
        int createdComparison = eventCreatedAt.compareTo(existing.getLastStripeEventCreatedAt());
        if (createdComparison != 0) {
            return createdComparison < 0;
        }
        if (eventId == null
                || eventId.isBlank()
                || existing.getLastStripeEventId() == null
                || existing.getLastStripeEventId().isBlank()) {
            return false;
        }
        // Stripe event IDs are unique but do not encode chronological order.
        // Events created in the same second must still reconcile against the
        // authoritative Subscription; only the exact same event is stale.
        return eventId.equals(existing.getLastStripeEventId());
    }

    private void advanceSubscriptionEventWatermark(
            UserSubscriptionEntity entity,
            Long eventCreatedAt,
            String eventId) {
        if (entity == null || entity.getId() == null || eventCreatedAt == null) {
            return;
        }
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, entity.getId())
                .set(UserSubscriptionEntity::getLastStripeEventCreatedAt, eventCreatedAt)
                .set(hasText(eventId), UserSubscriptionEntity::getLastStripeEventId, eventId)
                .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private void syncSubscription(
            Subscription subscription,
            boolean deleted,
            boolean activatePendingPlan,
            Long periodStartOverride,
            Long periodEndOverride) {
        if (syncStudyPassIfNeeded(subscription, null)) return;
        String clerkUserId = resolveUserId(subscription);
        UserSubscriptionEntity existing =
                userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        if (deleted && existing != null
                && existing.getStripeSubscriptionId() != null
                && !subscription.getId().equals(existing.getStripeSubscriptionId())) {
            log.warn("Ignored stale subscription.deleted: user={}, current={}, event={}",
                    clerkUserId, existing.getStripeSubscriptionId(), subscription.getId());
            return;
        }
        syncLockedSubscription(existing, clerkUserId, subscription, deleted, activatePendingPlan,
                periodStartOverride, periodEndOverride);
    }

    // The cancellation endpoint holds the same row lock as subscription.deleted.
    // Use identical entitlement mutations and idempotency keys in either arrival order.
    void applyConfirmedCancellation(UserSubscriptionEntity current, Subscription subscription) {
        if (!"canceled".equals(subscription.getStatus())
                || !subscription.getId().equals(current.getStripeSubscriptionId())) {
            throw new IllegalStateException("Immediate subscription cancellation was not confirmed");
        }
        syncLockedSubscription(current, current.getClerkUserId(), subscription, true, false, null, null);
    }

    private void syncLockedSubscription(UserSubscriptionEntity existing, String clerkUserId,
            Subscription subscription, boolean deleted, boolean activatePendingPlan,
            Long periodStartOverride, Long periodEndOverride) {
        String previousPlanCode = existing == null ? null : existing.getPlanCode();
        // applySubscription normalizes deleted rows (period and plan fields become null),
        // so capture the simulation quota window before the mutation for the clear ledger.
        LocalDateTime previousQuotaPeriodStart = existing == null ? null : existing.getQuotaPeriodStart();
        LocalDateTime previousQuotaPeriodEnd = existing == null ? null : existing.getQuotaPeriodEnd();
        String previousQuotaZone = existing == null ? null : existing.getQuotaPeriodTimeZone();

        ResolvedSubscriptionPlan resolved = deleted ? null : resolveSubscriptionPlan(subscription);
        SubscriptionPlanEntity plan = resolved == null ? null : resolved.plan();
        LocalDateTime now = LocalDateTime.now();
        if (!deleted
                && existing != null
                && hasOpenSubscriptionDispute(
                        clerkUserId,
                        existing.getStripeSubscriptionId())) {
            log.info(
                    "Keep subscription access frozen while dispute is open: "
                            + "user={}, subscription={}",
                    clerkUserId,
                    existing.getStripeSubscriptionId());
            return;
        }
        if (existing == null) {
            existing = new UserSubscriptionEntity();
            existing.setClerkUserId(clerkUserId);
            existing.setVersion(0);
            existing.setCreatedAt(now);
            existing.setUpdatedAt(now);
            applySubscription(existing, subscription, plan, deleted, activatePendingPlan,
                    periodStartOverride, periodEndOverride, now);
            applyContractPricingColumns(existing, resolved);
            applyPricingCountry(existing, subscription);
            userSubscriptionMapper.insert(existing);
        } else {
            applySubscription(existing, subscription, plan, deleted, activatePendingPlan,
                    periodStartOverride, periodEndOverride, now);
            applyContractPricingColumns(existing, resolved);
            applyPricingCountry(existing, subscription);
            updateSubscriptionEntity(existing, deleted);
        }

        if (deleted) {
            quotaGateway().clearPlanQuota(
                    clerkUserId,
                    subscription.getId(),
                    previousPlanCode,
                    "subscription:" + subscription.getId() + ":deleted",
                    previousQuotaPeriodStart,
                    previousQuotaPeriodEnd,
                    hasText(previousQuotaZone) ? previousQuotaZone : "UTC");
            quotaGateway().pauseAddons(
                    clerkUserId,
                    subscription.getId(),
                    "subscription:" + subscription.getId() + ":pause-addons");
        }
    }

    private boolean hasOpenSubscriptionDispute(
            String clerkUserId,
            String subscriptionId) {
        if (!hasText(clerkUserId) || !hasText(subscriptionId)) {
            return false;
        }
        RechargeOrderEntity disputed = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                        .eq(RechargeOrderEntity::getStripeSubscriptionId, subscriptionId)
                        .likeRight(RechargeOrderEntity::getOrderType, "subscription")
                        .eq(RechargeOrderEntity::getStatus, "disputed")
                        .last("LIMIT 1 FOR UPDATE"));
        return disputed != null
                && "disputed".equals(disputed.getStatus())
                && disputed.getOrderType() != null
                && disputed.getOrderType().startsWith("subscription")
                && subscriptionId.equals(disputed.getStripeSubscriptionId());
    }

    void handleSubscriptionScheduleEvent(SubscriptionSchedule schedule) {
        // A delayed metadata-only update must not resurrect a released trial schedule.
        if (schedule != null && "active".equals(schedule.getStatus()) && schedule.getMetadata() != null
                && hasText(schedule.getId())
                && schedule.getId().equals(schedule.getMetadata().get(BillingDomainServiceImpl.INTRO_RESUME_SCHEDULE))
                && !hasText(schedule.getMetadata().get("pending_plan_code"))) {
            return;
        }
        String subscriptionId = resolveScheduleSubscriptionId(schedule);
        if (!hasText(subscriptionId)) {
            log.info("Ignore schedule event without subscription binding: schedule={}", schedule == null ? null : schedule.getId());
            return;
        }
        // The cancellation path already holds the user row when it clears the unique
        // subscription index. Only discover the owner here, then lock in the same order.
        UserSubscriptionEntity owner = userSubscriptionMapper.selectByStripeSubscriptionId(subscriptionId);
        if (owner == null || !hasText(owner.getClerkUserId())) return;
        UserSubscriptionEntity existing = userSubscriptionMapper.selectByUserForUpdate(owner.getClerkUserId());
        // A new recovery can claim the same contract while this event waits for the user lock.
        if (existing == null || !subscriptionId.equals(existing.getStripeSubscriptionId()) || !hasText(schedule.getId())
                || existing.getPaymentRecoveryId() != null || !owner.getClerkUserId().equals(existing.getClerkUserId())
                || (hasText(schedule.getCustomer()) && !schedule.getCustomer().equals(existing.getStripeCustomerId()))) return;
        if ("active".equals(schedule.getStatus()) || "not_started".equals(schedule.getStatus())) {
            // Even the same schedule ID can have multiple revisions. Never project an
            // old event snapshot over a newer binding or a newer set of phases.
            try {
                Subscription remote = retrieveStripeSubscription(subscriptionId);
                if (remote == null || !subscriptionId.equals(remote.getId())
                        || (hasText(existing.getStripeCustomerId()) && !existing.getStripeCustomerId().equals(remote.getCustomer()))) {
                    throw new ReviewRequiredException("Cannot verify schedule subscription " + subscriptionId);
                }
                if (!schedule.getId().equals(remote.getSchedule())) return;
                SubscriptionSchedule active = retrieveStripeSubscriptionSchedule(schedule.getId());
                if (active == null || !schedule.getId().equals(active.getId()) || !subscriptionId.equals(active.getSubscription())
                        || !("active".equals(active.getStatus()) || "not_started".equals(active.getStatus()))) return;
                Map<String, String> metadata = active.getMetadata();
                if (metadata == null || !hasText(metadata.get("pending_plan_code"))) return;
                if (hasText(metadata.get("clerk_user_id")) && !metadata.get("clerk_user_id").equals(existing.getClerkUserId())) {
                    throw new ReviewRequiredException("Schedule user mismatch " + active.getId());
                }
                // Metadata remains on a released-at-end schedule through its final phase.
                // Only invoice fulfillment can activate the plan or clear a pending payment.
                if (metadata.get("pending_plan_code").equals(existing.getPlanCode())) return;
                var phase = active.getCurrentPhase();
                if (phase != null && phase.getEndDate() != null && active.getPhases() != null
                        && !active.getPhases().isEmpty() && active.getPhases().stream()
                        .noneMatch(next -> phase.getEndDate().equals(next.getStartDate()))) return;
                schedule = active;
            } catch (StripeException unavailable) {
                throw new IllegalStateException("Cannot verify current schedule " + schedule.getId(), unavailable);
            }
        } else if (!schedule.getId().equals(existing.getStripeScheduleId())
                || !Set.of("released", "canceled", "aborted", "completed").contains(Objects.toString(schedule.getStatus(), ""))) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        boolean keepReservation = false;
        if ("released".equals(schedule.getStatus()) && existing.getPendingEffectiveAt() != null
                && hasText(existing.getPendingPlanCode())) {
            try {
                Subscription remote = retrieveStripeSubscription(subscriptionId);
                if (remote == null || !subscriptionId.equals(remote.getId())
                        || (hasText(existing.getStripeCustomerId()) && !existing.getStripeCustomerId().equals(remote.getCustomer()))) {
                    throw new ReviewRequiredException("Cannot verify released schedule " + schedule.getId());
                }
                keepReservation = BillingDomainServiceImpl.awaitingPlanSettlement(existing, remote);
            } catch (StripeException unavailable) {
                throw new IllegalStateException("Cannot verify released schedule " + schedule.getId(), unavailable);
            }
        }
        if (keepReservation) {
            existing.setStripeScheduleId(null);
        } else {
            applyScheduleState(existing, schedule, now);
        }
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, existing.getId())
                .set(UserSubscriptionEntity::getStripeScheduleId, existing.getStripeScheduleId())
                .set(UserSubscriptionEntity::getPendingPlanCode, existing.getPendingPlanCode())
                .set(UserSubscriptionEntity::getPendingEffectiveAt, existing.getPendingEffectiveAt())
                .set(UserSubscriptionEntity::getLastSyncedAt, now)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
    }

    void applySubscription(
            UserSubscriptionEntity entity,
            Subscription subscription,
            SubscriptionPlanEntity plan,
            boolean deleted,
            boolean activatePendingPlan,
            Long periodStartOverride,
            Long periodEndOverride,
            LocalDateTime now) {
        String resolvedPlanCode = plan == null ? null : plan.getPlanCode();
        boolean keepQuotaMonth = !deleted && advancedAnnualQuota(entity, subscription, plan)
                && (periodStartOverride == null || periodStartOverride.equals(resolveSubscriptionPeriodStart(subscription)))
                && (periodEndOverride == null || periodEndOverride.equals(resolveSubscriptionPeriodEnd(subscription)));
        // A later subscription.updated (for example, cancel at period end) must not
        // rewind a paid annual upgrade to its first quota month.
        LocalDateTime previousMonth = !deleted && Objects.equals(entity.getPlanCode(), resolvedPlanCode)
                && Objects.equals(entity.getStripeSubscriptionId(), subscription.getId())
                && DateTimeFormats.APP_ZONE.getId().equals(entity.getQuotaPeriodTimeZone())
                && "UTC".equals(entity.getCurrentPeriodTimeZone())
                && Objects.equals(entity.getCurrentPeriodEnd(), fromEpoch(resolveSubscriptionPeriodEnd(subscription)))
                ? entity.getQuotaPeriodStart() : null;
        boolean pendingPlanMatchesResolvedPlan = entity.getPendingPlanCode() != null
                && resolvedPlanCode != null
                && entity.getPendingPlanCode().equals(resolvedPlanCode);
        boolean activatingPlan = activatePendingPlan && pendingPlanMatchesResolvedPlan;
        String scheduleId = resolveMirroredScheduleId(entity, subscription, deleted, activatingPlan);
        boolean pendingActivationNotPaid = !deleted
                && !activatePendingPlan
                && pendingPlanMatchesResolvedPlan
                && resolvedPlanCode != null
                && !resolvedPlanCode.equals(entity.getPlanCode());
        boolean staleDeferredPlan = !deleted
                && !hasText(subscription.getSchedule())
                && entity.getPendingPlanCode() != null
                && !pendingPlanMatchesResolvedPlan;
        if (!deleted || hasText(subscription.getCustomer())) {
            entity.setStripeCustomerId(subscription.getCustomer());
        }
        entity.setStatus(deleted ? "canceled" : subscription.getStatus());
        if (!deleted && ("active".equals(subscription.getStatus()) || "trialing".equals(subscription.getStatus()))) {
            entity.setGraceEndAt(null);
        }
        if (deleted) {
            normalizeDeletedSubscriptionState(entity);
        } else {
            entity.setStripeSubscriptionId(subscription.getId());
        }
        if (!deleted && !pendingActivationNotPaid) {
            entity.setTier(deleted ? "free" : plan.getTier());
            entity.setPlanCode(deleted ? null : plan.getPlanCode());
            entity.setCurrentPeriodStart(fromEpoch(resolvePeriodEpoch(periodStartOverride, resolveSubscriptionPeriodStart(subscription))));
            entity.setCurrentPeriodEnd(fromEpoch(resolvePeriodEpoch(periodEndOverride, resolveSubscriptionPeriodEnd(subscription))));
            entity.setCurrentPeriodTimeZone("UTC");
        }
        entity.setCancelAtPeriodEnd(!deleted && (Boolean.TRUE.equals(subscription.getCancelAtPeriodEnd())
                || BillingDomainServiceImpl.endsWithTrial(subscription)));
        entity.setStripeScheduleId(scheduleId);
        if ((!deleted && activatingPlan) || staleDeferredPlan) {
            entity.setPendingPlanCode(null);
            entity.setPendingEffectiveAt(null);
        }
        if (!deleted && !pendingActivationNotPaid) {
            boolean introTrialPlan = IntroTrialPlans.isIntroTrialPlan(
                    resolvedPlanCode, plan.getOfferKind());
            if (!keepQuotaMonth) {
                LocalDateTime quotaPeriodStart = fromEpoch(resolvePeriodEpoch(periodStartOverride, resolveSubscriptionPeriodStart(subscription)));
                LocalDateTime subscriptionPeriodEnd = fromEpoch(resolvePeriodEpoch(periodEndOverride, resolveSubscriptionPeriodEnd(subscription)));
                entity.setQuotaPeriodStart(quotaPeriodStart);
                // Catalog interval for trial SKUs is month/year (FE contract), but the
                // Stripe intro charge is a ~7-day window — always follow subscription period.
                entity.setQuotaPeriodEnd(introTrialPlan
                        ? subscriptionPeriodEnd
                        : ("year".equals(plan.getBillingInterval())
                        ? quotaPeriodStart.plusMonths(1)
                        : subscriptionPeriodEnd));
                entity.setQuotaPeriodTimeZone("UTC");
                Long annualStart = annualQuotaStart(subscription, plan, resolvePeriodEpoch(periodEndOverride,
                        resolveSubscriptionPeriodEnd(subscription)));
                if (annualStart != null) {
                    LocalDateTime start = DateTimeFormats.fromInstant(Instant.ofEpochSecond(annualStart));
                    if (previousMonth != null && previousMonth.isAfter(start) && previousMonth.isBefore(start.plusYears(1))) {
                        start = previousMonth;
                    }
                    entity.setQuotaPeriodStart(start);
                    entity.setQuotaPeriodEnd(start.plusMonths(1));
                    entity.setQuotaPeriodTimeZone(DateTimeFormats.APP_ZONE.getId());
                }
            }
            if (introTrialPlan) {
                entity.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
            } else if (resolvedPlanCode != null) {
                if (IntroTrialPlans.PHASE_INTRO.equals(entity.getSubscriptionPhase())
                        || (entity.getIntroTrialUsedAt() != null
                        && (IntroTrialPlans.isBasicPaidTier(plan.getTier())
                                || IntroTrialPlans.isProPaidTier(plan.getTier()))
                        && entity.getIntroTrialConvertedAt() == null)) {
                    entity.setIntroTrialConvertedAt(now);
                }
                entity.setSubscriptionPhase(IntroTrialPlans.PHASE_STANDARD);
            }
        } else if (deleted) {
            entity.setQuotaPeriodStart(null);
            entity.setQuotaPeriodEnd(null);
            entity.setSubscriptionPhase(null);
        }
        if (!deleted) entity.setLastSyncedAt(now);
        entity.setUpdatedAt(now);
    }

    /** 合同三列镜像订阅当前 Price 的解析结果：区合同回填，legacy/删除清空（NULL zone=legacy 合同）。 */
    private void applyContractPricingColumns(UserSubscriptionEntity entity, ResolvedSubscriptionPlan resolved) {
        if (resolved == null) {
            entity.setPricingZone(null);
            entity.setPriceVersion(null);
            entity.setCurrency(null);
            return;
        }
        entity.setPricingZone(resolved.pricingZone());
        entity.setPriceVersion(resolved.priceVersion());
        entity.setCurrency(resolved.currency());
    }

    /** 购买国家来自 checkout 写入的订阅 metadata；旧订阅/无国家头保持原值（NULL）。 */
    private void applyPricingCountry(UserSubscriptionEntity entity, Subscription subscription) {
        if (subscription == null || subscription.getMetadata() == null) {
            return;
        }
        String country = subscription.getMetadata().get("pricing_country");
        if (!hasText(country)) {
            String region = subscription.getMetadata().get("pricing_region");
            country = region == null || "unknown".equalsIgnoreCase(region.trim()) ? null : region;
        }
        if (country != null && country.trim().length() == 2) {
            entity.setPricingCountry(country.trim().toUpperCase(java.util.Locale.ROOT));
        }
    }

    void applyScheduleState(
            UserSubscriptionEntity entity,
            SubscriptionSchedule schedule,
            LocalDateTime now) {
        if (entity == null || schedule == null || !hasText(schedule.getId())) {
            return;
        }
        String status = schedule.getStatus();
        String pendingPlanCode = schedule.getMetadata() == null ? null : schedule.getMetadata().get("pending_plan_code");
        if ("active".equals(status) || "not_started".equals(status)) {
            boolean replaced = !schedule.getId().equals(entity.getStripeScheduleId());
            entity.setStripeScheduleId(schedule.getId());
            if (hasText(pendingPlanCode)) {
                entity.setPendingPlanCode(pendingPlanCode);
                LocalDateTime effectiveAt = fromEpoch(resolveScheduleCurrentPhaseEnd(schedule));
                if (effectiveAt != null || replaced || entity.getPendingEffectiveAt() == null) {
                    entity.setPendingEffectiveAt(effectiveAt != null ? effectiveAt : entity.getCurrentPeriodEnd());
                }
            }
        } else if (schedule.getId().equals(entity.getStripeScheduleId())) {
            entity.setStripeScheduleId(null);
            entity.setPendingPlanCode(null);
            entity.setPendingEffectiveAt(null);
        }
        entity.setLastSyncedAt(now);
        entity.setUpdatedAt(now);
    }

    static void normalizeDeletedSubscriptionState(UserSubscriptionEntity entity) {
        // The canceled-row cutoff is compared to Stripe event.created as UTC.
        // Keep it independent of the JVM zone and Recovery's Beijing entitlement dates.
        entity.setLastSyncedAt(LocalDateTime.now(ZoneOffset.UTC));
        entity.setTier("free");
        entity.setPlanCode(null);
        entity.setStripeSubscriptionId(null);
        entity.setStripeScheduleId(null);
        entity.setCurrentPeriodStart(null);
        entity.setCurrentPeriodEnd(null);
        entity.setQuotaPeriodStart(null);
        entity.setQuotaPeriodEnd(null);
        entity.setCurrentPeriodTimeZone(null);
        entity.setQuotaPeriodTimeZone(null);
        entity.setCancelAtPeriodEnd(false);
        entity.setPendingPlanCode(null);
        entity.setPendingEffectiveAt(null);
        entity.setPendingUpgradeOrderNo(null);
        entity.setPendingUpgradeExpiresAt(null);
        entity.setGraceEndAt(null);
        entity.setPricingZone(null);
        entity.setPriceVersion(null);
        entity.setCurrency(null);
    }

    static LocalDateTime calculateGraceEnd(LocalDateTime failedAt, int graceDays) {
        return failedAt.plusDays(Math.max(0, graceDays));
    }

    static String resolveMirroredScheduleId(
            UserSubscriptionEntity current, Subscription subscription, boolean deleted, boolean activatingPlan) {
        String remoteId = subscription.getSchedule();
        if (deleted || remoteId == null || remoteId.isBlank()) return null;
        if (!activatingPlan) return remoteId;

        // A paid conversion settles the reservation, but Stripe may still bind its
        // final phase. Never adopt a different schedule as proof of ownership.
        boolean convertingTrial = IntroTrialPlans.PHASE_INTRO.equals(current.getSubscriptionPhase())
                || IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode());
        return convertingTrial && subscription.getId() != null
                && subscription.getId().equals(current.getStripeSubscriptionId())
                && remoteId.equals(current.getStripeScheduleId()) ? remoteId : null;
    }

    private void updateSubscriptionEntity(UserSubscriptionEntity entity, boolean deleted) {
        LambdaUpdateWrapper<UserSubscriptionEntity> update = new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, entity.getId())
                .set(UserSubscriptionEntity::getStripeCustomerId, entity.getStripeCustomerId())
                .set(UserSubscriptionEntity::getStripeSubscriptionId, entity.getStripeSubscriptionId())
                .set(UserSubscriptionEntity::getStripeScheduleId, entity.getStripeScheduleId())
                .set(UserSubscriptionEntity::getTier, entity.getTier())
                .set(UserSubscriptionEntity::getStatus, entity.getStatus())
                .set(UserSubscriptionEntity::getCancelAtPeriodEnd, entity.getCancelAtPeriodEnd())
                .set(UserSubscriptionEntity::getCurrentPeriodStart, entity.getCurrentPeriodStart())
                .set(UserSubscriptionEntity::getCurrentPeriodEnd, entity.getCurrentPeriodEnd())
                .set(UserSubscriptionEntity::getQuotaPeriodStart, entity.getQuotaPeriodStart())
                .set(UserSubscriptionEntity::getQuotaPeriodEnd, entity.getQuotaPeriodEnd())
                .set(UserSubscriptionEntity::getCurrentPeriodTimeZone, entity.getCurrentPeriodTimeZone())
                .set(UserSubscriptionEntity::getQuotaPeriodTimeZone, entity.getQuotaPeriodTimeZone())
                .set(UserSubscriptionEntity::getPendingEffectiveAt, entity.getPendingEffectiveAt())
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, entity.getPendingUpgradeOrderNo())
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, entity.getPendingUpgradeExpiresAt())
                .set(UserSubscriptionEntity::getGraceEndAt, entity.getGraceEndAt())
                .set(UserSubscriptionEntity::getIntroTrialUsedAt, entity.getIntroTrialUsedAt())
                .set(UserSubscriptionEntity::getIntroTrialConvertedAt, entity.getIntroTrialConvertedAt())
                .set(UserSubscriptionEntity::getSubscriptionPhase, entity.getSubscriptionPhase())
                .set(UserSubscriptionEntity::getPricingZone, entity.getPricingZone())
                .set(UserSubscriptionEntity::getPriceVersion, entity.getPriceVersion())
                .set(UserSubscriptionEntity::getCurrency, entity.getCurrency())
                .set(UserSubscriptionEntity::getPricingCountry, entity.getPricingCountry())
                .set(UserSubscriptionEntity::getLastSyncedAt, entity.getLastSyncedAt())
                .set(UserSubscriptionEntity::getUpdatedAt, entity.getUpdatedAt());
        if (deleted) {
            update.set(UserSubscriptionEntity::getPlanCode, null)
                    .set(UserSubscriptionEntity::getPendingPlanCode, null)
                    .set(UserSubscriptionEntity::getSubscriptionPhase, null);
        } else {
            update.set(UserSubscriptionEntity::getPlanCode, entity.getPlanCode())
                    .set(UserSubscriptionEntity::getPendingPlanCode, entity.getPendingPlanCode());
        }
        userSubscriptionMapper.update(null, update);
    }

    private static boolean isEndedSubscription(Subscription subscription) {
        return "canceled".equals(subscription.getStatus()) || "incomplete_expired".equals(subscription.getStatus());
    }

    /** Only return a verified paid subscription for fulfillment. */
    private Subscription updateCheckoutSubscriptionLink(
            Session session,
            String clerkUserId,
            String planCode,
            boolean paymentSettled) {
        // Invoice and subscription events lock by user first. Updating by primary key
        // before taking that lock in syncSubscription can deadlock with either event.
        UserSubscriptionEntity existing = userSubscriptionMapper.selectByUserForUpdate(clerkUserId);
        boolean bound = BillingDomainServiceImpl.hasBlockingStripeSubscription(existing);
        String subscriptionId = session.getSubscription();
        if (bound && (!existing.getStripeSubscriptionId().equals(subscriptionId) || !paymentSettled)) {
            linkInitialOrderIfMissing(session, clerkUserId);
            return null;
        }
        // A deleted subscription leaves a free row with no ID. A late session (even
        // an unpaid one) must not reclaim that row before the next paid invoice.
        Subscription remote = null;
        if (hasText(subscriptionId)) {
            remote = readMembershipSubscription(subscriptionId);
            if (!hasText(remote.getStatus())) {
                throw new IllegalStateException("Missing Checkout subscription status: " + subscriptionId);
            }
            String owner = subscriptionUserMetadata(remote);
            if ((hasText(owner) && !owner.equals(clerkUserId))
                    || (hasText(session.getCustomer()) && !session.getCustomer().equals(remote.getCustomer()))) {
                throw new ReviewRequiredException("Checkout subscription owner mismatch: " + subscriptionId);
            }
            if (isEndedSubscription(remote)) {
                linkInitialOrderIfMissing(session, clerkUserId);
                return null;
            }
        }
        if (remote != null) rejectEarlierProjection(existing, remote);
        // invoice.paid can finish before Checkout. Keep subsequent reservations
        // while still allowing paid trial setup for the same subscription.
        if (bound && !"incomplete".equals(existing.getStatus())) {
            linkInitialOrderIfMissing(session, clerkUserId);
            return remote;
        }
        LocalDateTime now = LocalDateTime.now();
        // For intro trial, pending must be the conversion target (basic_*), never the trial SKU.
        String pendingPlanCode = paymentSettled ? resolveCheckoutPendingPlanCode(planCode) : null;
        if (existing == null) {
            existing = new UserSubscriptionEntity();
            existing.setClerkUserId(clerkUserId);
            existing.setTier("free");
            existing.setStatus("incomplete");
            existing.setStripeCustomerId(session.getCustomer());
            existing.setStripeSubscriptionId(session.getSubscription());
            existing.setCancelAtPeriodEnd(false);
            existing.setPendingPlanCode(pendingPlanCode);
            existing.setVersion(0);
            existing.setCreatedAt(now);
            existing.setUpdatedAt(now);
            userSubscriptionMapper.insert(existing);
        } else {
            userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                    .eq(UserSubscriptionEntity::getId, existing.getId())
                    .set(UserSubscriptionEntity::getStripeCustomerId, session.getCustomer())
                    .set(UserSubscriptionEntity::getStripeSubscriptionId, session.getSubscription())
                    .set(UserSubscriptionEntity::getStatus, paymentSettled ? existing.getStatus() : "incomplete")
                    .set(UserSubscriptionEntity::getPendingPlanCode, pendingPlanCode)
                    .set(!paymentSettled, UserSubscriptionEntity::getPendingEffectiveAt, null)
                    .set(UserSubscriptionEntity::getUpdatedAt, now));
        }
        linkInitialOrderIfMissing(session, clerkUserId);
        return paymentSettled ? remote : null;
    }

    private void linkInitialOrderIfMissing(Session session, String clerkUserId) {
        if (!hasText(clerkUserId) || !hasText(session.getId()) || !hasText(session.getSubscription())) return;
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .isNull(RechargeOrderEntity::getStripeSubscriptionId)
                .set(RechargeOrderEntity::getStripeSubscriptionId, session.getSubscription())
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private String resolveCheckoutPendingPlanCode(String planCode) {
        if (!hasText(planCode)) {
            return null;
        }
        if (!IntroTrialPlans.isIntroTrialPlanCode(planCode)) {
            return planCode;
        }
        SubscriptionPlanEntity trialPlan = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getPlanCode, planCode)
                        .last("LIMIT 1"));
        if (trialPlan != null && hasText(trialPlan.getConvertsToPlanCode())
                && !IntroTrialPlans.isIntroTrialPlanCode(trialPlan.getConvertsToPlanCode())) {
            return trialPlan.getConvertsToPlanCode();
        }
        return IntroTrialPlans.defaultConversionPlanCode(planCode);
    }

    private void completeOrderBySession(Session session, String packageCode, String planCode) {
        RechargeOrderEntity snapshot = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId()).last("LIMIT 1"));
        if (snapshot != null && snapshot.getCurrency() != null && session.getCurrency() != null
                && !snapshot.getCurrency().equalsIgnoreCase(session.getCurrency()))
            throw new IllegalStateException("Checkout currency differs from the confirmed order: " + session.getId());
        rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .set(RechargeOrderEntity::getPackageCode, packageCode)
                .set(RechargeOrderEntity::getPlanCode, planCode)
                .set(session.getCurrency() != null, RechargeOrderEntity::getCurrency, session.getCurrency())
                .set(session.getAmountTotal() != null, RechargeOrderEntity::getPriceCents,
                        session.getAmountTotal() == null ? null : Math.toIntExact(session.getAmountTotal()))
                .set(RechargeOrderEntity::getStripePaymentIntentId, session.getPaymentIntent())
                .set(session.getInvoice() != null && !session.getInvoice().isBlank(),
                        RechargeOrderEntity::getStripeInvoiceId,
                        session.getInvoice())
                .set(RechargeOrderEntity::getStatus, "completed")
                .set(RechargeOrderEntity::getPaidAt, LocalDateTime.now())
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
    }

    private void capturePaymentSucceeded(
            String clerkUserId,
            Session session,
            String planId,
            String packageType,
            String featureCode,
            Long quotaAmount,
            String rechargePackageCode) {
        Map<String, Object> paymentProps = buildBillingPaymentProps(
                session.getId(),
                session.getPaymentIntent(),
                planId,
                packageType,
                featureCode,
                quotaAmount,
                session.getAmountTotal() == null ? 0 : session.getAmountTotal().intValue(),
                session.getCurrency() == null ? "usd" : session.getCurrency(),
                session.getCustomerDetails() == null ? null : session.getCustomerDetails().getEmail()
        );
        String resolvedUserId = hasText(clerkUserId) ? clerkUserId : "unknown";
        analyticsService.capture(resolvedUserId, AnalyticsEvents.PAYMENT_COMPLETED, paymentProps);
        analyticsService.capture(resolvedUserId, AnalyticsEvents.BILLING_PAYMENT_SUCCEEDED, paymentProps);

    }

    private void capturePaymentFailed(
            String clerkUserId,
            Session session,
            String planId,
            String packageType,
            String featureCode,
            Long quotaAmount,
            String failureReason) {
        Map<String, Object> failedProps = buildBillingPaymentProps(
                session.getId(),
                session.getPaymentIntent(),
                planId,
                packageType,
                featureCode,
                quotaAmount,
                session.getAmountTotal() == null ? 0 : session.getAmountTotal().intValue(),
                session.getCurrency() == null ? "usd" : session.getCurrency(),
                session.getCustomerDetails() == null ? null : session.getCustomerDetails().getEmail()
        );
        failedProps.put("failure_reason", failureReason);
        analyticsService.capture(
                hasText(clerkUserId) ? clerkUserId : "unknown",
                AnalyticsEvents.BILLING_PAYMENT_FAILED,
                failedProps
        );
    }

    private void captureInvoicePaymentFailed(
            UserSubscriptionEntity entity,
            RechargeOrderEntity order,
            Invoice invoice,
            String eventType) {
        String clerkUserId = entity != null ? entity.getClerkUserId() : order != null ? order.getClerkUserId() : null;
        String planId = resolveInvoiceFailedPlanId(entity, order);
        Long quotaAmount = order != null && order.getQuotaAmount() != null
                ? order.getQuotaAmount()
                : 0L;
        int amountCents = order != null && order.getPriceCents() != null
                ? order.getPriceCents()
                : 0;
        String currency = order != null && hasText(order.getCurrency())
                ? order.getCurrency()
                : (invoice.getCurrency() == null ? "usd" : invoice.getCurrency());
        Map<String, Object> failedProps = buildBillingPaymentProps(
                order != null ? order.getStripeSessionId() : null,
                invoice.getPaymentIntent(),
                planId,
                "subscription",
                "subscription",
                quotaAmount,
                amountCents,
                currency,
                null
        );
        failedProps.put("stripe_invoice_id", invoice.getId());
        failedProps.put("failure_reason", eventType);
        analyticsService.capture(
                hasText(clerkUserId) ? clerkUserId : "unknown",
                AnalyticsEvents.BILLING_PAYMENT_FAILED,
                failedProps
        );
    }

    private Map<String, Object> buildBillingPaymentProps(
            String sessionId,
            String paymentIntentId,
            String planId,
            String packageType,
            String featureCode,
            Long quotaAmount,
            int amountCents,
            String currency,
            String customerEmail) {
        Map<String, Object> props = new HashMap<>();
        props.put("session_id", sessionId);
        props.put("checkout_session_id", sessionId);
        props.put("payment_intent_id", paymentIntentId);
        props.put("plan_id", planId);
        props.put("package_type", packageType);
        props.put("feature_code", featureCode);
        props.put("quota_amount", quotaAmount);
        props.put("amount", amountCents);
        props.put("price_cents", amountCents);
        props.put("currency", currency);
        props.put("customer_email", customerEmail);
        return props;
    }

    private boolean canDowngrade(UserSubscriptionEntity current, Subscription subscription, Invoice invoice) {
        return current != null && hasText(current.getPlanCode()) && hasText(current.getTier())
                && tierRank(current.getTier()) > tierRank("basic")
                && (isSubscriptionUpdateBillingReason(invoice) || "subscription_cycle".equals(invoice.getBillingReason()))
                && subscription.getId().equals(current.getStripeSubscriptionId())
                && !IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode());
    }

    private boolean isLowerFormalTier(UserSubscriptionEntity current, SubscriptionPlanEntity target) {
        return !IntroTrialPlans.isIntroTrialPlan(target.getPlanCode(), target.getOfferKind())
                && hasText(target.getTier()) && tierRank(target.getTier()) > 0
                && tierRank(target.getTier()) < tierRank(current.getTier());
    }

    private void requireScheduledDowngrade(UserSubscriptionEntity current, SubscriptionPlanEntity target,
                                            Subscription subscription, Invoice invoice, JsonObject rawInvoice) {
        // A lower live tier alone does not prove this invoice owns the new period. Never
        // fall through to an additive upgrade when the reservation and bill disagree.
        if (!target.getPlanCode().equals(current.getPendingPlanCode())
                || current.getPendingEffectiveAt() == null
                || (hasText(current.getStripeScheduleId()) && !current.getStripeScheduleId().equals(subscription.getSchedule()))
                || (hasText(current.getStripeCustomerId()) && !current.getStripeCustomerId().equals(subscription.getCustomer()))
                || !matchesContractLine(invoice, rawInvoice, subscription,
                        current.getPendingEffectiveAt().toEpochSecond(ZoneOffset.UTC))) {
            throw new ReviewRequiredException("Cannot verify scheduled downgrade invoice " + invoice.getId());
        }
    }

    private boolean isRepurchaseInvoice(UserSubscriptionEntity current, Subscription subscription,
                                        Invoice invoice, JsonObject raw, Long eventCreated) {
        if (current == null || current.getPaymentRecoveryId() != null
                || !("canceled".equals(current.getStatus()) || "incomplete_expired".equals(current.getStatus()))
                || !"subscription_create".equals(invoice.getBillingReason())
                || (!BillingEntitlementPolicy.allowsPlanRefresh(subscription.getStatus())
                    && !"incomplete".equals(subscription.getStatus()))
                || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0
                || !hasText(invoice.getId()) || !invoice.getId().equals(subscription.getLatestInvoice())
                || !hasText(invoice.getCustomer()) || !invoice.getCustomer().equals(current.getStripeCustomerId())
                || !hasText(current.getClerkUserId()) || !current.getClerkUserId().equals(subscriptionUserMetadata(subscription))) {
            return false;
        }
        // Legacy cancellation mirrors can contain either UTC or Beijing wall time.
        // Reject events older than both interpretations. An ambiguous timestamp
        // alone never authorizes a grant: verify the live line and pending Checkout.
        if ("canceled".equals(current.getStatus()) && current.getLastSyncedAt() != null
                && (eventCreated == null || eventCreated < DateTimeFormats.toEpochSecond(current.getLastSyncedAt()))) {
            return false;
        }
        return matchesContractLine(invoice, raw, subscription, resolveSubscriptionPeriodStart(subscription));
    }

    private boolean matchesPaidUpgrade(Invoice invoice, JsonObject raw, Subscription subscription,
                                        SubscriptionPlanEntity plan, Long start) {
        Long end = resolveSubscriptionPeriodEnd(subscription);
        if (!hasText(invoice.getId()) || !invoice.getId().equals(subscription.getLatestInvoice())
                || !hasText(invoice.getCustomer()) || !invoice.getCustomer().equals(subscription.getCustomer())
                || !hasText(invoice.getCurrency()) || !invoice.getCurrency().equalsIgnoreCase(subscription.getCurrency())
                || start == null || end == null || end <= start || invoice.getLines() == null
                || invoice.getLines().getData() == null || subscription.getItems() == null
                || Boolean.TRUE.equals(subscription.getItems().getHasMore())) return false;

        // One service line must independently identify the live product and period.
        // Explicit prorations on the same contract may change the net amount.
        int serviceLine = -1;
        var lines = invoice.getLines().getData();
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i);
            if (line == null || line.getPeriod() == null || line.getPeriod().getStart() == null
                    || line.getPeriod().getEnd() == null || line.getPeriod().getEnd() <= line.getPeriod().getStart()
                    || (hasText(line.getCurrency()) && !invoice.getCurrency().equalsIgnoreCase(line.getCurrency()))) return false;
            var nativeLine = rawInvoiceLine(raw, i);
            String nativeProration = readString(nativeLine, "parent", "subscription_item_details", "proration");
            if (Boolean.TRUE.equals(line.getProration()) || "true".equals(nativeProration)) {
                String owner = firstNonBlank(line.getSubscription(),
                        readString(nativeLine, "parent", "subscription_item_details", "subscription"));
                if (!subscription.getId().equals(owner)) return false;
                continue;
            }
            if (serviceLine != -1 || (line.getAmount() != null && line.getAmount() <= 0)) return false;
            serviceLine = i;
        }
        if (serviceLine < 0 || !matchesContractLine(invoice, raw, subscription, start, serviceLine)) return false;
        var price = subscription.getItems().getData().get(0).getPrice().getId();
        return price.equals(plan.getStripePriceId()) || zonePricing.skuCodeForPriceId(price)
                .map(plan.getPlanCode()::equals).orElse(false);
    }

    private JsonObject rawInvoiceLine(JsonObject raw, int index) {
        if (raw == null || !raw.has("lines") || !raw.get("lines").isJsonObject()) return null;
        var data = raw.getAsJsonObject("lines").get("data");
        if (data == null || !data.isJsonArray() || data.getAsJsonArray().size() <= index) return null;
        var line = data.getAsJsonArray().get(index);
        return line.isJsonObject() ? line.getAsJsonObject() : null;
    }

    private boolean matchesContractLine(Invoice invoice, JsonObject raw, Subscription subscription, Long effectiveAt) {
        return invoice.getLines() != null && invoice.getLines().getData() != null
                && invoice.getLines().getData().size() == 1
                && matchesContractLine(invoice, raw, subscription, effectiveAt, 0);
    }

    private boolean matchesContractLine(Invoice invoice, JsonObject raw, Subscription subscription, Long effectiveAt, int index) {
        if (effectiveAt == null || Boolean.TRUE.equals(invoice.getLines().getHasMore())
                || subscription.getItems() == null || subscription.getItems().getData() == null
                || subscription.getItems().getData().size() != 1) return false;
        InvoiceLineItem line = invoice.getLines().getData().get(index);
        SubscriptionItem item = subscription.getItems().getData().get(0);
        if (line == null || item == null || item.getPrice() == null) return false;
        // A fully discounted renewal can still have a positive subtotal.
        boolean billed = (invoice.getSubtotal() != null && invoice.getSubtotal() > 0)
                || (invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0);
        if (line.getPeriod() == null || !Objects.equals(line.getPeriod().getStart(), effectiveAt)
                || !Objects.equals(line.getPeriod().getStart(), resolveSubscriptionPeriodStart(subscription))
                || line.getPeriod().getEnd() == null || !line.getPeriod().getEnd().equals(resolveSubscriptionPeriodEnd(subscription))
                || !Objects.equals(1L, line.getQuantity()) || !Objects.equals(1L, item.getQuantity())
                || !billed || !Objects.equals(invoice.getCurrency(), subscription.getCurrency())
                || (hasText(invoice.getCustomer()) && !invoice.getCustomer().equals(subscription.getCustomer()))) {
            return false;
        }

        return matchesItemIdentity(line, raw, subscription, item, index);
    }

    private boolean matchesItemIdentity(InvoiceLineItem line, JsonObject raw, Subscription subscription,
                                        SubscriptionItem item, int index) {
        String priceId = line.getPrice() == null ? null : line.getPrice().getId();
        String lineSubscription = line.getSubscription();
        String lineItem = line.getSubscriptionItem();
        if (priceId == null) {
            // Clover moved the Price and subscription item out of the legacy SDK fields.
            JsonObject rawLine = rawInvoiceLine(raw, index);
            priceId = referenceId(rawLine, "pricing", "price_details", "price");
            lineSubscription = referenceId(rawLine, "parent", "subscription_item_details", "subscription");
            lineItem = referenceId(rawLine, "parent", "subscription_item_details", "subscription_item");
            if (!"false".equals(readString(rawLine, "parent", "subscription_item_details", "proration"))) return false;
        } else if (!"subscription".equals(line.getType()) || !Boolean.FALSE.equals(line.getProration())) {
            return false;
        }
        return hasText(priceId) && priceId.equals(item.getPrice().getId())
                && subscription.getId().equals(lineSubscription) && hasText(lineItem) && lineItem.equals(item.getId());
    }

    private boolean isScheduledMonthlyToAnnual(UserSubscriptionEntity current, SubscriptionPlanEntity target,
                                                String subscriptionId, Long periodStartEpoch) {
        if (current == null || !subscriptionId.equals(current.getStripeSubscriptionId())
                || !hasText(current.getPlanCode()) || IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())
                || !hasText(target.getTier()) || !target.getTier().equals(current.getTier())
                || !"year".equals(target.getBillingInterval())
                || !target.getPlanCode().equals(current.getPendingPlanCode())
                || current.getPendingEffectiveAt() == null || periodStartEpoch == null
                // Pending effective times are stored in UTC even for locally shifted recovery periods.
                || current.getPendingEffectiveAt().toEpochSecond(ZoneOffset.UTC) != periodStartEpoch) {
            return false;
        }
        return "month".equals(requirePlan(current.getPlanCode()).getBillingInterval());
    }

    // Annual membership has monthly quota windows. Re-reading the same contract
    // or receiving its first invoice late must not move an advanced month backwards.
    private boolean advancedAnnualQuota(UserSubscriptionEntity member, Subscription live, SubscriptionPlanEntity plan) {
        if (member == null || plan == null || !"year".equals(plan.getBillingInterval())
                || !Objects.equals(member.getStripeSubscriptionId(), live.getId())
                || !Objects.equals(member.getPlanCode(), plan.getPlanCode())
                || member.getQuotaPeriodStart() == null || member.getQuotaPeriodEnd() == null) return false;
        var start = resolveSubscriptionPeriodStart(live);
        var end = resolveSubscriptionPeriodEnd(live);
        var zone = BillingPeriodTimes.verifiedZone(member, start, end);
        if (zone == null) return false;
        var quotaStart = BillingPeriodTimes.utcQuotaStart(member, zone);
        var anchor = fromEpoch(start);
        return quotaStart != null && !quotaStart.isBefore(anchor.plusMonths(1)) && quotaStart.isBefore(fromEpoch(end));
    }

    private boolean alreadyBookedAnnualPeriod(UserSubscriptionEntity member, Subscription live, SubscriptionPlanEntity plan,
                                               Invoice invoice, RechargeOrderEntity order) {
        return order != null && "completed".equals(order.getStatus()) && advancedAnnualQuota(member,live,plan)
                && Objects.equals(resolveInvoicePeriodStart(invoice),resolveSubscriptionPeriodStart(live))
                && Objects.equals(resolveInvoicePeriodEnd(invoice),resolveSubscriptionPeriodEnd(live));
    }

    // Compare service periods under the membership lock. Delivery time and order IDs
    // do not establish whether a receipt owns the current quota window.
    private void guardRenewalPeriod(UserSubscriptionEntity member, Subscription live, SubscriptionPlanEntity plan,
                                    Invoice invoice, JsonObject raw, RechargeOrderEntity order, CheckedInvoice checked) {
        Long start = resolveInvoicePeriodStart(invoice);
        Long end = resolveInvoicePeriodEnd(invoice);
        Long liveStart = resolveSubscriptionPeriodStart(live);
        Long liveEnd = resolveSubscriptionPeriodEnd(live);
        Long storedStart = storedPeriodEpoch(member.getCurrentPeriodStart(), member.getCurrentPeriodTimeZone());
        Long storedEnd = storedPeriodEpoch(member.getCurrentPeriodEnd(), member.getCurrentPeriodTimeZone());
        boolean differentInvoice = hasText(live.getLatestInvoice()) && !invoice.getId().equals(live.getLatestInvoice());
        boolean older = start != null && (liveStart != null && start < liveStart || storedStart != null && start < storedStart)
                || end != null && (liveEnd != null && end < liveEnd || storedEnd != null && end < storedEnd);
        boolean advanced = advancedAnnualQuota(member,live,plan) && Objects.equals(start,liveStart)
                && Objects.equals(end,liveEnd) && !differentInvoice;
        boolean booked = order != null && "completed".equals(order.getStatus());
        if (checked != null && !older && ("subscription_cycle".equals(invoice.getBillingReason())
                || invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0)) {
            // Only an already booked current receipt can lack both service-line dates.
            if (booked && start == null && end == null) {
                start = liveStart;
                end = liveEnd;
            }
            if (start == null || end == null || start >= end || !start.equals(liveStart) || !end.equals(liveEnd)
                    || differentInvoice || !hasText(live.getLatestInvoice())
                    || !localPeriodCompatible(member, start, end)
                    || !booked && !matchesRenewalItem(invoice, raw, live))
                throw new ReviewRequiredException("Unverified renewal period: " + invoice.getId());
        }
        if (!older && !advanced) return;
        if (booked || checked != null && checked.wonDispute() != null)
            throw new ReviewRequiredException("Renewal predates membership: " + invoice.getId());
        if (start == null || end == null || end <= start || liveStart == null
                || !advanced && (end > liveStart || !differentInvoice || storedStart != null && end > storedStart)
                || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0
                || !hasText(invoice.getPaymentIntent()) || !hasText(invoice.getCustomer())
                || !invoice.getCustomer().equals(member.getStripeCustomerId())
                || !hasText(invoice.getCurrency()) || !invoice.getCurrency().equals(live.getCurrency())
                || invoice.getLines() == null || Boolean.TRUE.equals(invoice.getLines().getHasMore())
                || invoice.getLines().getData() == null || invoice.getLines().getData().size() != 1
                || !matchesRenewalItem(invoice, raw, live)
                || order != null && (!isOrderType(order,"subscription_renewal")
                    || !Set.of("failed","payment_failed","pending").contains(Objects.toString(order.getStatus(),""))
                    || order.getPaidAt() != null || !plan.getPlanCode().equals(order.getPlanCode()))) {
            throw new ReviewRequiredException("Conflicting historical renewal: " + invoice.getId());
        }
        verifyPaymentOwner(order, invoice);
        if (checked == null || checked.historical() == null) throw new NeedHistoricalReceipt(invoice, live.getId());
        var original = checked.historical();
        if (!invoice.getCustomer().equals(original.getCustomer()) || !invoice.getCurrency().equalsIgnoreCase(original.getCurrency())
                || !invoice.getAmountPaid().equals(original.getAmountPaid())
                || !matchesRenewalItem(original, original.getRawJsonObject(), live)
                || !start.equals(resolveInvoicePeriodStart(original)) || !end.equals(resolveInvoicePeriodEnd(original))
                || Boolean.TRUE.equals(invoice.getPaidOutOfBand()))
            throw new ReviewRequiredException("Inconsistent historical receipt: " + invoice.getId());
        String reason = HISTORICAL_RENEWAL_REVIEW;
        if (order == null) {
            insertInvoiceOrder(original, live.getId(), member.getClerkUserId(), plan, "subscription_renewal", reason);
        } else {
            int updated = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId())
                    .eq(RechargeOrderEntity::getStatus, order.getStatus())
                    .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                    .isNull(RechargeOrderEntity::getPaidAt)
                    .set(RechargeOrderEntity::getPriceCents, Math.toIntExact(invoice.getAmountPaid()))
                    .set(RechargeOrderEntity::getCurrency, invoice.getCurrency())
                    .set(RechargeOrderEntity::getStripePaymentIntentId, invoice.getPaymentIntent())
                    .set(RechargeOrderEntity::getStatus, "review_required")
                    .set(RechargeOrderEntity::getFailureReason, reason)
                    .set(RechargeOrderEntity::getPaidAt, invoicePaidTime(original))
                    .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
            if (updated != 1) throw new IllegalStateException("Concurrent historical invoice change");
        }
        throw new HistoricalRenewalRecorded(invoice.getId());
    }

    // A newer notification can still carry an older provider read. A projection must
    // not erase the later local period used to classify a delayed invoice.
    private void rejectEarlierProjection(UserSubscriptionEntity member, Subscription live) {
        if (member == null || !Objects.equals(member.getStripeSubscriptionId(), live.getId())
                || member.getCurrentPeriodStart() == null || isEndedSubscription(live)) return;
        var start = resolveSubscriptionPeriodStart(live);
        var end = resolveSubscriptionPeriodEnd(live);
        if (start == null || end == null || end <= start)
            throw new ReviewRequiredException("Missing subscription projection period: " + live.getId());
        if (BillingPeriodTimes.matchesUserPeriod(member, start, end)) return;
        var zone = BillingPeriodTimes.zoneOrNull(member.getCurrentPeriodTimeZone());
        long floor = zone == null ? member.getCurrentPeriodStart().toEpochSecond(ZoneOffset.UTC)
                : BillingPeriodTimes.epoch(member.getCurrentPeriodStart(), zone);
        if (end <= floor || start < floor
                && member.getCurrentPeriodEnd() != null
                && end < BillingPeriodTimes.epoch(member.getCurrentPeriodEnd(), zone == null ? ZoneOffset.UTC : zone))
            throw new ReviewRequiredException("Earlier subscription projection: " + live.getId());
    }

    private static boolean localPeriodCompatible(UserSubscriptionEntity member, long start, long end) {
        if (member.getCurrentPeriodStart() == null && member.getCurrentPeriodEnd() == null) return true;
        if (BillingPeriodTimes.matchesUserPeriod(member, start, end)) return true;
        var localEnd = member.getCurrentPeriodEnd();
        if (localEnd == null) return false;
        var zone = BillingPeriodTimes.zoneOrNull(member.getCurrentPeriodTimeZone());
        if (zone != null) return BillingPeriodTimes.epoch(localEnd, zone) <= start;
        // Legacy rows have no zone: both plausible interpretations must predate the invoice.
        return (member.getCurrentPeriodTimeZone() == null || member.getCurrentPeriodTimeZone().isBlank()) && localEnd.toEpochSecond(ZoneOffset.UTC) <= start
                && DateTimeFormats.toEpochSecond(localEnd) <= start;
    }

    private static Long storedPeriodEpoch(LocalDateTime date, String zone) {
        var resolved = BillingPeriodTimes.zoneOrNull(zone);
        return date == null || resolved == null ? null : BillingPeriodTimes.epoch(date, resolved);
    }

    private static LocalDateTime invoicePaidTime(Invoice invoice) {
        var transitions = invoice.getStatusTransitions();
        return transitions == null || transitions.getPaidAt() == null || transitions.getPaidAt() <= 0 ? null
                : LocalDateTime.ofEpochSecond(transitions.getPaidAt(), 0, ZoneOffset.UTC);
    }

    private boolean matchesRenewalItem(Invoice invoice, JsonObject raw, Subscription live) {
        if (live.getItems() == null || Boolean.TRUE.equals(live.getItems().getHasMore())
                || live.getItems().getData() == null || live.getItems().getData().size()!=1
                || invoice.getLines() == null || Boolean.TRUE.equals(invoice.getLines().getHasMore())
                || invoice.getLines().getData() == null || invoice.getLines().getData().size()!=1) return false;
        var item = live.getItems().getData().get(0);
        var line = invoice.getLines().getData().get(0);
        return line != null && item != null && item.getPrice()!=null && Long.valueOf(1).equals(line.getQuantity())
                && Long.valueOf(1).equals(item.getQuantity()) && matchesItemIdentity(line, raw, live, item, 0);
    }

    private void markInvoicePaid(
            Invoice invoice,
            String subscriptionId,
            String clerkUserId,
            SubscriptionPlanEntity plan,
            String orderType) {
        RechargeOrderEntity existing = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                        .last("LIMIT 1"));
        if (existing != null) {
            verifyInvoiceBinding(existing, invoice, clerkUserId, subscriptionId);
            completeSubscriptionOrder(existing, invoice, subscriptionId);
            return;
        }
        insertInvoiceOrder(invoice, subscriptionId, clerkUserId, plan, orderType, null);
    }

    private void insertInvoiceOrder(Invoice invoice, String subscriptionId, String clerkUserId,
                                    SubscriptionPlanEntity plan, String orderType, String reviewReason) {
        RechargeOrderEntity order = new RechargeOrderEntity();
        LocalDateTime now = LocalDateTime.now();
        order.setOrderNo(generateOrderNo());
        order.setOrderType(orderType);
        order.setClerkUserId(clerkUserId);
        order.setFeatureCode("subscription");
        order.setPackageCode(plan.getPlanCode());
        order.setPlanCode(plan.getPlanCode());
        order.setQuotaAmount(0L);
        order.setPriceCents(invoice.getAmountPaid() == null ? 0 : invoice.getAmountPaid().intValue());
        order.setCurrency(invoice.getCurrency() == null ? "usd" : invoice.getCurrency());
        order.setStripePaymentIntentId(invoice.getPaymentIntent());
        order.setStripeInvoiceId(invoice.getId());
        order.setStripeSubscriptionId(subscriptionId);
        order.setStatus(reviewReason == null ? "completed" : "review_required");
        order.setFailureReason(reviewReason);
        order.setPaidAt(reviewReason == null ? now : invoicePaidTime(invoice));
        order.setCreatedAt(now);
        order.setUpdatedAt(now);
        try {
            int inserted = rechargeOrderMapper.insert(order);
            if (reviewReason != null && inserted != 1) throw new IllegalStateException("Historical receipt not saved");
        } catch (DuplicateKeyException conflict) {
            throw new IllegalStateException("Recheck concurrent invoice order: " + invoice.getId(), conflict);
        }
    }

    private boolean protectedInvoiceOrder(RechargeOrderEntity order) {
        return order != null && Set.of("refunded", "partially_refunded", "review_required")
                .contains(Objects.toString(order.getStatus(), ""));
    }

    private void verifyInvoiceAmount(Invoice invoice, String subscription, CheckedInvoice checked) {
        if (checked == null) return;
        // Do not compare an open invoice's partial amount with a later full settlement.
        // Retry from a fresh header rather than turning this transient state into review.
        if (checked.unsettled())
            throw new IllegalStateException("Awaiting full settlement of invoice: " + invoice.getId());
        Long amount = invoice.getAmountPaid();
        if (amount == null || amount < 0 || amount > Integer.MAX_VALUE
                || (checked.amountPaid() != null && !amount.equals(checked.amountPaid())))
            throw new ReviewRequiredException("Missing or conflicting invoice amount: " + invoice.getId());
        if (amount != 0) return;
        if (hasText(invoice.getPaymentIntent()) || hasText(checked.payment()))
            throw new ReviewRequiredException("Unexpected payment on zero-cash invoice: " + invoice.getId());
        if (Long.valueOf(0L).equals(invoice.getTotal())) return;
        if (!amount.equals(checked.amountPaid()) || !Objects.equals(invoice.getId(), checked.invoice())
                || !subscription.equals(checked.subscription()) || !hasText(invoice.getCustomer())
                || !invoice.getCustomer().equals(checked.customer()) || !hasText(invoice.getCurrency())
                || !invoice.getCurrency().equalsIgnoreCase(checked.currency()))
            throw new ReviewRequiredException("Unverified zero-cash invoice: " + invoice.getId());
    }

    private void verifyGrantReceipt(Invoice invoice, String subscription, CheckedInvoice checked) {
        // A failed attempt can leave an intent on the order. Only the settled
        // invoice can identify the payment; local fields can only veto a mismatch.
        String payment = invoice.getPaymentIntent();
        String id = invoice.getId();
        if (checked != null && (!Objects.equals(id, checked.invoice())
                || !Objects.equals(subscription, checked.subscription())
                || hasText(checked.payment()) && !checked.payment().equals(payment)))
            throw new ReviewRequiredException("Payment changed before invoice grant: " + id);
        if (hasText(payment) && (checked == null || !hasText(checked.payment())))
            throw new NeedFinalPaymentCheck(new CheckedInvoice(invoice, subscription, false));
        // A balance offset only explains the discount. Any positive remainder still
        // needs an independently checked payment. Pure credit has no cash grant check.
        if (checked != null && !hasText(payment))
            throw new ReviewRequiredException("Unverified positive invoice payment: " + id);
    }

    // Clover no longer carries the legacy top-level payment_intent in invoice events.
    // Read the exact invoice using the SDK's pinned version, without replacing the event's
    // original lines, price or period with a newer snapshot.
    private void resolveInvoicePaymentReference(Invoice invoice, JsonObject raw, String subscriptionId, CheckedInvoice checked) {
        if (hasText(invoice.getPaymentIntent()) || invoice.getAmountPaid() == null || invoice.getAmountPaid() <= 0
                || ((checked == null || !hasText(checked.subscription()))
                    && !hasText(referenceId(raw, "parent", "subscription_details", "subscription")))) return;
        Invoice paid;
        try {
            paid = retrieveStripeInvoice(invoice.getId());
        } catch (StripeException error) {
            throw new IllegalStateException("Cannot read payment for invoice: " + invoice.getId(), error);
        }
        if (paid == null || !hasText(invoice.getId()) || !invoice.getId().equals(paid.getId())
                || !subscriptionId.equals(resolveInvoiceSubscriptionId(paid))
                || !hasText(invoice.getCustomer()) || !invoice.getCustomer().equals(paid.getCustomer())
                || !hasText(invoice.getCurrency()) || !invoice.getCurrency().equalsIgnoreCase(paid.getCurrency())
                || !invoice.getAmountPaid().equals(paid.getAmountPaid()) || !"paid".equals(paid.getStatus())
                || hasUnsettledEvidence(paid)) {
            throw new ReviewRequiredException("Cannot confirm invoice payment: " + invoice.getId());
        }
        if (hasText(paid.getPaymentIntent())) invoice.setPaymentIntent(paid.getPaymentIntent());
    }

    private void verifyInvoiceBinding(RechargeOrderEntity order, Invoice invoice, String user, String subscription) {
        if (order == null) return;
        if (!hasText(invoice.getId()) || !invoice.getId().equals(order.getStripeInvoiceId())
                || !hasText(user) || !user.equals(order.getClerkUserId())
                || !subscription.equals(order.getStripeSubscriptionId())
                || !isOrderType(order, "subscription_initial", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL,
                        "subscription_renewal", "subscription_upgrade", "subscription")
                || (hasText(order.getCurrency()) && hasText(invoice.getCurrency())
                    && !order.getCurrency().equalsIgnoreCase(invoice.getCurrency()))) {
            throw new ReviewRequiredException("Conflicting order for invoice: " + invoice.getId());
        }
        verifyInvoiceIntent(order, invoice);
        verifyPaymentOwner(order, invoice);
    }

    // Never appropriate a different order's PaymentIntent, including a failed legacy recharge.
    // The manual-upgrade exception in resolveRefundOrder is only for existing reversals.
    private void verifyPaymentOwner(RechargeOrderEntity order, Invoice invoice) {
        String known = order == null ? null : order.getStripePaymentIntentId();
        String intent = firstNonBlank(invoice.getPaymentIntent(), known);
        if (!hasText(intent) || (order != null && "completed".equals(order.getStatus()) && hasText(known))) return;
        Long target = order == null ? null : order.getId();
        var conflicts = rechargeOrderMapper.selectObjs(new LambdaQueryWrapper<RechargeOrderEntity>()
                .select(RechargeOrderEntity::getId)
                .eq(RechargeOrderEntity::getStripePaymentIntentId, intent)
                .ne(target != null, RechargeOrderEntity::getId, target)
                .last("LIMIT 1"));
        if (!conflicts.isEmpty()) {
            throw new ReviewRequiredException("Payment already linked to another order for invoice: " + invoice.getId());
        }
    }

    // The session ID is known when we insert the order, even when the subscription ID
    // is not. Resolve the Checkout from the paid subscription, never by user/recency.
    Session initialSession(String subscriptionId) throws StripeException {
        var result = Session.list(Map.of("subscription", subscriptionId, "limit", 2L));
        if (result == null || result.getData() == null || result.getData().isEmpty()) {
            throw new IllegalStateException("Initial Checkout not visible yet: " + subscriptionId);
        }
        if (Boolean.TRUE.equals(result.getHasMore()) || result.getData().size() != 1) {
            throw new ReviewRequiredException("Ambiguous Checkout for subscription: " + subscriptionId);
        }
        return result.getData().get(0);
    }

    private RechargeOrderEntity initialCheckoutOrder(Invoice invoice, Subscription subscription,
            String user, String plan, RechargeOrderEntity bound, boolean repurchase) {
        String purchase = subscription.getMetadata() == null ? null : subscription.getMetadata().get("purchase_type");
        String type = IntroTrialPlans.isIntroTrialPlanCode(plan)
                ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL : "subscription_initial";
        boolean checkout = "subscription".equals(purchase) || IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL.equals(purchase);
        if (bound != null && (!type.equals(bound.getOrderType()) || !plan.equals(bound.getPlanCode()))) {
            throw new ReviewRequiredException("Initial invoice product mismatch: " + invoice.getId());
        }
        if (bound != null && "completed".equals(bound.getStatus())) return bound;
        if (!checkout && !repurchase && bound == null) {
            // Legacy subscriptions may have been created outside Checkout.
            Long pending = rechargeOrderMapper.selectCount(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getClerkUserId, user)
                    .in(RechargeOrderEntity::getOrderType, "subscription_initial", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)
                    .isNotNull(RechargeOrderEntity::getStripeSessionId)
                    .isNull(RechargeOrderEntity::getStripeInvoiceId)
                    .in(RechargeOrderEntity::getStatus, "pending", "pending_checkout", "checkout_created", "failed"));
            if (pending == null || pending == 0) return null;
        }
        if (hasText(subscription.getLatestInvoice()) && !invoice.getId().equals(subscription.getLatestInvoice())) {
            throw new ReviewRequiredException("Initial invoice is no longer current: " + invoice.getId());
        }
        Session session = verifiedInitialSession(invoice,subscription,user,plan,checkout ? purchase : null);
        var order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId()).last("FOR UPDATE"));
        if (order == null || !session.getId().equals(order.getStripeSessionId())
                || !user.equals(order.getClerkUserId()) || !type.equals(order.getOrderType())
                || !plan.equals(order.getPlanCode()) || !invoice.getCurrency().equalsIgnoreCase(order.getCurrency())
                || (hasText(session.getPaymentIntent()) && hasText(order.getStripePaymentIntentId())
                    && !session.getPaymentIntent().equals(order.getStripePaymentIntentId()))
                || (session.getAmountSubtotal() != null && (order.getPriceCents() == null
                    || session.getAmountSubtotal().longValue() != order.getPriceCents().longValue()))
                || (bound != null && !Objects.equals(bound.getId(), order.getId()))
                || (hasText(order.getStripeInvoiceId()) && !invoice.getId().equals(order.getStripeInvoiceId()))
                || (hasText(order.getStripeSubscriptionId()) && !subscription.getId().equals(order.getStripeSubscriptionId()))
                || !List.of("pending", "pending_checkout", "checkout_created", "failed", "payment_failed")
                        .contains(Objects.toString(order.getStatus(), ""))) {
            throw new ReviewRequiredException("Conflicting initial order for invoice: " + invoice.getId());
        }
        if (!hasText(invoice.getPaymentIntent()) && hasText(session.getPaymentIntent())
                && invoice.getAmountPaid() != null && invoice.getAmountPaid() > 0) {
            // The session can expose a conflicting receipt, but it cannot by itself
            // identify the payment that settled this invoice.
            throw new ReviewRequiredException("Missing invoice payment for Checkout: " + invoice.getId());
        }
        verifyInvoiceIntent(order, invoice);
        return order;
    }

    // A legacy completed row may still point at another Checkout for this user.
    // Validate against the original purchase, since the live plan can have changed.
    private void verifyInitialBackfill(RechargeOrderEntity order, Invoice invoice, Subscription subscription) {
        if (order == null || !"completed".equals(order.getStatus())
                || !"subscription_create".equals(invoice.getBillingReason())
                || hasText(order.getStripePaymentIntentId()) || !hasText(invoice.getPaymentIntent())
                || !hasText(order.getStripeSessionId())) return;
        String plan = order.getPlanCode();
        String type = IntroTrialPlans.isIntroTrialPlanCode(plan)
                ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL : "subscription_initial";
        if (!hasText(plan) || !type.equals(order.getOrderType())) {
            throw new ReviewRequiredException("Invalid initial receipt: " + invoice.getId());
        }
        Session page = verifiedInitialSession(invoice,subscription,order.getClerkUserId(),plan,null);
        if (!order.getStripeSessionId().equals(page.getId()) || !hasText(order.getCurrency())
                || !invoice.getCurrency().equalsIgnoreCase(order.getCurrency())
                || invoice.getAmountPaid() == null || order.getPriceCents() == null
                || invoice.getAmountPaid().longValue() != order.getPriceCents().longValue()) {
            throw new ReviewRequiredException("Conflicting original Checkout for invoice: " + invoice.getId());
        }
    }

    private Session verifiedInitialSession(Invoice invoice, Subscription subscription,
            String user, String plan, String purchase) {
        Session session;
        try {
            session = initialSession(subscription.getId());
        } catch (StripeException error) {
            throw new IllegalStateException("Cannot verify Checkout for invoice: " + invoice.getId(), error);
        }
        if (session == null || !hasText(session.getInvoice()) || !"complete".equals(session.getStatus())
                || !("paid".equals(session.getPaymentStatus()) || ("no_payment_required".equals(session.getPaymentStatus())
                    && Long.valueOf(0L).equals(invoice.getAmountPaid())))) {
            throw new IllegalStateException("Paid invoice awaiting Checkout confirmation: " + invoice.getId());
        }
        var meta = session.getMetadata();
        String expectedPurchase = IntroTrialPlans.isIntroTrialPlanCode(plan)
                ? IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL : "subscription";
        // Compare discounted totals, not the list price or a balance-adjusted cash payment.
        Long total = invoice.getTotal() != null ? invoice.getTotal() : invoice.getAmountPaid();
        if (!"subscription".equals(session.getMode()) || !hasText(session.getId())
                || (session.getAmountTotal() != null && total != null && !session.getAmountTotal().equals(total))
                || (hasText(session.getPaymentIntent()) && hasText(invoice.getPaymentIntent())
                    && !session.getPaymentIntent().equals(invoice.getPaymentIntent()))
                || !subscription.getId().equals(session.getSubscription())
                || !invoice.getId().equals(session.getInvoice())
                || !hasText(subscription.getCustomer()) || !subscription.getCustomer().equals(session.getCustomer())
                || meta == null || !user.equals(meta.get("clerk_user_id")) || !plan.equals(meta.get("plan_code"))
                || !expectedPurchase.equals(meta.get("purchase_type")) || (purchase != null && !expectedPurchase.equals(purchase))
                || !hasText(invoice.getCurrency()) || !invoice.getCurrency().equalsIgnoreCase(session.getCurrency())
                || (hasText(session.getClientReferenceId()) && !user.equals(session.getClientReferenceId()))) {
            throw new ReviewRequiredException("Conflicting Checkout for invoice: " + invoice.getId());
        }
        return session;
    }

    private void verifyInvoiceIntent(RechargeOrderEntity order, Invoice invoice) {
        if (order != null && hasText(order.getStripePaymentIntentId()) && hasText(invoice.getPaymentIntent())
                && !order.getStripePaymentIntentId().equals(invoice.getPaymentIntent())) {
            throw new ReviewRequiredException("Conflicting payment for invoice " + invoice.getId());
        }
    }

    private boolean wasBackfilled(RechargeOrderEntity order) {
        return order != null && "completed".equals(order.getStatus()) && hasText(order.getBizContext())
                && order.getBizContext().contains("invoice_pi_backfilled")
                && "1".equals(readString(com.google.gson.JsonParser.parseString(order.getBizContext())
                        .getAsJsonObject(), "invoice_pi_backfilled"));
    }

    private void backfillInvoiceIntent(RechargeOrderEntity order, Invoice invoice) {
        if (hasText(order.getStripePaymentIntentId()) || !hasText(invoice.getPaymentIntent())) return;
        int changed = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .eq(RechargeOrderEntity::getStatus, "completed")
                .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                .isNull(order.getStripePaymentIntentId() == null, RechargeOrderEntity::getStripePaymentIntentId)
                .eq(order.getStripePaymentIntentId() != null, RechargeOrderEntity::getStripePaymentIntentId,
                        order.getStripePaymentIntentId())
                .and(q -> q.isNull(RechargeOrderEntity::getBizContext).or().apply("JSON_TYPE(biz_context) = 'OBJECT'"))
                .setSql("biz_context = JSON_SET(COALESCE(biz_context, JSON_OBJECT()), '$.invoice_pi_backfilled', 1)")
                .set(RechargeOrderEntity::getStripePaymentIntentId, invoice.getPaymentIntent())
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        if (changed != 1)
            throw new ReviewRequiredException("Invoice changed during payment backfill: " + invoice.getId());
    }

    private void completeSubscriptionOrder(RechargeOrderEntity order, Invoice invoice, String subscriptionId) {
        if (protectedInvoiceOrder(order)) return;
        verifyInvoiceIntent(order, invoice);
        if (order.getCurrency() != null && invoice.getCurrency() != null
                && !order.getCurrency().equalsIgnoreCase(invoice.getCurrency()))
            throw new IllegalStateException("Invoice currency differs from the confirmed order: " + invoice.getId());
        RechargeOrderEntity existingInvoiceOrder = rechargeOrderMapper.selectOne(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                        .last("LIMIT 1"));
        if (existingInvoiceOrder != null
                && existingInvoiceOrder.getId() != null
                && !existingInvoiceOrder.getId().equals(order.getId())) {
            throw new ReviewRequiredException("Invoice already linked to a different order: " + invoice.getId());
        }
        if ("completed".equals(order.getStatus()) && invoice.getId().equals(order.getStripeInvoiceId())) {
            backfillInvoiceIntent(order, invoice);
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        int changed = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getId, order.getId())
                .eq(RechargeOrderEntity::getStatus, order.getStatus())
                .and(q -> q.isNull(RechargeOrderEntity::getStripeInvoiceId)
                        .or().eq(RechargeOrderEntity::getStripeInvoiceId, invoice.getId()))
                .set(RechargeOrderEntity::getStripeInvoiceId, invoice.getId())
                .set(RechargeOrderEntity::getStripeSubscriptionId, subscriptionId)
                .set(invoice.getCurrency() != null, RechargeOrderEntity::getCurrency, invoice.getCurrency())
                .set(invoice.getAmountPaid() != null, RechargeOrderEntity::getPriceCents,
                        invoice.getAmountPaid() == null ? null : Math.toIntExact(invoice.getAmountPaid()))
                .set(hasText(invoice.getPaymentIntent()), RechargeOrderEntity::getStripePaymentIntentId, invoice.getPaymentIntent())
                .set(RechargeOrderEntity::getStatus, "completed")
                .set(RechargeOrderEntity::getFailureReason, null)
                .set(RechargeOrderEntity::getPaidAt, now)
                .set(RechargeOrderEntity::getUpdatedAt, now));
        if (changed != 1) {
            throw new IllegalStateException("Invoice order changed before completion: " + invoice.getId());
        }
        if (invoice.getCurrency() != null) order.setCurrency(invoice.getCurrency());
        if (invoice.getAmountPaid() != null) order.setPriceCents(Math.toIntExact(invoice.getAmountPaid()));
    }

    String resolveInvoiceOrderType(Invoice invoice) {
        if (isSubscriptionUpdateBillingReason(invoice)) {
            return "subscription_upgrade";
        }
        return "subscription_create".equals(invoice.getBillingReason())
                ? "subscription_initial"
                : "subscription_renewal";
    }

    boolean isSubscriptionUpgradeInvoice(Invoice invoice, RechargeOrderEntity order) {
        return isSubscriptionUpdateBillingReason(invoice)
                || (order != null && "subscription_upgrade".equals(order.getOrderType()));
    }

    static boolean shouldApplyQuotaGrantForInvoice(boolean upgrade, RechargeOrderEntity matchingManualUpgradeOrder) {
        if (!upgrade || matchingManualUpgradeOrder == null) {
            return true;
        }
        if (!"subscription_upgrade_manual".equals(matchingManualUpgradeOrder.getOrderType())) {
            return true;
        }
        return !Set.of("paid", "switching", "switched", "completed", "review_required")
                .contains(matchingManualUpgradeOrder.getStatus());
    }

    static boolean shouldIgnorePaidInvoiceSync(
            UserSubscriptionEntity existing,
            String subscriptionId,
            Long eventCreatedEpoch) {
        if (existing == null) {
            return false;
        }
        if (existing.getStripeSubscriptionId() != null
                && !existing.getStripeSubscriptionId().isBlank()
                && subscriptionId != null
                && !subscriptionId.isBlank()
                && !subscriptionId.equals(existing.getStripeSubscriptionId())) {
            return true;
        }
        if (!"canceled".equalsIgnoreCase(existing.getStatus())
                || existing.getLastSyncedAt() == null
                || eventCreatedEpoch == null) {
            return false;
        }
        return eventCreatedEpoch < existing.getLastSyncedAt().toEpochSecond(ZoneOffset.UTC);
    }

    private static boolean isOrderType(RechargeOrderEntity order, String... expectedTypes) {
        if (order == null || order.getOrderType() == null || order.getOrderType().isBlank()) {
            return false;
        }
        for (String expectedType : expectedTypes) {
            if (expectedType.equals(order.getOrderType())) {
                return true;
            }
        }
        return false;
    }

    static String resolvePaidInvoiceGrantType(Invoice invoice, RechargeOrderEntity selectedOrder) {
        if ((invoice != null && "subscription_create".equals(invoice.getBillingReason()))
                || isOrderType(selectedOrder, "subscription_initial", IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)) {
            return isOrderType(selectedOrder, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL)
                    ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL
                    : "subscription_initial";
        }
        return "subscription_renewal";
    }

    static boolean isPendingPlanActivationUpgrade(
            UserSubscriptionEntity existing,
            String resolvedPlanCode,
            String resolvedPlanTier,
            Invoice invoice,
            RechargeOrderEntity pendingUpgrade) {
        if (existing == null
                || existing.getPlanCode() == null
                || existing.getTier() == null
                || existing.getPendingPlanCode() == null
                || resolvedPlanCode == null
                || resolvedPlanTier == null
                || resolvedPlanCode.equals(existing.getPlanCode())
                || !resolvedPlanCode.equals(existing.getPendingPlanCode())
                || tierRank(resolvedPlanTier) <= tierRank(existing.getTier())) {
            return false;
        }
        return invoice != null && "subscription_update".equals(invoice.getBillingReason())
                || (pendingUpgrade != null && "subscription_upgrade".equals(pendingUpgrade.getOrderType()));
    }

    Long resolveSubscriptionPeriodStart(Subscription subscription) {
        return resolveSubscriptionPeriod(subscription, true);
    }

    Long resolveSubscriptionPeriodEnd(Subscription subscription) {
        return resolveSubscriptionPeriod(subscription, false);
    }

    private Long resolveSubscriptionPeriod(Subscription subscription, boolean start) {
        if (subscription == null) {
            return null;
        }
        Long fromRoot = start ? subscription.getCurrentPeriodStart() : subscription.getCurrentPeriodEnd();
        if (fromRoot != null) {
            return fromRoot;
        }
        JsonObject raw = subscription.getRawJsonObject();
        if (raw == null || !raw.has("items") || !raw.get("items").isJsonObject()) {
            return null;
        }
        JsonObject items = raw.getAsJsonObject("items");
        if (!items.has("data") || !items.get("data").isJsonArray() || items.getAsJsonArray("data").isEmpty()) {
            return null;
        }
        JsonElement first = items.getAsJsonArray("data").get(0);
        return first.isJsonObject()
                ? readLong(first.getAsJsonObject(), start ? "current_period_start" : "current_period_end")
                : null;
    }

    void clearPendingUpgradeState(UserSubscriptionEntity entity, RechargeOrderEntity order, String reason) {
        if (entity == null) {
            return;
        }
        if (!isSubscriptionUpgradeOrder(order)
                && !hasText(entity.getPendingPlanCode())
                && !hasText(entity.getPendingUpgradeOrderNo())) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, entity.getId())
                .set(UserSubscriptionEntity::getPendingPlanCode, null)
                .set(UserSubscriptionEntity::getPendingEffectiveAt, null)
                .set(UserSubscriptionEntity::getPendingUpgradeOrderNo, null)
                .set(UserSubscriptionEntity::getPendingUpgradeExpiresAt, null)
                .set(UserSubscriptionEntity::getUpdatedAt, now));
        entity.setPendingPlanCode(null);
        entity.setPendingEffectiveAt(null);
        entity.setPendingUpgradeOrderNo(null);
        entity.setPendingUpgradeExpiresAt(null);
    }

    private boolean isSubscriptionUpdateBillingReason(Invoice invoice) {
        return invoice != null && "subscription_update".equals(invoice.getBillingReason());
    }

    private boolean isSubscriptionUpgradeOrder(RechargeOrderEntity order) {
        return order != null
                && ("subscription_upgrade".equals(order.getOrderType())
                || "subscription_upgrade_manual".equals(order.getOrderType()));
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private RechargeOrderEntity findMatchingManualUpgradeOrder(
            String clerkUserId,
            String subscriptionId,
            String paymentIntentId,
            String targetPlanCode,
            String appliedOrder) {
        if (!hasText(clerkUserId) || !hasText(targetPlanCode)) {
            return null;
        }
        LambdaQueryWrapper<RechargeOrderEntity> query = new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getClerkUserId, clerkUserId)
                .eq(RechargeOrderEntity::getOrderType, "subscription_upgrade_manual")
                .eq(RechargeOrderEntity::getTargetPlanCode, targetPlanCode);
        if (hasText(appliedOrder)) {
            query.eq(RechargeOrderEntity::getStripeSubscriptionId, subscriptionId)
                    .eq(RechargeOrderEntity::getOrderNo, appliedOrder);
        } else if (hasText(paymentIntentId)) {
            query.eq(RechargeOrderEntity::getStripePaymentIntentId, paymentIntentId);
        } else if (hasText(subscriptionId)) {
            query.eq(RechargeOrderEntity::getStripeSubscriptionId, subscriptionId);
        } else {
            return null;
        }
        return rechargeOrderMapper.selectOne(query
                .orderByDesc(RechargeOrderEntity::getUpdatedAt)
                .last("LIMIT 1"));
    }

    private SubscriptionPlanEntity pricedWebhookPlan(SubscriptionPlanEntity source, String currency) {
        SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setPriceCents(pricingService.amount(source.getStripePriceId(), currency, source.getPriceCents(), source.getCurrency(),
                IntroTrialPlans.isIntroTrialPlanCode(source.getPlanCode()) ? "week" : source.getBillingInterval(), false, source.getStripeProductId()));
        copy.setCurrency(currency);
        return copy;
    }

    /** 区会员合同动作的 plan 副本：Price/金额/币种覆写为合同版本区价（与路径②同源）。 */
    private SubscriptionPlanEntity applyZoneMemberPlan(
            SubscriptionPlanEntity source,
            java.util.Optional<ZonePricingSelectionService.PricingSelection> selection) {
        ZonePricingSelectionService.PricingSelection zone = selection
                .orElseThrow(() -> new IllegalStateException(
                        "Zone member selection missing for " + source.getPlanCode()));
        SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
        org.springframework.beans.BeanUtils.copyProperties(source, copy);
        copy.setStripePriceId(zone.stripePriceId());
        copy.setStripeProductId(zone.stripeProductId());
        copy.setPriceCents(zone.amountMinor());
        copy.setCurrency(zone.currency());
        if (hasText(zone.billingInterval())) {
            copy.setBillingInterval(zone.billingInterval());
        }
        return copy;
    }

    private SubscriptionPlanEntity requirePlan(String planCode) {
        // Webhooks reconcile subscriptions/orders created while a plan was sellable.
        // Retiring a plan must not make those historical Stripe events unresolvable.
        SubscriptionPlanEntity plan = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getPlanCode, planCode)
                        .last("LIMIT 1"));
        if (plan == null) {
            throw new IllegalStateException("Unknown plan code: " + planCode);
        }
        return plan;
    }

    /**
     * A subscription-style paid trial carries {@code pending_plan_code} as its Schedule
     * conversion target, which is the same plan the upgrade checkout just sold. Clearing it
     * keeps {@link #applySubscription} from classifying the resolved plan as a pending
     * activation that was never paid for.
     */
    private void clearPaidTrialPendingConversionTarget(UserSubscriptionEntity current) {
        if (current == null
                || !IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())
                || IntroTrialPlans.isOneTimeProTrialPlanCode(current.getPlanCode())
                || !hasText(current.getPendingPlanCode())) {
            return;
        }
        userSubscriptionMapper.update(null, new LambdaUpdateWrapper<UserSubscriptionEntity>()
                .eq(UserSubscriptionEntity::getId, current.getId())
                .set(UserSubscriptionEntity::getPendingPlanCode, null)
                .set(UserSubscriptionEntity::getPendingEffectiveAt, null)
                .set(UserSubscriptionEntity::getUpdatedAt, LocalDateTime.now()));
        current.setPendingPlanCode(null);
        current.setPendingEffectiveAt(null);
    }

    private static final class TrialSwitchConflict extends RuntimeException {}

    private boolean protectPaidTrialSwitch(RechargeOrderEntity order, UserSubscriptionEntity current,
                                           Subscription sub, SubscriptionPlanEntity target) throws StripeException {
        String scheduleId = sub.getSchedule();
        boolean weekly = BillingDomainServiceImpl.isWeeklyPrice(sub);
        if (!weekly && !hasText(scheduleId) && !hasText(current.getStripeScheduleId())) return false;
        Long end = sub.getCurrentPeriodEnd();
        String key = BillingDomainServiceImpl.UPGRADE_TRIAL_STOP;
        if (!weekly || !hasText(order.getOrderNo()) || end == null
                || sub.getCurrentPeriodStart() == null || sub.getCurrentPeriodStart() >= end
                || !hasText(target.getStripePriceId()) || IntroTrialPlans.isIntroTrialPlanCode(target.getPlanCode())
                || !("month".equals(target.getBillingInterval()) || "year".equals(target.getBillingInterval()))
                || target.getStripePriceId().equals(sub.getItems().getData().get(0).getPrice().getId()))
            throw new TrialSwitchConflict();
        String marker = order.getOrderNo() + ":" + end;
        long now = resolveStripeSubscriptionNow(sub, LocalDateTime.now(ZoneOffset.UTC)).toEpochSecond(ZoneOffset.UTC);
        if (end <= now) throw new TrialSwitchConflict();
        // Passing no baseline forces verification of the actual recurring Price
        // even for legacy contracts in the default currency.
        pricingService.amount(target.getStripePriceId(), BillingPricingService.subscriptionCurrency(sub),
                null, target.getCurrency(), target.getBillingInterval(), true, target.getStripeProductId());
        if (!hasText(scheduleId)) {
            String previous = sub.getMetadata() == null ? null : sub.getMetadata().get(key);
            if (hasText(previous)) {
                // A retry after release requires the same order and no later user stop.
                requireProtectedTrial(sub, sub, end, marker);
                return true;
            }
            if (Boolean.TRUE.equals(sub.getCancelAtPeriodEnd())) return false;
            if (sub.getCancelAt() != null || !Boolean.FALSE.equals(sub.getCancelAtPeriodEnd())
                    || !hasText(sub.getItems().getData().get(0).getId())
                    || sub.getMetadata() == null || !current.getClerkUserId().equals(sub.getMetadata().get("clerk_user_id")))
                throw new TrialSwitchConflict();
            // Legacy or interrupted release with no conversion left: arm a stop first.
            updateStripeSubscription(sub, SubscriptionUpdateParams.builder()
                    .setCancelAt(end).putMetadata(key, marker)
                    .setProrationBehavior(SubscriptionUpdateParams.ProrationBehavior.NONE).build(),
                    RequestOptions.builder().setIdempotencyKey("trial-upgrade-detached:" + marker).build());
            requireProtectedTrial(sub, retrieveStripeSubscription(sub.getId()), end, marker);
            return true;
        }
        if (hasText(current.getStripeScheduleId()) && !scheduleId.equals(current.getStripeScheduleId()))
            throw new TrialSwitchConflict();
        var schedule = SubscriptionSchedule.retrieve(scheduleId);
        var params = BillingDomainServiceImpl.trialStopParams(current, sub, schedule, now, marker);
        if (params != null) {
            if (sub.getCancelAt() != null || !Boolean.FALSE.equals(sub.getCancelAtPeriodEnd()))
                throw new TrialSwitchConflict();
            schedule = schedule.update(params, RequestOptions.builder()
                    .setIdempotencyKey("trial-upgrade-stop:" + scheduleId + ":" + marker).build());
        }
        Subscription confirmed = retrieveStripeSubscription(sub.getId());
        BillingDomainServiceImpl.verifyTrialStop(sub, schedule, confirmed);
        if (schedule.getMetadata() == null || !marker.equals(schedule.getMetadata().get(key))
                || confirmed.getMetadata() == null || !marker.equals(confirmed.getMetadata().get(key))
                || !Boolean.FALSE.equals(confirmed.getCancelAtPeriodEnd()))
            throw new TrialSwitchConflict();
        schedule.release(SubscriptionScheduleReleaseParams.builder().setPreserveCancelDate(true).build());
        requireProtectedTrial(sub, retrieveStripeSubscription(sub.getId()), end, marker);
        return true;
    }

    private void requireProtectedTrial(Subscription source, Subscription live, Long end, String marker) {
        if (live == null || !source.getId().equals(live.getId()) || live.getSchedule() != null
                || live.getMetadata() == null || !marker.equals(live.getMetadata().get(BillingDomainServiceImpl.UPGRADE_TRIAL_STOP))
                || !Objects.equals(source.getCustomer(), live.getCustomer()) || !"active".equals(live.getStatus())
                || !end.equals(live.getCurrentPeriodEnd()) || !end.equals(live.getCancelAt())
                || !Boolean.FALSE.equals(live.getCancelAtPeriodEnd()) || !BillingDomainServiceImpl.isWeeklyPrice(live)
                || live.getItems().getData().size() != 1
                || !Objects.equals(source.getItems().getData().get(0).getId(), live.getItems().getData().get(0).getId())
                || !Objects.equals(source.getItems().getData().get(0).getPrice().getId(), live.getItems().getData().get(0).getPrice().getId())
                || end <= resolveStripeSubscriptionNow(live, LocalDateTime.now(ZoneOffset.UTC)).toEpochSecond(ZoneOffset.UTC))
            throw new TrialSwitchConflict();
    }

    private void releasePendingScheduleIfPresent(
            UserSubscriptionEntity current,
            Subscription stripeSubscription) throws StripeException {
        String scheduleId = firstNonBlank(current.getStripeScheduleId(), stripeSubscription.getSchedule());
        if (scheduleId == null) {
            return;
        }
        SubscriptionSchedule schedule = SubscriptionSchedule.retrieve(scheduleId);
        if ("active".equals(schedule.getStatus()) || "not_started".equals(schedule.getStatus())) {
            schedule.release(SubscriptionScheduleReleaseParams.builder()
                    .setPreserveCancelDate(false)
                    .build());
        }
    }

    private SubscriptionPlanEntity requirePlanBySubscription(Subscription subscription) {
        return resolveSubscriptionPlan(subscription).plan();
    }

    /** 三段反查结果：区命中时 plan 为区价副本（priceId/金额/币种已覆写），并携带合同三列。 */
    record ResolvedSubscriptionPlan(
            SubscriptionPlanEntity plan,
            String pricingZone,
            String priceVersion,
            String currency) {
        static ResolvedSubscriptionPlan legacy(SubscriptionPlanEntity plan) {
            return new ResolvedSubscriptionPlan(plan, null, null, null);
        }
    }

    /**
     * webhook 解析订阅当前 Price：区注册表（不看任何开关与 is_active，已售合同
     * 必须永远可解析）→ subscription_plans → stripe_price_aliases。三段全 miss
     * 即拒绝，绝不猜测。
     */
    ResolvedSubscriptionPlan resolveSubscriptionPlan(Subscription subscription) {
        if (subscription.getItems() == null
                || subscription.getItems().getData() == null
                || subscription.getItems().getData().isEmpty()) {
            throw new IllegalStateException("Subscription has no items: " + subscription.getId());
        }
        SubscriptionItem item = subscription.getItems().getData().get(0);
        if (item.getPrice() == null) {
            throw new IllegalStateException("Subscription item has no Price: " + subscription.getId());
        }
        String priceId = item.getPrice().getId();
        // 段一：区注册表反查。币种以订阅计费币种为准（Price 默认币种可能是 USD 基准）。
        java.util.Optional<ZonePricingSelectionService.PricingSelection> zone =
                zonePricing.contractSelectionByPriceId(priceId, subscription.getCurrency());
        if (zone.isPresent() && ZonePricingSelectionService.KIND_SUBSCRIPTION_PLAN.equals(zone.get().skuKind())) {
            ZonePricingSelectionService.PricingSelection selection = zone.get();
            SubscriptionPlanEntity base = requirePlan(selection.skuCode());
            SubscriptionPlanEntity copy = new SubscriptionPlanEntity();
            org.springframework.beans.BeanUtils.copyProperties(base, copy);
            copy.setStripePriceId(selection.stripePriceId());
            copy.setStripeProductId(selection.stripeProductId());
            copy.setPriceCents(selection.amountMinor());
            copy.setCurrency(selection.currency());
            if (hasText(selection.billingInterval())) {
                copy.setBillingInterval(selection.billingInterval());
            }
            return new ResolvedSubscriptionPlan(
                    copy, selection.zoneCode(), selection.priceVersion(), selection.currency());
        }
        // 段二：目录 Price。A Stripe subscription can outlive the catalog sale window for its Price.
        SubscriptionPlanEntity plan = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getStripePriceId, priceId)
                        .last("LIMIT 1"));
        if (plan != null) {
            return ResolvedSubscriptionPlan.legacy(plan);
        }
        // 段三：legacy 别名（退役 Price → SKU）。
        var alias = zonePricing.skuCodeForPriceId(priceId)
                .filter(sku -> subscriptionPlanMapper.selectOne(
                        new LambdaQueryWrapper<SubscriptionPlanEntity>()
                                .eq(SubscriptionPlanEntity::getPlanCode, sku)
                                .last("LIMIT 1")) != null)
                .orElse(null);
        if (alias != null) {
            return ResolvedSubscriptionPlan.legacy(requirePlan(alias));
        }
        log.error("Unresolvable Stripe subscription Price: price={}, subscription={}",
                priceId, subscription.getId());
        throw new IllegalStateException("Unknown Stripe subscription Price: " + priceId);
    }

    /** 漂移检测：live Price 仍指向同一 plan（目录等值，或区绑定/legacy 别名反查命中同 SKU）。 */
    private boolean subscriptionPriceStillMatchesPlan(String livePriceId, String planCode) {
        if (!hasText(livePriceId) || !hasText(planCode)) {
            return false;
        }
        SubscriptionPlanEntity catalog = subscriptionPlanMapper.selectOne(
                new LambdaQueryWrapper<SubscriptionPlanEntity>()
                        .eq(SubscriptionPlanEntity::getPlanCode, planCode)
                        .last("LIMIT 1"));
        if (catalog != null && livePriceId.equals(catalog.getStripePriceId())) {
            return true;
        }
        return zonePricing.skuCodeForPriceId(livePriceId)
                .map(planCode::equals)
                .orElse(false);
    }

    /**
     * 订阅支付成功后核销通行证抵扣。核销失败不阻断订阅落库——抵扣是让利，
     * 最坏结果是用户保留了抵扣资格，而不是订阅状态不一致。
     */
    private void consumeStudyPassUpgradeCredit(Map<String, String> metadata) {
        String rawPassId = metadata.get("study_pass_credit_id");
        if (rawPassId == null || rawPassId.isBlank()) {
            return;
        }
        BillingDomainService billingDomainService = billingDomainServiceProvider.getIfAvailable();
        if (billingDomainService == null) {
            log.warn("BillingDomainService unavailable to consume Study Pass credit: {}", rawPassId);
            return;
        }
        try {
            billingDomainService.consumeStudyPassUpgradeCredit(Long.valueOf(rawPassId.trim()));
        } catch (NumberFormatException e) {
            log.warn("Study Pass credit metadata is not a pass id: {}", rawPassId);
        } catch (RuntimeException e) {
            log.warn("Consume Study Pass credit failed for pass {}: {}", rawPassId, e.getMessage());
        }
    }

    private AddonPackageDefEntity requireAddon(String addonCode) {
        AddonPackageDefEntity addon = addonPackageDefMapper.selectOne(
                new LambdaQueryWrapper<AddonPackageDefEntity>()
                        .eq(AddonPackageDefEntity::getAddonCode, addonCode)
                        .eq(AddonPackageDefEntity::getIsActive, true)
                        .last("LIMIT 1"));
        if (addon == null) {
            throw new IllegalStateException("Unknown add-on code: " + addonCode);
        }
        return addon;
    }

    private static boolean closedCheckout(RechargeOrderEntity order) {
        return order != null && Set.of("completed", "refunded", "partially_refunded", "review_required",
                "refund_pending", "disputed").contains(Objects.toString(order.getStatus(), ""));
    }

    private RechargeOrderEntity lockCheckoutReceipt(Session session, String userId, String type) {
        if (!hasText(userId) || !hasText(session.getId())
                || (hasText(session.getClientReferenceId()) && !userId.equals(session.getClientReferenceId())))
            throw new ReviewRequiredException("Unverified Checkout owner: " + session.getId());
        var order = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .eq(RechargeOrderEntity::getOrderType, type)
                .last("LIMIT 1 FOR UPDATE"));
        if (order != null && (!userId.equals(order.getClerkUserId())
                || (hasText(order.getStripePaymentIntentId()) && !order.getStripePaymentIntentId().equals(session.getPaymentIntent()))))
            throw new ReviewRequiredException("Checkout receipt conflict: " + session.getId());
        return order;
    }

    private void resolveCheckoutRefund(Session session, String type, String reason, boolean orderExists) {
        String payment = session.getPaymentIntent();
        String review = "checkout_refund_unverified";
        if (hasText(payment) && session.getAmountTotal() != null && session.getAmountTotal() > 0 && hasText(session.getCurrency())) {
            try {
                var receipt = createCheckoutRefund(payment, session.getId(),
                        "addon".equals(type) ? "addon-refund" : "study-pass-refund");
                review = CheckoutRefundEvidence.reviewReason(receipt, payment, session.getAmountTotal(), session.getCurrency());
            } catch (StripeException unknown) {
                // An unanswered refund must not be followed by a grant on another delivery.
                review = "checkout_refund_unconfirmed:" + unknown.getClass().getSimpleName();
            }
        }
        if (!orderExists) {
            if (review != null) throw new ReviewRequiredException(review + ":" + session.getId());
            return;
        }
        int changed = rechargeOrderMapper.update(null, new LambdaUpdateWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripeSessionId, session.getId())
                .eq(RechargeOrderEntity::getOrderType, type)
                .eq(RechargeOrderEntity::getClerkUserId, firstNonBlank(session.getMetadata().get("clerk_user_id"),session.getClientReferenceId()))
                .set(hasText(payment), RechargeOrderEntity::getStripePaymentIntentId, payment)
                .set(RechargeOrderEntity::getStatus, review == null ? "refunded" : "review_required")
                .set(RechargeOrderEntity::getFailureReason, review == null ? reason : review + ":" + reason)
                .set(RechargeOrderEntity::getUpdatedAt, LocalDateTime.now()));
        if (changed != 1) throw new IllegalStateException("Checkout refund receipt not persisted");
    }

    private RechargeOrderEntity requireAddonOrderSnapshot(Session session, String clerkUserId, String addonCode) {
        var order = lockCheckoutReceipt(session, clerkUserId, "addon");
        if (closedCheckout(order)) return null;
        if (order == null) {
            resolveCheckoutRefund(session, "addon", "invalid_or_missing_addon_order", false);
            return null;
        }
        if (!Objects.equals(addonCode,order.getAddonCode()))
            throw new ReviewRequiredException("Add-on SKU mismatch: " + session.getId());
        if (order.getFeatureCode() == null || order.getQuotaAmount() == null || order.getQuotaAmount() <= 0
                || order.getValidityMonthsSnapshot() == null || order.getValidityMonthsSnapshot() <= 0) {
            resolveCheckoutRefund(session, "addon", "missing_addon_order_snapshot", true);
            return null;
        }
        Long expectedAmount = session.getAmountSubtotal() != null ? session.getAmountSubtotal() : session.getAmountTotal();
        if (expectedAmount != null
                && order.getPriceCents() != null
                && expectedAmount.longValue() != order.getPriceCents().longValue()) {
            throw new IllegalStateException("Add-on Checkout amount does not match order: " + session.getId());
        }
        if (session.getCurrency() != null
                && order.getCurrency() != null
                && !session.getCurrency().equalsIgnoreCase(order.getCurrency())) {
            throw new IllegalStateException("Add-on Checkout currency does not match order: " + session.getId());
        }
        return order;
    }

    Refund createCheckoutRefund(String paymentIntentId, String stripeReferenceId, String idempotencyPrefix)
            throws StripeException {
        if (!hasText(paymentIntentId)) {
            throw new IllegalStateException(
                    "Cannot refund Checkout without PaymentIntent: " + stripeReferenceId);
        }
        RefundCreateParams params = RefundCreateParams.builder()
                .setPaymentIntent(paymentIntentId)
                // Keep Stripe parameters stable across retries. The detailed,
                // mutable reason remains on the local order.
                .putMetadata("reason", idempotencyPrefix)
                .putMetadata("checkout_reference_id", stripeReferenceId)
                .build();
        RequestOptions options = RequestOptions.builder()
                .setIdempotencyKey(idempotencyPrefix + ":" + stripeReferenceId)
                .build();
        return Refund.create(params, options);
    }

    Invoice retrieveStripeInvoice(String invoiceId) throws StripeException {
        return Invoice.retrieve(invoiceId);
    }

    Charge retrieveStripeCharge(String chargeId) throws StripeException {
        return Charge.retrieve(chargeId);
    }

    Session retrieveStripeCheckoutSession(String sessionId) throws StripeException {
        return Session.retrieve(sessionId);
    }

    PaymentIntent retrieveStripePaymentIntent(String paymentIntentId) throws StripeException {
        return PaymentIntent.retrieve(paymentIntentId);
    }

    List<Invoice> listStripeCustomerInvoices(String customerId) throws StripeException {
        var invoices = Invoice.list(com.stripe.param.InvoiceListParams.builder()
                .setCustomer(customerId)
                .setLimit(100L)
                .build());
        return invoices == null || invoices.getData() == null ? List.of() : invoices.getData();
    }

    private static String subscriptionUserMetadata(Subscription subscription) {
        return subscription.getMetadata() == null
                ? null
                : subscription.getMetadata().get("clerk_user_id");
    }

    private String resolveUserId(Subscription subscription) {
        String fromMetadata = subscriptionUserMetadata(subscription);
        if (fromMetadata != null && !fromMetadata.isBlank()) {
            return fromMetadata;
        }
        UserSubscriptionEntity bySubscription = userSubscriptionMapper.selectOne(
                new LambdaQueryWrapper<UserSubscriptionEntity>()
                        .eq(UserSubscriptionEntity::getStripeSubscriptionId, subscription.getId())
                        .last("LIMIT 1"));
        if (bySubscription != null) {
            return bySubscription.getClerkUserId();
        }
        UserSubscriptionEntity byCustomer = userSubscriptionMapper.selectOne(
                new LambdaQueryWrapper<UserSubscriptionEntity>()
                        .eq(UserSubscriptionEntity::getStripeCustomerId, subscription.getCustomer())
                        .last("LIMIT 1"));
        if (byCustomer != null) {
            return byCustomer.getClerkUserId();
        }
        throw new IllegalStateException("Cannot resolve user for subscription: " + subscription.getId());
    }

    private BillingRobotNotifyGateway billingRobotNotifyGateway() {
        return billingRobotNotifyGatewayProvider.getIfAvailable();
    }

    private void notifyCheckoutSucceeded(
            String stripeEventId,
            String stripeEventType,
            Session session,
            Map<String, String> metadata,
            String purchaseType,
            String featureCode,
            long quotaAmount
    ) {
        BillingRobotNotifyGateway gateway = billingRobotNotifyGateway();
        if (gateway == null) {
            return;
        }
        gateway.notifyCheckoutSucceeded(BillingCheckoutNotifyRequest.builder()
                .stripeEventId(stripeEventId)
                .stripeEventType(stripeEventType)
                .sessionId(session.getId())
                .clerkUserId(firstNonBlank(metadata.get("clerk_user_id"), session.getClientReferenceId()))
                .purchaseType(purchaseType)
                .planCode(metadata.get("plan_code"))
                .targetPlanCode(metadata.get("target_plan_code"))
                .addonCode(metadata.get("addon_code"))
                .featureCode(featureCode)
                .quotaAmount(quotaAmount)
                .priceCents(session.getAmountTotal() != null ? session.getAmountTotal().intValue() : 0)
                .currency(session.getCurrency() != null ? session.getCurrency() : "usd")
                .customerEmail(session.getCustomerDetails() != null ? session.getCustomerDetails().getEmail() : null)
                .paymentIntentId(session.getPaymentIntent())
                .pricingCountry(firstNonBlank(
                        metadata != null ? metadata.get("pricing_country") : null,
                        session.getMetadata() != null ? session.getMetadata().get("pricing_country") : null))
                .build());
    }

    private void notifyCheckoutExpired(
            String stripeEventId,
            String stripeEventType,
            Session session,
            Map<String, String> metadata
    ) {
        BillingRobotNotifyGateway gateway = billingRobotNotifyGateway();
        if (gateway == null) {
            return;
        }
        String purchaseType = metadata != null ? metadata.get("purchase_type") : null;
        gateway.notifyCheckoutExpired(BillingCheckoutNotifyRequest.builder()
                .stripeEventId(stripeEventId)
                .stripeEventType(stripeEventType)
                .sessionId(session.getId())
                .clerkUserId(firstNonBlank(
                        metadata != null ? metadata.get("clerk_user_id") : null,
                        session.getClientReferenceId()))
                .purchaseType(purchaseType != null ? purchaseType : "subscription")
                .planCode(metadata != null ? metadata.get("plan_code") : null)
                .targetPlanCode(metadata != null ? metadata.get("target_plan_code") : null)
                .addonCode(metadata != null ? metadata.get("addon_code") : null)
                .featureCode(resolveAnalyticsFeatureCode(metadata))
                .priceCents(session.getAmountTotal() != null ? session.getAmountTotal().intValue() : 0)
                .currency(session.getCurrency() != null ? session.getCurrency() : "usd")
                .pricingCountry(firstNonBlank(
                        metadata != null ? metadata.get("pricing_country") : null,
                        session.getMetadata() != null ? session.getMetadata().get("pricing_country") : null))
                .build());
    }

    private void notifyInvoicePaymentFailed(
            String stripeEventId,
            String eventType,
            UserSubscriptionEntity entity,
            RechargeOrderEntity order,
            Invoice invoice
    ) {
        BillingRobotNotifyGateway gateway = billingRobotNotifyGateway();
        if (gateway == null) {
            return;
        }
        String clerkUserId = entity != null ? entity.getClerkUserId() : order != null ? order.getClerkUserId() : null;
        String notifyEventId = "payment_failed_" + firstNonBlank(invoice.getPaymentIntent(), invoice.getId());
        gateway.notifyPaymentFailed(BillingPaymentFailedNotifyRequest.builder()
                .notifyEventId(notifyEventId)
                .clerkUserId(clerkUserId)
                .purchaseType("subscription")
                .planCode(resolveInvoiceFailedPlanId(entity, order))
                .addonCode(order != null ? order.getAddonCode() : null)
                .priceCents(order != null && order.getPriceCents() != null
                        ? order.getPriceCents()
                        : (invoice.getAmountDue() != null ? invoice.getAmountDue().intValue() : 0))
                .currency(order != null && hasText(order.getCurrency())
                        ? order.getCurrency()
                        : (invoice.getCurrency() != null ? invoice.getCurrency() : "usd"))
                .paymentIntentId(invoice.getPaymentIntent())
                .invoiceId(invoice.getId())
                .failureReason(eventType)
                .stripeEventType(eventType)
                .pricingCountry(entity != null && hasText(entity.getPricingCountry())
                        ? entity.getPricingCountry()
                        : orderPricingCountry(order))
                .build());
    }

    private static String orderPricingCountry(RechargeOrderEntity order) {
        if (order == null || order.getBizContext() == null || order.getBizContext().isBlank()) {
            return null;
        }
        try {
            JsonObject json = com.stripe.net.ApiResource.GSON.fromJson(order.getBizContext(), JsonObject.class);
            return json != null && json.has("pricing_country") && !json.get("pricing_country").isJsonNull()
                    ? json.get("pricing_country").getAsString()
                    : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private BillingQuotaGateway quotaGateway() {
        BillingQuotaGateway gateway = quotaGatewayProvider.getIfAvailable();
        if (gateway == null) {
            throw new IllegalStateException("BillingQuotaGateway is not available; retry after quota service deployment");
        }
        return gateway;
    }

    private void receive(Event event) {
        StripeWebhookEventEntity existing = webhookEventMapper.selectById(event.getId());
        if (existing != null) {
            return;
        }
        StripeWebhookEventEntity entity = new StripeWebhookEventEntity();
        entity.setEventId(event.getId());
        entity.setEventType(event.getType());
        entity.setObjectId(resolveObjectId(event));
        entity.setStatus("received");
        entity.setAttemptCount(0);
        entity.setPayloadJson(com.stripe.net.ApiResource.GSON.toJson(event));
        entity.setReceivedAt(LocalDateTime.now());
        try {
            webhookEventMapper.insert(entity);
        } catch (DuplicateKeyException ignored) {
            log.debug("Stripe event already received: {}", event.getId());
        }
    }

    private boolean claim(StripeWebhookEventEntity current) {
        if (!Set.of("received", "failed", "processing").contains(current.getStatus())) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime staleBefore = webhookRecoveryCutoff(now);
        if ("processing".equals(current.getStatus())
                && current.getProcessingStartedAt() != null
                && current.getProcessingStartedAt().isAfter(staleBefore)) {
            return false;
        }
        int updated = webhookEventMapper.update(null, new LambdaUpdateWrapper<StripeWebhookEventEntity>()
                .eq(StripeWebhookEventEntity::getEventId, current.getEventId())
                .eq(StripeWebhookEventEntity::getAttemptCount, current.getAttemptCount())
                .eq(StripeWebhookEventEntity::getStatus, current.getStatus())
                .eq("processing".equals(current.getStatus()),
                        StripeWebhookEventEntity::getProcessingStartedAt,
                        current.getProcessingStartedAt())
                .set(StripeWebhookEventEntity::getStatus, "processing")
                .set(StripeWebhookEventEntity::getProcessingStartedAt, now)
                .set(StripeWebhookEventEntity::getLastError, null)
                .setSql("attempt_count = attempt_count + 1"));
        return updated == 1;
    }

    // A timeout can transfer ownership while the previous worker is waiting on Stripe.
    private LambdaUpdateWrapper<StripeWebhookEventEntity> ownedAttempt(StripeWebhookEventEntity row, int attempt) {
        return new LambdaUpdateWrapper<StripeWebhookEventEntity>()
                .eq(StripeWebhookEventEntity::getEventId, row.getEventId())
                .eq(StripeWebhookEventEntity::getStatus, "processing")
                .eq(StripeWebhookEventEntity::getAttemptCount, attempt);
    }

    private boolean markSucceeded(StripeWebhookEventEntity row, int attempt) {
        return webhookEventMapper.update(null, ownedAttempt(row, attempt)
                .set(StripeWebhookEventEntity::getStatus, "succeeded")
                .set(StripeWebhookEventEntity::getProcessedAt, LocalDateTime.now())
                .set(StripeWebhookEventEntity::getNextRetryAt, null)
                .set(StripeWebhookEventEntity::getLastError, null)) == 1;
    }

    private void markFailed(StripeWebhookEventEntity current, int attemptCount, RuntimeException error) {
        String message = error.getMessage() == null ? error.getClass().getSimpleName() : error.getMessage();
        if (message.length() > 2000) {
            message = message.substring(0, 2000);
        }
        boolean deadLetter = attemptCount >= Math.max(1, webhookRetryMaxAttempts);
        LocalDateTime now = LocalDateTime.now();
        int updated = webhookEventMapper.update(null, ownedAttempt(current, attemptCount)
                .set(StripeWebhookEventEntity::getStatus, deadLetter ? "dead_letter" : "failed")
                .set(StripeWebhookEventEntity::getLastError, message)
                .set(StripeWebhookEventEntity::getNextRetryAt,
                        deadLetter ? null : calculateNextRetryAt(now, attemptCount))
                .set(StripeWebhookEventEntity::getDeadLetteredAt, deadLetter ? now : null)
                .set(StripeWebhookEventEntity::getProcessedAt, now));
        if (deadLetter && updated == 1) {
            notifyBillingReviewRequired(current, "dead_letter", message, attemptCount);
        }
    }

    private void markReviewRequired(StripeWebhookEventEntity current, int attemptCount, String reason) {
        String message = reason == null ? "Manual billing review required" : reason;
        if (message.length() > 2000) {
            message = message.substring(0, 2000);
        }
        int updated = webhookEventMapper.update(null, ownedAttempt(current, attemptCount)
                .set(StripeWebhookEventEntity::getStatus, "review_required")
                .set(StripeWebhookEventEntity::getLastError, message)
                .set(StripeWebhookEventEntity::getNextRetryAt, null)
                .set(StripeWebhookEventEntity::getDeadLetteredAt, null)
                .set(StripeWebhookEventEntity::getProcessedAt, LocalDateTime.now()));
        if (updated == 1) notifyBillingReviewRequired(current, "review_required", message, attemptCount);
    }

    private void notifyBillingReviewRequired(
            StripeWebhookEventEntity event,
            String status,
            String reason,
            int attemptCount) {
        notifyBillingReviewRequired(BillingReviewNotifyRequest.builder()
                .stripeEventId(event == null ? null : event.getEventId())
                .stripeEventType(event == null ? null : event.getEventType())
                .objectId(event == null ? null : event.getObjectId())
                .status(status)
                .reason(reason)
                .attemptCount(attemptCount)
                .build());
    }

    private void notifyBillingReviewRequired(BillingReviewNotifyRequest request) {
        BillingRobotNotifyGateway gateway = billingRobotNotifyGateway();
        if (gateway == null) {
            return;
        }
        try {
            gateway.notifyBillingReviewRequired(request);
        } catch (RuntimeException e) {
            log.warn(
                    "Billing review notification failed: event={}, status={}",
                    request.getStripeEventId(),
                    request.getStatus(),
                    e);
        }
    }

    public int retryDueEvents(int batchSize) {
        if (batchSize <= 0) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime staleBefore = webhookRecoveryCutoff(now);
        List<StripeWebhookEventEntity> dueEvents = webhookEventMapper.selectList(
                new LambdaQueryWrapper<StripeWebhookEventEntity>()
                        .isNotNull(StripeWebhookEventEntity::getPayloadJson)
                        .and(candidate -> candidate
                                .and(failed -> failed
                                        .eq(StripeWebhookEventEntity::getStatus, "failed")
                                        .isNotNull(StripeWebhookEventEntity::getNextRetryAt)
                                        .le(StripeWebhookEventEntity::getNextRetryAt, now))
                                .or(received -> received
                                        .eq(StripeWebhookEventEntity::getStatus, "received")
                                        .le(StripeWebhookEventEntity::getReceivedAt, staleBefore))
                                .or(processing -> processing
                                        .eq(StripeWebhookEventEntity::getStatus, "processing")
                                        .le(StripeWebhookEventEntity::getProcessingStartedAt, staleBefore)))
                        .orderByAsc(StripeWebhookEventEntity::getReceivedAt)
                        .last("LIMIT " + batchSize));
        int succeeded = 0;
        for (StripeWebhookEventEntity due : dueEvents) {
            try {
                if (processInbox(due, null)) {
                    succeeded++;
                }
            } catch (RuntimeException e) {
                log.warn("Stripe webhook internal retry failed: event={}", due.getEventId(), e);
            }
        }
        return succeeded;
    }

    private LocalDateTime webhookRecoveryCutoff(LocalDateTime now) {
        long timeoutMinutes = webhookProcessingTimeoutMinutes > 0
                ? webhookProcessingTimeoutMinutes
                : 5L;
        return now.minusMinutes(timeoutMinutes);
    }

    static LocalDateTime calculateNextRetryAt(LocalDateTime failedAt, int attemptCount) {
        int exponent = Math.max(0, Math.min(6, attemptCount - 1));
        long delayMinutes = Math.min(60L, 1L << exponent);
        return failedAt.plusMinutes(delayMinutes);
    }

    private static final class ReviewRequiredException extends RuntimeException {
        private ReviewRequiredException(String message) {
            super(message);
        }
    }

    private String expectedObjectType(String type) {
        if (type.startsWith("checkout.session.")) return "checkout.session";
        if (type.startsWith("customer.subscription.")) return "subscription";
        if (type.startsWith("charge.dispute.")) return "dispute";
        if (type.startsWith("refund.") || "charge.refund.updated".equals(type)) return "refund";
        // Other billing events use the top-level prefix, e.g. invoice_payment.paid.
        return type.substring(0, type.indexOf('.'));
    }

    private String resolveObjectId(Event event) {
        // The webhook API version can differ from the SDK's. Only index data.object.id,
        // never the event ID, a related payment, or an expanded nested object.
        try {
            JsonObject object = invoiceEventData(event);
            if (object == null || !object.has("id") || !object.get("id").isJsonPrimitive()
                    || !object.getAsJsonPrimitive("id").isString()) return null;
            JsonElement kind = object.get("object");
            if (kind == null || !kind.isJsonPrimitive() || !kind.getAsJsonPrimitive().isString()
                    || !expectedObjectType(event.getType()).equals(kind.getAsString())) return null;
            String id = object.get("id").getAsString();
            return hasText(id) && id.length() <= 255 && id.equals(id.strip()) ? id : null;
        } catch (RuntimeException malformed) {
            return null;
        }
    }

    private <T extends StripeObject> T resolveRequired(Event event, Class<T> type) {
        T object = resolve(event, type);
        if (object == null) {
            throw new IllegalStateException("Cannot deserialize Stripe event " + event.getId() + " as " + type.getSimpleName());
        }
        return object;
    }

    private <T extends StripeObject> T resolve(Event event, Class<T> type) {
        StripeObject object = event.getDataObjectDeserializer().getObject().orElse(null);
        if (type.isInstance(object)) {
            return type.cast(object);
        }
        try {
            object = event.getDataObjectDeserializer().deserializeUnsafe();
            if (type.isInstance(object)) {
                return type.cast(object);
            }
        } catch (Exception ignored) {
            // Fall through to raw JSON parsing for webhook API version mismatches.
        }
        String raw = event.getDataObjectDeserializer().getRawJson();
        return raw == null || raw.isBlank()
                ? null
                : StripeObject.deserializeStripeObject(raw, type, null);
    }

    String resolveInvoiceSubscriptionId(Invoice invoice) {
        if (invoice.getSubscription() != null && !invoice.getSubscription().isBlank()) {
            return invoice.getSubscription();
        }
        if (invoice.getLines() != null && invoice.getLines().getData() != null) {
            for (InvoiceLineItem line : invoice.getLines().getData()) {
                if (line.getSubscription() != null && !line.getSubscription().isBlank()) {
                    return line.getSubscription();
                }
            }
        }
        JsonObject raw = invoice.getRawJsonObject();
        String fromParent = referenceId(raw, "parent", "subscription_details", "subscription");
        if (fromParent != null) {
            return fromParent;
        }
        if (raw == null || !raw.has("lines") || !raw.get("lines").isJsonObject()) {
            return null;
        }
        JsonObject lines = raw.getAsJsonObject("lines");
        if (!lines.has("data") || !lines.get("data").isJsonArray()) {
            return null;
        }
        for (JsonElement item : lines.getAsJsonArray("data")) {
            if (!item.isJsonObject()) {
                continue;
            }
            String fromLineParent = referenceId(
                    item.getAsJsonObject(),
                    "parent",
                    "subscription_item_details",
                    "subscription");
            if (fromLineParent != null) {
                return fromLineParent;
            }
        }
        return null;
    }

    Long resolveInvoicePeriodStart(Invoice invoice) {
        return resolveInvoicePeriod(invoice, true);
    }

    Long resolveInvoicePeriodEnd(Invoice invoice) {
        return resolveInvoicePeriod(invoice, false);
    }

    private Long resolveInvoicePeriod(Invoice invoice, boolean start) {
        if (invoice.getLines() == null || invoice.getLines().getData() == null) {
            return null;
        }
        for (InvoiceLineItem line : invoice.getLines().getData()) {
            if (line.getPeriod() == null) {
                continue;
            }
            Long value = start ? line.getPeriod().getStart() : line.getPeriod().getEnd();
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    String resolveInvoiceSubscriptionId(Event event) {
        return resolveInvoiceSubscriptionId(invoiceEventData(event));
    }

    private JsonObject invoiceEventData(Event event) {
        String raw = event.getDataObjectDeserializer().getRawJson();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return com.stripe.net.ApiResource.GSON.fromJson(raw, JsonObject.class);
    }

    String resolveInvoiceIdFromInvoicePayment(Event event) {
        String raw = event.getDataObjectDeserializer().getRawJson();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonObject invoicePayment = com.stripe.net.ApiResource.GSON.fromJson(raw, JsonObject.class);
        return referenceId(invoicePayment, "invoice");
    }

    private String resolveInvoiceSubscriptionId(JsonObject invoice) {
        String subscription = referenceId(invoice, "subscription");
        if (subscription != null) {
            return subscription;
        }
        String fromParent = referenceId(invoice, "parent", "subscription_details", "subscription");
        if (fromParent != null) {
            return fromParent;
        }
        if (invoice == null || !invoice.has("lines") || !invoice.get("lines").isJsonObject()) {
            return null;
        }
        JsonObject lines = invoice.getAsJsonObject("lines");
        if (!lines.has("data") || !lines.get("data").isJsonArray()) {
            return null;
        }
        for (JsonElement item : lines.getAsJsonArray("data")) {
            if (!item.isJsonObject()) {
                continue;
            }
            JsonObject line = item.getAsJsonObject();
            String fromLine = referenceId(line, "subscription");
            if (fromLine != null) {
                return fromLine;
            }
            String fromLineParent = referenceId(line, "parent", "subscription_item_details", "subscription");
            if (fromLineParent != null) {
                return fromLineParent;
            }
        }
        return null;
    }

    SubscriptionSchedule retrieveStripeSubscriptionSchedule(String scheduleId) throws StripeException {
        return SubscriptionSchedule.retrieve(scheduleId);
    }

    private String resolveScheduleSubscriptionId(SubscriptionSchedule schedule) {
        if (schedule == null) return null;
        String binding = firstNonBlank(schedule.getSubscription(), schedule.getReleasedSubscription());
        if (hasText(binding)) return binding;
        JsonObject raw = schedule.getRawJsonObject();
        String subscriptionId = readString(raw, "subscription");
        if (subscriptionId != null) {
            return subscriptionId;
        }
        return readString(raw, "released_subscription");
    }

    private Long resolveScheduleCurrentPhaseEnd(SubscriptionSchedule schedule) {
        if (schedule == null) {
            return null;
        }
        if (schedule.getCurrentPhase() != null && schedule.getCurrentPhase().getEndDate() != null) {
            return schedule.getCurrentPhase().getEndDate();
        }
        return readLong(schedule.getRawJsonObject(), "current_phase", "end_date");
    }

    Long resolveSubscriptionPeriodStart(Event event) {
        return resolveSubscriptionPeriod(event, "current_period_start");
    }

    Long resolveSubscriptionPeriodEnd(Event event) {
        return resolveSubscriptionPeriod(event, "current_period_end");
    }

    private Long resolveSubscriptionPeriod(Event event, String fieldName) {
        String raw = event.getDataObjectDeserializer().getRawJson();
        if (raw == null || raw.isBlank()) {
            return null;
        }
        JsonObject subscription = com.stripe.net.ApiResource.GSON.fromJson(raw, JsonObject.class);
        Long fromRoot = readLong(subscription, fieldName);
        if (fromRoot != null) {
            return fromRoot;
        }
        if (subscription == null || !subscription.has("items") || !subscription.get("items").isJsonObject()) {
            return null;
        }
        JsonObject items = subscription.getAsJsonObject("items");
        if (!items.has("data") || !items.get("data").isJsonArray() || items.getAsJsonArray("data").isEmpty()) {
            return null;
        }
        JsonElement first = items.getAsJsonArray("data").get(0);
        return first.isJsonObject() ? readLong(first.getAsJsonObject(), fieldName) : null;
    }

    private Long readLong(JsonObject object, String... path) {
        JsonElement current = object;
        for (String key : path) {
            if (current == null || !current.isJsonObject()) {
                return null;
            }
            JsonObject currentObject = current.getAsJsonObject();
            if (!currentObject.has(key)) {
                return null;
            }
            current = currentObject.get(key);
        }
        if (current == null || current.isJsonNull()) {
            return null;
        }
        return current.getAsLong();
    }

    private String readString(JsonObject object, String... path) {
        JsonElement current = object;
        for (String key : path) {
            if (current == null || !current.isJsonObject()) {
                return null;
            }
            JsonObject currentObject = current.getAsJsonObject();
            if (!currentObject.has(key)) {
                return null;
            }
            current = currentObject.get(key);
        }
        if (current == null || current.isJsonNull()) {
            return null;
        }
        String value = current.getAsString();
        return value == null || value.isBlank() ? null : value;
    }

    private Long readLong(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        return object.get(key).getAsLong();
    }

    private String firstNonBlank(String first, String second) {
        return first != null && !first.isBlank() ? first : second;
    }

    private String resolveAnalyticsPackageType(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        String purchaseType = metadata.get("purchase_type");
        if (purchaseType == null || purchaseType.isBlank()) {
            return null;
        }
        return purchaseType.startsWith("subscription") ? "subscription" : purchaseType;
    }

    private String resolveAnalyticsPlanId(Map<String, String> metadata) {
        if (metadata == null || metadata.isEmpty()) {
            return null;
        }
        return firstNonBlank(
                metadata.get("target_plan_code"),
                firstNonBlank(
                        metadata.get("plan_code"),
                        firstNonBlank(
                                metadata.get("addon_code"),
                                firstNonBlank(metadata.get("pending_plan_code"), metadata.get("current_plan_code"))
                        )
                )
        );
    }

    private String resolveAnalyticsFeatureCode(Map<String, String> metadata) {
        String packageType = resolveAnalyticsPackageType(metadata);
        if ("addon".equals(packageType) && metadata != null) {
            return metadata.get("feature_code");
        }
        return "subscription";
    }

    private String resolveInvoiceFailedPlanId(
            UserSubscriptionEntity entity,
            RechargeOrderEntity order) {
        if (order != null) {
            String fromOrder = firstNonBlank(order.getTargetPlanCode(), order.getPlanCode());
            if (hasText(fromOrder)) {
                return fromOrder;
            }
        }
        if (entity == null) {
            return null;
        }
        return firstNonBlank(entity.getPendingPlanCode(), entity.getPlanCode());
    }

    private static int tierRank(String tier) {
        return switch (tier) {
            case "basic" -> 1;
            case "plus" -> 2;
            case "pro" -> 3;
            default -> 0;
        };
    }

    static Long resolvePeriodEpoch(Long override, Long fallback) {
        return override != null ? override : fallback;
    }

    private Instant instant(Long epochSecond) {
        if (epochSecond == null) {
            throw new IllegalStateException("Stripe subscription period is missing");
        }
        return Instant.ofEpochSecond(epochSecond);
    }

    private LocalDateTime fromEpoch(Long epochSecond) {
        return epochSecond == null
                ? null
                : LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
    }

    private String generateOrderNo() {
        return "RO" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"))
                + UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
    }
}
