package com.studyagent.infra.service.billing;

import com.stripe.exception.StripeException;
import com.stripe.model.checkout.Session;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.service.domain.billing.IntroTrialPlans;

import java.util.Map;

/** Only a failed formal subscription creation can release a completed, unpaid Checkout. */
final class InitialPaymentCheck {
    static final String RELEASE_REASON = "initial_payment_verified_failed";

    enum Result { FAILED_FINAL, STILL_PENDING, MISSING_SESSION, IDENTITY, CONTRACT, INVOICE, PAYMENT, CHARGES, LOCAL_CONFLICT, LOOKUP_FAILED }

    private static boolean absent(String id) { return id == null || id.isBlank(); }
    private static boolean conflicts(String known, String id) { return known != null && !known.equals(id); }

    private static boolean matches(Map<String, String> metadata, RechargeOrderEntity order) {
        return metadata != null && "subscription".equals(metadata.get("purchase_type"))
                && order.getClerkUserId().equals(metadata.get("clerk_user_id"))
                && order.getPlanCode().equals(metadata.get("plan_code"));
    }

    static Result verify(BillingDomainServiceImpl stripe, RechargeOrderEntity order, Session page, String customer)
            throws StripeException {
        String subscription = page.getSubscription();
        String invoice = page.getInvoice();
        if (!"subscription_initial".equals(order.getOrderType()) || order.getPaidAt() != null
                || absent(order.getPlanCode()) || IntroTrialPlans.isIntroTrialPlanCode(order.getPlanCode())
                || !"subscription".equals(page.getMode()) || !"complete".equals(page.getStatus())
                || !"unpaid".equals(page.getPaymentStatus()) || !absent(page.getUrl())
                || !order.getStripeSessionId().equals(page.getId())
                || !order.getClerkUserId().equals(page.getClientReferenceId())
                || absent(customer) || !customer.equals(page.getCustomer())
                || absent(subscription) || conflicts(order.getStripeSubscriptionId(), subscription)
                || absent(invoice) || conflicts(order.getStripeInvoiceId(), invoice)
                || !matches(page.getMetadata(), order)) return Result.IDENTITY;

        var sub = stripe.retrieveStripeSubscription(subscription);
        if (sub == null || !subscription.equals(sub.getId()) || !customer.equals(sub.getCustomer())
                || !invoice.equals(sub.getLatestInvoice()) || !matches(sub.getMetadata(), order)) return Result.CONTRACT;
        if ("incomplete".equals(sub.getStatus())) return Result.STILL_PENDING;
        if (!"incomplete_expired".equals(sub.getStatus())) return Result.CONTRACT;

        var bill = stripe.retrieveStripeInvoice(invoice);
        if (bill == null || !invoice.equals(bill.getId()) || !subscription.equals(bill.getSubscription())
                || !customer.equals(bill.getCustomer()) || !"subscription_create".equals(bill.getBillingReason())
                || !"void".equals(bill.getStatus()) || !Boolean.FALSE.equals(bill.getPaid())
                || Boolean.TRUE.equals(bill.getPaidOutOfBand()) || !Long.valueOf(0).equals(bill.getAmountPaid())
                || bill.getNextPaymentAttempt() != null
                || (bill.getStatusTransitions() != null && bill.getStatusTransitions().getPaidAt() != null))
            return Result.INVOICE;

        var history = stripe.initialPaymentHistory(invoice);
        String payment = history == null ? null : history.soleCanceledIntent(invoice);
        if (absent(payment) || conflicts(bill.getPaymentIntent(), payment)
                || conflicts(order.getStripePaymentIntentId(), payment) || conflicts(page.getPaymentIntent(), payment))
            return Result.PAYMENT;
        var intent = stripe.retrieveStripePaymentIntent(payment);
        if (intent == null || !payment.equals(intent.getId()) || !customer.equals(intent.getCustomer())
                || !invoice.equals(intent.getInvoice()) || !"canceled".equals(intent.getStatus())
                || !Long.valueOf(0).equals(intent.getAmountReceived()) || !Long.valueOf(0).equals(intent.getAmountCapturable())
                || intent.getNextAction() != null) return Result.PAYMENT;

        var charges = stripe.initialPaymentCharges(payment);
        if (charges == null || !Boolean.FALSE.equals(charges.getHasMore()) || charges.getData() == null)
            return Result.CHARGES;
        boolean foundLatest = false;
        boolean foundInvoiceCharge = bill.getCharge() == null;
        for (var charge : charges.getData()) {
            if (charge == null || absent(charge.getId()) || !payment.equals(charge.getPaymentIntent())
                    || !customer.equals(charge.getCustomer()) || !invoice.equals(charge.getInvoice())
                    || charge.getBalanceTransaction() != null
                    || !"failed".equals(charge.getStatus()) || !Boolean.FALSE.equals(charge.getPaid())
                    || !Boolean.FALSE.equals(charge.getCaptured()) || !Long.valueOf(0).equals(charge.getAmountCaptured())
                    || Boolean.TRUE.equals(charge.getRefunded()) || Boolean.TRUE.equals(charge.getDisputed())
                    || (charge.getAmountRefunded() != null && charge.getAmountRefunded() != 0)) return Result.CHARGES;
            foundLatest |= charge.getId().equals(intent.getLatestCharge());
            foundInvoiceCharge |= charge.getId().equals(bill.getCharge());
        }
        if (!foundInvoiceCharge || !(foundLatest || (charges.getData().isEmpty() && intent.getLatestCharge() == null)))
            return Result.CHARGES;
        return stripe.hasConflictingInitialReceipt(order, subscription, invoice, payment)
                ? Result.LOCAL_CONFLICT : Result.FAILED_FINAL;
    }
}
