package com.studyagent.infra.service.billing;

import com.stripe.model.Refund;
import com.studyagent.infra.entity.RechargeOrderEntity;

/** Check a full refund against the collected amount, including any promotion. */
final class CheckoutRefundEvidence {
    private CheckoutRefundEvidence() {}

    static boolean protectedReceipt(RechargeOrderEntity order) {
        return "refunded".equals(order.getStatus()) || "refund_pending".equals(order.getStatus())
                || ("review_required".equals(order.getStatus()) && order.getFailureReason() != null
                    && (order.getFailureReason().startsWith("checkout_refund_")
                        || "checkout_payment_unverified".equals(order.getFailureReason())));
    }

    static String reviewReason(Refund receipt, String payment, Long amount, String currency) {
        if (receipt == null || receipt.getId() == null || receipt.getId().isBlank()) return "checkout_refund_unverified";
        if (payment == null || payment.isBlank() || !payment.equals(receipt.getPaymentIntent())
                || amount == null || amount <= 0 || !amount.equals(receipt.getAmount())
                || currency == null || currency.isBlank() || !currency.equalsIgnoreCase(receipt.getCurrency()))
            return "checkout_refund_mismatch:" + receipt.getId();
        return "succeeded".equals(receipt.getStatus()) ? null
                : "checkout_refund_" + (receipt.getStatus() == null ? "unknown" : receipt.getStatus()) + ":" + receipt.getId();
    }
}
