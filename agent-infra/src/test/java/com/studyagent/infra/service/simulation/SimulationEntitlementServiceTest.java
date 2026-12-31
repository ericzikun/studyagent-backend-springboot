package com.studyagent.infra.service.simulation;

import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingPlan;
import com.studyagent.service.domain.billing.SubscriptionResult;
import com.studyagent.service.domain.billing.PaymentRecoveryAccess;
import com.studyagent.service.domain.billing.PaymentRecoveryAccessService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SimulationEntitlementServiceTest {

    private BillingDomainService billing;
    private SimulationPassService passService;
    private SimulationTrialGrantService trialGrantService;
    private PaymentRecoveryAccessService paymentRecoveryAccessService;
    private JdbcTemplate jdbcTemplate;
    private SimulationEntitlementService service;

    @BeforeEach
    void setUp() {
        billing = mock(BillingDomainService.class);
        passService = mock(SimulationPassService.class);
        trialGrantService = mock(SimulationTrialGrantService.class);
        paymentRecoveryAccessService = mock(PaymentRecoveryAccessService.class);
        jdbcTemplate = mock(JdbcTemplate.class);
        service = new SimulationEntitlementService(
                billing, passService, trialGrantService, paymentRecoveryAccessService, jdbcTemplate);
        when(paymentRecoveryAccessService.resolve(anyString(), any())).thenReturn(PaymentRecoveryAccess.none());
        when(billing.isPaidMember(anyString())).thenReturn(false);
        when(billing.getCurrentSubscription(anyString())).thenReturn(null);
        when(passService.access(anyString(), anyBoolean())).thenReturn(
                new SimulationPassService.Access(
                        false, false, true, "simulation_lab_7d", null, 199, "usd", 7, false));
        when(passService.hasActivePass(anyString())).thenReturn(false);
    }

    @Test
    void freeUserGetsOneLifetimeTrialWhenNoSuccessfulLabExists() {
        when(trialGrantService.isUsed("user_free")).thenReturn(false);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("user_free");

        assertTrue(entitlement.canCreate());
        assertFalse(entitlement.previewLocked());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_FREE_TRIAL, entitlement.entitlement());
        assertEquals(1L, entitlement.limit());
        assertEquals(0L, entitlement.used());
    }

    @Test
    void memberUsageCountsAgainstSessionStorageBounds() {
        LocalDateTime sessionStart = LocalDateTime.now().minusDays(2);
        LocalDateTime sessionEnd = sessionStart.plusMonths(1);
        when(billing.isPaidMember("member")).thenReturn(true);
        when(billing.getEffectivePlanOrFree("member")).thenReturn(
                BillingPlan.builder().assignmentQuota(3L).build());
        when(billing.getCurrentSubscription("member")).thenReturn(
                SubscriptionResult.builder()
                        .planCode("pro_monthly")
                        .quotaPeriodStart(sessionStart.atZone(java.time.ZoneId.systemDefault()).withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime())
                        .quotaPeriodEnd(sessionEnd.atZone(java.time.ZoneId.systemDefault()).withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime())
                        .build());
        // Subscription API times are in Shanghai. Session creation uses the JVM clock.
        when(jdbcTemplate.queryForObject(
                anyString(), eq(Long.class), eq("member"),
                eq(sessionStart), eq(sessionEnd)))
                .thenReturn(3L);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("member");

        assertEquals(3L, entitlement.used());
        assertEquals(0L, entitlement.remaining());
        assertFalse(entitlement.canCreate());
    }

    @Test
    void freeUserIsLockedAfterFirstSuccessfulLab() {
        when(trialGrantService.isUsed("user_free")).thenReturn(true);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("user_free");

        assertFalse(entitlement.canCreate());
        assertTrue(entitlement.previewLocked());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_FREE_TRIAL_USED, entitlement.entitlement());
    }

    @Test
    void memberQuotaFollowsAssignmentQuotaAndPeriodUsage() {
        LocalDateTime start = com.studyagent.common.datetime.DateTimeFormats.now().minusDays(2);
        LocalDateTime end = start.plusMonths(1);
        when(billing.isPaidMember("member")).thenReturn(true);
        when(billing.getEffectivePlanOrFree("member")).thenReturn(
                BillingPlan.builder().assignmentQuota(3L).build());
        when(billing.getCurrentSubscription("member")).thenReturn(
                SubscriptionResult.builder()
                        .planCode("pro_monthly")
                        .quotaPeriodStart(start)
                        .quotaPeriodEnd(end)
                        .build());
        when(passService.access(eq("member"), eq(true))).thenReturn(
                new SimulationPassService.Access(
                        true, false, false, "simulation_lab_7d", null, 199, "usd", 7, true));
        when(jdbcTemplate.queryForObject(
                anyString(), eq(Long.class), anyString(),
                any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1L);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("member");

        assertTrue(entitlement.canCreate());
        assertFalse(entitlement.previewLocked());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_MEMBERSHIP, entitlement.entitlement());
        assertEquals(3L, entitlement.limit());
        assertEquals(1L, entitlement.used());
        assertEquals(2L, entitlement.remaining());
    }

    @Test
    void activePassAllowsThreeGenerationsInItsWindow() {        LocalDateTime start = LocalDateTime.now().minusDays(1);
        LocalDateTime end = start.plusDays(7);
        when(passService.hasActivePass("pass_user")).thenReturn(true);
        when(passService.activePassStartedAt("pass_user")).thenReturn(start);
        when(passService.access(eq("pass_user"), eq(false))).thenReturn(
                new SimulationPassService.Access(
                        true, false, true, "simulation_lab_7d",
                        end, 199, "usd", 7, false));
        when(jdbcTemplate.queryForObject(
                anyString(), eq(Long.class), anyString(),
                any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(1L);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("pass_user");

        assertTrue(entitlement.canCreate());
        assertFalse(entitlement.unlimited());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_PASS, entitlement.entitlement());
        assertEquals(3L, entitlement.limit());
        assertEquals(1L, entitlement.used());
        assertEquals(2L, entitlement.remaining());
    }

    @Test
    void membershipSupersedesAnExhaustedActivePass() {
        LocalDateTime start = com.studyagent.common.datetime.DateTimeFormats.now().minusDays(2);
        LocalDateTime end = start.plusMonths(1);
        when(billing.isPaidMember("member_with_pass")).thenReturn(true);
        when(billing.getEffectivePlanOrFree("member_with_pass")).thenReturn(
                BillingPlan.builder().assignmentQuota(16L).build());
        when(billing.getCurrentSubscription("member_with_pass")).thenReturn(
                SubscriptionResult.builder()
                        .planCode("pro_monthly")
                        .quotaPeriodStart(start)
                        .quotaPeriodEnd(end)
                        .build());
        when(passService.hasActivePass("member_with_pass")).thenReturn(true);
        when(passService.activePassStartedAt("member_with_pass")).thenReturn(start.minusDays(1));
        when(passService.access(eq("member_with_pass"), eq(true))).thenReturn(
                new SimulationPassService.Access(
                        true, false, false, "simulation_lab_7d",
                        end, 199, "usd", 7, true));
        when(jdbcTemplate.queryForObject(
                anyString(), eq(Long.class), anyString(),
                any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(3L);

        SimulationEntitlementService.Entitlement entitlement =
                service.resolve("member_with_pass");

        assertTrue(entitlement.canCreate());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_MEMBERSHIP, entitlement.entitlement());
        assertEquals(16L, entitlement.limit());
        assertEquals(13L, entitlement.remaining());
    }

    @Test
    void activeLegacySubscriptionWithoutPlanFallsBackToFreeTrial() {
        // BillingDomainService.isPaidMember only checks status + stripe subscription id,
        // so a legacy free row still looks like a paid member there.
        when(billing.isPaidMember("legacy_free")).thenReturn(true);
        when(billing.getCurrentSubscription("legacy_free")).thenReturn(
                SubscriptionResult.builder()
                        .tier("free")
                        .status("active")
                        .canConsumePaidEntitlements(true)
                        .build());

        SimulationEntitlementService.Entitlement entitlement = service.resolve("legacy_free");

        assertTrue(entitlement.canCreate());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_FREE_TRIAL, entitlement.entitlement());
        assertEquals(1L, entitlement.limit());
        assertEquals(1L, entitlement.remaining());
    }

    @Test
    void memberWithoutStoredPeriodsFallsBackToCurrentMonth() {
        when(billing.isPaidMember("member_no_period")).thenReturn(true);
        when(billing.getEffectivePlanOrFree("member_no_period")).thenReturn(
                BillingPlan.builder().planCode("plus_monthly").assignmentQuota(8L).build());
        when(billing.getCurrentSubscription("member_no_period")).thenReturn(
                SubscriptionResult.builder()
                        .planCode("plus_monthly")
                        .canConsumePaidEntitlements(true)
                        .build());
        when(jdbcTemplate.queryForObject(
                anyString(), eq(Long.class), eq("member_no_period"),
                any(LocalDateTime.class), any(LocalDateTime.class)))
                .thenReturn(2L);

        SimulationEntitlementService.Entitlement entitlement = service.resolve("member_no_period");

        assertEquals(SimulationEntitlementService.ENTITLEMENT_MEMBERSHIP, entitlement.entitlement());
        assertNotNull(entitlement.periodStart());
        assertEquals(1, entitlement.periodStart().getDayOfMonth());
        assertEquals(entitlement.periodStart().plusMonths(1), entitlement.periodEnd());
        assertEquals(8L, entitlement.limit());
        assertEquals(2L, entitlement.used());
        assertEquals(6L, entitlement.remaining());
    }

    @Test
    void paymentRecoveryLockBeatsActivePassAndStopsNewPassPurchase() {
        LocalDateTime passEnd = LocalDateTime.of(2026, 11, 20, 0, 0);
        when(passService.hasActivePass("user_locked")).thenReturn(true);
        when(passService.activePassStartedAt("user_locked")).thenReturn(passEnd.minusDays(7));
        when(passService.access(eq("user_locked"), anyBoolean())).thenReturn(
                new SimulationPassService.Access(
                        true, false, true, "simulation_lab_7d",
                        passEnd, 199, "usd", 7, false));
        when(paymentRecoveryAccessService.resolve(eq("user_locked"), any()))
                .thenReturn(new PaymentRecoveryAccess(true, false, null, null, null));

        SimulationEntitlementService.Entitlement entitlement = service.resolve("user_locked");

        assertFalse(entitlement.canCreate());
        assertTrue(entitlement.previewLocked());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY, entitlement.entitlement());
        assertFalse(entitlement.purchasable());
        assertFalse(entitlement.membershipIncluded());
    }

    @Test
    void paymentRecoveryLockAlsoBeatsActiveMembership() {
        when(billing.isPaidMember("member_locked")).thenReturn(true);
        when(paymentRecoveryAccessService.resolve(eq("member_locked"), any()))
                .thenReturn(new PaymentRecoveryAccess(true, false, null, null, null));

        SimulationEntitlementService.Entitlement entitlement = service.resolve("member_locked");

        assertFalse(entitlement.canCreate());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_PAYMENT_RECOVERY, entitlement.entitlement());
    }

    @Test
    void adminKeepsIndependentAccessWhileRecoveryIsLocked() {
        when(passService.access(eq("user_admin"), anyBoolean())).thenReturn(
                new SimulationPassService.Access(
                        false, true, true, "simulation_lab_7d", null, 199, "usd", 7, false));
        when(paymentRecoveryAccessService.resolve(eq("user_admin"), any()))
                .thenReturn(new PaymentRecoveryAccess(true, false, null, null, null));

        SimulationEntitlementService.Entitlement entitlement = service.resolve("user_admin");

        assertTrue(entitlement.canCreate());
        assertEquals(SimulationEntitlementService.ENTITLEMENT_ADMIN, entitlement.entitlement());
    }

    @Test
    void simulationUsesCurrentAllowanceMonthWithinAPaidYear() {
        var start = com.studyagent.common.datetime.DateTimeFormats.today().withDayOfMonth(1).minusMonths(2).atStartOfDay();
        when(billing.isPaidMember("annual")).thenReturn(true);
        when(billing.getEffectivePlanOrFree("annual")).thenReturn(
                BillingPlan.builder().billingInterval("year").assignmentQuota(3L).build());
        when(billing.getCurrentSubscription("annual")).thenReturn(SubscriptionResult.builder()
                .planCode("basic_yearly").currentPeriodStart(start).currentPeriodEnd(start.plusYears(1))
                .quotaPeriodStart(start).quotaPeriodEnd(start.plusMonths(1)).build());
        var result = service.resolve("annual");
        assertTrue(result.canCreate());
        assertEquals(start.plusMonths(1).plusMonths(1), result.periodStart());
        org.mockito.Mockito.verify(jdbcTemplate).queryForObject(anyString(), eq(Long.class), eq("annual"),
                eq(result.periodStart().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).withZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime()),
                eq(result.periodEnd().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).withZoneSameInstant(java.time.ZoneId.systemDefault()).toLocalDateTime()));
    }

    @Test
    void expiredMembershipCannotHideASeparateValidPass() {
        var now = com.studyagent.common.datetime.DateTimeFormats.now();
        when(billing.isPaidMember("expired")).thenReturn(true);
        when(billing.getCurrentSubscription("expired")).thenReturn(SubscriptionResult.builder()
                .planCode("basic_monthly").currentPeriodStart(now.minusMonths(1)).currentPeriodEnd(now.minusMinutes(1))
                .quotaPeriodStart(now.minusMonths(1)).quotaPeriodEnd(now.plusHours(7)).build());
        when(passService.hasActivePass("expired")).thenReturn(true);
        when(passService.access("expired",true)).thenReturn(new SimulationPassService.Access(
                true, false, false, "simulation_lab_7d", now.plusDays(3), 199, "usd", 7, true));
        var result = service.resolve("expired");
        assertEquals(SimulationEntitlementService.ENTITLEMENT_PASS, result.entitlement());
        assertTrue(result.canCreate());
        assertFalse(result.membershipIncluded());
    }
}
