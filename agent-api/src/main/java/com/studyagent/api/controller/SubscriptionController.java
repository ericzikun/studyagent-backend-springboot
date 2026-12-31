package com.studyagent.api.controller;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.studyagent.api.common.Result;
import com.studyagent.common.api.ApiCode;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.SubscriptionResult;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/v1/subscription")
@RequiredArgsConstructor
public class SubscriptionController {
    private final BillingDomainService billingDomainService;

    @GetMapping("/current")
    public Result<SubscriptionResult> current(
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            return Result.error(ApiCode.USER_NOT_LOGGED_IN);
        }
        return Result.success(billingDomainService.getCurrentSubscription(clerkUserId));
    }

    @PostMapping("/study-pass/cancel")
    public Result<com.studyagent.service.domain.billing.StudyPassAccount> cancelStudyPass(
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) return Result.error(ApiCode.USER_NOT_LOGGED_IN);
        try { return Result.success(billingDomainService.cancelStudyPassAtPeriodEnd(clerkUserId)); }
        catch (BillingDomainException e) {
            return Result.error("SUBSCRIPTION_NOT_FOUND".equals(e.getCode()) ? ApiCode.SUBSCRIPTION_NOT_FOUND : ApiCode.STRIPE_API_ERROR, e.getMessage());
        }
    }

    public record CancelRequest(String expectedSubscriptionId) {}

    @PostMapping("/cancel")
    public Result<SubscriptionResult> cancel(
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId,
            @RequestBody(required = false) CancelRequest request) {
        return execute(clerkUserId, () -> request == null
                ? billingDomainService.cancelAtPeriodEnd(clerkUserId)
                : billingDomainService.cancelAtPeriodEnd(clerkUserId, request.expectedSubscriptionId()));
    }

    public record ResumeRequest(String expectedSubscriptionId) {}

    @PostMapping("/resume")
    public Result<SubscriptionResult> resume(
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId,
            @RequestBody(required = false) ResumeRequest request) {
        var result = execute(clerkUserId, () -> billingDomainService.resumeSubscription(
                clerkUserId, request == null ? null : request.expectedSubscriptionId()));
        if (result.getMeta().getStatusCode().equals(ApiCode.PAYMENT_PROCESSING.getCode()))
            return Result.error(ApiCode.PAYMENT_PROCESSING.getCode(),
                    "Renewal not confirmed. Refresh this page to check your subscription.");
        return result;
    }

    @PostMapping("/change")
    public Result<SubscriptionResult> change(
            @RequestBody ChangePlanRequest request,
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId) {
        com.studyagent.service.domain.billing.BillingPricingContext.confirm(
                request.getExpectedCurrency(), request.getExpectedAmountCents(), request.getQuoteVersion());
        return execute(clerkUserId, () -> billingDomainService.changeSubscription(clerkUserId, request.getResolvedPlanCode()));
    }

    @PostMapping("/upgrade")
    @Deprecated(forRemoval = false)
    public Result<SubscriptionResult> upgrade(
            @RequestBody ChangePlanRequest request,
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            return Result.error(ApiCode.USER_NOT_LOGGED_IN);
        }
        return Result.error(
                ApiCode.BAD_REQUEST,
                "This endpoint has been deprecated. Use /v1/payment/subscription-checkout instead.");
    }

    @PostMapping("/downgrade")
    public Result<SubscriptionResult> downgrade(
            @RequestBody ChangePlanRequest request,
            @RequestAttribute(value = "clerkUserId", required = false) String clerkUserId) {
        com.studyagent.service.domain.billing.BillingPricingContext.confirm(
                request.getExpectedCurrency(), request.getExpectedAmountCents(), request.getQuoteVersion());
        return execute(clerkUserId, () -> billingDomainService.downgradeSubscription(clerkUserId, request.getResolvedPlanCode()));
    }

    private Result<SubscriptionResult> execute(String clerkUserId, SubscriptionAction action) {
        if (clerkUserId == null || clerkUserId.isBlank()) {
            return Result.error(ApiCode.USER_NOT_LOGGED_IN);
        }
        try {
            return Result.success(action.execute());
        } catch (BillingDomainException e) {
            if (e.getCode().startsWith("PRICING_")) return PricingErrors.result(e);
            return switch (e.getCode()) {
                case "SUBSCRIPTION_NOT_FOUND" -> Result.error(ApiCode.SUBSCRIPTION_NOT_FOUND);
                case "PAYMENT_PROCESSING" -> Result.error(ApiCode.PAYMENT_PROCESSING);
                case "BILLING_RECORD_NOT_FOUND" -> Result.error(ApiCode.BILLING_RECORD_NOT_FOUND);
                case "BILLING_INVOICE_NOT_AVAILABLE" -> Result.error(ApiCode.BILLING_INVOICE_NOT_AVAILABLE);
                case "STRIPE_NOT_CONFIGURED" -> Result.error(ApiCode.STRIPE_NOT_CONFIGURED);
                case "INVALID_PLAN", "PLAN_PRICE_NOT_CONFIGURED" ->
                        Result.error(ApiCode.INVALID_PLAN, e.getMessage());
                case "UPGRADE_REQUIRES_CHECKOUT" ->
                        Result.error(ApiCode.SUBSCRIPTION_UPGRADE_REQUIRES_CHECKOUT);
                case "INVALID_UPGRADE_TARGET", "INVALID_DOWNGRADE_TARGET", "INVALID_SUBSCRIPTION_ITEMS",
                        "SUBSCRIPTION_STATE_INVALID" ->
                        Result.error(ApiCode.SUBSCRIPTION_STATE_INVALID);
                case "TRIAL_ALREADY_USED" -> Result.error(ApiCode.INTRO_TRIAL_ALREADY_USED);
                case "BASIC_REQUIRES_TRIAL" -> Result.error(ApiCode.BASIC_REQUIRES_TRIAL);
                case "STRIPE_ERROR" -> Result.error(ApiCode.STRIPE_API_ERROR, e.getMessage());
                default -> Result.error(ApiCode.INTERNAL_ERROR, e.getMessage());
            };
        }
    }

    @FunctionalInterface
    private interface SubscriptionAction {
        SubscriptionResult execute();
    }

    @Data
    static class ChangePlanRequest {
        private String expectedCurrency;
        private Integer expectedAmountCents;
        private String quoteVersion;
        @JsonAlias({"targetPlanCode", "newPlanCode", "plan_code", "target_plan_code", "new_plan_code"})
        private String planCode;

        String getResolvedPlanCode() {
            return planCode == null ? null : planCode.trim();
        }
    }
}
