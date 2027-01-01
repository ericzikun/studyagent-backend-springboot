package com.studyagent.api.controller;

import com.studyagent.api.common.Result;
import com.studyagent.common.api.ApiCode;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.SubscriptionResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class SubscriptionControllerTest {

    @Mock
    private BillingDomainService billingDomainService;

    private SubscriptionController controller;

    @BeforeEach
    void setUp() {
        controller = new SubscriptionController(billingDomainService);
    }

    @Test
    void recoveryCancellationProcessingUses1018InsteadOfInternalError() {
        when(billingDomainService.cancelAtPeriodEnd("user_1"))
                .thenThrow(new BillingDomainException("PAYMENT_PROCESSING", "Preference is being verified"));
        assertThat(controller.cancel("user_1", null).getMeta().getStatusCode()).isEqualTo(1018);
        when(billingDomainService.cancelAtPeriodEnd("user_1", "sub_old"))
                .thenThrow(new BillingDomainException("PAYMENT_PROCESSING", "Subscription changed"));
        assertThat(controller.cancel("user_1", new SubscriptionController.CancelRequest("sub_old"))
                .getMeta().getStatusCode()).isEqualTo(1018);
    }

    @Test
    void legacyResumeRequiresRefresh() {
        when(billingDomainService.resumeSubscription("user_1", null))
                .thenThrow(new BillingDomainException("PAYMENT_PROCESSING", "Refresh before resuming"));
        var legacy = controller.resume("user_1", null);
        assertThat(legacy.getMeta().getStatusCode()).isEqualTo(1018);
        assertThat(legacy.getMeta().getStatusMsg()).contains("Refresh");
        assertThat(controller.resume("user_1", new SubscriptionController.ResumeRequest(null))
                .getMeta().getStatusCode()).isEqualTo(1018);
    }

    @Test
    void recoveryResumeOwnershipFailureUses1026InsteadOfInternalError() {
        when(billingDomainService.resumeSubscription("user_1", "sub_old"))
                .thenThrow(new BillingDomainException("BILLING_RECORD_NOT_FOUND", "Recovery record not found"));
        assertThat(controller.resume("user_1", new SubscriptionController.ResumeRequest("sub_old")).getMeta().getStatusCode()).isEqualTo(1026);
    }

    @Test
    void upgrade_shouldReturnDeprecatedErrorWithoutCallingBillingService() {
        SubscriptionController.ChangePlanRequest request = new SubscriptionController.ChangePlanRequest();
        request.setPlanCode("plus_yearly");

        Result<SubscriptionResult> result = controller.upgrade(request, "user_1");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(400);
        assertThat(result.getMeta().getStatusMsg()).contains("deprecated");
        verifyNoInteractions(billingDomainService);
    }

    @Test
    void change_shouldStillDelegateToBillingDomainService() {
        SubscriptionController.ChangePlanRequest request = new SubscriptionController.ChangePlanRequest();
        request.setPlanCode("plus_yearly");
        SubscriptionResult subscriptionResult = SubscriptionResult.builder().planCode("plus_yearly").build();
        when(billingDomainService.changeSubscription("user_1", "plus_yearly")).thenReturn(subscriptionResult);

        Result<SubscriptionResult> result = controller.change(request, "user_1");

        assertThat(result.getMeta().getStatusCode()).isEqualTo(0);
        assertThat(result.getData()).isSameAs(subscriptionResult);
        verify(billingDomainService).changeSubscription("user_1", "plus_yearly");
    }

    @Test
    void change_shouldSurfaceCheckoutMessageForImmediateUpgradeRequests() {
        SubscriptionController.ChangePlanRequest request = new SubscriptionController.ChangePlanRequest();
        request.setPlanCode("plus_yearly");
        when(billingDomainService.changeSubscription("user_1", "plus_yearly"))
                .thenThrow(new BillingDomainException(
                        "UPGRADE_REQUIRES_CHECKOUT",
                        "Immediate upgrades must use /v1/payment/subscription-checkout"));

        Result<SubscriptionResult> result = controller.change(request, "user_1");

        assertThat(result.getMeta().getStatusCode())
                .isEqualTo(ApiCode.SUBSCRIPTION_UPGRADE_REQUIRES_CHECKOUT.getCode());
        assertThat(result.getMeta().getStatusMsg()).contains("/v1/payment/subscription-checkout");
    }

    @Test
    void passCancellationRequiresAuthenticatedIdentity() {
        assertThat(controller.cancelStudyPass(null).getMeta().getStatusCode()).isEqualTo(ApiCode.USER_NOT_LOGGED_IN.getCode());
        verifyNoInteractions(billingDomainService);
    }

    @Test
    void passCancellationUsesTheSeparatePassOperation() {
        var account = com.studyagent.service.domain.billing.StudyPassAccount.builder()
                .active(true).cancelAtPeriodEnd(true).build();
        when(billingDomainService.cancelStudyPassAtPeriodEnd("user_1")).thenReturn(account);
        assertThat(controller.cancelStudyPass("user_1").getData()).isSameAs(account);
        verify(billingDomainService).cancelStudyPassAtPeriodEnd("user_1");
        org.mockito.Mockito.verifyNoMoreInteractions(billingDomainService);
    }
}
