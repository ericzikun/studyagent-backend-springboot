package com.studyagent.api.controller;

import com.stripe.model.Charge;
import com.stripe.model.PaymentIntent;
import com.studyagent.api.service.robot.RobotNotifyAsyncService;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.infra.service.QuotaRechargeService;
import com.studyagent.infra.service.billing.StripeBillingWebhookService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WebhookControllerTest {
    // Signed Clover envelopes exercise the controller and the real supports() filter.
    // Business settlement is tested separately with the durable MySQL inbox.
    static java.util.stream.Stream<String> billingEvents() {
        return java.util.stream.Stream.of(
                "invoice.payment_failed","invoice.payment_action_required","invoice.paid","invoice.payment_succeeded","invoice_payment.paid",
                "invoice.finalized","invoice.voided","invoice.marked_uncollectible",
                "customer.subscription.created","customer.subscription.updated","customer.subscription.deleted",
                "subscription_schedule.updated","subscription_schedule.released","subscription_schedule.canceled","subscription_schedule.aborted","subscription_schedule.completed",
                "checkout.session.completed","checkout.session.expired","checkout.session.async_payment_succeeded","checkout.session.async_payment_failed",
                "refund.created","refund.updated","refund.failed","charge.refund.updated",
                "charge.refunded","charge.dispute.created","charge.dispute.funds_withdrawn","charge.dispute.funds_reinstated","charge.dispute.closed",
                "credit_note.created","credit_note.updated","credit_note.voided","customer.updated","customer.subscription.trial_will_end");
    }

    private int deliver(StripeBillingWebhookService billing, String type, boolean valid) throws Exception {
        var endpoint = new WebhookController(recharge, mock(AnalyticsService.class),
                mock(RobotNotifyAsyncService.class),billing);
        String secret = java.util.UUID.randomUUID().toString();
        ReflectionTestUtils.setField(endpoint,"webhookSecret",secret);
        String object = type.startsWith("checkout.") ? "checkout.session" : type.startsWith("charge.dispute.") ? "dispute"
                : type.startsWith("customer.subscription.") ? "subscription" : type.startsWith("charge.refund.") ? "refund"
                : type.substring(0,type.indexOf('.'));
        String payload = """
                {"id":"evt_route","object":"event","type":"%s","api_version":"2025-12-15.clover",
                 "data":{"object":{"id":"obj_route","object":"%s","metadata":{"purchase_type":"subscription"}}}}
                """.formatted(type,object);
        long now = java.time.Instant.now().getEpochSecond();
        var signer = javax.crypto.Mac.getInstance("HmacSHA256");
        signer.init(new javax.crypto.spec.SecretKeySpec(secret.getBytes(java.nio.charset.StandardCharsets.UTF_8),"HmacSHA256"));
        var bytes = signer.doFinal((now+"."+payload).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        String signature = "t="+now+",v1="+java.util.HexFormat.of().formatHex(bytes);
        return endpoint.stripeWebhook(valid ? payload : payload+" ",signature).getStatusCode().value();
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("billingEvents")
    void signedEventReachesBillingInboxOnce(String type) throws Exception {
        var billing = mock(StripeBillingWebhookService.class);
        when(billing.supports(any())).thenCallRealMethod();
        org.junit.jupiter.api.Assertions.assertEquals(200,deliver(billing,type,true));
        verify(billing).process(argThat(e -> type.equals(e.getType()) && "evt_route".equals(e.getId())));
        verifyNoInteractions(recharge);
    }

    @ParameterizedTest
    @ValueSource(strings={"charge.dispute.updated","invoice.created","customer.subscription.paused","charge.succeeded"})
    void ignoredEventsAreAcknowledgedButDoNotSettle(String type) throws Exception {
        var billing = mock(StripeBillingWebhookService.class);
        when(billing.supports(any())).thenCallRealMethod();
        org.junit.jupiter.api.Assertions.assertEquals(200,deliver(billing,type,true));
        verify(billing,never()).process(any());
        verifyNoInteractions(recharge);
    }

    @org.junit.jupiter.api.Test
    void changedBodyIsRejectedBeforeAnyRouting() throws Exception {
        var billing = mock(StripeBillingWebhookService.class);
        org.junit.jupiter.api.Assertions.assertEquals(401,deliver(billing,"refund.created",false));
        verifyNoInteractions(billing,recharge);
    }

    private final QuotaRechargeService recharge = mock(QuotaRechargeService.class);
    private final WebhookController controller = new WebhookController(recharge, mock(AnalyticsService.class),
            mock(RobotNotifyAsyncService.class), mock(StripeBillingWebhookService.class));

    @ParameterizedTest
    @ValueSource(strings = {"subscription_upgrade_manual", "addon", "study_pass", "unknown", "legacy"})
    void onlyLegacyPackageFailuresCreateRechargeRecords(String kind) {
        PaymentIntent intent = new PaymentIntent();
        intent.setId("pi_retry");
        intent.setCurrency("sgd");
        intent.setAmount(12017L);
        intent.setMetadata(switch (kind) {
            case "legacy" -> Map.of("clerk_user_id", "user", "package_type", "credits_pack", "credits", "10");
            case "unknown" -> Map.of();
            default -> Map.of("clerk_user_id", "user", "purchase_type", kind, "upgrade_order_no", "RO_854");
        });
        ReflectionTestUtils.invokeMethod(controller, "handlePaymentIntentFailed", intent, "payment_intent.payment_failed");
        Charge charge = new Charge();
        charge.setPaymentIntent(intent.getId());
        charge.setAmount(intent.getAmount());
        charge.setCurrency(intent.getCurrency());
        try (var stripe = mockStatic(PaymentIntent.class, withSettings().mockMaker(org.mockito.MockMakers.INLINE))) {
            stripe.when(() -> PaymentIntent.retrieve("pi_retry")).thenReturn(intent);
            ReflectionTestUtils.invokeMethod(controller, "handleChargeFailed", charge, "charge.failed");
        }
        if ("legacy".equals(kind)) {
            verify(recharge, times(2)).processPaymentFailed(eq("user"), anyString(), eq("credits_pack"),
                    eq(10L), eq(12017), eq("sgd"), eq("pi_retry"), anyString());
        } else {
            verifyNoInteractions(recharge);
        }
    }
}
