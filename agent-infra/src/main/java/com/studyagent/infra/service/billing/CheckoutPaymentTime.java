package com.studyagent.infra.service.billing;

import com.stripe.model.Invoice;
import com.stripe.model.checkout.Session;
import com.studyagent.infra.entity.RechargeOrderEntity;

/** Only the original settled invoice can date a Checkout. Never use a later renewal. */
public final class CheckoutPaymentTime {
    private CheckoutPaymentTime() {}

    public static Long verifiedSeconds(String sessionId, Session page, RechargeOrderEntity order, Invoice invoice) {
        if (page == null || order == null || invoice == null || !present(sessionId)
                || !sessionId.equals(page.getId()) || !sessionId.equals(order.getStripeSessionId())
                || !present(order.getClerkUserId()) || page.getMetadata() == null
                || !order.getClerkUserId().equals(page.getMetadata().get("clerk_user_id"))
                || (present(page.getClientReferenceId()) && !order.getClerkUserId().equals(page.getClientReferenceId()))
                || !"paid".equals(page.getPaymentStatus()) || !"complete".equals(page.getStatus())
                || !present(page.getInvoice()) || !page.getInvoice().equals(invoice.getId())
                || conflicts(order.getStripeInvoiceId(), invoice.getId())
                || !present(page.getCustomer()) || !page.getCustomer().equals(invoice.getCustomer())
                || !present(page.getCurrency()) || !page.getCurrency().equalsIgnoreCase(invoice.getCurrency())
                || (present(order.getCurrency()) && !page.getCurrency().equalsIgnoreCase(order.getCurrency()))
                || page.getAmountTotal() == null || page.getAmountTotal() <= 0
                || !page.getAmountTotal().equals(invoice.getAmountPaid())
                || !"paid".equals(invoice.getStatus()) || !Boolean.TRUE.equals(invoice.getPaid())
                || Boolean.TRUE.equals(invoice.getPaidOutOfBand())
                || !Long.valueOf(0).equals(invoice.getAmountRemaining())
                || !present(invoice.getPaymentIntent())
                || conflicts(order.getStripePaymentIntentId(), invoice.getPaymentIntent())
                || conflicts(page.getPaymentIntent(), invoice.getPaymentIntent())
                || invoice.getStatusTransitions() == null) return null;
        if ("subscription".equals(page.getMode())) {
            if (!present(page.getSubscription()) || !page.getSubscription().equals(invoice.getSubscription())
                    || conflicts(order.getStripeSubscriptionId(), page.getSubscription())) return null;
        } else if (!"payment".equals(page.getMode()) || !present(page.getPaymentIntent())
                || present(invoice.getSubscription())) return null;
        Long paid = invoice.getStatusTransitions().getPaidAt();
        return paid != null && paid > 0 && page.getCreated() != null && paid >= page.getCreated() ? paid : null;
    }

    private static boolean conflicts(String known, String actual) {
        return present(known) && !known.equals(actual);
    }

    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }
}
