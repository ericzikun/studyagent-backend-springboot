package com.studyagent.service.domain.payment;

import lombok.Builder;
import lombok.Data;

import java.util.Map;

/**
 * 支付会话状态查询结果
 */
@Data
@Builder
public class SessionStatusResult {
    /** Stripe-owned purchase kind; lets the return page verify the matching entitlement. */
    private String purchaseType;
    private String recoveryId;
    private String orderNo;
    private String targetPlanCode;
    private String sessionId;
    private String status;
    private String paymentStatus;
    private Long amountTotal;
    private String currency;
    private String customerEmail;
    private Long createdAt;
    /** Confirmed payment time, in Unix seconds. Absent when payment cannot be dated. */
    private Long paidAt;
    private String clerkUserId;
}
