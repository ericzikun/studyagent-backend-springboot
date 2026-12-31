package com.studyagent.service.domain.billing;

import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;
import java.util.List;

@Data
@Builder
public class SubscriptionResult {
    /** Null for legacy accounts and while recovery cohorts remain disabled. */
    private PaymentRecoverySummary paymentRecovery;
    private String tier;
    private String planCode;
    /** 当前有效已付周期仍使用旧版正式 Pro 价格；仅供徽章展示，不参与计费或权限。 */
    private Boolean legacyPro;
    private String status;
    private BillingAccessState accessState;
    private Boolean canConsumePaidEntitlements;
    private Boolean canRefreshPlan;
    private Boolean canPurchaseAddon;
    private List<String> availableActions;
    private Boolean isAdmin;
    /** Quota VIP：额度不扣 + 套餐权益无限，无运营后台。 */
    private Boolean isQuotaVip;
    private Integer effectiveMaxFiles;
    private Integer effectiveMaxFollowupEdits;
    private List<String> effectiveAllowedOutputTypes;
    private String stripeCustomerId;
    private String stripeSubscriptionId;
    private String stripeScheduleId;
    private LocalDateTime currentPeriodStart;
    private LocalDateTime currentPeriodEnd;
    /** Internal calendar for rolling annual allowances. API timestamps are already in app time. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private java.time.ZoneId quotaCalendarZone;
    private LocalDateTime quotaPeriodStart;
    private LocalDateTime quotaPeriodEnd;
    private Boolean cancelAtPeriodEnd;
    private String pendingPlanCode;
    private LocalDateTime pendingEffectiveAt;
    /** Nested Basic paid-trial state for frontend {@code basicTrial}. */
    private BasicTrialAccount basicTrial;
    /** 下周期换价预告（rollout 已安排未生效）；legacy 合同为 null。 */
    private NextCyclePriceChange nextCyclePriceChange;
    /**
     * 学习内容库（题库与知识讲解）阅读放行判定：有效付费会员 **或** 未过期的题库通行证。
     * 与 {@link #canConsumePaidEntitlements} 语义分离——通行证不放行任何工具额度、
     * add-on 或输出类型权益。
     */
    private Boolean canReadStudyLibrary;
    /** 题库通行证明细，仅用于展示；放行判定一律以 {@link #canReadStudyLibrary} 为准。 */
    private StudyPassAccount studyPass;
}
