package com.studyagent.infra.service.billing;

import com.google.gson.annotations.SerializedName;
import com.stripe.exception.StripeException;
import com.stripe.net.ApiMode;
import com.stripe.net.ApiResource;
import com.stripe.net.BaseAddress;
import com.stripe.net.RequestOptions;
import java.util.List;
import java.util.Map;

/** SDK 24's Invoice exposes only one payment. Check the full allocation list as well.
 * Pin this GET alone to Clover. Never change the global version or follow unbounded pages under lock. */
final class InitialPaymentHistory {
    static final com.google.gson.Gson JSON = new com.google.gson.Gson();
    @SerializedName("has_more") Boolean hasMore;
    List<Allocation> data;

    static final class Allocation {
        String invoice;
        String status;
        @SerializedName("amount_paid") Long amountPaid;
        Payment payment;
    }

    static final class Payment {
        String type;
        @SerializedName("payment_intent") String intent;
    }

    // Use the SDK transport/authentication and its raw response type. The SDK Gson
    // intentionally disallows reflection on application classes.
    static final class Reader extends ApiResource {
        static InitialPaymentHistory retrieve(String invoice) throws StripeException {
            return read(invoice, getGlobalResponseGetter(), RequestOptions.builder());
        }
    }

    static InitialPaymentHistory read(String invoice, com.stripe.net.StripeResponseGetter transport,
                                      RequestOptions.RequestOptionsBuilder builder) throws StripeException {
        var options = RequestOptions.RequestOptionsBuilder.unsafeSetStripeVersionOverride(
                builder.setMaxNetworkRetries(0), "2025-12-15.clover").build();
        com.stripe.model.StripeRawJsonObject response = transport.request(BaseAddress.API, ApiResource.RequestMethod.GET, "/v1/invoice_payments",
                Map.of("invoice", invoice, "limit", 2L), com.stripe.model.StripeRawJsonObject.class, options, ApiMode.V1);
        return JSON.fromJson(response.getRawJsonObject(), InitialPaymentHistory.class);
    }

    // Additional payment attempts within this intent are checked separately via Charge.list.
    // Multiple allocations, including detached or non-PI payments, need individual review.
    String soleCanceledIntent(String invoice) {
        if (!Boolean.FALSE.equals(hasMore) || data == null || data.size() != 1) return null;
        var item = data.get(0);
        if (item == null || !invoice.equals(item.invoice) || !"canceled".equals(item.status)
                || (item.amountPaid != null && item.amountPaid != 0) || item.payment == null
                || !"payment_intent".equals(item.payment.type)) return null;
        return item.payment.intent;
    }
}
