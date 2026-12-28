package com.studyagent.api.controller;

import com.studyagent.common.api.ApiCode;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingHostedInvoiceResult;
import com.studyagent.service.domain.billing.BillingPortalSessionResult;
import com.studyagent.service.domain.billing.BillingRecordPageResult;
import com.studyagent.service.domain.billing.BillingRecordResult;
import com.studyagent.service.domain.billing.SubscriptionResult;
import com.studyagent.service.domain.payment.PaymentDomainService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BillingControllerTest {
    private BillingDomainService billingDomainService;
    private PaymentDomainService paymentDomainService;
    private BillingController controller;

    @BeforeEach
    void setUp() {
        billingDomainService = mock(BillingDomainService.class);
        paymentDomainService = mock(PaymentDomainService.class);
        controller = new BillingController(billingDomainService, paymentDomainService);
    }

    @Test
    void quoteAndCheckoutUseTheSamePaymentPendingStatus() {
        when(billingDomainService.getPurchaseQuote("user", "subscription", "pro_monthly"))
                .thenThrow(new BillingDomainException("SUBSCRIPTION_CHANGE_PENDING", "internal details"));
        var result = controller.quote("subscription", "pro_monthly", null, "user");
        assertThat(result.getMeta().getStatusCode()).isEqualTo(ApiCode.SUBSCRIPTION_CHANGE_PENDING.getCode());
    }

    @Test
    void replacementQuoteRoutesWithRecoveryIdAndCurrentTarget() {
        var quote = com.studyagent.service.domain.billing.BillingQuote.builder().kind("subscription_replacement").skuCode("pro_monthly").build();
        when(billingDomainService.getRecoveryReplacementQuote("user_1", "91", "pro_monthly")).thenReturn(quote);
        assertThat(controller.quote("subscription_replacement", "pro_monthly", "91", "user_1").getData()).isEqualTo(quote);
    }

    @Test
    void publicRecoveryLookupRequiresLoginAndKeepsOwnershipErrorsGeneric() {
        String reference="pr_0123456789abcdef0123456789abcdef";
        assertThat(controller.recoveryByReference(reference,null).getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
        verifyNoInteractions(billingDomainService);
        when(billingDomainService.getRecoveryByPublicReference("user_1",reference))
                .thenThrow(new BillingDomainException("BILLING_RECORD_NOT_FOUND","Unavailable"));
        assertThat(controller.recoveryByReference(reference,"user_1").getMeta().getStatusCode()).isEqualTo(1026);
        verify(billingDomainService).getRecoveryByPublicReference("user_1",reference);
    }

    @Test
    void recoveryActionsMapOwnershipAndProcessingToStableBusinessCodes() {
        when(billingDomainService.createRecoveryHostedInvoice("user_1", "91"))
                .thenThrow(new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Not found"));
        assertThat(controller.recoveryHostedInvoice("91", "user_1").getMeta().getStatusCode()).isEqualTo(1026);
        when(billingDomainService.reconcilePaymentRecovery("user_1", "91"))
                .thenThrow(new BillingDomainException("PAYMENT_PROCESSING", "Reconciling"));
        assertThat(controller.reconcileRecovery("91", "user_1").getMeta().getStatusCode()).isEqualTo(1018);
        var request = new BillingController.RecoveryReplacementExitRequest(); request.setOrderNo("order_91");
        assertThat(controller.exitReplacement("91", request, null).getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
    }

    @Test
    void portalPurposeRoutesToRecoveryAwareDomainMethod() {
        var request = new BillingController.BillingPortalSessionRequest(); request.setPurpose("payment_method_update");
        when(billingDomainService.createRecoveryAwarePortalSession("user_1", null, "payment_method_update"))
                .thenReturn(BillingPortalSessionResult.builder().url("https://billing.stripe.com/p/method").build());
        assertThat(controller.portalSession(request, "user_1").getData()).containsEntry("url", "https://billing.stripe.com/p/method");
    }

    @Test
    void portalSessionRequiresLogin() {
        BillingController.BillingPortalSessionRequest request =
                new BillingController.BillingPortalSessionRequest();
        request.setReturnUrl("http://localhost:3001/dashboard");

        var result = controller.portalSession(request, null);

        assertThat(result.getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
        verifyNoInteractions(billingDomainService);
    }

    @Test
    void recordsRequiresLogin() {
        var result = controller.records(null, null, null);

        assertThat(result.getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
        verifyNoInteractions(billingDomainService);
    }

    @Test
    void hostedInvoiceRequiresLogin() {
        var result = controller.hostedInvoice("RO202606150001", null);

        assertThat(result.getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
        verifyNoInteractions(billingDomainService);
    }

    @Test
    void recordsReturnsLocalBillingRows() {
        when(billingDomainService.getBillingRecords("user_1", "cursor_1", 25))
                .thenReturn(BillingRecordPageResult.builder()
                        .items(List.of(BillingRecordResult.builder()
                                .id("RO202606150001")
                                .paidAt(LocalDateTime.parse("2026-06-15T08:00:00"))
                                .amountCents(98214)
                                .currency("php")
                                .status("completed")
                                .orderType("subscription_initial")
                                .build()))
                        .nextCursor("cursor_2")
                        .build());

        var result = controller.records("cursor_1", 25, "user_1");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(0);
        assertThat(result.getData().getItems()).hasSize(1);
        assertThat(result.getData().getItems().get(0).getId()).isEqualTo("RO202606150001");
        assertThat(result.getData().getNextCursor()).isEqualTo("cursor_2");
        verify(billingDomainService).getBillingRecords("user_1", "cursor_1", 25);
        verifyNoInteractions(paymentDomainService);
    }

    @Test
    void hostedInvoiceReturnsStripeUrl() {
        when(billingDomainService.createBillingHostedInvoice("user_1", "RO202606150001"))
                .thenReturn(BillingHostedInvoiceResult.builder()
                        .url("https://invoice.stripe.com/i/test_123")
                        .build());

        var result = controller.hostedInvoice("RO202606150001", "user_1");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(0);
        assertThat(result.getData()).containsEntry("url", "https://invoice.stripe.com/i/test_123");
        verify(billingDomainService).createBillingHostedInvoice("user_1", "RO202606150001");
        verifyNoInteractions(paymentDomainService);
    }

    @Test
    void accountReturnsEffectiveEntitlementFields() {
        when(billingDomainService.getCurrentSubscription("admin_user"))
                .thenReturn(SubscriptionResult.builder()
                        .tier("free")
                        .status("free")
                        .isAdmin(true)
                        .effectiveMaxFiles(null)
                        .effectiveMaxFollowupEdits(null)
                        .effectiveAllowedOutputTypes(List.of("writing", "ppt", "coding"))
                        .build());

        var result = controller.account("admin_user");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(0);
        assertThat(result.getData().getIsAdmin()).isTrue();
        assertThat(result.getData().getEffectiveAllowedOutputTypes())
                .containsExactly("writing", "ppt", "coding");
        assertThat(result.getData().getEffectiveMaxFiles()).isNull();
        assertThat(result.getData().getEffectiveMaxFollowupEdits()).isNull();
        verify(billingDomainService).getCurrentSubscription("admin_user");
    }

    @Test
    void portalSessionReturnsStripeUrl() {
        BillingController.BillingPortalSessionRequest request =
                new BillingController.BillingPortalSessionRequest();
        request.setReturnUrl("http://localhost:3001/dashboard");
        when(billingDomainService.createBillingPortalSession(
                "user_1",
                "http://localhost:3001/dashboard"))
                .thenReturn(BillingPortalSessionResult.builder()
                        .url("https://billing.stripe.com/p/session/test_123")
                        .build());

        var result = controller.portalSession(request, "user_1");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(0);
        assertThat(result.getData()).containsEntry("url", "https://billing.stripe.com/p/session/test_123");
        verify(billingDomainService).createBillingPortalSession(
                "user_1",
                "http://localhost:3001/dashboard");
        verifyNoInteractions(paymentDomainService);
    }

    @Test
    void portalSessionMapsMissingCustomer() {
        BillingController.BillingPortalSessionRequest request =
                new BillingController.BillingPortalSessionRequest();
        request.setReturnUrl("http://localhost:3001/dashboard");
        when(billingDomainService.createBillingPortalSession(
                "user_2",
                "http://localhost:3001/dashboard"))
                .thenThrow(new BillingDomainException(
                        "STRIPE_CUSTOMER_NOT_FOUND",
                        "No Stripe billing customer found for user"));

        var result = controller.portalSession(request, "user_2");

        assertThat(result.getMeta().getStatusCode())
                .isEqualTo(ApiCode.BILLING_CUSTOMER_NOT_FOUND.getCode());
    }
}
