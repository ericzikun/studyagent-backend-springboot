package com.studyagent.infra.service.billing;

import com.stripe.exception.StripeException;
import com.stripe.model.Invoice;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionSchedule;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.service.domain.billing.BillingDomainException;

import java.time.ZoneOffset;
import java.util.Objects;

/** A new renewal period may already be visible on Stripe before its first collection attempt. */
final class UnattemptedRenewal {
    static final String MARKER = "cancel_before_collection";

    private UnattemptedRenewal() {}

    static boolean cancelIfDue(BillingDomainServiceImpl stripe, UserSubscriptionEntity current,
            Subscription sub, boolean cancel) throws StripeException {
        return cancelIfDue(stripe, current, sub, cancel, null);
    }

    static boolean cancelIfDue(BillingDomainServiceImpl stripe, UserSubscriptionEntity current,
            Subscription sub, boolean cancel, RenewalCancellationTasks.Task task) throws StripeException {
        return inspect(stripe, current, sub, cancel, task).ended();
    }

    // Keep the invoice already read for the first-collection check. A later Stripe
    // update can move to another invoice; never use this evidence for that successor.
    record Inspection(boolean ended, Invoice invoice) {}

    static Inspection inspect(BillingDomainServiceImpl stripe, UserSubscriptionEntity current,
                              Subscription sub, boolean cancel, RenewalCancellationTasks.Task task) throws StripeException {
        if (task != null && (!task.subscription().equals(sub.getId())
                || !task.invoice().equals(sub.getLatestInvoice()))) throw unconfirmed();
        if (sub.getLatestInvoice() == null || !BillingPricingService.canResumeWithoutSchedule(sub)
                || !("active".equals(sub.getStatus()) || "canceled".equals(sub.getStatus()))) return new Inspection(false, null);
        Invoice bill = stripe.retrieveStripeInvoice(sub.getLatestInvoice());
        if (bill == null || !sub.getLatestInvoice().equals(bill.getId())) throw unconfirmed();
        return new Inspection(cancelBeforeCollection(stripe, current, sub, cancel, task, bill), bill);
    }

    private static boolean cancelBeforeCollection(BillingDomainServiceImpl stripe, UserSubscriptionEntity current,
            Subscription sub, boolean cancel, RenewalCancellationTasks.Task task, Invoice bill) throws StripeException {
        if (hasMoneyMovement(bill) || Boolean.TRUE.equals(bill.getAttempted())) return false;
        boolean marked = marked(bill, sub);
        if (task != null && (!marked || !Boolean.FALSE.equals(bill.getAutoAdvance()))) throw unconfirmed();
        if (!cancel) {
            if (marked) throw unconfirmed();
            return false;
        }
        if (!marked && (!pending(bill) || !"active".equals(sub.getStatus())
                || !renewal(bill) || bill.getAmountDue() == null || bill.getAmountDue() <= 0)) return false;
        verifyOwner(current, sub, bill);
        if ("canceled".equals(sub.getStatus())) {
            // The schedule callback may already have cleared the reservation. No Stripe write remains.
            verifyStopped(bill, sub);
            stripe.syncEndedRenewal(current, sub);
            stripe.renewalTasks.finished(current.getClerkUserId(), sub.getId(), bill.getId());
            return true;
        }
        verifyPeriod(current, sub, bill, stripe.resolveBusinessNowEpoch(sub));
        if (pending(bill)) {
            if (!unattempted(stripe, bill)) return false;
        } else if (!marked || !"void".equals(bill.getStatus())) {
            throw unconfirmed();
        }
        if (!marked || Boolean.TRUE.equals(bill.getAutoAdvance())) {
            stripe.renewalTasks.remember(current.getClerkUserId(), sub.getId(), bill.getId());
            try {
                stripe.pauseUnattemptedRenewal(bill);
            } catch (com.stripe.exception.ApiConnectionException lostResponse) {
                // The write may have committed. Continue only with independent proof from Stripe.
                Invoice observed = stripe.retrieveStripeInvoice(bill.getId());
                if (observed == null || !marked(observed, sub) || !Boolean.FALSE.equals(observed.getAutoAdvance()))
                    throw lostResponse;
            }
        }
        // A timeout can leave the pause committed on Stripe and the local transaction rolled back.
        // Only resume work on this exact invoice. Never finalize a subscription draft just to void it.
        Subscription live = stripe.retrieveStripeSubscription(sub.getId());
        if (live == null || !"active".equals(live.getStatus()) || !sub.getId().equals(live.getId()) || !sub.getLatestInvoice().equals(live.getLatestInvoice())
                || !Objects.equals(sub.getSchedule(), live.getSchedule())
                || !Objects.equals(sub.getCurrentPeriodStart(), live.getCurrentPeriodStart())
                || !Objects.equals(sub.getCurrentPeriodEnd(), live.getCurrentPeriodEnd())) throw unconfirmed();
        SubscriptionSchedule schedule = null;
        if (live.getSchedule() != null) {
            schedule = stripe.retrieveStripeSubscriptionSchedule(live.getSchedule());
            if (schedule == null || !live.getSchedule().equals(schedule.getId())
                    || !"active".equals(schedule.getStatus()) || !sub.getId().equals(schedule.getSubscription()))
                throw unconfirmed();
        }
        Invoice paused = stripe.retrieveStripeInvoice(bill.getId());
        verifyOwner(current, live, paused);
        if (hasMoneyMovement(paused) || Boolean.TRUE.equals(paused.getAttempted())) {
            // Keep the intent until the caller confirms the next renewal really stopped.
            return false;
        }
        verifyPeriod(current, live, paused, stripe.resolveBusinessNowEpoch(live));
        if (!marked(paused, live) || !Boolean.FALSE.equals(paused.getAutoAdvance())) throw unconfirmed();
        if (!"void".equals(paused.getStatus())) {
            if (!pending(paused) || !unattempted(stripe, paused)) throw unconfirmed();
            if ("open".equals(paused.getStatus())) {
                verifyStopped(stripe.voidStripeInvoice(paused.getId()), live);
            }
        }
        stripe.endUnpaidSubscription(live, schedule);
        Subscription ended = stripe.retrieveStripeSubscription(live.getId());
        if (ended == null || !live.getId().equals(ended.getId()) || !"canceled".equals(ended.getStatus())
                || !live.getCustomer().equals(ended.getCustomer())) throw unconfirmed();
        verifyStopped(stripe.retrieveStripeInvoice(bill.getId()), sub);
        stripe.syncEndedRenewal(current, ended);
        stripe.renewalTasks.finished(current.getClerkUserId(), sub.getId(), bill.getId());
        return true;
    }

    private static boolean marked(Invoice bill, Subscription sub) {
        return bill.getMetadata() != null && sub.getId().equals(bill.getMetadata().get(MARKER));
    }

    private static boolean renewal(Invoice bill) {
        return "charge_automatically".equals(bill.getCollectionMethod())
                && ("subscription_cycle".equals(bill.getBillingReason())
                    || "subscription_update".equals(bill.getBillingReason()));
    }

    private static boolean pending(Invoice bill) {
        return "draft".equals(bill.getStatus()) || "open".equals(bill.getStatus());
    }

    private static boolean hasMoneyMovement(Invoice bill) {
        return Boolean.TRUE.equals(bill.getPaid()) || "paid".equals(bill.getStatus())
                || bill.getCharge() != null || bill.getAmountPaid() != null && bill.getAmountPaid() > 0;
    }

    private static boolean unattempted(BillingDomainServiceImpl stripe, Invoice bill) throws StripeException {
        if (!Boolean.FALSE.equals(bill.getAttempted()) || !Long.valueOf(0).equals(bill.getAttemptCount())
                || !Long.valueOf(0).equals(bill.getAmountPaid()) || !Boolean.FALSE.equals(bill.getPaid())
                || bill.getCharge() != null || !Objects.equals(bill.getAmountRemaining(), bill.getAmountDue()))
            throw unconfirmed();
        if (bill.getPaymentIntent() == null) return true;
        var intent = stripe.retrieveStripePaymentIntent(bill.getPaymentIntent());
        if (intent == null || !bill.getPaymentIntent().equals(intent.getId())) throw unconfirmed();
        return ("requires_confirmation".equals(intent.getStatus()) || "requires_payment_method".equals(intent.getStatus()))
                && intent.getLatestCharge() == null && intent.getLastPaymentError() == null
                && intent.getNextAction() == null && Long.valueOf(0).equals(intent.getAmountReceived());
    }

    private static void verifyStopped(Invoice bill, Subscription sub) {
        if (bill == null || !sub.getLatestInvoice().equals(bill.getId()) || !sub.getId().equals(bill.getSubscription())
                || !sub.getCustomer().equals(bill.getCustomer()) || !Long.valueOf(0).equals(bill.getAmountPaid())
                || !marked(bill, sub) || hasMoneyMovement(bill) || !Boolean.FALSE.equals(bill.getAutoAdvance())
                || !("draft".equals(bill.getStatus()) || "void".equals(bill.getStatus()))) throw unconfirmed();
    }

    /** A claimed cancellation can survive a lost pause write, so the paid invoice may lack MARKER. */
    static void verifyPaidSuccessor(UserSubscriptionEntity current, Subscription sub, Invoice bill, long now) {
        if (sub == null || sub.getId() == null || sub.getLatestInvoice() == null
                || !"active".equals(sub.getStatus()) || sub.getCancelAtPeriodEnd() == null
                || sub.getCancelAt() != null && !sub.getCancelAt().equals(sub.getCurrentPeriodEnd())
                || sub.getSchedule() != null || sub.getPauseCollection() != null
                || current.getStripeScheduleId() != null || current.getPendingPlanCode() != null
                || current.getPendingUpgradeOrderNo() != null || current.getPaymentRecoveryId() != null)
            throw unconfirmed();
        verifyOwner(current, sub, bill);
        if (!"paid".equals(bill.getStatus()) || !Boolean.TRUE.equals(bill.getPaid())
                || bill.getAmountDue() == null || bill.getAmountDue() <= 0
                || !bill.getAmountDue().equals(bill.getAmountPaid()) || !Long.valueOf(0).equals(bill.getAmountRemaining())
                || bill.getCurrency() == null || !bill.getCurrency().equals(sub.getCurrency())
                || bill.getMetadata() != null && bill.getMetadata().containsKey(MARKER) && !marked(bill, sub))
            throw unconfirmed();
        verifyPeriod(current, sub, bill, now);
    }

    private static void verifyOwner(UserSubscriptionEntity current, Subscription sub, Invoice bill) {
        if (bill == null || !sub.getId().equals(current.getStripeSubscriptionId())
                || !sub.getId().equals(bill.getSubscription()) || !sub.getLatestInvoice().equals(bill.getId())
                || sub.getCustomer() == null || !sub.getCustomer().equals(current.getStripeCustomerId())
                || !sub.getCustomer().equals(bill.getCustomer())) throw unconfirmed();
    }

    private static void verifyPeriod(UserSubscriptionEntity current, Subscription sub, Invoice bill, long now) {
        Long start = sub.getCurrentPeriodStart(), end = sub.getCurrentPeriodEnd();
        if (start == null || end == null || now < start || now >= end || !renewal(bill)
                || !BillingPricingService.canResumeWithoutSchedule(sub)
                || !Long.valueOf(0).equals(bill.getStartingBalance())
                || !atRenewalBoundary(current, start, end)
                || ("subscription_update".equals(bill.getBillingReason())
                    && !("paid".equals(bill.getStatus()) && BillingPeriodTimes.matchesUserPeriod(current, start, end))
                    && (current.getPendingPlanCode() == null || current.getPendingEffectiveAt() == null
                        || current.getPendingEffectiveAt().toEpochSecond(ZoneOffset.UTC) != start))
                || bill.getLines() == null || !Boolean.FALSE.equals(bill.getLines().getHasMore())
                || bill.getLines().getData() == null || bill.getLines().getData().size() != 1) throw unconfirmed();
        var item = sub.getItems().getData().get(0);
        var line = bill.getLines().getData().get(0);
        if (line == null || !"subscription".equals(line.getType())
                || line.getSubscription() != null && !sub.getId().equals(line.getSubscription())
                || line.getPeriod() == null || !start.equals(line.getPeriod().getStart())
                || !end.equals(line.getPeriod().getEnd()) || !Boolean.FALSE.equals(line.getProration())
                || line.getPrice() == null || !item.getPrice().getId().equals(line.getPrice().getId())
                || item.getId() == null || !item.getId().equals(line.getSubscriptionItem())
                || !Long.valueOf(1).equals(item.getQuantity()) || !item.getQuantity().equals(line.getQuantity()))
            throw unconfirmed();
    }

    private static boolean atRenewalBoundary(UserSubscriptionEntity current, long start, long end) {
        // subscription.updated may already have mirrored the new period before invoice.paid.
        if (BillingPeriodTimes.matchesUserPeriod(current, start, end)) return true;
        var previousEnd = current.getCurrentPeriodEnd();
        if (previousEnd == null) return false;
        var zone = BillingPeriodTimes.zoneOrNull(current.getCurrentPeriodTimeZone());
        if (zone != null) return BillingPeriodTimes.epoch(previousEnd, zone) == start;
        return current.getCurrentPeriodTimeZone() == null
                && (previousEnd.toEpochSecond(ZoneOffset.UTC) == start
                    || BillingPeriodTimes.epoch(previousEnd, DateTimeFormats.APP_ZONE) == start);
    }

    private static BillingDomainException unconfirmed() {
        return new BillingDomainException("PAYMENT_PROCESSING", "Renewal cancellation not confirmed. Refresh and retry.");
    }
}
