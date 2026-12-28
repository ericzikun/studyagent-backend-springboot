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
