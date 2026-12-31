package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.studyagent.infra.entity.AddonPackageDefEntity;
import com.studyagent.infra.entity.PricingCountryRouteEntity;
import com.studyagent.infra.entity.PricingZoneEntity;
import com.studyagent.infra.entity.PricingZonePriceEntity;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserAiQuotaEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.AiFeatureDefsMapper;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.StudyPassMapper;
import com.studyagent.infra.mapper.StudyPassProductMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserAiQuotaMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.service.PlanQuotaServiceImpl;
import com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.ConvertedYearlyTrialMigrationOutcome;
import com.studyagent.service.domain.billing.IntroTrialPlans;
import com.studyagent.service.domain.billing.PaymentRecoveryAccessService;
import com.studyagent.service.domain.payment.CheckoutSessionResult;
import com.studyagent.service.domain.quota.PlanQuotaService;
import com.studyagent.service.domain.quota.QuotaVipAccessService;
import com.studyagent.service.domain.user.UserRepository;
import com.stripe.exception.InvalidRequestException;
import com.stripe.exception.StripeException;
import com.stripe.model.Customer;
import com.stripe.model.Invoice;
import com.studyagent.infra.service.simulation.SimulationEntitlementService;
import com.studyagent.infra.service.simulation.SimulationPassService;
import com.studyagent.infra.service.simulation.SimulationTrialGrantService;
import com.stripe.model.InvoiceItem;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.model.checkout.Session;
import com.stripe.net.RequestOptions;
import com.stripe.param.CustomerCreateParams;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.SubscriptionScheduleReleaseParams;
import com.stripe.param.SubscriptionScheduleUpdateParams;
import com.stripe.param.SubscriptionUpdateParams;
import com.stripe.param.checkout.SessionCreateParams;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;

@ExtendWith(MockitoExtension.class)
class BillingDomainServiceImplTest {
    @org.junit.jupiter.api.BeforeEach
    void successfulOrderInsert() {
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.insert(any(RechargeOrderEntity.class))).thenReturn(1);
    }

    @BeforeAll
    static void initTableInfo() {
        MybatisPlusTableInfoTestHelper.initTableInfo(RechargeOrderEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(UserSubscriptionEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(SubscriptionPlanEntity.class);
    }

    @Mock
    private SubscriptionPlanMapper subscriptionPlanMapper;
    @Mock
    private AddonPackageDefMapper addonPackageDefMapper;
    @Mock
    private StudyPassProductMapper studyPassProductMapper;
    @Mock
    private StudyPassMapper studyPassMapper;
    @Mock
    private UserSubscriptionMapper userSubscriptionMapper;
    @Mock
    private RechargeOrderMapper rechargeOrderMapper;
    @Mock
    private PlanQuotaService planQuotaService;
    @Mock
    private UserRepository userRepository;
    @Mock
    private QuotaVipAccessService quotaVipAccessService;
    @Mock
    private UserSubscriptionBootstrapService userSubscriptionBootstrapService;

    private final StripePriceGateway regionalPrices = org.mockito.Mockito.mock(StripePriceGateway.class);
    private final BillingRegionalPricingProperties regionalConfiguration = new BillingRegionalPricingProperties();
    private final BillingPricingService regionalPricing = new BillingPricingService(regionalPrices, regionalConfiguration);

    /** 空目录的 zone 选价：全部反查为空，测试走 legacy 路径（区价测试另建 fixture）。 */
    private final ZonePricingSelectionService zonePricing = new ZonePricingSelectionService(
            new ZonePricingCatalog(
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class),
                    60),
            regionalPricing);

    /** account 下周期换价预告默认无安排；区价测试按需 stub。 */
    private final SubscriptionPriceRolloutService rolloutService = org.mockito.Mockito.mock(SubscriptionPriceRolloutService.class);

    @Test
    void missingTestClockKeepsTheAccountReadableAndPaidFactsIntact() {
        var member=stubLegacyProBadgeAccount();member.setPaymentRecoveryId(91L);member.setStatus("trialing");when(userSubscriptionMapper.selectByUser("user_badge")).thenReturn(member);
        var start=LocalDateTime.now().plusDays(14);var end=start.plusMonths(1);member.setCurrentPeriodStart(start);member.setCurrentPeriodEnd(end);
        var roots=org.mockito.Mockito.mock(com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper.class);
        var root=new com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity();root.setId(91L);root.setClerkUserId("user_badge");root.setStripeSubscriptionId(member.getStripeSubscriptionId());root.setStatus("PAID");root.setGrantState("GRANTED");root.setDisplayTier("pro");root.setPlanCode("pro_monthly");root.setEntitlementStartAt(start);root.setEntitlementEndAt(end);root.setContractSnapshot("registered_test_clock_controlled_operation");
        when(roots.selectById(91L)).thenReturn(root);
        var resolver=new PaymentRecoveryAccessServiceImpl(userSubscriptionMapper,roots,org.mockito.Mockito.mock(com.studyagent.infra.mapper.SubscriptionRecoveryActionMapper.class),org.mockito.Mockito.mock(com.studyagent.infra.mapper.SubscriptionRecoveryReplacementMapper.class));
        var service=service();org.springframework.test.util.ReflectionTestUtils.setField(service,"paymentRecoveryAccessService",resolver);
        var result=service.getCurrentSubscription("user_badge");assertEquals("pro",result.getTier());assertEquals("pro_monthly",result.getPlanCode());assertEquals("PAID",result.getPaymentRecovery().state());assertEquals(end,result.getCurrentPeriodEnd());assertEquals(com.studyagent.service.domain.billing.BillingAccessState.SUSPENDED,result.getAccessState());assertFalse(result.getCanConsumePaidEntitlements());assertFalse(result.getCanRefreshPlan());assertFalse(result.getCanPurchaseAddon());
        assertEquals("GRANTED",root.getGrantState());verify(userSubscriptionMapper,never()).updateById(any(UserSubscriptionEntity.class));org.mockito.Mockito.verifyNoInteractions(planQuotaService);
    }

    @Test
    void expiredRecoveryPaidPeriodDoesNotFallBackToTechnicalTrialRights() {
        var current = stubLegacyProBadgeAccount(); current.setStatus("trialing");
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "PAID", false,
                "pro", "pro_monthly", 100L, 100L, 0L, "usd", null, null, null, List.of(), "PENDING", null, null);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_badge", current.getStripeSubscriptionId())).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, false, null, null, summary));
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        assertFalse(service.isPaidMember("user_badge"));
        assertFalse(service.getCurrentSubscription("user_badge").getCanRefreshPlan());
        assertEquals("free", service.getEffectivePlanOrFree("user_badge").getTier());
    }

    @Test
    void lockedRecoveryBlocksAddonQuoteAndActualCheckoutWithTypedData() throws Exception {
        var current = stubLegacyProBadgeAccount(); current.setStatus("past_due");
        when(userSubscriptionMapper.selectByUserForUpdate("user_badge")).thenReturn(current);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "pro", "pro_monthly", 100L, 0L, 100L, "usd", null, null, null, List.of(), null, null, null);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_badge", current.getStripeSubscriptionId())).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, summary));
        var service = service(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        for (Runnable action : List.<Runnable>of(() -> service.getPurchaseQuote("user_badge", "addon", "addon_1"),
                () -> service.createAddonCheckout("user_badge", null, "addon_1", null, null, null))) {
            var error = assertThrows(com.studyagent.common.exception.BusinessException.class, action::run);
            assertEquals(1033, error.getCode());
            var data = (com.studyagent.common.exception.CommercialBlockData) error.getData();
            assertEquals("payment_recovery_required", data.getReasonCode()); assertEquals("91", data.getPaymentRecoveryId());
        }
        org.mockito.Mockito.verifyNoInteractions(addonPackageDefMapper);
    }

    @Test
    void terminalRecoveryHistoryAllowsNormalNewPurchaseDespiteStaleAnchorSync() throws Exception {
        for (String state : List.of("EXPIRED", "CANCELED", "SWITCHED")) {
            for (String anchor : List.of("PENDING", "REVIEW")) {
                var service = historicalRecoveryPurchaseService(state, anchor, null);
                var quote = service.getPurchaseQuote("user_history", "subscription", "pro_monthly");
                assertEquals("subscription", quote.getKind(), state + ":" + anchor);
                var checkout = service.createSubscriptionCheckout("user_history", null, "pro_monthly",
                        "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
                assertTrue(checkout.getSessionId().startsWith("mock_cs_"), state + ":" + anchor);
            }
        }
    }

    @Test
    void terminalHistoryStillBlocksActiveReplacementAndUnknownRecoveryFacts() throws Exception {
        for (String replacementState : List.of("OPEN", "UNKNOWN")) {
            var replacement = new com.studyagent.service.domain.billing.PaymentRecoverySummary.Replacement("order_pending", replacementState, null);
            var service = historicalRecoveryPurchaseService("CANCELED", "REVIEW", replacement);
            assertEquals("PAYMENT_PROCESSING", assertThrows(BillingDomainException.class,
                    () -> service.getPurchaseQuote("user_history", "subscription", "pro_monthly")).getCode());
        }
        var unknown = historicalRecoveryPurchaseService("UNKNOWN", "CONFIRMED", null);
        assertEquals("PAYMENT_PROCESSING", assertThrows(BillingDomainException.class,
                () -> unknown.getPurchaseQuote("user_history", "subscription", "pro_monthly")).getCode());
    }

    @Test
    void currentPaidRecoveryStillBlocksOrdinaryPurchaseUntilRenewalSyncIsConfirmed() throws Exception {
        for (String anchor : List.of("PENDING", "REVIEW")) {
            var service = historicalRecoveryPurchaseService("PAID", anchor, null);
            assertEquals("PAYMENT_PROCESSING", assertThrows(BillingDomainException.class,
                    () -> service.getPurchaseQuote("user_history", "subscription", "pro_monthly")).getCode());
        }
    }

    private BillingDomainServiceImpl historicalRecoveryPurchaseService(String state, String anchor,
            com.studyagent.service.domain.billing.PaymentRecoverySummary.Replacement replacement) throws Exception {
        var current = new UserSubscriptionEntity(); current.setId(91L); current.setClerkUserId("user_history");
        current.setTier("free"); current.setPlanCode("free"); current.setStatus("free"); current.setPaymentRecoveryId(91L);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var formal = plan("pro_monthly", "pro", "month", 7999); formal.setStripePriceId("price_formal_current");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(formal);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", state, false,
                "pro", "pro_monthly", 100L, 100L, 0L, "usd", null, null, null, List.of(), anchor, "OPEN", replacement);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_history", null)).thenReturn(new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, false, null, null, summary));
        var service = service(); setStripeSecretKey(service, "sk_test_xxx"); setBillingCheckoutMockEnabled(service, true);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        return service;
    }

    @Test
    void lockedRecoveryPreservesExistingCancelAndResumeThroughDurablePreferenceAction() throws Exception {
        assertRecoveryCancellationChannel("OPEN_MANUAL", true, false);
    }

    @Test
    void paidSyncRecoveryPreservesCancelAndResumeWithoutChangingSavedPaidPeriod() throws Exception {
        assertRecoveryCancellationChannel("PAID", false, true);
    }

    private void assertRecoveryCancellationChannel(String state, boolean locked, boolean paid) throws Exception {
        var current = stubLegacyProBadgeAccount(); current.setStatus("past_due"); current.setPaymentRecoveryId(91L);
        current.setStripeScheduleId("sub_sched_preserved");
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_badge")).thenReturn(current);
        var start = Instant.now().minusSeconds(60); var end = start.plusSeconds(30 * 86400);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", state, locked,
                "pro", "pro_monthly", 100L, paid ? 100L : 0L, paid ? 0L : 100L, "usd", null, null, null, List.of(), "PENDING", null, null);
        var access = new com.studyagent.service.domain.billing.PaymentRecoveryAccess(locked, paid, paid ? start : null, paid ? end : null, summary);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        org.mockito.Mockito.lenient().when(resolver.resolve("user_badge", "sub_badge")).thenReturn(access);
        org.mockito.Mockito.lenient().when(resolver.resolveForUpdate("user_badge", "sub_badge")).thenReturn(access);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        var transactionManager = org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        var service = new TestBillingDomainService(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "transactionManager", transactionManager);
        var stale = assertThrows(BillingDomainException.class, () -> service.cancelAtPeriodEnd("user_badge", "sub_previous"));
        assertEquals("PAYMENT_PROCESSING", stale.getCode());
        org.mockito.Mockito.verifyNoInteractions(coordinator);
        var result = org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> service.cancelAtPeriodEnd("user_badge", "sub_badge"));
        if (locked) assertEquals(List.of("resolve_payment","cancel_subscription"), result.getAvailableActions());
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> service.resumeSubscription("user_badge", "sub_badge"));
        verify(coordinator).setCancellationPreference("user_badge", 91L, true);
        verify(coordinator).resumeRenewal("user_badge", 91L, "sub_badge");
        org.mockito.Mockito.verifyNoInteractions(transactionManager);
        assertNull(service.releasedScheduleId); assertNull(service.lastSubscriptionUpdateParams);
        assertEquals("sub_sched_preserved", current.getStripeScheduleId()); assertEquals("pro_monthly", current.getPlanCode());
        if (paid) {
            assertEquals(com.studyagent.common.datetime.DateTimeFormats.fromInstant(start), result.getCurrentPeriodStart());
            assertEquals(com.studyagent.common.datetime.DateTimeFormats.fromInstant(end), result.getCurrentPeriodEnd());
        }
    }

    @Test
    void subscriptionMutationUsesCurrentRecoveryReadAfterUserRowLock() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setPlanCode("pro_monthly"); current.setStatus("active");
        when(userSubscriptionMapper.selectByUserForUpdate("user_recovery")).thenReturn(current);
        var formal = plan("pro_monthly", "pro", "month", 7999); formal.setStripePriceId("price_formal_current");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(formal);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        // The plain read still represents the earlier RR snapshot; current read sees the new recovery lock.
        when(resolver.resolveForUpdate("user_recovery", "sub_old")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, null));
        var service = service(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var error = assertThrows(BillingDomainException.class, () -> service.changeSubscription("user_recovery", "pro_monthly"));
        assertEquals("PAYMENT_PROCESSING", error.getCode());
        var order = org.mockito.Mockito.inOrder(userSubscriptionMapper, resolver);
        order.verify(userSubscriptionMapper).selectByUserForUpdate("user_recovery");
        order.verify(resolver).resolveForUpdate("user_recovery", "sub_old");
    }

    @Test
    void replacementRequiresCompleteQuoteWhenRegionalPricingIsDisabled() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setStripeCustomerId("cus_recovery");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var formal = plan("pro_monthly", "pro", "month", 7999); formal.setStripePriceId("price_formal_current");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(formal);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(regionalPrices.retrieve(eq("price_formal_current"),org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(regionalPrice("price_formal_current","month",7999,499));
        when(coordinator.summary("user_recovery",91L)).thenReturn(new com.studyagent.service.domain.billing.PaymentRecoverySummary(
                "91","OPEN_MANUAL",true,"pro","pro_monthly",7999L,0L,7999L,"usd",null,LocalDateTime.now().plusDays(2),null,List.of(),null,null,null));
        // A pending replacement must not weaken the earlier mandatory quote admission.
        org.mockito.Mockito.lenient().when(coordinator.activeReplacement("user_recovery", 91L))
                .thenReturn(new com.studyagent.infra.entity.SubscriptionRecoveryReplacementEntity());
        var service = service(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        var error = assertThrows(com.studyagent.service.domain.billing.BillingPricingException.class,
                () -> service.createRecoveryReplacementCheckout("user_recovery", null,
                        new com.studyagent.service.domain.billing.RecoveryReplacementCheckoutCommand("91", "pro_monthly", null, null, null, null, null, null)));
        assertEquals("PRICING_QUOTE_REQUIRED", error.getCode());
        assertEquals("subscription_replacement", error.getQuote().getKind());
        verify(coordinator, never()).reserveReplacement(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
    }

    @Test
    void recoveryPortalRejectsSubscriptionPauseEvenWhenOtherMethodOnlyFeaturesAreSafe() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setStripeCustomerId("cus_recovery"); current.setPaymentRecoveryId(91L);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        var config = com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"bpc_method\",\"active\":true,\"livemode\":false,\"features\":{\"invoice_history\":{\"enabled\":false},\"subscription_update\":{\"enabled\":false},\"subscription_cancel\":{\"enabled\":false},\"customer_update\":{\"enabled\":false},\"payment_method_update\":{\"enabled\":true},\"subscription_pause\":{\"enabled\":true}}}", com.stripe.model.billingportal.Configuration.class);
        var service = new TestBillingDomainService() {
            @Override com.stripe.model.billingportal.Configuration retrieveStripePortalConfiguration(String id) { return config; }
        };
        var properties = new PaymentRecoveryProperties(); properties.setPortalMethodOnlyConfigurationId("bpc_method");
        setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryProperties", properties);
        var error = assertThrows(BillingDomainException.class,
                () -> service.createRecoveryAwarePortalSession("user_recovery", "http://localhost:3000/account", "payment_method_update"));
        assertEquals("BILLING_INVOICE_NOT_AVAILABLE", error.getCode());
        verify(coordinator, never()).createPortalSession(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any());
    }

    @Test
    void legacyPortalCallerUsesVerifiedMethodOnlyFlowDuringActiveReplacement() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setStripeCustomerId("cus_recovery"); current.setPaymentRecoveryId(91L);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(coordinator.requiresMethodOnlyPortal("user_recovery", 91L)).thenReturn(true);
        when(coordinator.createPortalSession(eq("user_recovery"), eq(91L), eq("manage"), any())).thenReturn(
                com.studyagent.service.domain.billing.BillingPortalSessionResult.builder().url("https://billing.stripe.com/p/recovery").build());
        var config = com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"bpc_method\",\"active\":true,\"livemode\":false,\"features\":{\"invoice_history\":{\"enabled\":false},\"subscription_update\":{\"enabled\":false},\"subscription_cancel\":{\"enabled\":false},\"customer_update\":{\"enabled\":false},\"payment_method_update\":{\"enabled\":true},\"subscription_pause\":{\"enabled\":false}}}", com.stripe.model.billingportal.Configuration.class);
        var service = new TestBillingDomainService() {
            @Override com.stripe.model.billingportal.Configuration retrieveStripePortalConfiguration(String id) { return config; }
        };
        var properties = new PaymentRecoveryProperties(); properties.setPortalMethodOnlyConfigurationId("bpc_method");
        properties.setPortalManagementConfigurationId("bpc_manage");
        setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryProperties", properties);
        assertEquals("https://billing.stripe.com/p/recovery", service.createBillingPortalSession("user_recovery", "http://localhost:3000/account").getUrl());
        var params = ArgumentCaptor.forClass(Map.class);
        verify(coordinator).createPortalSession(eq("user_recovery"), eq(91L), eq("manage"), params.capture());
        assertEquals("bpc_method", params.getValue().get("configuration"));
        assertEquals("cus_recovery", params.getValue().get("customer"));
        assertEquals("payment_method_update", ((Map<?, ?>) params.getValue().get("flow_data")).get("type"));
        assertEquals("http://localhost:3000/account", params.getValue().get("return_url"));
    }

    @Test
    void recoveryPortalNeverFallsBackToOrdinaryPortalWhenRestrictedConfigurationIsMissing() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setStripeCustomerId("cus_recovery"); current.setPaymentRecoveryId(91L);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var service = service(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryProperties", new PaymentRecoveryProperties());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class));
        var error = assertThrows(BillingDomainException.class,
                () -> service.createRecoveryAwarePortalSession("user_recovery", "http://localhost:3000/", "payment_method_update"));
        assertEquals("BILLING_INVOICE_NOT_AVAILABLE", error.getCode());
    }

    @Test
    void replacementCheckoutReservesFrozenSubscriptionParametersAndReturnsSavedOrder() throws Exception {
        var fixture = recoveryCheckoutFixture();
        var service = fixture.service(); var coordinator = fixture.coordinator();
        var savedOrder = fixture.order(); var frozen = fixture.params();
        var result = service.createRecoveryReplacementCheckout("user_recovery", null,
                fixture.command("resume"));
        assertEquals(savedOrder.get().getOrderNo(), result.getOrderNo());
        assertEquals("subscription_replacement", savedOrder.get().getOrderType());
        assertEquals(SessionCreateParams.Mode.SUBSCRIPTION, frozen.get().getMode());
        assertEquals(Boolean.TRUE, frozen.get().getAllowPromotionCodes());
        assertTrue(frozen.get().getExpiresAt() >= Instant.now().plusSeconds(1800).getEpochSecond());
        for (var metadata : List.of(frozen.get().getMetadata(), frozen.get().getSubscriptionData().getMetadata())) {
            assertEquals("subscription_replacement", metadata.get("purchase_type"));
            assertEquals("91", metadata.get("recovery_id")); assertEquals("sub_old", metadata.get("old_subscription_id"));
            assertEquals(result.getOrderNo(), metadata.get("order_no")); assertEquals("user_recovery", metadata.get("clerk_user_id"));
        }
        verify(coordinator).runDueAction(93L);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));

        var active = coordinator.replacement("user_recovery", result.getOrderNo());
        when(coordinator.activeReplacement("user_recovery", 91L)).thenReturn(active);
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(savedOrder.get());
        var resumed = service.createRecoveryReplacementCheckout("user_recovery", null,
                fixture.command("resume"));
        assertEquals(result.getOrderNo(), resumed.getOrderNo()); assertEquals(result.getSessionId(), resumed.getSessionId());
        verify(coordinator, times(1)).reserveReplacement(eq("user_recovery"), eq(91L), any(), any(), any());
        verify(coordinator, times(1)).runDueAction(93L);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"CREATING","PROCESSING","UNKNOWN","OTHER_TARGET"})
    void anUnresolvedOrDifferentReplacementCannotCreateAnotherCheckout(String state) throws Exception {
        var fixture=recoveryCheckoutFixture();var first=fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume"));
        var active=fixture.coordinator().replacement("user_recovery",first.getOrderNo());active.setState("OTHER_TARGET".equals(state)?"OPEN":state);if("OTHER_TARGET".equals(state))active.setTargetPlanCode("pro_yearly");
        when(fixture.coordinator().activeReplacement("user_recovery",91L)).thenReturn(active);
        var error=assertThrows(BillingDomainException.class,()->fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));assertEquals("PAYMENT_PROCESSING",error.getCode());
        verify(fixture.coordinator(),times(1)).reserveReplacement(eq("user_recovery"),eq(91L),any(),any(),any());verify(fixture.coordinator(),times(1)).runDueAction(93L);verify(fixture.coordinator(),never()).requestReplacementExit(anyString(),org.mockito.ArgumentMatchers.anyLong(),anyString());
        var gateway=(SubscriptionRecoveryStripeGateway)org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(),"recoveryStripeGateway");verify(gateway,times(1)).readCheckout("cs_recovery");verify(rechargeOrderMapper,never()).insert(any(RechargeOrderEntity.class));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"open_paid","complete_paid","expired_unpaid"})
    void cachedReplacementOnlyReturnsAUrlAfterFreshProviderConfirmsOpenAndUnpaid(String state) throws Exception {
        var fixture=recoveryCheckoutFixture();var first=fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume"));
        var active=fixture.coordinator().replacement("user_recovery",first.getOrderNo());when(fixture.coordinator().activeReplacement("user_recovery",91L)).thenReturn(active);when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(fixture.order().get());
        var gateway=(SubscriptionRecoveryStripeGateway)org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(),"recoveryStripeGateway");var stale=gateway.readCheckout("cs_recovery");String[] status=state.split("_");stale.setStatus(status[0]);stale.setPaymentStatus(status[1]);when(gateway.readCheckout("cs_recovery")).thenReturn(stale);
        var error=assertThrows(BillingDomainException.class,()->fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));assertEquals("PAYMENT_PROCESSING",error.getCode());
        verify(fixture.coordinator(),times(1)).reserveReplacement(eq("user_recovery"),eq(91L),any(),any(),any());verify(fixture.coordinator(),times(1)).runDueAction(93L);verify(rechargeOrderMapper,never()).insert(any(RechargeOrderEntity.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"amount", "currency", "price", "order", "session", "missing"})
    void conflictingOpenReplacementRequiresRefreshWithoutCreatingOrClosingAPage(String conflict) throws Exception {
        var fixture = recoveryCheckoutFixture();
        var first = fixture.service().createRecoveryReplacementCheckout("user_recovery", null, fixture.command("resume"));
        var active = fixture.coordinator().replacement("user_recovery", first.getOrderNo());
        when(fixture.coordinator().activeReplacement("user_recovery", 91L)).thenReturn(active);
        var gateway = (SubscriptionRecoveryStripeGateway) org.springframework.test.util.ReflectionTestUtils
                .getField(fixture.service(), "recoveryStripeGateway");
        var page = gateway.readCheckout("cs_recovery");
        var order = fixture.order().get();
        switch (conflict) {
            case "amount" -> page.setAmountSubtotal(6999L);
            case "currency" -> page.setCurrency("eur");
            case "price" -> page.getLineItems().getData().get(0).getPrice().setId("price_old");
            case "order" -> order.setOrderNo("different_order");
            case "session" -> page.setId("cs_other");
            case "missing" -> order = null;
        }
        when(gateway.readCheckout("cs_recovery")).thenReturn(page);
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
        var failure = assertThrows(BillingDomainException.class, () ->
                fixture.service().createRecoveryReplacementCheckout("user_recovery", null, fixture.command("resume")));
        assertEquals("PAYMENT_PROCESSING", failure.getCode());
        verify(fixture.coordinator()).reserveReplacement(eq("user_recovery"), eq(91L), any(), any(), any());
        verify(fixture.coordinator()).runDueAction(93L);
        verify(fixture.coordinator(), never()).requestReplacementExit(anyString(), eq(91L), anyString());
    }

    @Test
    void originalInvoicePaidDuringReplacementCreationNeverExposesNewCheckoutUrl() throws Exception {
        var fixture = recoveryCheckoutFixture();
        org.mockito.Mockito.doNothing().doThrow(new BillingDomainException("PAYMENT_PROCESSING", "Old invoice paid"))
                .when(fixture.coordinator()).assertReplacementEligible("user_recovery", 91L);
        var error = assertThrows(BillingDomainException.class, () -> fixture.service().createRecoveryReplacementCheckout("user_recovery", null,
                fixture.command(null)));
        assertEquals("PAYMENT_PROCESSING", error.getCode());
        verify(fixture.coordinator()).requestReplacementExit("user_recovery", 91L, fixture.order().get().getOrderNo());
    }

    private record RecoveryCheckoutFixture(BillingDomainServiceImpl service, SubscriptionPaymentRecoveryService coordinator,
            java.util.concurrent.atomic.AtomicReference<RechargeOrderEntity> order,
            java.util.concurrent.atomic.AtomicReference<SessionCreateParams> params,
            com.studyagent.service.domain.billing.BillingQuote quote) {
        com.studyagent.service.domain.billing.RecoveryReplacementCheckoutCommand command(String resume) {
            return new com.studyagent.service.domain.billing.RecoveryReplacementCheckoutCommand("91", "pro_monthly",
                    "http://localhost:3000/success", "http://localhost:3000/cancel", resume,
                    quote.getQuoteVersion(), quote.getCurrency(), quote.getAmountCents());
        }
    }

    @Test
    void replacementUsesOriginalInvoiceCurrencyAndRejectsStaleUsdConfirmation() throws Exception {
        var fixture = recoveryCheckoutFixture();
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "pro","pro_monthly",18900L,0L,18900L,"hkd",null,LocalDateTime.now().plusDays(2),null,List.of(),null,null,null);
        when(fixture.coordinator().summary("user_recovery",91L)).thenReturn(summary);
        Price price = regionalPrice("price_formal_current","month",7999,499);
        var option = new Price.CurrencyOption(); option.setUnitAmount(12900L);
        price.setCurrencyOptions(java.util.Map.of("hkd",option));
        when(regionalPrices.retrieve(eq("price_formal_current"),org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(price);
        var quote = fixture.service().getRecoveryReplacementQuote("user_recovery","91","pro_monthly");
        assertEquals("hkd",quote.getCurrency());
        assertEquals(12900,quote.getAmountCents());
        assertThrows(com.studyagent.service.domain.billing.BillingPricingException.class, () ->
                fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));
        assertNull(fixture.order().get());
        var command = new com.studyagent.service.domain.billing.RecoveryReplacementCheckoutCommand("91","pro_monthly",
                "http://localhost:3000/success","http://localhost:3000/cancel","resume",
                quote.getQuoteVersion(),quote.getCurrency(),quote.getAmountCents());
        fixture.service().createRecoveryReplacementCheckout("user_recovery", null, command);
        assertEquals("hkd",fixture.params().get().getCurrency());
        assertEquals("hkd",fixture.order().get().getCurrency());
        assertEquals(12900,fixture.order().get().getPriceCents());
    }

    @Test
    void unavailableReplacementCurrencyNeverFallsBackToNewSale() throws Exception {
        var fixture = recoveryCheckoutFixture();
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "pro","pro_monthly",18900L,0L,18900L,"hkd",null,LocalDateTime.now().plusDays(2),null,List.of(),null,null,null);
        when(fixture.coordinator().summary("user_recovery",91L)).thenReturn(summary);
        var failure = assertThrows(BillingDomainException.class, () ->
                fixture.service().getRecoveryReplacementQuote("user_recovery","91","pro_monthly"));
        assertEquals("PRICING_CURRENCY_UNAVAILABLE",failure.getCode());
        assertThrows(BillingDomainException.class, () ->
                fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));
        assertNull(fixture.order().get());
    }

    @Test
    void canceledUncreatedReplacementReportsFailureInsteadOfIndefiniteProcessing() throws Exception {
        var fixture = recoveryCheckoutFixture();
        var rejected = new com.studyagent.infra.entity.SubscriptionRecoveryReplacementEntity();
        rejected.setState("CANCELED");
        when(fixture.coordinator().replacement(eq("user_recovery"),anyString())).thenReturn(rejected);
        var failure = assertThrows(BillingDomainException.class, () ->
                fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));
        assertEquals("STRIPE_ERROR",failure.getCode());
    }

    private RecoveryCheckoutFixture recoveryCheckoutFixture() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old"); current.setStripeCustomerId("cus_recovery");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var formal = plan("pro_monthly", "pro", "month", 7999); formal.setStripePriceId("price_formal_current");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(formal);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        var gateway = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        var savedOrder = new java.util.concurrent.atomic.AtomicReference<RechargeOrderEntity>();
        var frozen = new java.util.concurrent.atomic.AtomicReference<SessionCreateParams>();
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "pro", "pro_monthly", 7999L, 0L, 7999L, "usd", null, LocalDateTime.now().plusDays(2), null, List.of(), null, null, null);
        when(coordinator.summary("user_recovery", 91L)).thenReturn(summary);
        when(regionalPrices.retrieve(eq("price_formal_current"),org.mockito.ArgumentMatchers.anyBoolean()))
                .thenReturn(regionalPrice("price_formal_current","month",7999,499));
        org.mockito.Mockito.lenient().when(coordinator.reserveReplacement(eq("user_recovery"), eq(91L), any(), any(), any())).thenAnswer(call -> {
            savedOrder.set(call.getArgument(2)); frozen.set(call.getArgument(3));
            return new SubscriptionPaymentRecoveryService.ReplacementReservation(91L, 92L, 93L, savedOrder.get().getOrderNo(), call.getArgument(4));
        });
        org.mockito.Mockito.lenient().when(coordinator.replacement(eq("user_recovery"), anyString())).thenAnswer(call -> {
            var replacement = new com.studyagent.infra.entity.SubscriptionRecoveryReplacementEntity();
            replacement.setCheckoutSessionId("cs_recovery"); replacement.setOrderNo(call.getArgument(1));
            replacement.setRecoveryId(91L); replacement.setState("OPEN"); replacement.setTargetPlanCode("pro_monthly");
            return replacement;
        });
        org.mockito.Mockito.lenient().when(gateway.readCheckout("cs_recovery")).thenAnswer(call -> {
            var session = new Session(); session.setId("cs_recovery"); session.setUrl("https://checkout.stripe.com/c/recovery");
            session.setStatus("open"); session.setPaymentStatus("unpaid"); session.setCustomer("cus_recovery");
            session.setClientReferenceId("user_recovery"); session.setCurrency(savedOrder.get().getCurrency()); session.setAmountSubtotal(savedOrder.get().getPriceCents().longValue()); session.setAmountTotal(session.getAmountSubtotal()-1000L);
            session.setExpiresAt(frozen.get().getExpiresAt()); session.setMetadata(frozen.get().getMetadata());
            var item = new com.stripe.model.LineItem(); item.setQuantity(1L); var price = new Price(); price.setId(formal.getStripePriceId()); item.setPrice(price);
            var items = new com.stripe.model.LineItemCollection(); items.setData(List.of(item)); session.setLineItems(items);
            return session;
        });
        var service = service(); setStripeSecretKey(service, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "recoveryStripeGateway", gateway);
        return new RecoveryCheckoutFixture(service, coordinator, savedOrder, frozen,
                service.getRecoveryReplacementQuote("user_recovery", "91", "pro_monthly"));
    }

    @Test
    void recoveryReplacementQuoteAllowsSameFormalTierAndBindsRootToSignature() throws Exception {
        var current = new UserSubscriptionEntity(); current.setClerkUserId("user_recovery");
        current.setStripeSubscriptionId("sub_old");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        var formal = plan("pro_monthly", "pro", "month", 7999); formal.setStripePriceId("price_formal_current");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(formal);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        when(regionalPrices.retrieve("price_formal_current",false)).thenReturn(regionalPrice("price_formal_current","month",7999,499));
        when(coordinator.summary(eq("user_recovery"),org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call ->
                new com.studyagent.service.domain.billing.PaymentRecoverySummary(call.getArgument(1).toString(), "OPEN_MANUAL", true,
                        "pro","pro_monthly",7999L,0L,7999L,"usd",null,LocalDateTime.now().plusDays(2),null,List.of(),null,null,null));
        var quote = service.getRecoveryReplacementQuote("user_recovery", "91", "pro_monthly");
        var other = service.getRecoveryReplacementQuote("user_recovery", "92", "pro_monthly");
        assertEquals("subscription_replacement", quote.getKind());
        assertEquals(7999, quote.getAmountCents());
        assertNotEquals(quote.getQuoteVersion(), other.getQuoteVersion());
        verify(coordinator).assertReplacementEligible("user_recovery", 91L);
    }

    @Test
    void recoveryReplacementRejectsIntroTrialSkuBeforeAnyReservation() {
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan("pro_trial_to_monthly", "pro", "month", 299));
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryService", coordinator);
        var error = assertThrows(BillingDomainException.class, () -> service.getRecoveryReplacementQuote("user_recovery", "91", "pro_trial_to_monthly"));
        assertEquals("PRICING_NOT_ELIGIBLE", error.getCode());
        verify(coordinator, never()).reserveReplacement(any(), org.mockito.ArgumentMatchers.anyLong(), any(), any(), any());
    }

    @Test
    void lockedRecoveryOverridesLegacyGraceAndPreservesFormalDisplayPlan() {
        var member = stubLegacyProBadgeAccount();
        member.setPlanCode("pro_trial_to_monthly");
        member.setStatus("past_due");
        member.setGraceEndAt(LocalDateTime.now().plusDays(3));
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "pro", "pro_monthly", 100L, 0L, 100L, "usd", null, null, null, List.of(), null, null, null);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_badge", member.getStripeSubscriptionId())).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, summary));
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var result = service.getCurrentSubscription("user_badge");
        assertEquals(com.studyagent.service.domain.billing.BillingAccessState.SUSPENDED, result.getAccessState());
        assertFalse(result.getCanConsumePaidEntitlements());
        assertFalse(result.getCanRefreshPlan());
        assertFalse(result.getCanPurchaseAddon());
        assertEquals("pro_monthly", result.getPlanCode());
        assertEquals(summary, result.getPaymentRecovery());
        assertFalse(service.isPaidMember("user_badge"));
    }

    @Test
    void recoveredPaidCycleSurvivesTechnicalCancellationAndKeepsFullPeriod() {
        var member = stubLegacyProBadgeAccount();
        member.setStatus("canceled");
        var start = Instant.now().minusSeconds(60);
        var end = start.plusSeconds(30 * 86400);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "PAID", false,
                "pro", "pro_monthly", 100L, 100L, 0L, "usd", null, null, null, List.of(), "PENDING", null, null);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_badge", member.getStripeSubscriptionId())).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, true, start, end, summary));
        var service = service();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        var result = service.getCurrentSubscription("user_badge");
        assertEquals("canceled", result.getStatus());
        assertTrue(result.getCanConsumePaidEntitlements());
        assertTrue(result.getCanRefreshPlan());
        assertTrue(result.getCanPurchaseAddon());
        assertEquals(com.studyagent.common.datetime.DateTimeFormats.fromInstant(start), result.getCurrentPeriodStart());
        assertEquals(com.studyagent.common.datetime.DateTimeFormats.fromInstant(end), result.getCurrentPeriodEnd());
        assertTrue(service.isPaidMember("user_badge"));
        assertEquals("pro", service.getEffectivePlanOrFree("user_badge").getTier());
    }

    @Test
    void legacyProBadgeSurvivesCycleSelectionCancellationAndScheduledPriceChange() {
        UserSubscriptionEntity member = stubLegacyProBadgeAccount();
        var change = com.studyagent.service.domain.billing.NextCyclePriceChange.builder()
                .targetVersion("regional-new").effectiveAt(member.getCurrentPeriodEnd()).build();
        when(rolloutService.scheduledChangeFor("user_badge", "sub_badge"))
                .thenReturn(java.util.Optional.of(change));
        member.setCancelAtPeriodEnd(true);
        member.setPendingPlanCode("basic_monthly");
        for (String code : List.of("pro_monthly", "pro_yearly")) {
            member.setPlanCode(code);
            var result = service().getCurrentSubscription("user_badge");
            assertEquals(Boolean.TRUE, result.getLegacyPro(), code);
            assertEquals(change, result.getNextCyclePriceChange());
        }
    }

    @Test
    void legacyProBadgeTracksActualContractVersionAndRejectsIncompletePricing() {
        UserSubscriptionEntity member = stubLegacyProBadgeAccount();
        member.setPricingZone("Z040");
        member.setPriceVersion("legacy");
        assertEquals(Boolean.TRUE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setPriceVersion("regional-new");
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setPriceVersion(null);
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setPricingZone(null);
        member.setPriceVersion("regional-new");
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
    }

    @Test
    void otherTiersAndProTrialsDoNotKeepLegacyProBadge() {
        UserSubscriptionEntity member = stubLegacyProBadgeAccount();
        for (String tier : List.of("basic", "plus")) {
            member.setTier(tier);
            member.setPlanCode(tier + "_monthly");
            assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro(), tier);
        }
        member.setTier("pro");
        member.setPlanCode("pro_trial_to_monthly");
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setPlanCode("pro_monthly");
        member.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setSubscriptionPhase(IntroTrialPlans.PHASE_STANDARD);
        member.setStatus("trialing");
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
    }

    @Test
    void expiredUnpaidAndIncompleteContractsDoNotKeepLegacyProBadge() {
        UserSubscriptionEntity member = stubLegacyProBadgeAccount();
        for (String status : List.of("canceled", "lapsed", "free", "incomplete", "unpaid", "paused", "past_due")) {
            member.setStatus(status);
            assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro(), status);
        }
        member.setStatus("active");
        member.setCurrentPeriodEnd(LocalDateTime.now().minusSeconds(1));
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setCurrentPeriodEnd(null);
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setCurrentPeriodEnd(LocalDateTime.now().plusDays(1));
        member.setCurrentPeriodStart(LocalDateTime.now().plusHours(1));
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setCurrentPeriodStart(null);
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
        member.setCurrentPeriodStart(LocalDateTime.now().minusDays(1));
        member.setStripeSubscriptionId(null);
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
    }

    @Test
    void absentSubscriptionExplicitlyHasNoLegacyProBadge() {
        assertEquals(Boolean.FALSE, service().getCurrentSubscription("user_badge").getLegacyPro());
    }

    private UserSubscriptionEntity stubLegacyProBadgeAccount() {
        UserSubscriptionEntity member = new UserSubscriptionEntity();
        member.setClerkUserId("user_badge");
        member.setTier("pro");
        member.setPlanCode("pro_monthly");
        member.setStatus("active");
        member.setStripeSubscriptionId("sub_badge");
        member.setCurrentPeriodStart(LocalDateTime.now().minusDays(1));
        member.setCurrentPeriodEnd(LocalDateTime.now().plusDays(29));
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(member);
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenAnswer(call -> {
            SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
            plan.setPlanCode(member.getPlanCode());
            plan.setTier(member.getTier());
            plan.setAllowedOutputTypes("[\"writing\"]");
            return plan;
        });
        return member;
    }

    @Test
    void getCatalogMapsActivePlansAndAddons() {
        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_monthly");
        plan.setTier("basic");
        plan.setBillingInterval("month");
        plan.setStripePriceId("price_basic");
        plan.setPriceCents(1999);
        plan.setCurrency("usd");
        plan.setAssignmentQuota(3L);
        plan.setDetectionQuota(3L);
        plan.setHumanizerQuota(2L);

        AddonPackageDefEntity addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_assignment_3");
        addon.setFeatureCode("task_create");
        addon.setStripePriceId("price_addon");
        addon.setQuotaAmount(3L);
        addon.setValidityMonths(2);
        addon.setPriceCents(999);
        addon.setCurrency("usd");

        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of(plan));
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addon));

        BillingDomainServiceImpl service = service();
        var result = service.getCatalog();

        assertEquals("basic_monthly", result.getPlans().get(0).getPlanCode());
        assertEquals(3L, result.getPlans().get(0).getAssignmentQuota());
        assertEquals("time", result.getPlans().get(0).getAssignmentQuotaUnit());
        assertEquals("words", result.getPlans().get(0).getDetectionQuotaUnit());
        assertEquals("words", result.getPlans().get(0).getHumanizerQuotaUnit());
        assertEquals("addon_assignment_3", result.getAddons().get(0).getAddonCode());
        assertEquals(2, result.getAddons().get(0).getValidityMonths());
        assertEquals("time", result.getAddons().get(0).getQuotaUnit());
    }

    @Test
    void getCatalogTreatsManualSubscriptionAsNonStripeContract() {
        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_monthly");
        plan.setTier("basic");
        plan.setBillingInterval("month");
        plan.setStripePriceId("price_basic");
        plan.setPriceCents(1999);
        plan.setCurrency("usd");
        plan.setAssignmentQuota(3L);
        plan.setDetectionQuota(3L);
        plan.setHumanizerQuota(2L);

        AddonPackageDefEntity addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_assignment_3");
        addon.setFeatureCode("task_create");
        addon.setStripePriceId("price_addon");
        addon.setQuotaAmount(3L);
        addon.setValidityMonths(2);
        addon.setPriceCents(999);
        addon.setCurrency("usd");

        UserSubscriptionEntity manual = new UserSubscriptionEntity();
        manual.setClerkUserId("user_manual");
        manual.setPlanCode("pro_monthly");
        manual.setTier("pro");
        manual.setStatus("active");
        manual.setStripeSubscriptionId("manual_sub_pro_user_manual");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(manual);
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of(plan));
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of(addon));

        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("HK")) {
            com.studyagent.service.domain.billing.BillingPricingContext.identify("user_manual");
            var result = service().getCatalog();
            assertEquals(1, result.getPlans().size());
            assertEquals("basic_monthly", result.getPlans().get(0).getPlanCode());
        }
    }

    @Test
    void catalogStudyPassPricesFromZoneRegistry() throws Exception {
        // 区价开启后 legacy Study Pass 行（day/30）不再满足 month 校验；
        // 目录必须与下单同源，走区绑定价格。
        regionalConfiguration.setEnabled(true);
        var zoneMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class);
        var routeMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class);
        var priceMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class);
        var aliasMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class);
        when(zoneMapper.selectList(any())).thenReturn(List.of(zoneRow("Z090", "SG", true)));
        var sgRoute = routeRow("SG", "Z090");
        sgRoute.setCurrency("sgd");
        when(routeMapper.selectList(any())).thenReturn(List.of(sgRoute));
        var passBinding = monthlyBinding("Z090", "price_z090_study");
        passBinding.setSkuCode("study_pass_subscription_30d");
        passBinding.setSkuKind("study_pass");
        passBinding.setStripeProductId(null);
        passBinding.setCurrencyAmounts("{\"sgd\":{\"amountMinor\":89}}");
        when(priceMapper.selectList(any())).thenReturn(List.of(passBinding));
        when(aliasMapper.selectList(any())).thenReturn(List.of());
        var zonedPricing = new ZonePricingSelectionService(
                new ZonePricingCatalog(zoneMapper, routeMapper, priceMapper, aliasMapper, 60), regionalPricing);
        var service = new BillingDomainServiceImpl(
                subscriptionPlanMapper, addonPackageDefMapper, studyPassProductMapper, studyPassMapper,
                userSubscriptionMapper, rechargeOrderMapper, planQuotaService, userRepository,
                quotaVipAccessService, userSubscriptionBootstrapService,
                regionalPricing, zonedPricing, rolloutService,
                org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class));

        var legacyPass = new com.studyagent.infra.entity.StudyPassProductEntity();
        legacyPass.setPassCode("study_pass_subscription_30d");
        legacyPass.setStripePriceId("price_legacy_study");
        legacyPass.setStripeProductId("prod_VJqvMKubYOnfWS");
        legacyPass.setPriceCents(99);
        legacyPass.setCurrency("usd");
        legacyPass.setBillingType("subscription");
        legacyPass.setValidityDays(30);
        legacyPass.setDisplayOrder(5);
        legacyPass.setIsActive(true);
        when(studyPassProductMapper.selectList(any(Wrapper.class))).thenReturn(List.of(legacyPass));
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        var price = new com.stripe.model.Price();
        price.setId("price_z090_study");
        price.setCurrency("sgd");
        price.setUnitAmount(89L);
        price.setActive(true);
        price.setLivemode(false);
        var recurring = new com.stripe.model.Price.Recurring();
        recurring.setInterval("month");
        recurring.setIntervalCount(1L);
        price.setRecurring(recurring);
        when(regionalPrices.retrieve("price_z090_study", false)).thenReturn(price);

        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("SG")) {
            assertTrue(zonedPricing.newPurchaseSelection(
                    "study_pass_subscription_30d", ZonePricingSelectionService.KIND_STUDY_PASS).isPresent());
            var catalog = service.getCatalog();
            assertNotNull(catalog.getStudyPass());
            assertEquals("study_pass_subscription_30d", catalog.getStudyPass().getPassCode());
            assertEquals(89, catalog.getStudyPass().getPriceCents());
            assertEquals("sgd", catalog.getStudyPass().getCurrency());
        }
    }

    @Test
    void getCatalogSellsSubscriptionProTrialsAndHidesHistoricalTrials() {
        SubscriptionPlanEntity proTrialMonthly = new SubscriptionPlanEntity();
        proTrialMonthly.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        proTrialMonthly.setTier("pro");
        proTrialMonthly.setBillingInterval("month");
        proTrialMonthly.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        proTrialMonthly.setConvertsToPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        proTrialMonthly.setTrialDays(7);

        SubscriptionPlanEntity proTrialYearly = new SubscriptionPlanEntity();
        proTrialYearly.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_YEARLY);
        proTrialYearly.setTier("pro");
        proTrialYearly.setBillingInterval("year");
        proTrialYearly.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        proTrialYearly.setConvertsToPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_YEARLY);
        proTrialYearly.setTrialDays(7);

        SubscriptionPlanEntity onceRetired = new SubscriptionPlanEntity();
        onceRetired.setPlanCode(IntroTrialPlans.PRO_TRIAL_ONCE_PLAN_CODE);
        onceRetired.setTier("pro");
        onceRetired.setBillingInterval("once");
        onceRetired.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        onceRetired.setConvertsToPlanCode(null);
        onceRetired.setTrialDays(7);

        SubscriptionPlanEntity monthlyTrial = new SubscriptionPlanEntity();
        monthlyTrial.setPlanCode(IntroTrialPlans.TRIAL_PLAN_CODE_MONTHLY);
        monthlyTrial.setTier("basic");
        monthlyTrial.setBillingInterval("month");
        monthlyTrial.setOfferKind(IntroTrialPlans.OFFER_KIND_BASIC_PAID_TRIAL);
        monthlyTrial.setConvertsToPlanCode(IntroTrialPlans.CONVERSION_PLAN_CODE_MONTHLY);
        monthlyTrial.setTrialDays(7);

        when(subscriptionPlanMapper.selectList(any(Wrapper.class)))
                 .thenReturn(List.of(proTrialMonthly, proTrialYearly, onceRetired, monthlyTrial));
        for (var offer : List.of(proTrialMonthly, proTrialYearly, onceRetired, monthlyTrial)) {
            offer.setPriceCents(299); offer.setCurrency("usd");
        }
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        var result = service().getCatalog();

        assertEquals(1, result.getPlans().size());
        assertEquals(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY, result.getPlans().get(0).getPlanCode());
        assertEquals(
                IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY,
                result.getPlans().get(0).getConvertsToPlanCode());

    }

    @Test
    void testVariantHidesTrialAndBlocksQuoteAndCheckoutWhileControlRetainsIt() throws Exception {
        final String trialCode = IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY;
        var trial = plan(trialCode, "pro", "month", 299);
        trial.setStripePriceId("price_trial_fixture");
        trial.setIsActive(true);
        trial.setCurrency("usd");
        trial.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        trial.setTrialDays(7);
        trial.setConvertsToPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        var formal = plan("pro_monthly", "pro", "month", 1999);
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trial, formal));
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial);

        var billing = service();
        setStripeSecretKey(billing, "sk_test_fixture");
        setBillingCheckoutMockEnabled(billing, true);
        var experiment = org.mockito.Mockito.mock(ProTrialExperiment.class);
        var timestamp = java.time.Instant.parse("2026-12-10T00:00:00Z");
        when(experiment.assignmentFor("user_a"))
                .thenReturn(new ProTrialExperiment.Assignment("pro-trial", "control", "initial", timestamp));
        when(experiment.assignmentFor("user_b"))
                .thenReturn(new ProTrialExperiment.Assignment("pro-trial", "test", "initial", timestamp));
        billing.setProTrialExperiment(experiment);

        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open(null)) {
            com.studyagent.service.domain.billing.BillingPricingContext.identify("user_a");
            var control = billing.getCatalog();
            assertEquals("control", control.getExperimentVariant());
            assertTrue(control.getPlans().stream().anyMatch(offer -> trialCode.equals(offer.getPlanCode())));

            com.studyagent.service.domain.billing.BillingPricingContext.identify("user_b");
            var test = billing.getCatalog();
            assertEquals("test", test.getExperimentVariant());
            assertEquals(List.of("pro_monthly"), test.getPlans().stream().map(offer -> offer.getPlanCode()).toList());
            assertEquals("INVALID_PLAN", assertThrows(BillingDomainException.class,
                    () -> billing.getPurchaseQuote("user_b", "subscription", trialCode)).getCode());
            assertEquals("INVALID_PLAN", assertThrows(BillingDomainException.class,
                    () -> billing.createSubscriptionCheckout("user_b", null, trialCode, null, null, null)).getCode());
        }
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void isPaidMemberOnlyAcceptsEffectivePaidStatuses() {
        UserSubscriptionEntity active = new UserSubscriptionEntity();
        active.setStripeSubscriptionId("sub_123");
        active.setStatus("active");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(active);

        BillingDomainServiceImpl service = service();
        assertTrue(service.isPaidMember("user_1"));

        active.setStatus("past_due");
        assertFalse(service.isPaidMember("user_1"));
    }

    @Test
    void getEffectivePlanOrFreeReturnsActualPlanForActiveSubscription() {
        UserSubscriptionEntity active = new UserSubscriptionEntity();
        active.setStatus("active");
        active.setPlanCode("pro_monthly");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly");
        plan.setTier("pro");
        plan.setBillingInterval("month");
        plan.setStripePriceId("price_pro_monthly");
        plan.setAssignmentQuota(20L);
        plan.setDetectionQuota(10L);
        plan.setHumanizerQuota(5L);
        plan.setMaxFiles(12);
        plan.setMaxFollowupEdits(8);
        plan.setAllowedOutputTypes("[\"writing\",\"ppt\"]");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(active);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);

        BillingDomainServiceImpl service = service();
        var result = service.getEffectivePlanOrFree("user_1");

        assertEquals("pro_monthly", result.getPlanCode());
        assertEquals("pro", result.getTier());
        assertEquals("[\"writing\",\"ppt\"]", result.getAllowedOutputTypes());
        assertEquals(12, result.getMaxFiles());
    }

    @Test
    void getEffectivePlanOrFreeReturnsActualPlanForTrialingSubscription() {
        UserSubscriptionEntity active = new UserSubscriptionEntity();
        active.setStatus("trialing");
        active.setPlanCode("plus_legacy");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_legacy");
        plan.setTier("plus");
        plan.setBillingInterval("month");
        plan.setIsActive(false);
        plan.setStripePriceId(null);
        plan.setAssignmentQuota(8L);
        plan.setDetectionQuota(4L);
        plan.setHumanizerQuota(2L);
        plan.setMaxFiles(6);
        plan.setMaxFollowupEdits(5);
        plan.setAllowedOutputTypes("[\"writing\",\"slides\"]");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(active);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);

        BillingDomainServiceImpl service = service();
        var result = service.getEffectivePlanOrFree("user_trialing");

        assertEquals("plus_legacy", result.getPlanCode());
        assertEquals("plus", result.getTier());
        assertEquals("[\"writing\",\"slides\"]", result.getAllowedOutputTypes());
        assertEquals(6, result.getMaxFiles());
    }

    @Test
    void getEffectivePlanOrFreeReturnsSyntheticFreePlanWhenNoActiveSubscription() {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(null);

        BillingDomainServiceImpl service = service();
        var result = service.getEffectivePlanOrFree("user_2");

        assertEquals("free", result.getPlanCode());
        assertEquals("free", result.getTier());
        assertEquals("none", result.getBillingInterval());
        assertEquals(1L, result.getAssignmentQuota());
        assertEquals(3000L, result.getDetectionQuota());
        assertEquals(1000L, result.getHumanizerQuota());
        assertEquals("words", result.getDetectionQuotaUnit());
        assertEquals("words", result.getHumanizerQuotaUnit());
        assertEquals(3, result.getMaxFiles());
        assertEquals(3, result.getMaxFollowupEdits());
        assertEquals("[\"writing\"]", result.getAllowedOutputTypes());
    }

    @Test
    void getEffectivePlanOrFreeReturnsSyntheticFreePlanForPastDueSubscription() {
        UserSubscriptionEntity active = new UserSubscriptionEntity();
        active.setStatus("past_due");
        active.setPlanCode("pro_monthly");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(active);

        BillingDomainServiceImpl service = service();
        var result = service.getEffectivePlanOrFree("user_3");

        assertEquals("free", result.getPlanCode());
        assertEquals("free", result.getTier());
        assertEquals(3, result.getMaxFiles());
    }

    @Test
    void resolveCheckoutSuccessUrl_appendsResumeToken() {
        BillingDomainServiceImpl service = service();

        assertEquals(
                "http://localhost:3001/payment-success?resumeToken=resume_tok_1&session_id={CHECKOUT_SESSION_ID}",
                service.resolveCheckoutSuccessUrl("http://localhost:3001/payment-success", "resume_tok_1"));
        assertEquals(
                "http://localhost:3001/payment-success?foo=bar&resumeToken=resume_tok_1&session_id={CHECKOUT_SESSION_ID}",
                service.resolveCheckoutSuccessUrl("http://localhost:3001/payment-success?foo=bar", "resume_tok_1"));
    }

    @Test
    @DisplayName("Downgrade schedule create params should not carry metadata when from_subscription is used")
    void buildDowngradeScheduleCreateParamsDoesNotIncludeMetadata() {
        var params = BillingDomainServiceImpl.buildDowngradeScheduleCreateParams("sub_123");

        assertEquals("sub_123", params.getFromSubscription());
        assertNull(params.getMetadata());
    }

    @Test
    void buildDowngradeScheduleUpdateParamsIncludesMetadataAndPhases() {
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setPlanCode("free");
        targetPlan.setStripePriceId("price_free");

        var params = BillingDomainServiceImpl.buildDowngradeScheduleUpdateParams(
                "user_1",
                targetPlan,
                100L,
                200L,
                "price_current",
                2L);

        assertEquals(SubscriptionScheduleUpdateParams.EndBehavior.RELEASE, params.getEndBehavior());
        assertEquals(SubscriptionScheduleUpdateParams.ProrationBehavior.NONE, params.getProrationBehavior());
        assertEquals(2, params.getPhases().size());
        assertEquals(Map.of(
                "clerk_user_id", "user_1",
                "pending_plan_code", "free",
                "change_type", "downgrade"), params.getMetadata());
    }

    @Test
    void downgradeSubscriptionPreservesActiveTrialEndOnCurrentPhaseOnly() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_trial_preserve", "pro_monthly", "pro");
        current.setCurrentPeriodStart(LocalDateTime.ofInstant(Instant.ofEpochSecond(start), java.time.ZoneOffset.UTC));
        current.setCurrentPeriodEnd(LocalDateTime.ofInstant(Instant.ofEpochSecond(end), java.time.ZoneOffset.UTC));
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_trial_preserve", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        service.downgradeSubscription("user_1", "basic_monthly");

        var phases = service.lastScheduleUpdateParams.getPhases();
        assertEquals(2, phases.size());
        assertEquals(Long.valueOf(start), phases.get(0).getStartDate());
        assertEquals(Long.valueOf(end), phases.get(0).getEndDate());
        assertEquals("hkd", phases.get(0).getCurrency());
        assertEquals(Long.valueOf(trialEnd), phases.get(0).getTrialEnd());
        assertEquals("price_pro_monthly", phases.get(0).getItems().get(0).getPrice());
        assertEquals(1L, phases.get(0).getItems().get(0).getQuantity());
        assertEquals(Long.valueOf(end), phases.get(1).getStartDate());
        assertEquals("price_basic_monthly", phases.get(1).getItems().get(0).getPrice());
        assertNull(phases.get(1).getTrialEnd());
        assertNotNull(service.lastScheduleUpdateOptions);
        assertTrue(service.lastScheduleUpdateOptions.getIdempotencyKey().contains(":v3:"));
    }

    @Test
    void downgradeSubscriptionDoesNotAddTrialEndWhenSubscriptionHasNone() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_no_trial", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_no_trial", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        service.downgradeSubscription("user_1", "basic_monthly");

        var phases = service.lastScheduleUpdateParams.getPhases();
        assertNull(phases.get(0).getTrialEnd());
        assertNull(phases.get(1).getTrialEnd());
    }

    @Test
    void downgradeSubscriptionDoesNotReviveEndedTrial() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 30L * 86400;
        long end = now + 5L * 86400;
        long endedTrial = now - 3600;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_ended_trial", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_ended_trial", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(endedTrial);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        service.downgradeSubscription("user_1", "basic_monthly");

        assertNull(service.lastScheduleUpdateParams.getPhases().get(0).getTrialEnd());
        assertNull(service.lastScheduleUpdateParams.getPhases().get(1).getTrialEnd());
    }

    @Test
    void downgradeSubscriptionRejectsTrialingSubscriptionWithoutConfirmableTrialEndBeforeAnyWrite() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 5L * 86400;
        long end = now + 25L * 86400;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_trialing_missing", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_trialing_missing", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("trialing");
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(0, service.createdSchedules);
        assertEquals(0, service.scheduleUpdateAttempts);
    }

    @Test
    void downgradeSubscriptionRejectsExistingPhaseConflictBeforeReleasingSchedule() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 5L * 86400;
        long end = now + 25L * 86400;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_phase_conflict", "pro_monthly", "pro");
        current.setStripeScheduleId("sub_sched_old");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_phase_conflict", "sub_sched_old", "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        service.subscriptionToRetrieve = subscription;
        service.existingScheduleToRetrieve = scheduleWithPhases("sub_sched_old",
                phase(start, end - 3600, "price_pro_monthly", 1L, null));
        service.replacementScheduleToCreate = schedule("sub_sched_new");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(0, service.createdSchedules);
        assertEquals(0, service.scheduleUpdateAttempts);
    }

    @Test
    void downgradeSubscriptionTimeoutWithRemoteAppliedSucceedsAfterReadbackWithoutReleaseOrSecondUpdate() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_timeout_applied", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_timeout_applied", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        service.applyScheduleUpdateBeforeFailure = true;

        var result = service.downgradeSubscription("user_1", "basic_monthly");

        assertEquals("basic_monthly", result.getPendingPlanCode());
        assertEquals("sub_sched_new", result.getStripeScheduleId());
        assertNull(service.releasedScheduleId);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertEquals(0, service.updatedSchedules);
    }

    @Test
    void downgradeSubscriptionTimeoutWithUnreadableResultReportsPendingVerificationWithoutRelease() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_timeout_unknown", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_timeout_unknown", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        service.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("readback timeout");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("PAYMENT_PROCESSING", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertNull(current.getPendingPlanCode());
        assertNull(current.getStripeScheduleId());
    }

    @Test
    void downgradeRetryAfterUnknownResultReusesRemoteScheduleWithoutReleaseOrSecondUpdate() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;
        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_timeout_unknown", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_timeout_unknown", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        service.applyScheduleUpdateBeforeFailure = true;
        service.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("readback timeout");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));
        assertEquals("PAYMENT_PROCESSING", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertNull(current.getPendingPlanCode());

        service.scheduleRetrieveFailure = null;
        service.scheduleUpdateFailure = null;
        subscription.setSchedule("sub_sched_new");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        var result = service.downgradeSubscription("user_1", "basic_monthly");

        assertEquals("basic_monthly", result.getPendingPlanCode());
        assertEquals("sub_sched_new", result.getStripeScheduleId());
        assertNull(service.releasedScheduleId);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertEquals(1, service.createdSchedules);
    }

    @Test
    void downgradeRetryWithDifferentTargetConflictsWithoutReleaseOrUpdate() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;
        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_retry_diff", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity plusPlan = plan("plus_monthly", "plus", "month", 3999);
        plusPlan.setCurrency("hkd");
        plusPlan.setStripePriceId("price_plus_monthly");
        plusPlan.setIsActive(true);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plusPlan, currentPlan);
        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_retry_diff", "sub_sched_new", "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.existingScheduleToRetrieve = scheduleWithPhases("sub_sched_new",
                phase(start, end, "price_pro_monthly", 1L, trialEnd),
                phase(end, end + 30 * 86400, "price_basic_monthly", 1L, null));

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "plus_monthly"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(0, service.scheduleUpdateAttempts);
        assertEquals(0, service.createdSchedules);
        assertNull(current.getPendingPlanCode());
    }

    @Test
    void downgradeRetryFromNewServiceInstanceReusesRemoteScheduleWithoutWrite() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;
        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_retry_cross", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        SubscriptionSchedule appliedSchedule = scheduleWithPhases("sub_sched_new",
                phase(start, end, "price_pro_monthly", 1L, trialEnd),
                phase(end, end + 30 * 86400, "price_basic_monthly", 1L, null));
        appliedSchedule.setSubscription("sub_retry_cross");
        appliedSchedule.setMetadata(Map.of("pending_plan_code", "basic_monthly", "change_type", "downgrade"));

        TestBillingDomainService firstInstance = new TestBillingDomainService();
        setStripeSecretKey(firstInstance, "sk_test_123");
        Subscription subscription = subscription("sub_retry_cross", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        firstInstance.subscriptionToRetrieve = subscription;
        firstInstance.replacementScheduleToCreate = schedule("sub_sched_new");
        firstInstance.updatedScheduleToReturn = schedule("sub_sched_new");
        firstInstance.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        firstInstance.applyScheduleUpdateBeforeFailure = true;
        firstInstance.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("readback timeout");
        assertThrows(BillingDomainException.class,
                () -> firstInstance.downgradeSubscription("user_1", "basic_monthly"));
        assertNull(current.getPendingPlanCode());

        TestBillingDomainService secondInstance = new TestBillingDomainService();
        setStripeSecretKey(secondInstance, "sk_test_123");
        Subscription subscriptionOnSecond = subscription("sub_retry_cross", "sub_sched_new", "price_pro_monthly", start, end);
        subscriptionOnSecond.setCurrency("hkd");
        subscriptionOnSecond.setStatus("active");
        subscriptionOnSecond.setTrialEnd(trialEnd);
        secondInstance.subscriptionToRetrieve = subscriptionOnSecond;
        secondInstance.existingScheduleToRetrieve = appliedSchedule;
        secondInstance.replacementScheduleToCreate = schedule("sub_sched_should_not_create");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        var result = secondInstance.downgradeSubscription("user_1", "basic_monthly");

        assertEquals("basic_monthly", result.getPendingPlanCode());
        assertEquals("sub_sched_new", result.getStripeScheduleId());
        assertNull(secondInstance.releasedScheduleId);
        assertEquals(0, secondInstance.scheduleUpdateAttempts);
        assertEquals(0, secondInstance.createdSchedules);
    }

    @Test
    void downgradeRetryWithOnlyCurrentPhaseUntrackedBlocksWithoutReleaseOrUpdate() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;
        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_single_phase", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_single_phase", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        service.applyScheduleUpdateBeforeFailure = false;
        service.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("readback timeout");
        assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        service.scheduleRetrieveFailure = null;
        service.scheduleUpdateFailure = null;
        subscription.setSchedule("sub_sched_new");
        service.existingScheduleToRetrieve = scheduleWithPhases("sub_sched_new",
                phase(start, end, "price_pro_monthly", 1L, trialEnd));
        service.replacementScheduleToCreate = schedule("sub_sched_retry");
        service.updatedScheduleToReturn = schedule("sub_sched_retry");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertEquals(1, service.createdSchedules);
        assertNull(current.getPendingPlanCode());
    }

    @Test
    void downgradeRetryWithMatchingPhasesButMissingMetadataUntrackedBlocksWithoutWrite() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 20L * 86400;
        long end = now + 10L * 86400;
        long trialEnd = end;
        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_meta_missing", "pro_monthly", "pro");
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        Subscription subscription = subscription("sub_meta_missing", "sub_sched_unverified", "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("active");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.existingScheduleToRetrieve = scheduleWithPhases("sub_sched_unverified",
                phase(start, end, "price_pro_monthly", 1L, trialEnd),
                phase(end, end + 30 * 86400, "price_basic_monthly", 1L, null));

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", error.getCode());
        assertNull(service.releasedScheduleId);
        assertEquals(0, service.scheduleUpdateAttempts);
        assertEquals(0, service.createdSchedules);
        assertNull(current.getPendingPlanCode());
    }

    @Test
    void downgradeSubscriptionAfterRecoveryPaymentPreservesTechnicalTrialEnd() throws Exception {
        long now = Instant.now().getEpochSecond();
        long start = now - 2L * 86400;
        long end = now + 28L * 86400;
        long trialEnd = end;

        UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_recovery_trial", "pro_monthly", "pro");
        current.setPaymentRecoveryId(91L);
        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("hkd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setCurrency("hkd");
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "PAID", false,
                "pro", "pro_monthly", 18900L, 18900L, 0L, "hkd", null, null, null, List.of(), "CONFIRMED", null, null);
        when(resolver.resolveForUpdate("user_1", "sub_recovery_trial")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, true,
                        Instant.ofEpochSecond(start), Instant.ofEpochSecond(end), summary));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        Subscription subscription = subscription("sub_recovery_trial", null, "price_pro_monthly", start, end);
        subscription.setCurrency("hkd");
        subscription.setStatus("trialing");
        subscription.setTrialEnd(trialEnd);
        service.subscriptionToRetrieve = subscription;
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        service.downgradeSubscription("user_1", "basic_monthly");

        var phases = service.lastScheduleUpdateParams.getPhases();
        assertEquals(Long.valueOf(trialEnd), phases.get(0).getTrialEnd());
        assertNull(phases.get(1).getTrialEnd());
    }

    private UserSubscriptionEntity downgradeCurrentSubscription(
            String user, String subscriptionId, String planCode, String tier) {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(40L);
        current.setClerkUserId(user);
        current.setPlanCode(planCode);
        current.setTier(tier);
        current.setStatus("active");
        current.setStripeSubscriptionId(subscriptionId);
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-24T10:00:00"));
        return current;
    }

    @Test
    void manualUpgradeQuote_monthlyToMonthlyChargesTargetMonthlyFullPrice() {
        UpgradeChargeQuote quote = UpgradeChargeCalculator.quote(
                plan("basic_monthly", "basic", "month", 999),
                plan("plus_monthly", "plus", "month", 1999),
                LocalDateTime.parse("2026-06-23T10:00:00"),
                LocalDateTime.parse("2026-07-23T10:00:00"),
                LocalDateTime.parse("2026-06-23T10:00:00"));

        assertEquals(1999, quote.getAmountCents());
        assertEquals("monthly_full", quote.getChargeType());
        assertEquals(0, quote.getRemainingAnnualMonthsExcludingCurrent());
    }

    @Test
    void manualUpgradeQuote_yearlySourceWithMonthlyTargetChargesFullMonthlyPrice() {
        UpgradeChargeQuote quote = UpgradeChargeCalculator.quote(
                plan("pro_trial_to_yearly", "pro", "year", 299),
                plan("plus_monthly", "plus", "month", 1999),
                LocalDateTime.parse("2026-06-24T10:00:00"),
                LocalDateTime.parse("2026-07-01T10:00:00"),
                LocalDateTime.parse("2026-06-26T10:00:00"),
                299,
                "in_trial");

        assertEquals(1999, quote.getAmountCents());
        assertEquals("monthly_full", quote.getChargeType());
        assertEquals("target_monthly_full", quote.getPricingFormula());
        assertEquals(0, quote.getRemainingAnnualMonthsExcludingCurrent());
    }

    @Test
    void manualUpgradeQuote_annualToAnnualLastMonthChargesFullTargetAnnualPrice() {
        UpgradeChargeQuote quote = UpgradeChargeCalculator.quote(
                plan("basic_yearly", "basic", "year", 11988),
                plan("pro_yearly", "pro", "year", 23988),
                LocalDateTime.parse("2025-12-23T10:00:00"),
                LocalDateTime.parse("2026-12-23T10:00:00"),
                LocalDateTime.parse("2026-11-23T10:00:00"));

        assertEquals(23988, quote.getAmountCents());
        assertEquals("annual_full", quote.getChargeType());
        assertEquals(0, quote.getRemainingAnnualMonthsExcludingCurrent());
    }

    @Test
    void manualUpgradeQuote_annualCreditUsesActualNetPaidInsteadOfCatalogPrice() {
        UpgradeChargeQuote quote = UpgradeChargeCalculator.quote(
                plan("basic_yearly", "basic", "year", 12000),
                plan("plus_yearly", "plus", "year", 24000),
                LocalDateTime.parse("2026-01-01T00:00:00"),
                LocalDateTime.parse("2027-01-01T00:00:00"),
                LocalDateTime.parse("2026-06-15T00:00:00"),
                6000,
                "in_discounted");

        assertEquals(21000, quote.getAmountCents());
        assertEquals(6000, quote.getCurrentNetPaidCents());
        assertEquals("in_discounted", quote.getSourceInvoiceId());
    }

    @Test
    void annualUpgradePreviewUsesManualUpgradePaidInvoiceInsteadOfTechnicalZeroLatestInvoice() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.addManualUpgradeSource("RO_BASIC_PAID", "basic_yearly", "cs_basic", "pi_basic",
                "in_basic_paid", 61900L, 0L, false, "hkd");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);

        var quote = fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly");

        assertEquals(63159, quote.getAmountCents());
        assertEquals("hkd", quote.getCurrency());
        assertEquals("upgrade", quote.getAction());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"63159,116892", "50000,128955"})
    void secondAnnualUpgradeUsesPaidAmountPlusVerifiedTransfer(int paid, int expected) {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "plus_yearly", "plus", 119900, "pro_yearly", "pro", 226800);
        fixture.addManualUpgradeSource("RO_PLUS_PAID", "plus_yearly", "cs_plus", "pi_plus",
                "in_plus_paid", paid, 0L, false, "hkd");
        fixture.lastManualOrder.setPlanCode("basic_yearly");
        fixture.lastManualOrder.setQuotedAmountCents(63159);
        fixture.lastManualOrder.setBizContext("""
                {"snapshot_version":2,"source_type":"renewal_invoice","source_invoice_id":"in_basic",
                 "current_interval":"year","target_interval":"year","current_net_paid_cents":61900,
                 "remaining_annual_months_excluding_current":11,"credit_cents":56741,
                 "old_period_start":"%s","old_period_end":"%s","old_period_time_zone":"UTC"}
                """.formatted(fixture.periodStart, fixture.periodEnd));
        fixture.addInvoice("in_basic",61900,61900,"hkd","sub_annual","cus_123","ch_basic");
        fixture.addCharge("ch_basic",61900,0,false,"hkd");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero_2");
        fixture.addInvoice("in_technical_zero_2", 0L, 0L, "hkd", "sub_annual", "cus_123", null);

        var quote = fixture.service.getPurchaseQuote("user_1", "subscription", "pro_yearly");

        assertEquals(expected, quote.getAmountCents());
        assertEquals("hkd", quote.getCurrency());
    }

    @Test
    void annualUpgradePreviewRejectsTechnicalZeroInvoiceWithoutRealSource() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void annualUpgradePreviewRequiresReviewWithPartialRefund() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_renewal");
        fixture.addInvoice("in_renewal", 61900L, 61900L, "hkd", "sub_annual", "cus_123", "ch_renewal");
        fixture.addCharge("ch_renewal", 61900L, 10000L, false, "hkd");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        var error = assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));
        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void annualUpgradePreviewRejectsDisputedCharge() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_renewal");
        fixture.addInvoice("in_renewal", 61900L, 61900L, "hkd", "sub_annual", "cus_123", "ch_renewal");
        fixture.addCharge("ch_renewal", 61900L, 0L, true, "hkd");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void annualUpgradePreviewRejectsCurrencyMismatchFromManualUpgradeSource() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.addManualUpgradeSource("RO_BASIC_USD", "basic_yearly", "cs_basic", "pi_basic",
                "in_basic_usd", 61900L, 0L, false, "usd");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void annualUpgradePreviewRejectsUnverifiableManualUpgradeEvidence() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.addManualUpgradeSource("RO_BASIC_UNPAID", "basic_yearly", "cs_basic", "pi_basic",
                "in_basic_paid", 61900L, 0L, false, "hkd");
        fixture.service.sessionsById.get("cs_basic").setPaymentStatus("unpaid");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    private final class AnnualUpgradeFixture {
        private final TestBillingDomainService service = new TestBillingDomainService();
        private final LocalDateTime periodStart;
        private final LocalDateTime periodEnd;
        private RechargeOrderEntity lastManualOrder;
        private SubscriptionPlanEntity currentPlan;
        private SubscriptionPlanEntity targetPlan;

        private AnnualUpgradeFixture(String currentCode, String currentTier, int currentPrice,
                                     String targetCode, String targetTier, int targetPrice) {
            this.periodStart = LocalDateTime.now().minusDays(19).withNano(0);
            this.periodEnd = periodStart.plusYears(1);
            long startEpoch = periodStart.toEpochSecond(java.time.ZoneOffset.UTC);
            long endEpoch = periodEnd.toEpochSecond(java.time.ZoneOffset.UTC);
            UserSubscriptionEntity current = new UserSubscriptionEntity();
            current.setId(50L);
            current.setClerkUserId("user_1");
            current.setPlanCode(currentCode);
            current.setTier(currentTier);
            current.setStatus("active");
            current.setStripeCustomerId("cus_123");
            current.setStripeSubscriptionId("sub_annual");
            current.setCurrentPeriodStart(periodStart);
            current.setCurrentPeriodEnd(periodEnd);
            current.setQuotaPeriodStart(periodStart);
            current.setCurrency("hkd");

            SubscriptionPlanEntity currentPlan = plan(currentCode, currentTier, "year", currentPrice);
            currentPlan.setCurrency("hkd");
            currentPlan.setStripePriceId("price_" + currentCode);
            currentPlan.setIsActive(true);
            SubscriptionPlanEntity targetPlan = plan(targetCode, targetTier, "year", targetPrice);
            targetPlan.setCurrency("hkd");
            targetPlan.setStripePriceId("price_" + targetCode);
            targetPlan.setIsActive(true);
            this.currentPlan = currentPlan;
            this.targetPlan = targetPlan;

            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
            org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
            setStripeSecretKeyUnchecked(service, "sk_test_123");
            Subscription remote = subscription("sub_annual", null, "price_" + currentCode, startEpoch, endEpoch);
            remote.setCurrency("hkd");
            remote.setStatus("active");
            remote.setCustomer("cus_123");
            remote.setLatestInvoice("in_latest_paid");
            service.subscriptionToRetrieve = remote;
        }

        private void addInvoice(String invoiceId, long amountPaid, long subtotal, String currency,
                                String subscriptionId, String customerId, String chargeId) {
            Invoice invoice = new Invoice();
            invoice.setId(invoiceId);
            invoice.setCurrency(currency);
            invoice.setAmountPaid(amountPaid);
            invoice.setSubtotal(subtotal);
            invoice.setSubtotalExcludingTax(subtotal);
            invoice.setPaid(true);
            invoice.setStatus("paid");
            invoice.setCustomer(customerId);
            invoice.setSubscription(subscriptionId);
            invoice.setCharge(chargeId);
            invoice.setPeriodStart(periodStart.toEpochSecond(java.time.ZoneOffset.UTC));
            invoice.setPeriodEnd(periodEnd.toEpochSecond(java.time.ZoneOffset.UTC));
            addInvoiceLine(invoice, currentPlan.getStripePriceId(),
                    periodStart.toEpochSecond(java.time.ZoneOffset.UTC),
                    periodEnd.toEpochSecond(java.time.ZoneOffset.UTC), currency);
            service.invoicesById.put(invoiceId, invoice);
        }

        private void addCharge(String chargeId, long amount, long amountRefunded, boolean disputed, String currency) {
            com.stripe.model.Charge charge = new com.stripe.model.Charge();
            charge.setId(chargeId);
            charge.setAmount(amount);
            charge.setAmountCaptured(amount);
            charge.setAmountRefunded(amountRefunded);
            charge.setDisputed(disputed);
            charge.setRefunded(amountRefunded > 0);
            charge.setPaid(true);
            charge.setStatus("succeeded");
            charge.setCurrency(currency);
            service.chargesById.put(chargeId, charge);
        }

        private void addManualUpgradeSource(String orderNo, String targetPlanCode,
                                            String sessionId, String paymentIntentId,
                                            String invoiceId, long amountPaid, long refunded,
                                            boolean disputed, String invoiceCurrency) {
            RechargeOrderEntity order = new RechargeOrderEntity();
            order.setId(2552L);
            order.setOrderNo(orderNo);
            order.setOrderType("subscription_upgrade_manual");
            order.setClerkUserId("user_1");
            order.setPlanCode("basic_monthly");
            order.setTargetPlanCode(targetPlanCode);
            order.setStripeSubscriptionId("sub_annual");
            order.setStripeSessionId(sessionId);
            order.setStripePaymentIntentId(null);
            order.setStripeInvoiceId(null);
            order.setStatus("completed");
            order.setCurrency(invoiceCurrency);
            order.setPriceCents((int) amountPaid);
            order.setQuotedAmountCents((int) amountPaid);
            order.setUpgradeChargeType("annual_diff");
            order.setUpgradeEffectiveAt(periodStart);
            order.setPaidAt(periodStart);
            lastManualOrder = order;
            org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectList(any(Wrapper.class)))
                    .thenReturn(List.of(order));

            Session session = new Session();
            session.setId(sessionId);
            session.setPaymentStatus("paid");
            session.setStatus("complete");
            session.setCustomer("cus_123");
            session.setCurrency(invoiceCurrency);
            session.setPaymentIntent(paymentIntentId);
            session.setInvoice(invoiceId);
            session.setAmountTotal(amountPaid);
            session.setMetadata(Map.of(
                    "purchase_type", "subscription_upgrade_manual",
                    "upgrade_order_no", orderNo,
                    "clerk_user_id", "user_1",
                    "current_subscription_id", "sub_annual",
                    "target_plan_code", targetPlanCode));
            service.sessionsById.put(sessionId, session);

            com.stripe.model.PaymentIntent paymentIntent = new com.stripe.model.PaymentIntent();
            paymentIntent.setId(paymentIntentId);
            paymentIntent.setStatus("succeeded");
            paymentIntent.setCurrency(invoiceCurrency);
            paymentIntent.setCustomer("cus_123");
            paymentIntent.setAmount(amountPaid);
            paymentIntent.setAmountReceived(amountPaid);
            paymentIntent.setInvoice(invoiceId);
            service.paymentIntentsById.put(paymentIntentId, paymentIntent);

            addInvoice(invoiceId, amountPaid, amountPaid, invoiceCurrency, null, "cus_123", "ch_" + invoiceId);
            addCharge("ch_" + invoiceId, amountPaid, refunded, disputed, invoiceCurrency);
        }
    }

    private AnnualUpgradeFixture annualUpgradeFixture(
            String currentCode, String currentTier, int currentPrice,
            String targetCode, String targetTier, int targetPrice) {
        return new AnnualUpgradeFixture(currentCode, currentTier, currentPrice, targetCode, targetTier, targetPrice);
    }

    private void setStripeSecretKeyUnchecked(BillingDomainServiceImpl service, String value) {
        try {
            setStripeSecretKey(service, value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void addInvoiceLine(Invoice invoice, String priceId, long start, long end, String currency) {
        com.stripe.model.InvoiceLineItem line = new com.stripe.model.InvoiceLineItem();
        line.setId(invoice.getId() + "_line");
        line.setCurrency(currency);
        com.stripe.model.Price price = new com.stripe.model.Price();
        price.setId(priceId);
        line.setPrice(price);
        com.stripe.model.InvoiceLineItem.Period period = new com.stripe.model.InvoiceLineItem.Period();
        period.setStart(start);
        period.setEnd(end);
        line.setPeriod(period);
        com.stripe.model.InvoiceLineItemCollection lines = new com.stripe.model.InvoiceLineItemCollection();
        lines.setData(List.of(line));
        invoice.setLines(lines);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"canceled","owner","start","price","missingItem"})
    void upgradeCannotChargeAgainstChangedRemoteContract(String change) throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        var remote = fixture.service.subscriptionToRetrieve;
        switch (change) {
            case "canceled" -> remote.setStatus("canceled");
            case "owner" -> remote.setCustomer("cus_other");
            case "start" -> remote.setCurrentPeriodStart(remote.getCurrentPeriodStart() + 1200);
            case "price" -> remote.getItems().getData().get(0).getPrice().setId("price_other");
            case "missingItem" -> remote.setItems(null);
        }
        assertThrows(BillingDomainException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertNull(fixture.service.lastCheckoutParams);
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void upgradeMustNotDisplaceOldPageIfRemotePeriodChanged() throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        fixture.service.subscriptionToRetrieve.setCurrentPeriodEnd(Instant.now().plusSeconds(1200).getEpochSecond());
        assertThrows(BillingDomainException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertNull(fixture.service.lastCheckoutParams);
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void paidPageOnOppositeMembershipPathBlocksNewCheckout(boolean initial) throws Exception {
        var store = new CheckoutOrderTestStore();
        var fixture = new MonthlyUpgradeCheckoutFixture();
        if (initial) {
            fixture.current.setStatus("free");
            fixture.current.setTier("free");
            fixture.current.setPlanCode("free");
            fixture.current.setStripeSubscriptionId(null);
        }
        var checkout = fixture.service;
        checkout.checkoutAttempts = 1;
        org.springframework.test.util.ReflectionTestUtils.setField(checkout,"rechargeOrderMapper",store.orders);
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_type,status,stripe_session_id)
                VALUES ('user_1',?,'pending','cs_paid')
                """,initial ? "subscription_upgrade_manual" : "subscription_initial");
        var page = new Session();
        page.setId("cs_paid");
        page.setStatus("complete");
        page.setPaymentStatus("paid");
        page.setClientReferenceId("user_1");
        checkout.sessionsById.put("cs_paid",page);
        var error = assertThrows(BillingDomainException.class, () -> checkout.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertEquals("SUBSCRIPTION_CHANGE_PENDING",error.getCode());
        assertNull(checkout.lastCheckoutParams);
    }

    @Test
    void lostReplacementPointerMustStillBlockNewUpgrade() throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        var store = new CheckoutOrderTestStore();
        store.db.execute("""
                CREATE TABLE subscription_payment_recovery_replacements(
                    clerk_user_id VARCHAR(128), recovery_id BIGINT, active_subscription_key VARCHAR(128))
                """);
        store.db.update("INSERT INTO subscription_payment_recovery_replacements VALUES ('user_1',9,'sub_retired')");
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(store.dataSource);
        var guard = new CheckoutCreationGuard(store.db, manager);
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service, "checkoutGuard", guard);
        var error = assertThrows(BillingDomainException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertEquals("PAYMENT_PROCESSING", error.getCode());
        assertNull(fixture.service.lastCheckoutParams);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"open","expired"})
    void upgradeMustNotReplaceAnOrderWithConflictingPaymentEvidence(String status) {
        var f = new MonthlyUpgradeCheckoutFixture();
        var old = new Session();
        old.setId("cs_old_upgrade");
        old.setClientReferenceId("user_1");
        old.setCustomer("cus_123");
        old.setPaymentStatus("unpaid");
        f.current.setPendingUpgradeOrderNo("RO_old");
        f.service.sessionsById.put(old.getId(), old);
        old.setStatus(status);
        var store = new CheckoutOrderTestStore();
        org.springframework.test.util.ReflectionTestUtils.setField(f.service,"rechargeOrderMapper",store.orders);
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_no,order_type,status,stripe_session_id,paid_at)
                VALUES ('user_1','RO_old','subscription_upgrade_manual','checkout_created','cs_old_upgrade',CURRENT_TIMESTAMP)
                """);
        assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class,
                () -> f.service.createSubscriptionCheckout("user_1", "user@example.com", "pro_monthly",
                        "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null)).getCode());
        assertEquals("checkout_created", store.db.queryForObject("SELECT status FROM recharge_orders", String.class));
        assertEquals("RO_old", f.current.getPendingUpgradeOrderNo());
        assertNull(f.service.lastCheckoutParams);
        assertNull(f.service.expiredCheckoutSessionId);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"paid", "otherUser", "completed", "clean"})
    void incompleteResumeChecksPaidAtBeforeReturningSamePricePage(String scenario) throws Exception {
        var member = incompleteIntroTrialSubscription("user_pending_checkout");
        var trial = introTrialPlan();
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial, conversionPlan());
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(member);
        when(userSubscriptionMapper.selectByUserForUpdate(member.getClerkUserId())).thenReturn(member);
        var service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        stubOpenResumableCheckout(service, member, trial, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL);
        var store = new CheckoutOrderTestStore();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "rechargeOrderMapper", store.orders);
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_type,plan_code,status,stripe_session_id,price_cents,currency)
                VALUES (?, 'subscription_intro_trial','pro_trial_to_monthly','pending','cs_test_pending_resume',299,'usd')
                """, member.getClerkUserId());
        switch (scenario) {
            case "paid" -> store.db.update("UPDATE recharge_orders SET paid_at=CURRENT_TIMESTAMP");
            case "otherUser", "completed" -> store.db.update("""
                    INSERT INTO recharge_orders(clerk_user_id,order_type,status,stripe_session_id,paid_at)
                    VALUES (?, 'subscription_initial', ?, 'cs_prior', CURRENT_TIMESTAMP)
                    """, "otherUser".equals(scenario) ? "user_other" : member.getClerkUserId(),
                    "completed".equals(scenario) ? "completed" : "pending");
        }
        java.util.function.Supplier<CheckoutSessionResult> checkout = () -> service.createSubscriptionCheckout(
                member.getClerkUserId(), "user@example.com", trial.getPlanCode(), null, null, null);
        if ("paid".equals(scenario)) {
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class, checkout::get).getCode());
            assertEquals(0, service.checkoutSessionRetrieveAttempts);
        } else {
            assertEquals("cs_test_pending_resume", checkout.get().getSessionId());
        }
        assertEquals(0, service.checkoutAttempts);
        assertNull(service.expiredCheckoutSessionId);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void oldInitialPaymentEvidenceStopsBothMembershipReads(boolean lock) {
        var store = new CheckoutOrderTestStore();
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_type,status,stripe_session_id,paid_at)
                VALUES ('user_1', 'subscription_initial', 'payment_failed', 'cs_prior', CURRENT_TIMESTAMP)
                """);
        assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class,
                () -> BillingDomainServiceImpl.membershipCheckoutOrders(store.orders, "user_1", lock)).getCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "subscription_upgrade,failed,true", "subscription_upgrade,failed,false",
            "subscription_upgrade,payment_failed,true", "subscription_upgrade,payment_failed,false",
            "subscription_upgrade_manual,failed,true", "subscription_upgrade_manual,failed,false",
            "subscription_upgrade_manual,payment_failed,true", "subscription_upgrade_manual,payment_failed,false"
    })
    void failedUpgradeBlocksRetryOnlyWithPaymentEvidence(String type, String status, boolean paid) {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        var store = new CheckoutOrderTestStore();
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service, "rechargeOrderMapper", store.orders);
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_no,order_type,status,paid_at)
                VALUES ('user_1','RO_old',?,?,?)
                """, type, status, paid ? LocalDateTime.now() : null);
        java.util.function.Supplier<CheckoutSessionResult> checkout = () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null);
        if (paid) {
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class, checkout::get).getCode());
            assertNull(fixture.service.lastCheckoutParams);
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class,
                    () -> BillingDomainServiceImpl.membershipCheckoutOrders(store.orders, "user_1", false)).getCode());
        } else {
            assertTrue(BillingDomainServiceImpl.membershipCheckoutOrders(store.orders, "user_1", false).isEmpty());
            assertEquals("cs_test_manual_upgrade", checkout.get().getSessionId());
        }
        assertEquals(status, store.db.queryForObject(
                "SELECT status FROM recharge_orders WHERE order_no='RO_old'", String.class));
        assertEquals(0, fixture.service.checkoutSessionRetrieveAttempts);
    }

    @Test
    void upgradeInsertMustNotReportSuccessWhenNoOrderWasSaved() throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.insert(any(RechargeOrderEntity.class))).thenReturn(0);
        assertThrows(IllegalStateException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertEquals("cs_test_manual_upgrade", fixture.service.expiredCheckoutSessionId);
    }

    @Test
    void upgradeDeadlineConvertsPeriodZoneAndKeepsDistantDefaultExpiry() {
        var now = Instant.parse("2026-12-01T00:00:00Z");
        var zone = java.time.ZoneId.of("Asia/Hong_Kong");
        var end = LocalDateTime.ofInstant(now.plusSeconds(3601),zone);
        assertEquals(Long.valueOf(now.plusSeconds(2701).getEpochSecond()),BillingDomainServiceImpl.upgradeExpiry(end,zone,now));
        assertThrows(BillingDomainException.class, () -> BillingDomainServiceImpl.upgradeExpiry(end.minusSeconds(1),zone,now));
        assertNull(BillingDomainServiceImpl.upgradeExpiry(end.plusDays(2),zone,now));
    }

    @Test
    void upgradeDeadlineReservesFifteenMinutesBeforeRenewal() throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        fixture.current.setCancelAtPeriodEnd(true);
        var end = LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(65).withNano(0);
        fixture.current.setCurrentPeriodEnd(end);
        fixture.service.subscriptionToRetrieve.setCurrentPeriodEnd(end.toEpochSecond(java.time.ZoneOffset.UTC));
        fixture.service.createSubscriptionCheckout("user_1", "user@example.com", "pro_monthly",
                "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
        assertEquals(Long.valueOf(end.minusMinutes(15).toEpochSecond(java.time.ZoneOffset.UTC)),
                fixture.service.lastCheckoutParams.getExpiresAt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void lastHourBlocksUpgradeBeforeClosingPreviousPage(boolean canceled) throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        fixture.current.setCancelAtPeriodEnd(canceled);
        var end = LocalDateTime.now(java.time.ZoneOffset.UTC).plusMinutes(60).withNano(0);
        fixture.current.setCurrentPeriodEnd(end);
        fixture.service.subscriptionToRetrieve.setCurrentPeriodEnd(end.toEpochSecond(java.time.ZoneOffset.UTC));
        var error = assertThrows(BillingDomainException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertEquals("SUBSCRIPTION_CHANGE_PENDING", error.getCode());
        assertNull(fixture.service.lastCheckoutParams);
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void previousContractPaymentBlocksUpgradeEvenWithoutPointer() throws Exception {
        var fixture = new MonthlyUpgradeCheckoutFixture();
        var store = new CheckoutOrderTestStore();
        store.db.update("INSERT INTO recharge_orders(clerk_user_id,order_type,stripe_subscription_id,status) VALUES(?,?,?,?)",
                "user_1", "subscription_upgrade_manual", "sub_old", "switch_failed");
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service, "rechargeOrderMapper", store.orders);
        var error = assertThrows(BillingDomainException.class, () -> fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null));
        assertEquals("SUBSCRIPTION_CHANGE_PENDING", error.getCode());
        assertNull(fixture.service.lastCheckoutParams);
    }

    @Test
    void paidPendingManualUpgradeBlocksNewCheckoutBeforeClearingPointerOrResumingRenewal() throws Exception {
        MonthlyUpgradeCheckoutFixture fixture = new MonthlyUpgradeCheckoutFixture();
        fixture.current.setCancelAtPeriodEnd(true);
        fixture.current.setPendingUpgradeOrderNo("RO_PENDING");
        fixture.stubBlockingOrder("review_required", "user_1", "sub_123");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.createSubscriptionCheckout(
                        "user_1", "user@example.com", "pro_monthly",
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled", "resume_tok_pending"));

        assertEquals("SUBSCRIPTION_CHANGE_PENDING", error.getCode());
        assertNull(fixture.service.lastCheckoutParams);
        assertNull(fixture.service.lastSubscriptionUpdateParams);
        assertEquals("RO_PENDING", fixture.current.getPendingUpgradeOrderNo());
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void paidPendingManualUpgradeBlocksWhenPointerAlreadyClearedAndAcrossInstances() throws Exception {
        for (String status : List.of("paid", "switching", "switch_failed", "quota_failed", "review_required")) {
            MonthlyUpgradeCheckoutFixture fixture = new MonthlyUpgradeCheckoutFixture();
            fixture.current.setPendingUpgradeOrderNo(null);
            fixture.stubBlockingOrder(status, "user_1", "sub_123");
            BillingDomainException first = assertThrows(BillingDomainException.class,
                    () -> fixture.service.createSubscriptionCheckout(
                            "user_1", "user@example.com", "pro_monthly",
                            "http://localhost:3001/payment-success",
                            "http://localhost:3001/payment-canceled", "resume_tok_1"));
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", first.getCode(), status);

            TestBillingDomainService secondInstance = new TestBillingDomainService();
            setStripeSecretKey(secondInstance, "sk_test_123");
            secondInstance.subscriptionToRetrieve = fixture.service.subscriptionToRetrieve;
            BillingDomainException second = assertThrows(BillingDomainException.class,
                    () -> secondInstance.createSubscriptionCheckout(
                            "user_1", "user@example.com", "pro_monthly",
                            "http://localhost:3001/payment-success",
                            "http://localhost:3001/payment-canceled", "resume_tok_2"));
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", second.getCode(), status + "-cross-instance");
            assertNull(secondInstance.lastCheckoutParams);
        }
    }

    @Test
    void refundedOrCompletedManualUpgradeUnlocksNewCheckout() throws Exception {
        for (String status : List.of("refunded", "completed")) {
            MonthlyUpgradeCheckoutFixture fixture = new MonthlyUpgradeCheckoutFixture();
            fixture.stubBlockingOrder(status, "user_1", "sub_123");

            var result = fixture.service.createSubscriptionCheckout(
                    "user_1", "user@example.com", "pro_monthly",
                    "http://localhost:3001/payment-success",
                    "http://localhost:3001/payment-canceled", "resume_tok_unlock");

            assertEquals("cs_test_manual_upgrade", result.getSessionId(), status);
            assertNotNull(fixture.service.lastCheckoutParams, status);
        }
    }

    private final class MonthlyUpgradeCheckoutFixture {
        private final TestBillingDomainService service = new TestBillingDomainService();
        private final UserSubscriptionEntity current = new UserSubscriptionEntity();

        private MonthlyUpgradeCheckoutFixture() {
            LocalDateTime periodStart = LocalDateTime.now().minusDays(5).withNano(0);
            LocalDateTime periodEnd = periodStart.plusMonths(1);
            long startEpoch = periodStart.toEpochSecond(java.time.ZoneOffset.UTC);
            long endEpoch = periodEnd.toEpochSecond(java.time.ZoneOffset.UTC);
            current.setId(70L);
            current.setClerkUserId("user_1");
            current.setPlanCode("plus_monthly");
            current.setTier("plus");
            current.setStatus("active");
            current.setStripeCustomerId("cus_123");
            current.setStripeSubscriptionId("sub_123");
            current.setCurrentPeriodStart(periodStart);
            current.setCurrentPeriodEnd(periodEnd);
            current.setCurrentPeriodTimeZone("UTC");
            SubscriptionPlanEntity currentPlan = plan("plus_monthly", "plus", "month", 3999);
            currentPlan.setCurrency("usd");
            currentPlan.setStripePriceId("price_plus_monthly");
            currentPlan.setIsActive(true);
            SubscriptionPlanEntity targetPlan = plan("pro_monthly", "pro", "month", 7999);
            targetPlan.setCurrency("usd");
            targetPlan.setStripePriceId("price_pro_monthly");
            targetPlan.setIsActive(true);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
            org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
                Object wrapper = invocation.getArgument(0);
                String condition = "";
                if (wrapper instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query) {
                    query.getSqlSegment();
                    condition = String.valueOf(query.getParamNameValuePairs().values());
                }
                return condition.contains("pro_monthly") ? targetPlan : currentPlan;
            });
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
            setStripeSecretKeyUnchecked(service, "sk_test_123");
            Subscription remote = subscription("sub_123", null, "price_plus_monthly", startEpoch, endEpoch);
            remote.setCurrency("usd");
            remote.setStatus("active");
            remote.setCustomer("cus_123");
            service.subscriptionToRetrieve = remote;
        }

        private boolean queryHasSubscriptionFilter(Object wrapper) {
            return wrapper instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query
                    && query.getSqlSegment().contains("stripe_subscription_id");
        }

        private void stubBlockingOrder(String status, String userId, String subscriptionId) {
            org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
                Object wrapper = invocation.getArgument(0);
                String values = "";
                if (wrapper instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query) {
                    query.getSqlSegment();
                    values = String.valueOf(query.getParamNameValuePairs().values());
                }
                boolean matches = values.contains(userId)
                        && (!queryHasSubscriptionFilter(wrapper) || values.contains(subscriptionId))
                        && values.contains("subscription_upgrade_manual")
                        && values.contains(status);
                return matches ? new RechargeOrderEntity() : null;
            });
        }
    }

    @Test
    void unlabelledPeriodWithRemoteDriftBlocksCheckoutBeforeCreatingOrder() {
        MonthlyUpgradeCheckoutFixture fixture = new MonthlyUpgradeCheckoutFixture();
        fixture.current.setCurrentPeriodTimeZone(null);
        fixture.current.setCurrentPeriodStart(fixture.current.getCurrentPeriodStart().plusMinutes(1));
        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> fixture.service.createSubscriptionCheckout("user_1", "user@example.com", "pro_monthly",
                        "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", "resume_tok"));
        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
        verify(rechargeOrderMapper, org.mockito.Mockito.never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void annualCreditUsesQuotaZoneAtMonthBoundaryAndFallsBackToSubscriptionStart() {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        LocalDateTime start = LocalDateTime.parse("2026-01-01T20:00");
        current.setCurrentPeriodStart(start);
        current.setCurrentPeriodTimeZone("UTC");
        current.setQuotaPeriodStart(start.plusHours(8));
        current.setQuotaPeriodTimeZone("Asia/Shanghai");
        LocalDateTime quota = BillingPeriodTimes.utcQuotaStart(current, java.time.ZoneOffset.UTC);
        assertEquals(start, quota);
        assertEquals(11, UpgradeChargeCalculator.calculateRemainingAnnualMonthsExcludingCurrent(
                quota, start.plusYears(1), start.plusMonths(1).minusSeconds(1)));
        assertEquals(10, UpgradeChargeCalculator.calculateRemainingAnnualMonthsExcludingCurrent(
                quota, start.plusYears(1), start.plusMonths(1)));
        current.setQuotaPeriodStart(null);
        assertEquals(start, BillingPeriodTimes.utcQuotaStart(current, java.time.ZoneOffset.UTC));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void realQuoteSnapshotRoundTripsIntoWebhookValidationWithAppZoneWallTime(boolean declared) throws Exception {
        MonthlyUpgradeCheckoutFixture fixture = new MonthlyUpgradeCheckoutFixture();
        LocalDateTime appWallStart = fixture.current.getCurrentPeriodStart()
                .atZone(java.time.ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)
                .toLocalDateTime();
        LocalDateTime appWallEnd = fixture.current.getCurrentPeriodEnd()
                .atZone(java.time.ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)
                .toLocalDateTime();
        fixture.current.setCurrentPeriodTimeZone(declared ? "Asia/Shanghai" : null);
        fixture.current.setCurrentPeriodStart(appWallStart);
        fixture.current.setCurrentPeriodEnd(appWallEnd);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
            Object wrapper = invocation.getArgument(0);
            String condition = "";
            if (wrapper instanceof com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query) {
                query.getSqlSegment();
                condition = String.valueOf(query.getParamNameValuePairs().values());
            }
            SubscriptionPlanEntity plan = plan(condition.contains("pro_monthly") ? "pro_monthly" : "plus_monthly",
                    condition.contains("pro_monthly") ? "pro" : "plus", "month",
                    condition.contains("pro_monthly") ? 7999 : 3999);
            plan.setCurrency("usd");
            plan.setStripePriceId(condition.contains("pro_monthly") ? "price_pro_monthly" : "price_plus_monthly");
            plan.setIsActive(true);
            return plan;
        });

        fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "pro_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", "resume_tok_roundtrip");
        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertTrue(order.getBizContext().contains("\"old_period_time_zone\":\"Asia/Shanghai\""));
        assertTrue(order.getBizContext().contains("\"old_period_start\":\"" + appWallStart + "\""));
        assertTrue(order.getBizContext().contains("\"old_period_end\":\"" + appWallEnd + "\""));

        LocalDateTime newStart = LocalDateTime.now(java.time.ZoneOffset.UTC).withNano(0);
        LocalDateTime newEnd = newStart.plusMonths(1);
        Subscription switchedSubscription = new Subscription();
        switchedSubscription.setId("sub_123");
        switchedSubscription.setCurrency("usd");
        switchedSubscription.setCustomer("cus_123");
        switchedSubscription.setStatus("active");
        switchedSubscription.setCurrentPeriodStart(newStart.toEpochSecond(java.time.ZoneOffset.UTC));
        switchedSubscription.setCurrentPeriodEnd(newEnd.toEpochSecond(java.time.ZoneOffset.UTC));
        switchedSubscription.setMetadata(Map.of("clerk_user_id", "user_1"));
        SubscriptionItem switchedItem = new SubscriptionItem();
        switchedItem.setId("si_123");
        switchedItem.setQuantity(1L);
        Price switchedPrice = new Price();
        switchedPrice.setId("price_pro_monthly");
        switchedItem.setPrice(switchedPrice);
        switchedSubscription.setItems(new SubscriptionItemCollection());
        switchedSubscription.getItems().setData(List.of(switchedItem));
        var billingQuotaGateway = org.mockito.Mockito.mock(
                com.studyagent.service.domain.billing.BillingQuotaGateway.class);
        var quotaProvider = org.mockito.Mockito.mock(
                org.springframework.beans.factory.ObjectProvider.class);
        when(quotaProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var robotProvider = org.mockito.Mockito.mock(
                org.springframework.beans.factory.ObjectProvider.class);
        var domainProvider = org.mockito.Mockito.mock(
                org.springframework.beans.factory.ObjectProvider.class);
        var analytics = org.mockito.Mockito.mock(
                com.studyagent.common.analytics.AnalyticsService.class);
        var webhookEventMapper = org.mockito.Mockito.mock(
                com.studyagent.infra.mapper.StripeWebhookEventMapper.class);
        var transactionManager = org.mockito.Mockito.mock(
                org.springframework.transaction.PlatformTransactionManager.class);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(fixture.current);
        when(rechargeOrderMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        final boolean[] refunded = {false};
        StripeBillingWebhookService webhook = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analytics,
                quotaProvider,
                robotProvider,
                domainProvider,
                transactionManager,
                regionalPricing,
                zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return fixture.service.subscriptionToRetrieve;
            }

            @Override
            boolean upgradePaymentAvailable(String id, String currency) { return true; }

            @Override
            com.stripe.model.Refund createCheckoutRefund(String paymentIntentId, String stripeReferenceId,
                                                         String idempotencyPrefix) {
                refunded[0] = true;
                throw new AssertionError("No refund expected");
            }

            @Override
            Subscription updateStripeSubscription(Subscription source, SubscriptionUpdateParams params,
                                                  RequestOptions options) {
                return switchedSubscription;
            }
        };

        boolean switched = webhook.attemptManualUpgradeSwitch(
                order, "user_1", "cs_test_manual_upgrade", null);

        assertTrue(switched);
        assertFalse(refunded[0]);
        verify(billingQuotaGateway).grantUpgradeFromCheckout(
                eq("user_1"), eq("sub_123"), eq("pro_monthly"), any(), any(), eq(order.getOrderNo()));
    }

    @Test
    void manualUpgradeCheckoutPersistsVersionedSnapshotWithRealSourceAndLatestInvoice() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.addManualUpgradeSource("RO_BASIC_PAID", "basic_yearly", "cs_basic", "pi_basic",
                "in_basic_paid", 61900L, 0L, false, "hkd");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);
        when(rechargeOrderMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(fixture.lastManualOrder), List.of());

        fixture.service.createSubscriptionCheckout(
                "user_1", "user@example.com", "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", "resume_tok_annual");

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals(63159, order.getQuotedAmountCents());
        String context = order.getBizContext();
        assertTrue(context.contains("\"snapshot_version\":3"));
        assertTrue(context.contains("\"carried_credit_cents\":0"));
        assertTrue(context.contains("\"target_price_cents\":119900"));
        assertTrue(context.contains("\"source_type\":\"manual_upgrade\""));
        assertTrue(context.contains("\"source_invoice_id\":\"in_basic_paid\""));
        assertTrue(context.contains("\"subscription_latest_invoice_id\":\"in_technical_zero\""));
        assertTrue(context.contains("\"current_net_paid_cents\":61900"));
        assertTrue(context.contains("\"credit_cents\":56741"));
        assertTrue(context.contains("\"remaining_annual_months_excluding_current\":11"));
        assertTrue(context.contains("\"switch_strategy\":\"annual_diff\""));
        assertTrue(context.contains("\"old_period_start\":\"" + fixture.periodStart + "\""));
        assertTrue(context.contains("\"old_period_end\":\"" + fixture.periodEnd + "\""));
    }

    @Test
    void annualUpgradeQuoteIsBlockedWhenSettledSourceIsRefunded() {
        AnnualUpgradeFixture fixture = annualUpgradeFixture(
                "basic_yearly", "basic", 61900, "plus_yearly", "plus", 119900);
        fixture.addManualUpgradeSource("RO_BASIC_PAID", "basic_yearly", "cs_basic", "pi_basic",
                "in_basic_paid", 61900L, 0L, false, "hkd");
        fixture.service.subscriptionToRetrieve.setLatestInvoice("in_technical_zero");
        fixture.addInvoice("in_technical_zero", 0L, 0L, "hkd", "sub_annual", "cus_123", null);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class)))
                .thenReturn(fixture.targetPlan, fixture.currentPlan, fixture.targetPlan, fixture.currentPlan);

        var first = fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly");
        fixture.service.chargesById.get("ch_in_basic_paid").setAmountRefunded(10000L);
        assertEquals(63159, first.getAmountCents());
        assertThrows(BillingDomainException.class,
                () -> fixture.service.getPurchaseQuote("user_1", "subscription", "plus_yearly"));
    }

    @Test
    void manualUpgradeCheckoutEnablesInvoiceCreation() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(20L);
        current.setClerkUserId("user_1");
        current.setPlanCode("basic_yearly");
        current.setTier("basic");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2027-06-24T10:00:00"));
        current.setQuotaPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));

        SubscriptionPlanEntity currentPlan = plan("basic_yearly", "basic", "year", 11988);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_basic_yearly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("plus_yearly", "plus", "year", 19188);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_plus_yearly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        long startEpoch = current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC);
        long endEpoch = current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC);
        service.subscriptionToRetrieve = subscription("sub_123", null, "price_basic_yearly", startEpoch, endEpoch);
        service.subscriptionToRetrieve.setCurrency("usd");
        service.subscriptionToRetrieve.setStatus("active");
        service.subscriptionToRetrieve.setCustomer("cus_123");
        service.subscriptionToRetrieve.setLatestInvoice("in_latest_paid");
        Invoice latest = new Invoice();
        latest.setId("in_latest_paid");
        latest.setCurrency("usd");
        latest.setAmountPaid(11988L);
        latest.setSubtotal(11988L);
        latest.setSubtotalExcludingTax(11988L);
        latest.setPaid(true);
        latest.setStatus("paid");
        latest.setCustomer("cus_123");
        latest.setSubscription("sub_123");
        latest.setCharge("ch_latest");
        latest.setPeriodStart(startEpoch);
        latest.setPeriodEnd(endEpoch);
        addInvoiceLine(latest, "price_basic_yearly", startEpoch, endEpoch, "usd");
        service.invoicesById.put("in_latest_paid", latest);
        com.stripe.model.Charge charge = new com.stripe.model.Charge();
        charge.setId("ch_latest");
        charge.setAmount(11988L);
        charge.setAmountCaptured(11988L);
        charge.setAmountRefunded(0L);
        charge.setDisputed(false);
        charge.setPaid(true);
        charge.setStatus("succeeded");
        charge.setCurrency("usd");
        service.chargesById.put("ch_latest", charge);

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_3");

        assertEquals("cs_test_manual_upgrade", result.getSessionId());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getEnabled());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getDescription()
                .contains("basic_yearly"));
        assertEquals(
                "subscription_upgrade_manual",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("purchase_type"));
        assertEquals(
                "plus_yearly",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("target_plan_code"));
    }

    @Test
    void manualUpgradeCheckoutKeepsPendingScheduleUntilPayment() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(21L);
        current.setClerkUserId("user_1");
        current.setPlanCode("basic_yearly");
        current.setTier("basic");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_old");
        current.setPendingPlanCode("free");
        current.setPendingEffectiveAt(LocalDateTime.parse("2027-06-24T10:00:00"));
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2027-06-24T10:00:00"));
        current.setQuotaPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));

        SubscriptionPlanEntity currentPlan = plan("basic_yearly", "basic", "year", 11988);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_basic_yearly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("plus_yearly", "plus", "year", 19188);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_plus_yearly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        long startEpoch = current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC);
        long endEpoch = current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC);
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_old",
                "price_basic_yearly",
                startEpoch,
                endEpoch);
        service.subscriptionToRetrieve.setCurrency("usd");
        service.subscriptionToRetrieve.setStatus("active");
        service.subscriptionToRetrieve.setCustomer("cus_123");
        service.subscriptionToRetrieve.setLatestInvoice("in_latest_paid");
        Invoice latest = new Invoice();
        latest.setId("in_latest_paid");
        latest.setCurrency("usd");
        latest.setAmountPaid(11988L);
        latest.setSubtotal(11988L);
        latest.setSubtotalExcludingTax(11988L);
        latest.setPaid(true);
        latest.setStatus("paid");
        latest.setCustomer("cus_123");
        latest.setSubscription("sub_123");
        latest.setCharge("ch_latest");
        latest.setPeriodStart(startEpoch);
        latest.setPeriodEnd(endEpoch);
        addInvoiceLine(latest, "price_basic_yearly", startEpoch, endEpoch, "usd");
        service.invoicesById.put("in_latest_paid", latest);
        com.stripe.model.Charge charge = new com.stripe.model.Charge();
        charge.setId("ch_latest");
        charge.setAmount(11988L);
        charge.setAmountCaptured(11988L);
        charge.setAmountRefunded(0L);
        charge.setDisputed(false);
        charge.setPaid(true);
        charge.setStatus("succeeded");
        charge.setCurrency("usd");
        service.chargesById.put("ch_latest", charge);
        service.existingScheduleToRetrieve = schedule("sub_sched_old");
        service.existingScheduleToRetrieve.setSubscription(service.subscriptionToRetrieve.getId());

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_4");

        assertEquals("cs_test_manual_upgrade", result.getSessionId());
        // 放弃/未完成支付时不得丢失已排期的待切换变更：创建 Checkout 不释放 Schedule。
        assertNull(service.releasedScheduleId);
        assertEquals("sub_sched_old", service.subscriptionToRetrieve.getSchedule());
        assertEquals("free", current.getPendingPlanCode());
        assertNotNull(current.getPendingEffectiveAt());
    }

    @Test
    void proTrialManualUpgradeKeepsConversionScheduleAndPendingTarget() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(31L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_trial_to_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_intro");
        current.setSubscriptionPhase("intro");
        current.setPendingPlanCode("pro_monthly");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).withNano(0));
        current.setPendingEffectiveAt(current.getCurrentPeriodStart().plusDays(7));
        current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusDays(7));
        current.setQuotaPeriodStart(current.getCurrentPeriodStart());

        SubscriptionPlanEntity currentPlan = plan("pro_trial_to_monthly", "pro", "month", 299);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_pro_trial_monthly");
        currentPlan.setConvertsToPlanCode("pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("pro_monthly", "pro", "month", 7999);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_pro_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_intro",
                "price_pro_trial_monthly",
                current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
        service.subscriptionToRetrieve.setCustomer(current.getStripeCustomerId());
        service.subscriptionToRetrieve.setStatus("active");
        service.existingScheduleToRetrieve = schedule("sub_sched_intro");

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "pro_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_6");

        assertEquals("cs_test_manual_upgrade", result.getSessionId());
        assertEquals(7999, result.getQuotedAmountCents());
        assertEquals("monthly_full", result.getUpgradeChargeType());
        // The trial Schedule is the fallback conversion if this checkout is abandoned.
        assertNull(service.releasedScheduleId);
        assertEquals("sub_sched_intro", service.subscriptionToRetrieve.getSchedule());
        assertEquals("pro_monthly", current.getPendingPlanCode());
        assertNotNull(current.getPendingEffectiveAt());
        // The 7-day intro fee is never credited and its invoice is never read.
        assertEquals(0, service.invoiceRetrieveAttempts);

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals("subscription_upgrade_manual", order.getOrderType());
        assertEquals("pro_trial_to_monthly", order.getPlanCode());
        assertEquals("pro_monthly", order.getTargetPlanCode());
        assertEquals("monthly_full", order.getUpgradeChargeType());
        assertEquals(7999, order.getPriceCents());
        assertTrue(order.getBizContext().contains("\"current_net_paid_cents\":0"));
    }

    @Test
    void proTrialUpgradeCheckoutPreservesCancellationAndSchedule() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(32L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_trial_to_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setCancelAtPeriodEnd(true);
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_intro");
        current.setPendingPlanCode("pro_monthly");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).withNano(0));
        current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusDays(7));
        current.setQuotaPeriodStart(current.getCurrentPeriodStart());

        SubscriptionPlanEntity currentPlan = plan("pro_trial_to_monthly", "pro", "month", 299);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_pro_trial_monthly");
        currentPlan.setConvertsToPlanCode("pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("pro_monthly", "pro", "month", 7999);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_pro_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_intro",
                "price_pro_trial_monthly",
                current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
        service.subscriptionToRetrieve.setCustomer(current.getStripeCustomerId());
        service.subscriptionToRetrieve.setStatus("active");
        service.subscriptionToRetrieve.setCancelAtPeriodEnd(true);
        service.subscriptionToRetrieve.setCanceledAt(1782302400L);
        service.existingScheduleToRetrieve = schedule("sub_sched_intro");

        service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "pro_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_7");

        assertNull(service.lastSubscriptionUpdateParams);
        assertTrue(current.getCancelAtPeriodEnd());
        assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        var saved = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(saved.capture());
        assertTrue(saved.getValue().getBizContext().contains("\"checkout_canceled_at\":1782302400"));
        assertNull(service.releasedScheduleId);
        assertEquals("pro_monthly", current.getPendingPlanCode());
    }

    @Test
    void proAnnualTrialManualUpgradeQuotesFullAnnualPriceWithoutInvoiceCredit() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(33L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_trial_to_yearly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_intro");
        current.setPendingPlanCode("pro_yearly");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).withNano(0));
        current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusDays(7));
        current.setQuotaPeriodStart(current.getCurrentPeriodStart());

        SubscriptionPlanEntity currentPlan = plan("pro_trial_to_yearly", "pro", "year", 299);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_pro_trial_yearly");
        currentPlan.setConvertsToPlanCode("pro_yearly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("pro_yearly", "pro", "year", 38388);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_pro_yearly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_intro",
                "price_pro_trial_yearly",
                current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
        service.subscriptionToRetrieve.setCustomer(current.getStripeCustomerId());
        service.subscriptionToRetrieve.setStatus("active");
        service.existingScheduleToRetrieve = schedule("sub_sched_intro");

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "pro_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_8");

        assertEquals(38388, result.getQuotedAmountCents());
        assertEquals("annual_full", result.getUpgradeChargeType());
        // A year-interval trial would otherwise read its 7-day invoice as upgrade credit.
        assertEquals(0, service.invoiceRetrieveAttempts);
        assertNull(service.releasedScheduleId);
        assertEquals("pro_yearly", current.getPendingPlanCode());
    }

    @Test
    void proTrialCanBuyLowerTierPlanImmediately() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(34L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_trial_to_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_intro");
        current.setSubscriptionPhase("intro");
        current.setPendingPlanCode("pro_monthly");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).withNano(0));
        current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusDays(7));
        current.setQuotaPeriodStart(current.getCurrentPeriodStart());

        SubscriptionPlanEntity currentPlan = plan("pro_trial_to_monthly", "pro", "month", 299);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_pro_trial_monthly");
        currentPlan.setConvertsToPlanCode("pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 3999);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_plus_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_intro",
                "price_pro_trial_monthly",
                current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
        service.subscriptionToRetrieve.setCustomer(current.getStripeCustomerId());
        service.subscriptionToRetrieve.setStatus("active");
        service.existingScheduleToRetrieve = schedule("sub_sched_intro");

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "plus_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_9");

        assertEquals("cs_test_manual_upgrade", result.getSessionId());
        assertEquals(3999, result.getQuotedAmountCents());
        assertEquals("monthly_full", result.getUpgradeChargeType());
        assertEquals("plus_monthly", result.getTargetPlanCode());
        // Abandoning this checkout must still convert to Pro at trial end.
        assertNull(service.releasedScheduleId);
        assertEquals("pro_monthly", current.getPendingPlanCode());

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals("subscription_upgrade_manual", order.getOrderType());
        assertEquals("pro_trial_to_monthly", order.getPlanCode());
        assertEquals("plus_monthly", order.getTargetPlanCode());
        assertEquals("monthly_full", order.getUpgradeChargeType());
        assertEquals(3999, order.getPriceCents());
    }

    @Test
    void convertedYearlyTrialMigrationVoidsUnpaidInvoiceAndSwitchesToMonthly() throws Exception {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class)))
                .thenReturn(convertedYearlyTrialSubscription(51L, "user_1"));
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class)))
                .thenReturn(yearlyProPlan(), monthlyProPlan());
        when(rechargeOrderMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123", null, "price_pro_yearly", 1789539935L, 1818677935L);
        Invoice openAnnualInvoice = new Invoice();
        openAnnualInvoice.setId("in_open_annual");
        service.openInvoicesToReturn = List.of(openAnnualInvoice);

        var outcome = service.migrateConvertedYearlyTrialToMonthly("user_1");

        assertEquals(ConvertedYearlyTrialMigrationOutcome.VOIDED_AND_SWITCHED_TO_MONTHLY, outcome);
        assertEquals(List.of("in_open_annual"), service.voidedInvoiceIds);
        assertEquals(7999, service.lastCreatedInvoiceItemAmount);
        assertEquals(1, service.createdInvoiceCount);
        assertNotNull(service.lastSubscriptionUpdateParams);
        assertNotNull(service.lastSubscriptionUpdateParams.getTrialEnd());
    }

    @Test
    void convertedYearlyTrialMigrationRespectsScheduledCancellation() throws Exception {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class)))
                .thenReturn(convertedYearlyTrialSubscription(52L, "user_2"));
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class)))
                .thenReturn(yearlyProPlan(), monthlyProPlan());
        when(rechargeOrderMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123", null, "price_pro_yearly", 1789539935L, 1818677935L);
        service.subscriptionToRetrieve.setCancelAtPeriodEnd(true);
        Invoice openAnnualInvoice = new Invoice();
        openAnnualInvoice.setId("in_open_annual");
        service.openInvoicesToReturn = List.of(openAnnualInvoice);

        var outcome = service.migrateConvertedYearlyTrialToMonthly("user_2");

        assertEquals(ConvertedYearlyTrialMigrationOutcome.VOIDED_ONLY_CANCEL_AT_PERIOD_END, outcome);
        assertEquals(List.of("in_open_annual"), service.voidedInvoiceIds);
        assertNull(service.lastCreatedInvoiceItemAmount);
        assertEquals(0, service.createdInvoiceCount);
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void convertedYearlyTrialMigrationSchedulesMonthlySwitchWhenAnnualTermPaid() throws Exception {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class)))
                .thenReturn(convertedYearlyTrialSubscription(53L, "user_3"));
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class)))
                .thenReturn(yearlyProPlan(), monthlyProPlan());
        when(rechargeOrderMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123", null, "price_pro_yearly", 1789539935L, 1818677935L);
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        var outcome = service.migrateConvertedYearlyTrialToMonthly("user_3");

        assertEquals(ConvertedYearlyTrialMigrationOutcome.SCHEDULED_MONTHLY_AT_PERIOD_END, outcome);
        assertEquals(1, service.createdSchedules);
        assertEquals(1, service.updatedSchedules);
        assertNull(service.lastCreatedInvoiceItemAmount);
        assertEquals(0, service.createdInvoiceCount);
    }

    @Test
    void convertedYearlyTrialMigrationSkipsSubscriptionsWithoutYearlyTrialOrder() throws Exception {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class)))
                .thenReturn(convertedYearlyTrialSubscription(54L, "user_4"));
        when(rechargeOrderMapper.selectCount(any(Wrapper.class))).thenReturn(0L);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var outcome = service.migrateConvertedYearlyTrialToMonthly("user_4");

        assertEquals(ConvertedYearlyTrialMigrationOutcome.SKIPPED, outcome);
        assertEquals(0, service.createdInvoiceCount);
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void convertedYearlyTrialMigrationSkipsSubscriptionsAlreadyOnMonthlyPlan() throws Exception {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class)))
                .thenReturn(convertedYearlyTrialSubscription(55L, "user_5"));
        when(rechargeOrderMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(monthlyProPlan());

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var outcome = service.migrateConvertedYearlyTrialToMonthly("user_5");

        assertEquals(ConvertedYearlyTrialMigrationOutcome.SKIPPED, outcome);
        assertEquals(0, service.createdInvoiceCount);
    }

    private UserSubscriptionEntity convertedYearlyTrialSubscription(long id, String clerkUserId) {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(id);
        current.setClerkUserId(clerkUserId);
        current.setPlanCode("pro_yearly");
        current.setTier("pro");
        current.setStatus("past_due");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-09-16T06:19:35"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2027-09-16T06:19:35"));
        return current;
    }

    private SubscriptionPlanEntity yearlyProPlan() {
        SubscriptionPlanEntity plan = plan("pro_yearly", "pro", "year", 38388);
        plan.setStripePriceId("price_pro_yearly");
        return plan;
    }

    private SubscriptionPlanEntity monthlyProPlan() {
        SubscriptionPlanEntity plan = plan("pro_monthly", "pro", "month", 7999);
        plan.setStripePriceId("price_pro_monthly");
        return plan;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void canceledMembershipResumesOnlyThroughConfirmedSchedule(boolean failWrite) throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(22L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setCancelAtPeriodEnd(true);
        current.setStripeSubscriptionId("sub_123");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-24T10:00:00"));

        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 3999);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_plus_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        if (!failWrite) when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService() {
            @Override protected long resolveBusinessNowEpoch(Subscription sub) { return sub.getCurrentPeriodStart()+3600; }
        };
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                null,
                "price_pro_monthly",
                1782302367L,
                1784894367L);
        service.subscriptionToRetrieve.setStatus("active");
        service.subscriptionToRetrieve.setCancelAtPeriodEnd(true);
        var paid = new Invoice();
        paid.setId("in_latest_paid"); paid.setStatus("paid"); paid.setAmountPaid(7999L); paid.setAttempted(true);
        service.invoicesById.put(paid.getId(), paid);
        service.replacementScheduleToCreate = scheduleWithPhases("sub_sched_new",
                phase(1782302367L, 1784894367L, "price_pro_monthly", 1L, null));
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        if (failWrite) {
            service.scheduleUpdateFailure = new InvalidRequestException("target unavailable", "price",
                    "req_failure", "resource_missing", 404, null);
            assertThrows(BillingDomainException.class, () -> service.downgradeSubscription("user_1", "plus_monthly"));
            assertEquals(1, service.scheduleUpdateAttempts);
            assertEquals("sub_sched_new", service.releasedScheduleId);
            assertEquals(Boolean.TRUE, service.preservedCancelDate);
            assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
            assertTrue(current.getCancelAtPeriodEnd());
            assertNull(service.lastSubscriptionUpdateParams);
            assertNull(current.getPendingPlanCode());
            return;
        }
        var result = service.downgradeSubscription("user_1", "plus_monthly");

        assertEquals("plus_monthly", result.getPendingPlanCode());
        assertNull(service.lastSubscriptionUpdateParams);
        assertFalse(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        assertFalse(current.getCancelAtPeriodEnd());
        // A resume sent while the old panel still showed Pro ending must not undo this reservation.
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService",
                org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class));
        for (int attempt = 0; attempt < 2; attempt++) {
            var changed = assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_1", "sub_123"));
            assertEquals("PAYMENT_PROCESSING", changed.getCode());
            assertEquals("sub_sched_new", service.subscriptionToRetrieve.getSchedule());
            assertEquals("sub_sched_new", current.getStripeScheduleId());
            assertEquals("plus_monthly", current.getPendingPlanCode());
            assertNull(service.releasedScheduleId);
        }
    }

    @Test
    void downgradeSubscriptionPricesTargetFromContractZone() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(23L);
        current.setClerkUserId("user_zone_dg");
        current.setPlanCode("pro_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeSubscriptionId("sub_zone_dg");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-10-26T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-11-26T10:00:00"));
        current.setPricingZone("Z090");
        current.setPriceVersion("regional-20261018-v1");
        current.setCurrency("sgd");
        current.setPricingCountry("SG");

        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 3499);
        currentPlan.setCurrency("sgd");
        currentPlan.setStripePriceId("price_z090_pro");
        currentPlan.setIsActive(true);
        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 4599);
        targetPlan.setCurrency("sgd");
        targetPlan.setStripePriceId("price_z090_plus");
        targetPlan.setIsActive(true);

        var zoneMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class);
        var routeMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class);
        var priceMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class);
        var aliasMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class);
        when(zoneMapper.selectList(any())).thenReturn(List.of(zoneRow("Z090", "SG", true)));
        when(routeMapper.selectList(any())).thenReturn(List.of());
        var proBinding = monthlyBinding("Z090", "price_z090_pro");
        proBinding.setStripeProductId(null);
        proBinding.setCurrencyAmounts("{\"sgd\":{\"amountMinor\":3499}}");
        var plusBinding = monthlyBinding("Z090", "price_z090_plus");
        plusBinding.setSkuCode("plus_monthly");
        plusBinding.setStripeProductId(null);
        plusBinding.setCurrencyAmounts("{\"sgd\":{\"amountMinor\":4599}}");
        when(priceMapper.selectList(any())).thenReturn(List.of(proBinding, plusBinding));
        when(aliasMapper.selectList(any())).thenReturn(List.of());
        var zonedPricing = new ZonePricingSelectionService(
                new ZonePricingCatalog(zoneMapper, routeMapper, priceMapper, aliasMapper, 60), regionalPricing);

        var targetPrice = new com.stripe.model.Price();
        targetPrice.setId("price_z090_plus");
        targetPrice.setCurrency("sgd");
        targetPrice.setUnitAmount(4599L);
        targetPrice.setActive(true);
        targetPrice.setLivemode(false);
        var recurring = new com.stripe.model.Price.Recurring();
        recurring.setInterval("month");
        recurring.setIntervalCount(1L);
        targetPrice.setRecurring(recurring);
        when(regionalPrices.retrieve("price_z090_plus", false)).thenReturn(targetPrice);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService(zonedPricing);
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription("sub_zone_dg", null, "price_z090_pro", 1793000000L, 1795600000L);
        service.subscriptionToRetrieve.setCurrency("sgd");
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        var result = service.downgradeSubscription("user_zone_dg", "plus_monthly");

        assertEquals("plus_monthly", result.getPendingPlanCode());
        var phases = service.lastScheduleUpdateParams.getPhases();
        assertEquals("price_z090_plus", phases.get(1).getItems().get(0).getPrice());
        assertEquals("sgd", phases.get(1).getCurrency());
    }

    @Test
    void manualUpgradeCheckoutSnapshotsCancellationWithoutResuming() throws Exception {
        checkCanceledUpgradeCheckout(false);
    }

    @Test
    void failedUpgradeCheckoutCreationDoesNotResumeRenewal() throws Exception {
        checkCanceledUpgradeCheckout(true);
    }

    private void checkCanceledUpgradeCheckout(boolean failCreation) throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(22L);
        current.setClerkUserId("user_1");
        current.setPlanCode("basic_monthly");
        current.setTier("basic");
        current.setStatus("active");
        current.setCancelAtPeriodEnd(true);
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_123");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(LocalDateTime.now(java.time.ZoneOffset.UTC).minusDays(1).withNano(0));
        current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusMonths(1));
        current.setQuotaPeriodStart(current.getCurrentPeriodStart());

        SubscriptionPlanEntity currentPlan = plan("basic_monthly", "basic", "month", 1999);
        currentPlan.setCurrency("usd");
        currentPlan.setStripePriceId("price_basic_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 3999);
        targetPlan.setCurrency("usd");
        targetPlan.setStripePriceId("price_plus_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate(current.getClerkUserId())).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        if (!failCreation) when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService() {
            @Override
            Session createStripeCheckoutSession(SessionCreateParams params, RequestOptions options)
                    throws com.stripe.exception.StripeException {
                if (failCreation) throw new com.stripe.exception.ApiConnectionException("Checkout unavailable");
                return super.createStripeCheckoutSession(params, options);
            }
        };
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                null,
                "price_basic_monthly",
                current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
        service.subscriptionToRetrieve.setCustomer(current.getStripeCustomerId());
        service.subscriptionToRetrieve.setStatus("active");
        service.subscriptionToRetrieve.setCancelAtPeriodEnd(true);
        service.subscriptionToRetrieve.setCanceledAt(1782302400L);

        if (failCreation) {
            assertEquals("STRIPE_ERROR", assertThrows(BillingDomainException.class,
                    () -> service.createSubscriptionCheckout("user_1", "user@example.com", "plus_monthly",
                            "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled",
                            "resume_tok_5")).getCode());
            assertTrue(current.getCancelAtPeriodEnd());
            assertNull(service.lastSubscriptionUpdateParams);
            verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
            return;
        }
        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "plus_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_5");

        assertEquals("cs_test_manual_upgrade", result.getSessionId());
        assertNull(service.lastSubscriptionUpdateParams);
        assertTrue(current.getCancelAtPeriodEnd());
        assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        var saved = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(saved.capture());
        assertTrue(saved.getValue().getBizContext().contains("\"checkout_canceled_at\":1782302400"));
    }

    @Test
    void buildManualUpgradeCheckoutIdempotencyKeyUsesOrderNumber() {
        assertEquals(
                "manual-upgrade-checkout:RO202606230001",
                BillingDomainServiceImpl.buildManualUpgradeCheckoutIdempotencyKey("RO202606230001"));
        assertFalse(
                BillingDomainServiceImpl.buildManualUpgradeCheckoutIdempotencyKey("RO202606230001")
                        .equals(BillingDomainServiceImpl.buildManualUpgradeCheckoutIdempotencyKey("RO202606230002")));
    }

    @Test
    void resolveUpgradeSuccessUrlDoesNotAppendCheckoutSessionPlaceholder() {
        BillingDomainServiceImpl service = service();

        assertEquals(
                "http://localhost:3001/payment-success?foo=bar&resumeToken=resume_tok_1",
                service.resolveUpgradeSuccessUrl(
                        "http://localhost:3001/payment-success?foo=bar",
                        "resume_tok_1"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"missing", "unknown", "owner", "id", "lost", "paid", "processing"})
    void uncertainUpgradeMustKeepOrderAndPointer(String scenario) {
        var current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setPendingUpgradeOrderNo("RO_still_open");
        var old = new RechargeOrderEntity();
        old.setClerkUserId("user_1");
        old.setOrderType("subscription_upgrade_manual");
        old.setStatus("pending_checkout");
        old.setStripeSessionId("missing".equals(scenario) ? null : "cs_old");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(old));
        var service = new TestBillingDomainService() {
            @Override Session expireStripeCheckoutSession(Session session) {
                if ("paid".equals(scenario)) {
                    session.setStatus("complete");
                    session.setPaymentStatus("paid");
                }
                return session;
            }
        };
        var session = new Session();
        session.setId("id".equals(scenario) ? "cs_other" : "cs_old");
        session.setClientReferenceId("owner".equals(scenario) ? "other" : "user_1");
        session.setStatus("unknown".equals(scenario) ? null : "open");
        session.setPaymentStatus("processing".equals(scenario) ? null : "unpaid");
        ((TestBillingDomainService) service).sessionsById.put("cs_old", session);
        assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class,
                () -> service.clearPendingUpgradeStateForRetry(current)).getCode());
        assertEquals("RO_still_open", current.getPendingUpgradeOrderNo());
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void clearPendingUpgradeStateForRetryKeepsDeferredPlanChange() {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(10L);
        current.setClerkUserId("user_1");
        current.setPendingPlanCode("plus_monthly");
        current.setPendingUpgradeOrderNo("RO202606230001");

        BillingDomainServiceImpl service = service();
        service.clearPendingUpgradeStateForRetry(current);

        // 只重置升级 Checkout 记账；已排期的套餐变更（deferred change）必须保留。
        assertEquals("plus_monthly", current.getPendingPlanCode());
        assertNull(current.getPendingUpgradeOrderNo());
        assertNull(current.getPendingUpgradeExpiresAt());
        verify(rechargeOrderMapper, never()).update(isNull(), any(Wrapper.class));
        verify(userSubscriptionMapper).update(isNull(), any(Wrapper.class));
    }

    @Test
    void clearPendingUpgradeStateForRetryExpiresOpenStripeCheckoutBeforeLocalState() {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(11L);
        current.setClerkUserId("user_1");
        current.setPendingPlanCode("plus_yearly");
        current.setPendingUpgradeOrderNo("RO_old");

        RechargeOrderEntity oldOrder = new RechargeOrderEntity();
        oldOrder.setId(301L);
        oldOrder.setClerkUserId("user_1");
        oldOrder.setOrderType("subscription_upgrade_manual");
        oldOrder.setStripeSessionId("cs_old_upgrade");
        oldOrder.setStatus("pending_checkout");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(oldOrder));

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutSessionStatus = "open";

        service.clearPendingUpgradeStateForRetry(current);

        assertEquals("cs_old_upgrade", service.expiredCheckoutSessionId);
        verify(rechargeOrderMapper).update(isNull(), any(Wrapper.class));
    }

    private TestBillingDomainService canceledTrial(UserSubscriptionEntity current) throws Exception {
        current.setId(123L);
        current.setPlanCode("pro_trial_to_monthly");
        current.setSubscriptionPhase("intro");
        current.setCancelAtPeriodEnd(true);
        long start = Instant.now().minusSeconds(86400).getEpochSecond();
        var remote = subscription("sub_badge", null, "price_week", start, start + 7 * 86400);
        remote.setStartDate(start);
        var recurring = new com.stripe.model.Price.Recurring();
        recurring.setInterval("week");
        remote.getItems().getData().get(0).getPrice().setRecurring(recurring);
        remote.setStatus("active");
        remote.setCancelAtPeriodEnd(true);
        remote.setCancelAt(remote.getCurrentPeriodEnd());
        remote.setMetadata(Map.of("plan_code", current.getPlanCode(), "conversion_plan_code", "pro_monthly"));
        var trial = plan(current.getPlanCode(), "pro", "week", 299);
        trial.setStripePriceId("price_week");
        var monthly = plan("pro_monthly", "pro", "month", 1999);
        monthly.setStripePriceId("price_month");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class)))
                .thenAnswer(call -> {
                    com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?> query = call.getArgument(0);
                    query.getSqlSegment();
                    return query.getParamNameValuePairs().containsValue(trial.getPlanCode()) ? trial : monthly;
                });
        var service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = remote;
        service.replacementScheduleToCreate = scheduleWithPhases("sched_resume",
                phase(start, remote.getCurrentPeriodEnd(), "price_week", 1L, null));
        service.replacementScheduleToCreate.setSubscription(remote.getId());
        return service;
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"retry", "scheduled_cancel", "no_marker", "changed_price", "changed_target"})
    void trialResumeCanReconcileAfterWriteAndReadTimeout(String scenario) throws Exception {
        var current = stubLegacyProBadgeAccount();
        var first = canceledTrial(current);
        first.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("write timeout");
        first.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("read timeout");
        assertThrows(BillingDomainException.class, () -> first.resumeSubscription("user_badge", "sub_badge"));
        assertTrue(first.subscriptionToRetrieve.getCancelAtPeriodEnd());
        assertNull(first.releasedScheduleId);
        var retry = new TestBillingDomainService();
        setStripeSecretKey(retry, "sk_test_123");
        retry.subscriptionToRetrieve = first.subscriptionToRetrieve;
        var schedule = first.storedSchedules.get("sched_resume");
        retry.existingScheduleToRetrieve = schedule;
        assertEquals("sched_resume", schedule.getMetadata().get("intro_resume_schedule"));
        if ("scheduled_cancel".equals(scenario)) {
            retry.subscriptionToRetrieve.setCancelAtPeriodEnd(false);
            schedule.setEndBehavior("cancel");
        } else if ("no_marker".equals(scenario)) {
            schedule.setMetadata(Map.of());
        } else if ("changed_price".equals(scenario)) {
            schedule.getPhases().get(0).getItems().get(0).setPrice("price_other");
        } else if ("changed_target".equals(scenario)) {
            schedule.getMetadata().put("intro_resume_target", "price_other");
        }
        if ("retry".equals(scenario) || "scheduled_cancel".equals(scenario)) {
            retry.resumeSubscription("user_badge", "sub_badge");
            assertEquals("pro_monthly", current.getPendingPlanCode());
            assertEquals(1, retry.scheduleUpdateAttempts);
            assertEquals(first.lastScheduleUpdateOptions.getIdempotencyKey(), retry.lastScheduleUpdateOptions.getIdempotencyKey());
        } else {
            assertThrows(BillingDomainException.class, () -> retry.resumeSubscription("user_badge", "sub_badge"));
            assertTrue(retry.subscriptionToRetrieve.getCancelAtPeriodEnd());
            assertEquals(0, retry.scheduleUpdateAttempts);
        }
        assertEquals(0, retry.createdSchedules);
        assertNull(retry.releasedScheduleId);
        assertNull(retry.lastSubscriptionUpdateParams);
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"valid", "cancel", "invalid_end", "wrong_user"})
    void resumeAcceptsConfirmedFiniteConversionPhase(String variant) throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        var remote = service.subscriptionToRetrieve;
        long end = remote.getCurrentPeriodEnd();
        long nextEnd = Instant.ofEpochSecond(end).atOffset(java.time.ZoneOffset.UTC).plusMonths(1).toEpochSecond();
        var schedule = scheduleWithPhases("sched_confirmed",
                phase(remote.getCurrentPeriodStart(), end, "price_week", 1L, null),
                phase(end, nextEnd, "price_month", 1L, null));
        schedule.setSubscription(remote.getId());
        schedule.setEndBehavior("release");
        schedule.setMetadata(Map.of("pending_plan_code", "pro_monthly", "change_type", "intro_trial_conversion",
                "intro_resume_schedule", schedule.getId(), "intro_resume_user", current.getClerkUserId(),
                "intro_resume_target", "price_month", "intro_resume_end", String.valueOf(end)));
        remote.setSchedule(schedule.getId());
        remote.setCancelAtPeriodEnd(false);
        remote.setCancelAt(null);
        service.existingScheduleToRetrieve = schedule;
        if ("cancel".equals(variant)) schedule.setEndBehavior("cancel");
        if ("invalid_end".equals(variant)) schedule.getPhases().get(1).setEndDate(end);
        if ("wrong_user".equals(variant)) {
            var metadata = new java.util.HashMap<>(schedule.getMetadata());
            metadata.put("intro_resume_user", "other");
            schedule.setMetadata(metadata);
        }
        if (!"valid".equals(variant)) {
            assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
            assertTrue(current.getCancelAtPeriodEnd());
            assertNull(service.releasedScheduleId);
            return;
        }
        service.resumeSubscription("user_badge", "sub_badge");
        assertFalse(current.getCancelAtPeriodEnd());
        assertEquals(schedule.getId(), current.getStripeScheduleId());
        assertEquals("pro_monthly", current.getPendingPlanCode());
    }

    @Test
    void deferredChangeMustNotEnableWeeklyPrice() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        current.setPlanCode("pro_monthly");
        current.setSubscriptionPhase("standard");
        var pro = plan("pro_monthly", "pro", "month", 7999);
        pro.setStripePriceId("price_pro_monthly");
        var plus = plan("plus_monthly", "plus", "month", 3999);
        plus.setStripePriceId("price_plus_monthly");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plus, pro);
        service.scheduleUpdateFailure = new InvalidRequestException("Unavailable target", "price",
                "req_x", "resource_missing", 404, null);
        assertThrows(BillingDomainException.class, () -> service.downgradeSubscription("user_badge", "plus_monthly"));
        assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void staleLocalPlanMustNotEnableWeeklyRenewal() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        current.setPlanCode("pro_monthly");
        service.subscriptionToRetrieve.setMetadata(Map.of());
        service.subscriptionToRetrieve.setSchedule("sched_existing");
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        assertNull(service.releasedScheduleId);
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void trialResumeRestoresOriginalBoundaryAndRepeatedResumeKeepsTheSchedule() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        Long end = service.subscriptionToRetrieve.getCurrentPeriodEnd();
        service.resumeSubscription("user_badge", "sub_badge");
        service.resumeSubscription("user_badge", "sub_badge");
        assertEquals(1, service.createdSchedules);
        assertEquals(1, service.scheduleUpdateAttempts);
        assertNull(service.releasedScheduleId);
        assertNull(service.lastSubscriptionUpdateParams);
        assertFalse(current.getCancelAtPeriodEnd());
        assertEquals("sched_resume", current.getStripeScheduleId());
        assertEquals("pro_monthly", current.getPendingPlanCode());
        assertEquals(LocalDateTime.ofEpochSecond(end, 0, java.time.ZoneOffset.UTC), current.getPendingEffectiveAt());
        var phases = service.lastScheduleUpdateParams.getPhases();
        assertEquals(end, phases.get(0).getEndDate());
        assertEquals(end, phases.get(1).getStartDate());
        assertEquals("price_month", phases.get(1).getItems().get(0).getPrice());
    }

    @Test
    void trialResumeRejectsAlreadyRenewedWeekAndChangedTargetBeforeWriting() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        var remote = service.subscriptionToRetrieve;
        remote.setStartDate(remote.getCurrentPeriodStart() - 7 * 86400);
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        remote.setStartDate(remote.getCurrentPeriodStart());
        remote.setMetadata(Map.of("plan_code", current.getPlanCode(), "conversion_plan_code", "pro_yearly"));
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        assertEquals(0, service.createdSchedules);
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void trialResumeDoesNotOverwriteForeignSchedule() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.subscriptionToRetrieve.setSchedule("sched_other");
        service.existingScheduleToRetrieve = schedule("sched_other");
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        assertEquals(0, service.createdSchedules);
        assertEquals(0, service.scheduleUpdateAttempts);
        assertNull(service.releasedScheduleId);
    }

    @Test
    void trialResumeAcceptsTimedOutWriteOnlyAfterReadback() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        service.applyScheduleUpdateBeforeFailure = true;
        service.resumeSubscription("user_badge", "sub_badge");
        assertFalse(current.getCancelAtPeriodEnd());
        assertEquals("pro_monthly", current.getPendingPlanCode());
    }

    @Test
    void trialResumeFailureDoesNotEnableWeeklyRenewal() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("timeout");
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        assertTrue(current.getCancelAtPeriodEnd());
        assertTrue(service.subscriptionToRetrieve.getCancelAtPeriodEnd());
        assertEquals("sched_resume", service.releasedScheduleId);
        assertNull(service.lastSubscriptionUpdateParams);
    }

    @Test
    void trialResumeUnknownReadbackDoesNotReleasePossiblyAppliedSchedule() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.scheduleRetrieveFailure = new com.stripe.exception.ApiConnectionException("readback timeout");
        assertThrows(BillingDomainException.class, () -> service.resumeSubscription("user_badge", "sub_badge"));
        assertNull(service.releasedScheduleId);
        service.scheduleRetrieveFailure = null;
        service.resumeSubscription("user_badge", "sub_badge");
        assertEquals(1, service.createdSchedules);
        assertEquals("pro_monthly", current.getPendingPlanCode());
    }

    @Test
    void repeatedCancellationAndResumeCorrectRemoteDrift() throws Exception {
        for (boolean cancel : List.of(true, false)) {
            var current = stubLegacyProBadgeAccount();
            current.setCancelAtPeriodEnd(cancel);
            var service = new TestBillingDomainService();
            setStripeSecretKey(service, "sk_test_123");
            var remote = subscription("sub_badge", null, "price_month", 100L, 200L);
            var recurring = new com.stripe.model.Price.Recurring();
            recurring.setInterval("month");
            remote.getItems().getData().get(0).getPrice().setRecurring(recurring);
            remote.setMetadata(Map.of("plan_code", "pro_trial_to_monthly"));
            remote.setStatus("active");
            remote.setCancelAtPeriodEnd(!cancel);
            service.subscriptionToRetrieve = remote;
            if (cancel) service.cancelAtPeriodEnd("user_badge");
            else service.resumeSubscription("user_badge", "sub_badge");
            assertEquals(cancel, service.lastSubscriptionUpdateParams.getCancelAtPeriodEnd());
            assertEquals(cancel, current.getCancelAtPeriodEnd());
            service.lastSubscriptionUpdateParams = null;
            current.setCancelAtPeriodEnd(!cancel);
            if (cancel) service.cancelAtPeriodEnd("user_badge");
            else service.resumeSubscription("user_badge", "sub_badge");
            assertNull(service.lastSubscriptionUpdateParams);
            assertEquals(cancel, current.getCancelAtPeriodEnd());
        }
    }

    @Test
    void unconfirmedCancellationCannotReturnSuccess() throws Exception {
        var current = stubLegacyProBadgeAccount();
        current.setCancelAtPeriodEnd(false);
        var service = new TestBillingDomainService() {
            @Override
            Subscription updateStripeSubscription(Subscription subscription, SubscriptionUpdateParams params) {
                return subscription;
            }
        };
        setStripeSecretKey(service, "sk_test_123");
        assertEquals("STRIPE_ERROR", assertThrows(BillingDomainException.class,
                () -> service.cancelAtPeriodEnd("user_badge")).getCode());
        assertEquals(false, current.getCancelAtPeriodEnd());
    }

    @Test
    void canSkipCancellationUpdateOnlyWhenNoManagedScheduleExists() {
        assertTrue(BillingDomainServiceImpl.canSkipCancellationUpdate(
                true,
                true,
                null,
                null));
        assertFalse(BillingDomainServiceImpl.canSkipCancellationUpdate(
                true,
                true,
                "sub_sched_local",
                null));
        assertFalse(BillingDomainServiceImpl.canSkipCancellationUpdate(
                false,
                false,
                null,
                "sub_sched_remote"));
    }

    @Test
    void shouldClearPendingScheduleStateWhenCancelingWithoutScheduleButPendingPlanExists() {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setPendingPlanCode("basic_yearly");

        assertTrue(BillingDomainServiceImpl.shouldClearPendingScheduleStateBeforeCancellation(
                true,
                null,
                current));
    }

    @Test
    void shouldNotClearPendingScheduleStateWhenResumingWithoutScheduleAndOnlyPendingPlanExists() {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setPendingPlanCode("basic_yearly");

        assertFalse(BillingDomainServiceImpl.shouldClearPendingScheduleStateBeforeCancellation(
                false,
                null,
                current));
    }

    @Test
    void downgradeSubscriptionReleasesExistingScheduleBeforeCreatingReplacement() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(30L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_old");
        current.setPendingPlanCode("plus_yearly");
        current.setPendingEffectiveAt(LocalDateTime.parse("2026-07-24T11:59:27"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-24T11:59:27"));

        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_old",
                "price_pro_monthly",
                1782302367L,
                1784894367L);
        service.existingScheduleToRetrieve = schedule("sub_sched_old");
        service.existingScheduleToRetrieve.setSubscription(service.subscriptionToRetrieve.getId());
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.updatedScheduleToReturn = schedule("sub_sched_new");

        var result = service.downgradeSubscription("user_1", "basic_monthly");

        assertEquals("sub_sched_new", result.getStripeScheduleId());
        assertEquals("basic_monthly", result.getPendingPlanCode());
        assertEquals("sub_sched_old", service.releasedScheduleId);
        assertEquals("sub_sched_new", current.getStripeScheduleId());
        assertEquals(1, service.createdSchedules);
        assertEquals(1, service.updatedSchedules);
    }

    @Test
    void downgradeSubscriptionClearsLocalPendingStateWhenReplacementSchedulingFailsAfterRelease() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(31L);
        current.setClerkUserId("user_1");
        current.setPlanCode("pro_monthly");
        current.setTier("pro");
        current.setStatus("active");
        current.setStripeSubscriptionId("sub_123");
        current.setStripeScheduleId("sub_sched_old");
        current.setPendingPlanCode("plus_yearly");
        current.setPendingEffectiveAt(LocalDateTime.parse("2026-07-24T11:59:27"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-24T11:59:27"));

        SubscriptionPlanEntity currentPlan = plan("pro_monthly", "pro", "month", 7999);
        currentPlan.setStripePriceId("price_pro_monthly");
        currentPlan.setIsActive(true);

        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        service.subscriptionToRetrieve = subscription(
                "sub_123",
                "sub_sched_old",
                "price_pro_monthly",
                1782302367L,
                1784894367L);
        service.existingScheduleToRetrieve = schedule("sub_sched_old");
        service.existingScheduleToRetrieve.setSubscription(service.subscriptionToRetrieve.getId());
        service.replacementScheduleToCreate = schedule("sub_sched_new");
        service.scheduleUpdateFailure = new InvalidRequestException(
                "No such price: 'price_basic_monthly'",
                "price",
                "req_789",
                "resource_missing",
                404,
                null);

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.downgradeSubscription("user_1", "basic_monthly"));

        assertEquals("STRIPE_ERROR", exception.getCode());
        assertEquals("sub_sched_old", service.releasedScheduleId);
        assertNull(current.getStripeScheduleId());
        assertNull(current.getPendingPlanCode());
        assertNull(current.getPendingEffectiveAt());
    }

    @Test
    void classifyPlanChangeBlocksAnnualToMonthlyDowngrade() {
        assertEquals(
                BillingDomainServiceImpl.PlanChangeAction.UNSUPPORTED,
                BillingDomainServiceImpl.classifyPlanChange("pro", "year", "basic", "month"));
    }

    @Test
    void classifyPlanChangeSchedulesMonthlyToYearlySameTierSwitch() {
        assertEquals(
                BillingDomainServiceImpl.PlanChangeAction.DEFERRED_CHANGE,
                BillingDomainServiceImpl.classifyPlanChange("basic", "month", "basic", "year"));
    }

    @Test
    void classifyPlanChangeRejectsYearlyToMonthlySameTierSwitch() {
        assertEquals(
                BillingDomainServiceImpl.PlanChangeAction.UNSUPPORTED,
                BillingDomainServiceImpl.classifyPlanChange("basic", "year", "basic", "month"));
    }

    @Test
    void classifyPlanChangeRejectsYearlyToMonthlyEvenWhenTierWouldUpgrade() {
        assertEquals(
                BillingDomainServiceImpl.PlanChangeAction.UNSUPPORTED,
                BillingDomainServiceImpl.classifyPlanChange("basic", "year", "plus", "month"));
    }

    @Test
    void changeSubscriptionRejectsImmediateUpgradeAndPointsToCheckoutEndpoint() throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setPlanCode("basic_yearly");
        current.setTier("basic");
        current.setStatus("active");
        current.setStripeSubscriptionId("sub_123");

        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setPlanCode("plus_yearly");
        targetPlan.setTier("plus");
        targetPlan.setBillingInterval("year");
        targetPlan.setStripePriceId("price_plus_yearly");
        targetPlan.setIsActive(true);

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setPlanCode("basic_yearly");
        currentPlan.setTier("basic");
        currentPlan.setBillingInterval("year");
        currentPlan.setStripePriceId("price_basic_yearly");
        currentPlan.setIsActive(true);

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan, currentPlan);

        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_123");

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.changeSubscription("user_1", "plus_yearly"));

        assertEquals("UPGRADE_REQUIRES_CHECKOUT", exception.getCode());
        assertTrue(exception.getMessage().contains("/v1/payment/subscription-checkout"));
    }

    @Test
    void createSubscriptionCheckoutRetriesWithFreshCustomerWhenStoredCustomerWasDeleted() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(12L);
        subscription.setClerkUserId("user_1");
        subscription.setTier("free");
        subscription.setStatus("canceled");
        subscription.setStripeCustomerId("cus_deleted");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setStripePriceId("price_plus_yearly");
        plan.setPriceCents(19999);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate(subscription.getClerkUserId())).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_1",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_1");

        assertEquals("cs_test_retried", result.getSessionId());
        assertEquals("cus_recreated", subscription.getStripeCustomerId());
        assertEquals(2, service.checkoutAttempts);
        assertEquals(1, service.createdCustomers);
        verify(userSubscriptionMapper, times(2)).update(isNull(), any(Wrapper.class));
    }

    @Test
    void createSubscriptionCheckoutRecreatesCustomerWhenStoredCustomerObjectIsDeleted() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(17L);
        subscription.setClerkUserId("user_deleted_customer");
        subscription.setTier("free");
        subscription.setStatus("canceled");
        subscription.setStripeCustomerId("cus_deleted");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setStripePriceId("price_plus_yearly");
        plan.setPriceCents(19999);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate(subscription.getClerkUserId())).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService() {
            @Override
            Customer retrieveStripeCustomer(String id) {
                Customer customer = new Customer();
                customer.setId(id);
                customer.setDeleted(true);
                return customer;
            }

            @Override
            Session createStripeCheckoutSession(SessionCreateParams params) {
                Session session = new Session();
                session.setId("cs_test_recreated_customer");
                session.setUrl("https://checkout.stripe.com/c/pay/cs_test_recreated_customer");
                session.setExpiresAt(123456789L);
                return session;
            }
        };
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_deleted_customer",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_deleted");

        // 删除态 Customer 对象（不是 StripeException）也要自愈：清引用并重建。
        assertEquals("cus_recreated", subscription.getStripeCustomerId());
        assertEquals(1, service.createdCustomers);
        assertEquals("cs_test_recreated_customer", result.getSessionId());
    }

    @Test
    void createSubscriptionCheckoutSurfacesCustomerRecreationFailureAfterMissingCustomerRetry() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(13L);
        subscription.setClerkUserId("user_2");
        subscription.setTier("free");
        subscription.setStatus("canceled");
        subscription.setStripeCustomerId("cus_deleted");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setStripePriceId("price_plus_yearly");
        plan.setPriceCents(19999);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate(subscription.getClerkUserId())).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        service.customerCreationFailure = new InvalidRequestException(
                "No such customer during recreation",
                "customer",
                "req_456",
                "resource_missing",
                404,
                null);
        setStripeSecretKey(service, "sk_test_123");

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createSubscriptionCheckout(
                        "user_2",
                        "user@example.com",
                        "plus_yearly",
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        "resume_tok_2"));

        assertEquals("STRIPE_ERROR", exception.getCode());
        assertTrue(exception.getMessage().contains("Create Stripe customer failed"));
        assertEquals(1, service.checkoutAttempts);
        assertEquals(1, service.createdCustomers);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {" pro_monthly ", "PRO_MONTHLY"})
    void checkoutUsesCanonicalPlanForOrderAndBothMetadataSnapshots(String alias) throws Exception {
        var user = new UserSubscriptionEntity();
        user.setId(8L);
        user.setClerkUserId("user_alias");
        user.setTier("free");
        user.setStatus("free");
        user.setStripeCustomerId("cus_trial");
        var plan = conversionPlan();
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any())).thenReturn(user);
        when(userSubscriptionMapper.selectByUserForUpdate("user_alias")).thenReturn(user);
        var service = new TestBillingDomainService();
        service.checkoutAttempts = 1;
        setStripeSecretKey(service, "sk_test_123");
        service.createSubscriptionCheckout("user_alias", "user@example.com", alias,
                "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
        var order = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(order.capture());
        assertEquals(plan.getPlanCode(), order.getValue().getPlanCode());
        assertEquals(plan.getPlanCode(), service.lastCheckoutParams.getMetadata().get("plan_code"));
        assertEquals(plan.getPlanCode(), service.lastCheckoutParams.getSubscriptionData().getMetadata().get("plan_code"));
    }

    @Test
    void createSubscriptionCheckoutDoesNotMarkPendingPlanBeforeCheckoutCompletes() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(15L);
        subscription.setClerkUserId("user_3");
        subscription.setTier("free");
        subscription.setStatus("free");
        subscription.setStripeCustomerId("cus_existing");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setStripePriceId("price_plus_yearly");
        plan.setPriceCents(19999);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate(subscription.getClerkUserId())).thenReturn(subscription);

        BillingDomainServiceImpl service = new BillingDomainServiceImpl(
                subscriptionPlanMapper,
                addonPackageDefMapper,
                studyPassProductMapper,
                studyPassMapper,
                userSubscriptionMapper,
                rechargeOrderMapper,
                planQuotaService,
                userRepository,
                quotaVipAccessService,
                userSubscriptionBootstrapService,
                    regionalPricing, zonePricing, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class)) {
            @Override Customer retrieveStripeCustomer(String id) {
                var customer = new Customer(); customer.setId(id); customer.setEmail("user@example.com");
                customer.setMetadata(java.util.Map.of()); return customer;
            }
            @Override Customer updateStripeCustomer(Customer customer, com.stripe.param.CustomerUpdateParams params) { return customer; }
            @Override
            Session createStripeCheckoutSession(SessionCreateParams params) {
                Session session = new Session();
                session.setId("cs_test_initial");
                session.setUrl("https://checkout.stripe.com/c/pay/cs_test_initial");
                session.setExpiresAt(123456789L);
                session.setSubscription("sub_new");
                return session;
            }
        };
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_3",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_6");

        assertEquals("cs_test_initial", result.getSessionId());
        assertEquals(19999, result.getQuotedAmountCents());
        verify(userSubscriptionMapper, never()).update(isNull(), any(Wrapper.class));
    }

    @Test
    void createSubscriptionCheckoutRequiresPaymentResolutionForRecoverableDelinquency() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(29L);
        subscription.setClerkUserId("user_delinquent");
        subscription.setTier("basic");
        subscription.setPlanCode("basic_monthly");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_123");

        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 3999);
        targetPlan.setStripePriceId("price_plus_monthly");
        targetPlan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_delinquent")).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        for (String status : new String[]{"past_due", "unpaid", "incomplete"}) {
            subscription.setStatus(status);
            BillingDomainException exception = assertThrows(
                    BillingDomainException.class,
                    () -> service.createSubscriptionCheckout(
                            "user_delinquent",
                            "user@example.com",
                            "plus_monthly",
                            "http://localhost:3001/payment-success",
                            "http://localhost:3001/payment-canceled",
                            null));
            assertEquals("PAYMENT_RESOLUTION_REQUIRED", exception.getCode());
        }

        assertEquals(0, service.checkoutAttempts);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void quoteResumesOpenCheckoutForIncompleteSubscription() throws Exception {
        UserSubscriptionEntity subscription = incompleteIntroTrialSubscription("user_pending_checkout");
        SubscriptionPlanEntity trial = introTrialPlan();
        SubscriptionPlanEntity monthly = conversionPlan();

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial, monthly);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        stubOpenResumableCheckout(service, subscription, trial, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL);

        var quote = service.getPurchaseQuote(
                subscription.getClerkUserId(), "subscription", "pro_trial_to_monthly");

        assertEquals("pro_trial_to_monthly", quote.getSkuCode());
        assertEquals(299, quote.getAmountCents());
        assertEquals("week", quote.getBillingInterval());
        assertEquals(0, service.checkoutAttempts);
        assertNull(service.expiredCheckoutSessionId);
    }

    @Test
    void incompleteResumeRechecksReviewBeforeReturningAnotherOpenPage() throws Exception {
        var member = incompleteIntroTrialSubscription("user_pending_checkout");
        var trial = introTrialPlan();
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial, conversionPlan());
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(member);
        when(userSubscriptionMapper.selectByUserForUpdate(member.getClerkUserId())).thenReturn(member);
        var service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        stubOpenResumableCheckout(service, member, trial, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL);

        var store = new CheckoutOrderTestStore();
        store.db.update("""
                INSERT INTO recharge_orders(clerk_user_id,order_type,plan_code,status,stripe_session_id,price_cents,currency)
                VALUES (?, 'subscription_intro_trial','pro_trial_to_monthly','pending','cs_test_pending_resume',299,'usd'),
                       (?, 'subscription_initial','old_plan','pending','cs_prior',2999,'usd')
                """, member.getClerkUserId(), member.getClerkUserId());
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenAnswer(call -> {
            var result = store.orders.selectOne(call.getArgument(0));
            assertNull(result);
            assertEquals(1,store.db.update("UPDATE recharge_orders SET status='review_required' WHERE stripe_session_id='cs_prior'"));
            return result;
        });
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenAnswer(call ->
                store.orders.selectList(call.getArgument(0)));

        var error = assertThrows(BillingDomainException.class, () -> service.createSubscriptionCheckout(
                member.getClerkUserId(), "user@example.com", trial.getPlanCode(), null, null, null));
        assertEquals("SUBSCRIPTION_CHANGE_PENDING",error.getCode());
        assertNull(service.expiredCheckoutSessionId);
        assertEquals(0,service.checkoutAttempts);
    }

    @Test
    void checkoutKeepsNewestMatchingPageWhenLockingOrdersForwards() throws Exception {
        var member = new UserSubscriptionEntity();
        member.setId(1L);
        member.setClerkUserId("user_two_pages");
        member.setStripeCustomerId("cus_existing");
        member.setStatus("free");
        member.setTier("free");
        var monthly = conversionPlan();
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(monthly);
        when(userSubscriptionMapper.selectOne(any())).thenReturn(member);
        when(userSubscriptionMapper.selectByUserForUpdate(member.getClerkUserId())).thenReturn(member);
        var service = new TestBillingDomainService();
        setStripeSecretKey(service,"sk_test_123");
        var store = new CheckoutOrderTestStore();
        org.springframework.test.util.ReflectionTestUtils.setField(service,"rechargeOrderMapper",store.orders);
        for (String id : List.of("cs_old", "cs_new")) {
            stubOpenResumableCheckout(service,member,monthly,"subscription_initial");
            var page = service.checkoutSnapshotToRetrieve;
            page.setId(id);
            service.sessionsById.put(id,page);
            store.db.update("""
                    INSERT INTO recharge_orders(clerk_user_id,order_type,plan_code,status,stripe_session_id,price_cents,currency)
                    VALUES (?, 'subscription_initial','pro_monthly','pending',?,2999,'usd')
                    """,member.getClerkUserId(),id);
        }
        var result = service.createSubscriptionCheckout(member.getClerkUserId(),"user@example.com",
                monthly.getPlanCode(),null,null,null);
        assertEquals("cs_new",result.getSessionId());
        assertEquals("cs_old",service.expiredCheckoutSessionId);
        assertEquals("open",service.sessionsById.get("cs_new").getStatus());
        assertEquals(0,service.checkoutAttempts);
    }

    @Test
    void createSubscriptionCheckoutResumesOpenCheckoutForIncompleteSubscription() throws Exception {
        UserSubscriptionEntity subscription = incompleteIntroTrialSubscription("user_pending_checkout");
        SubscriptionPlanEntity trial = introTrialPlan();
        SubscriptionPlanEntity monthly = conversionPlan();

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial, monthly);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_pending_checkout")).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        stubOpenResumableCheckout(service, subscription, trial, IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL);

        CheckoutSessionResult result = service.createSubscriptionCheckout(
                subscription.getClerkUserId(),
                "user@example.com",
                "pro_trial_to_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                null);

        assertEquals("cs_test_pending_resume", result.getSessionId());
        assertEquals("https://checkout.stripe.test/resume", result.getCheckoutUrl());
        assertEquals(0, service.checkoutAttempts);
        assertNull(service.expiredCheckoutSessionId);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void createSubscriptionCheckoutAllowsFreshCheckoutAfterIncompleteExpired() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(30L);
        subscription.setClerkUserId("user_expired");
        subscription.setTier("basic");
        subscription.setPlanCode("basic_monthly");
        subscription.setStatus("incomplete_expired");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_old");

        SubscriptionPlanEntity targetPlan = plan("plus_monthly", "plus", "month", 3999);
        targetPlan.setStripePriceId("price_plus_monthly");
        targetPlan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_expired")).thenReturn(subscription);

        BillingDomainServiceImpl service = new BillingDomainServiceImpl(
                subscriptionPlanMapper,
                addonPackageDefMapper,
                studyPassProductMapper,
                studyPassMapper,
                userSubscriptionMapper,
                rechargeOrderMapper,
                planQuotaService,
                userRepository,
                quotaVipAccessService,
                userSubscriptionBootstrapService,
                    regionalPricing, zonePricing, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class)) {
            @Override Customer retrieveStripeCustomer(String id) {
                var customer = new Customer(); customer.setId(id); customer.setEmail("user@example.com");
                customer.setMetadata(java.util.Map.of()); return customer;
            }
            @Override Customer updateStripeCustomer(Customer customer, com.stripe.param.CustomerUpdateParams params) { return customer; }
            @Override
            Session createStripeCheckoutSession(SessionCreateParams params) {
                Session session = new Session();
                session.setId("cs_test_fresh_after_expired");
                session.setUrl("https://checkout.stripe.com/c/pay/cs_test_fresh_after_expired");
                session.setExpiresAt(123456789L);
                return session;
            }
        };
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_expired",
                "user@example.com",
                "plus_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                null);

        assertEquals("cs_test_fresh_after_expired", result.getSessionId());
    }

    @Test
    void createSubscriptionCheckoutLocksPendingInitialOrderBeforeCreatingStripeSession() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(31L);
        subscription.setClerkUserId("user_lock_pending");
        subscription.setTier("free");
        subscription.setStatus("free");
        subscription.setStripeCustomerId("cus_lock_pending");

        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_lock_pending")).thenReturn(subscription);

        BillingDomainServiceImpl service = new BillingDomainServiceImpl(
                subscriptionPlanMapper,
                addonPackageDefMapper,
                studyPassProductMapper,
                studyPassMapper,
                userSubscriptionMapper,
                rechargeOrderMapper,
                planQuotaService,
                userRepository,
                quotaVipAccessService,
                userSubscriptionBootstrapService,
                    regionalPricing, zonePricing, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class)) {
            @Override Customer retrieveStripeCustomer(String id) {
                var customer = new Customer(); customer.setId(id); customer.setEmail("user@example.com");
                customer.setMetadata(java.util.Map.of()); return customer;
            }
            @Override Customer updateStripeCustomer(Customer customer, com.stripe.param.CustomerUpdateParams params) { return customer; }
            @Override
            Session createStripeCheckoutSession(SessionCreateParams params) {
                Session session = new Session();
                session.setId("cs_test_lock_pending");
                session.setUrl("https://checkout.stripe.com/c/pay/cs_test_lock_pending");
                session.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond());
                return session;
            }
        };
        setStripeSecretKey(service, "sk_test_123");

        service.createSubscriptionCheckout(
                "user_lock_pending",
                "user@example.com",
                "basic_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                null);

        ArgumentCaptor<Wrapper> queryCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(rechargeOrderMapper).selectList(queryCaptor.capture());
        var pendingQuery = (com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>) queryCaptor.getValue();
        String sql = pendingQuery.getCustomSqlSegment();
        assertTrue(sql.contains("FOR UPDATE"));
        assertFalse(sql.contains("LIMIT 1"));
        assertTrue(pendingQuery.getParamNameValuePairs().values().containsAll(List.of(
                "subscription_initial", "subscription_intro_trial", "pro_trial_once")));
    }

    @Test
    void createSubscriptionCheckoutBootstrapsSubscriptionRowBeforeLocking() throws Exception {
        UserSubscriptionEntity concurrentSubscription = new UserSubscriptionEntity();
        concurrentSubscription.setId(32L);
        concurrentSubscription.setClerkUserId("user_concurrent_first_checkout");
        concurrentSubscription.setTier("free");
        concurrentSubscription.setStatus("free");
        concurrentSubscription.setStripeCustomerId("cus_concurrent");

        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        RechargeOrderEntity pending = new RechargeOrderEntity();
        pending.setId(203L);
        pending.setClerkUserId("user_concurrent_first_checkout");
        pending.setOrderType("subscription_initial");
        pending.setPlanCode("basic_monthly");
        pending.setStripeSessionId("cs_concurrent_open");
        pending.setCurrency("usd"); pending.setPriceCents(1999);
        pending.setStatus("pending");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(concurrentSubscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_concurrent_first_checkout"))
                .thenReturn(concurrentSubscription);
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pending));

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutSessionStatus = "open";
        service.checkoutSessionUrl = "https://checkout.stripe.com/c/pay/cs_concurrent_open";
        service.checkoutSessionExpiresAt = Instant.now().plusSeconds(1800).getEpochSecond();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_concurrent_first_checkout",
                "user@example.com",
                "basic_monthly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                null);

        assertEquals("cs_concurrent_open", result.getSessionId());
        assertEquals(0, service.checkoutAttempts);
        verify(userSubscriptionBootstrapService).ensureExists(
                "user_concurrent_first_checkout");
        verify(userSubscriptionMapper, never()).insert(any(UserSubscriptionEntity.class));
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void initialCheckoutExpiresStripeSessionWhenLocalOrderInsertFails() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(33L);
        subscription.setClerkUserId("user_order_failure");
        subscription.setTier("free");
        subscription.setStatus("free");
        subscription.setStripeCustomerId("cus_order_failure");

        SubscriptionPlanEntity targetPlan = plan("basic_monthly", "basic", "month", 1999);
        targetPlan.setStripePriceId("price_basic_monthly");
        targetPlan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(targetPlan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_order_failure"))
                .thenReturn(subscription);
        when(rechargeOrderMapper.insert(any(RechargeOrderEntity.class)))
                .thenThrow(new IllegalStateException("simulated order insert failure"));

        TestBillingDomainService service = new TestBillingDomainService() {
            @Override
            Session createStripeCheckoutSession(SessionCreateParams params) {
                Session session = new Session();
                session.setId("cs_orphan_candidate");
                session.setUrl("https://checkout.stripe.com/c/pay/cs_orphan_candidate");
                session.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond());
                return session;
            }
        };
        setStripeSecretKey(service, "sk_test_123");

        assertThrows(
                IllegalStateException.class,
                () -> service.createSubscriptionCheckout(
                        "user_order_failure",
                        "user@example.com",
                        "basic_monthly",
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        null));

        assertEquals("cs_orphan_candidate", service.expiredCheckoutSessionId);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"trial_first", "monthly_first", "paid", "processing",
            "unknown", "other_owner", "missing", "expiry_race", "unconfirmed", "older_paid", "multiple_open"})
    void initialPaymentPagesAreExclusiveAcrossTrialAndFormalPlans(String scenario) throws Exception {
        boolean monthlyFirst = "monthly_first".equals(scenario);
        var current = new UserSubscriptionEntity();
        current.setId(1L);
        current.setClerkUserId("user_checkout");
        current.setStripeCustomerId("cus_checkout");
        current.setStatus("free");
        current.setTier("free");
        var monthly = conversionPlan();
        var trial = introTrialPlan();
        var target = monthlyFirst ? trial : monthly;
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(target, monthly);
        when(userSubscriptionMapper.selectOne(any())).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_checkout")).thenReturn(current);
        TestBillingDomainService checkout = new TestBillingDomainService() {
            @Override Session expireStripeCheckoutSession(Session session) {
                if ("expiry_race".equals(scenario)) {
                    session.setStatus("complete");
                    session.setPaymentStatus("paid");
                    return session;
                }
                if ("unconfirmed".equals(scenario)) return session;
                return super.expireStripeCheckoutSession(session);
            }
        };
        setStripeSecretKey(checkout, "sk_test_123");
        org.springframework.test.util.ReflectionTestUtils.setField(checkout, "introTrialEnabled", true);
        checkout.checkoutAttempts = 1; // Skip this fixture's missing-customer simulation.
        var orders = new java.util.ArrayList<RechargeOrderEntity>();
        for (long id : List.of(2L, 1L)) {
            var pending = new RechargeOrderEntity();
            pending.setId(id);
            pending.setClerkUserId("user_checkout");
            pending.setOrderType(monthlyFirst ? "subscription_initial" : "subscription_intro_trial");
            pending.setPlanCode(monthlyFirst ? monthly.getPlanCode() : trial.getPlanCode());
            pending.setStatus("pending");
            pending.setStripeSessionId("missing".equals(scenario) ? null : "cs_old_" + id);
            orders.add(pending);
            var old = new Session();
            old.setId("cs_old_" + id);
            old.setClientReferenceId("other_owner".equals(scenario) ? "another" : "user_checkout");
            old.setCustomer("cus_checkout");
            old.setStatus("unknown".equals(scenario) ? null : "open");
            old.setPaymentStatus("unpaid");
            if ("paid".equals(scenario) || "processing".equals(scenario) || ("older_paid".equals(scenario) && id == 1)) {
                old.setStatus("complete");
                if (!"processing".equals(scenario)) old.setPaymentStatus("paid");
            }
            checkout.sessionsById.put(old.getId(), old);
            if (!List.of("older_paid", "multiple_open").contains(scenario)) break;
        }
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectList(any())).thenReturn(orders);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        org.junit.jupiter.api.function.Executable create = () -> checkout.createSubscriptionCheckout(
                "user_checkout", "user@example.com", target.getPlanCode(),
                "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
        if (List.of("monthly_first", "trial_first", "multiple_open").contains(scenario)) {
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(create);
            assertTrue(checkout.sessionsById.values().stream().allMatch(s -> "expired".equals(s.getStatus())));
            verify(rechargeOrderMapper).insert(any(RechargeOrderEntity.class));
        } else {
            var error = assertThrows(BillingDomainException.class, create);
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", error.getCode());
            assertNull(checkout.lastCheckoutParams);
            verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
            verify(rechargeOrderMapper, never()).update(isNull(), any());
            if ("older_paid".equals(scenario)) assertNull(checkout.expiredCheckoutSessionId);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void parallelFirstPurchasesLeaveOneOpenSession(boolean trialFirst) throws Exception {
        var store = new CheckoutOrderTestStore();
        store.createAttemptsTable();
        store.db.execute("""
                CREATE TABLE subscription_payment_recovery_replacements(
                  clerk_user_id VARCHAR(128), recovery_id BIGINT, active_subscription_key VARCHAR(128))
                """);
        store.db.execute("CREATE TABLE member_lock(id INT PRIMARY KEY)");
        store.db.update("INSERT INTO member_lock VALUES (1)");
        var tx = new org.springframework.transaction.support.TransactionTemplate(
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(store.dataSource));
        var user = new UserSubscriptionEntity();
        user.setId(1L);
        user.setTier("free");
        user.setStatus("free");
        user.setClerkUserId("user_race");
        user.setStripeCustomerId("cus_race");
        when(userSubscriptionMapper.selectOne(any())).thenReturn(user);
        when(subscriptionPlanMapper.selectOne(any())).thenAnswer(call -> {
            var query = (com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<?>) call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("pro_trial_to_monthly")
                    ? introTrialPlan() : conversionPlan();
        });
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var started = new java.util.concurrent.CountDownLatch(1);
        when(userSubscriptionMapper.selectByUserForUpdate("user_race")).thenAnswer(call -> {
            if (started.getCount() == 0) waiting.countDown();
            store.db.queryForObject("SELECT id FROM member_lock WHERE id=1 FOR UPDATE", Integer.class);
            return user;
        });
        var pages = new java.util.concurrent.ConcurrentHashMap<String, Session>();
        class Shop extends TestBillingDomainService {
            Shop() throws Exception {
                setStripeSecretKey(this, "sk_test_123");
                org.springframework.test.util.ReflectionTestUtils.setField(this, "rechargeOrderMapper", store.orders);
                org.springframework.test.util.ReflectionTestUtils.setField(this, "introTrialEnabled", true);
                org.springframework.test.util.ReflectionTestUtils.setField(this, "checkoutGuard",
                        new CheckoutCreationGuard(store.db,tx.getTransactionManager()));
            }
            @Override Session retrieveStripeCheckoutSession(String id) { return pages.get(id); }
            @Override Session createStripeCheckoutSession(SessionCreateParams params) throws com.stripe.exception.StripeException {
                String attempt = params.getMetadata().get("checkout_attempt_id");
                var options = RequestOptions.builder().setIdempotencyKey("checkout:" + attempt).build();
                return guardedCheckout(params, options, () -> {
                    assertEquals(1, store.db.queryForObject("""
                            SELECT count(*) FROM billing_checkout_attempts
                            WHERE clerk_user_id='user_race' AND purchase_scope='membership' AND attempt_id=?
                            """, Integer.class, attempt));
                    return newPage(params);
                });
            }
            private Session newPage(SessionCreateParams params) {
                String id = "cs_" + params.getMetadata().get("plan_code");
                var page = new Session();
                page.setId(id);
                page.setUrl("https://checkout.stripe.test/" + id);
                page.setStatus("open");
                page.setPaymentStatus("unpaid");
                page.setClientReferenceId("user_race");
                page.setCustomer("cus_race");
                pages.put(id, page);
                return page;
            }
            String buy(boolean trial) {
                return createSubscriptionCheckout("user_race", "user@example.com",
                        trial ? "pro_trial_to_monthly" : "pro_monthly",
                        "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null)
                        .getSessionId();
            }
        }
        Shop first = new Shop();
        Shop second = new Shop();
        var executor = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var older = executor.submit(() -> tx.execute(status -> {
                String id = first.buy(trialFirst);
                started.countDown(); // The first pending order is not committed yet.
                try {
                    assertTrue(waiting.await(5, java.util.concurrent.TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                return id;
            }));
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var newer = tx.execute(status -> second.buy(!trialFirst));
            assertEquals("expired", pages.get(older.get(5, java.util.concurrent.TimeUnit.SECONDS)).getStatus());
            assertEquals("open", pages.get(newer).getStatus());
            assertEquals(0, store.db.queryForObject("SELECT count(*) FROM billing_checkout_attempts", Integer.class));
            assertEquals(1, store.db.queryForObject("SELECT count(*) FROM recharge_orders WHERE status='pending'", Integer.class));
            assertEquals(1, store.db.queryForObject("SELECT count(*) FROM recharge_orders WHERE status='checkout_expired'", Integer.class));
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void usedTrialCannotCloseUnpaidFormalCheckout() throws Exception {
        var current = new UserSubscriptionEntity();
        current.setClerkUserId("user_existing");
        current.setStatus("free");
        current.setTier("free");
        current.setStripeCustomerId("cus_existing");
        current.setIntroTrialUsedAt(LocalDateTime.now().minusMonths(1));
        var service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(introTrialPlan(), conversionPlan());
        when(userSubscriptionMapper.selectOne(any())).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_existing")).thenReturn(current);
        stubOpenResumableCheckout(service, current, conversionPlan(), "subscription_initial");
        var ex = assertThrows(BillingDomainException.class, () -> service.createSubscriptionCheckout(
                "user_existing", "user@example.com", "pro_trial_to_monthly", null, null, null));
        assertEquals("TRIAL_ALREADY_USED", ex.getCode());
        assertNull(service.expiredCheckoutSessionId);
        assertNull(service.lastCheckoutParams);
    }

    @Test
    void createSubscriptionCheckoutReusesExistingOpenSessionForSameUserAndPlan() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setTier("free");
        subscription.setStatus("free");
        subscription.setStripeCustomerId("cus_existing");

        SubscriptionPlanEntity plan = plan("plus_yearly", "plus", "year", 19188);
        plan.setStripePriceId("price_plus_yearly");
        plan.setCurrency("usd");
        plan.setIsActive(true);

        RechargeOrderEntity pending = new RechargeOrderEntity();
        pending.setId(201L);
        pending.setClerkUserId("user_5");
        pending.setOrderType("subscription_initial");
        pending.setPlanCode("plus_yearly");
        pending.setPriceCents(19188); pending.setCurrency("usd");
        pending.setStripeSessionId("cs_existing_open");
        pending.setStatus("pending");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_5")).thenReturn(subscription);
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pending));

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutSessionStatus = "open";
        service.checkoutSessionUrl = "https://checkout.stripe.com/c/pay/cs_existing_open";
        service.checkoutSessionExpiresAt = Instant.now().plusSeconds(1800).getEpochSecond();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_5",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_reuse");

        assertEquals("cs_existing_open", result.getSessionId());
        assertEquals("https://checkout.stripe.com/c/pay/cs_existing_open", result.getCheckoutUrl());
        assertEquals(0, service.checkoutAttempts);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void createSubscriptionCheckoutExpiresOpenSessionForDifferentPlanBeforeCreatingNewOne() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(20L);
        subscription.setClerkUserId("user_6");
        subscription.setTier("free");
        subscription.setStatus("free");
        subscription.setStripeCustomerId("cus_existing");

        SubscriptionPlanEntity plan = plan("plus_yearly", "plus", "year", 19188);
        plan.setStripePriceId("price_plus_yearly");
        plan.setCurrency("usd");
        plan.setIsActive(true);

        RechargeOrderEntity pending = new RechargeOrderEntity();
        pending.setId(202L);
        pending.setClerkUserId("user_6");
        pending.setOrderType("subscription_initial");
        pending.setPlanCode("basic_monthly");
        pending.setStripeSessionId("cs_old_plan_open");
        pending.setStatus("pending");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_6")).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pending));

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutSessionStatus = "open";
        service.checkoutSessionUrl = "https://checkout.stripe.com/c/pay/cs_old_plan_open";
        service.checkoutSessionExpiresAt = Instant.now().plusSeconds(1800).getEpochSecond();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_6",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_replace_plan");

        assertEquals("cs_old_plan_open", service.expiredCheckoutSessionId);
        assertEquals("cs_test_retried", result.getSessionId());
        verify(rechargeOrderMapper, atLeastOnce()).update(isNull(), any(Wrapper.class));
        verify(rechargeOrderMapper).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void createSubscriptionCheckoutUsesLocalMockCheckoutWhenStripeIsNotConfigured() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(18L);
        subscription.setClerkUserId("user_4");
        subscription.setTier("free");
        subscription.setStatus("free");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setPriceCents(19188);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingCheckoutMockEnabled(service, true);

        var result = service.createSubscriptionCheckout(
                "user_4",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_4");

        assertTrue(result.getSessionId().startsWith("mock_cs_"));
        assertEquals(19188, result.getQuotedAmountCents());
        assertTrue(result.getCheckoutUrl().contains("session_id=" + result.getSessionId()));
        assertEquals("plus", subscription.getTier());
        assertEquals("plus_yearly", subscription.getPlanCode());
        assertEquals("active", subscription.getStatus());
        assertTrue(subscription.getStripeCustomerId().startsWith("mock_cus_"));
        assertTrue(subscription.getStripeSubscriptionId().startsWith("mock_sub_"));
        assertEquals(0, service.checkoutAttempts);
        assertEquals(0, service.createdCustomers);

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals("subscription_initial", order.getOrderType());
        assertEquals("completed", order.getStatus());
        assertEquals("plus_yearly", order.getPlanCode());
        assertEquals(19188, order.getPriceCents());
        assertEquals(result.getSessionId(), order.getStripeSessionId());
        verify(planQuotaService).resetFromPaidInvoice(
                eq("user_4"),
                eq(subscription.getStripeSubscriptionId()),
                eq("plus_yearly"),
                any(Instant.class),
                any(Instant.class),
                eq(result.getSessionId()),
                eq("subscription_initial"));
    }

    @Test
    void createSubscriptionCheckoutRejectsHistoricalYearlyTrialEvenIfDatabaseRowIsActive() throws Exception {
        SubscriptionPlanEntity yearlyTrial = new SubscriptionPlanEntity();
        yearlyTrial.setPlanCode(IntroTrialPlans.TRIAL_PLAN_CODE_YEARLY);
        yearlyTrial.setTier("basic");
        yearlyTrial.setBillingInterval("year");
        yearlyTrial.setOfferKind(IntroTrialPlans.OFFER_KIND_BASIC_PAID_TRIAL);
        yearlyTrial.setTrialDays(7);
        yearlyTrial.setConvertsToPlanCode(IntroTrialPlans.CONVERSION_PLAN_CODE_YEARLY);
        yearlyTrial.setPriceCents(299);
        yearlyTrial.setCurrency("usd");
        yearlyTrial.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(yearlyTrial);

        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingCheckoutMockEnabled(service, true);

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createSubscriptionCheckout(
                        "user_legacy_yearly_trial",
                        "user@example.com",
                        IntroTrialPlans.TRIAL_PLAN_CODE_YEARLY,
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        "resume_legacy_yearly_trial"));

        assertEquals("INVALID_PLAN", exception.getCode());
        verify(userSubscriptionMapper, never()).selectOne(any(Wrapper.class));
    }

    @Test
    void createSubscriptionCheckoutRejectsRetiredBasicMonthlyTrial() throws Exception {
        SubscriptionPlanEntity monthlyTrial = new SubscriptionPlanEntity();
        monthlyTrial.setPlanCode(IntroTrialPlans.TRIAL_PLAN_CODE_MONTHLY);
        monthlyTrial.setTier("basic");
        monthlyTrial.setBillingInterval("month");
        monthlyTrial.setOfferKind(IntroTrialPlans.OFFER_KIND_BASIC_PAID_TRIAL);
        monthlyTrial.setTrialDays(7);
        monthlyTrial.setConvertsToPlanCode(IntroTrialPlans.CONVERSION_PLAN_CODE_MONTHLY);
        monthlyTrial.setPriceCents(299);
        monthlyTrial.setCurrency("usd");
        monthlyTrial.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(monthlyTrial);

        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingCheckoutMockEnabled(service, true);

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createSubscriptionCheckout(
                        "user_active_basic",
                        "user@example.com",
                        IntroTrialPlans.TRIAL_PLAN_CODE_MONTHLY,
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        "resume_active_basic_trial"));

        assertEquals("INVALID_PLAN", exception.getCode());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void createSubscriptionCheckoutRejectsProTrialForActiveFormalMember() throws Exception {
        SubscriptionPlanEntity proTrial = new SubscriptionPlanEntity();
        proTrial.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        proTrial.setTier("pro");
        proTrial.setBillingInterval("month");
        proTrial.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        proTrial.setTrialDays(7);
        proTrial.setConvertsToPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        proTrial.setPriceCents(299);
        proTrial.setCurrency("usd");
        proTrial.setIsActive(true);

        UserSubscriptionEntity activeBasic = new UserSubscriptionEntity();
        activeBasic.setId(300L);
        activeBasic.setClerkUserId("user_active_basic");
        activeBasic.setPlanCode("basic_monthly");
        activeBasic.setTier("basic");
        activeBasic.setStatus("active");
        activeBasic.setStripeSubscriptionId("mock_sub_active_basic");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(proTrial);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(activeBasic);

        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingCheckoutMockEnabled(service, true);

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createSubscriptionCheckout(
                        "user_active_basic",
                        "user@example.com",
                        IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY,
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        "resume_active_pro_trial"));

        assertEquals("SUBSCRIPTION_STATE_INVALID", exception.getCode());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void createSubscriptionCheckoutMockFulfillsProTrialWithConversionTarget() throws Exception {
        SubscriptionPlanEntity proTrial = new SubscriptionPlanEntity();
        proTrial.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        proTrial.setTier("pro");
        proTrial.setBillingInterval("month");
        proTrial.setOfferKind(IntroTrialPlans.OFFER_KIND_PRO_PAID_TRIAL);
        proTrial.setTrialDays(7);
        proTrial.setConvertsToPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        proTrial.setPriceCents(299);
        proTrial.setCurrency("usd");
        proTrial.setAssignmentQuota(1L);
        proTrial.setDetectionQuota(3000L);
        proTrial.setHumanizerQuota(1000L);
        proTrial.setIsActive(true);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(401L);
        current.setClerkUserId("user_pro_trial");
        current.setStatus("free");

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(proTrial);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(userSubscriptionMapper.update(isNull(), any())).thenReturn(1);
        when(rechargeOrderMapper.insert(any(RechargeOrderEntity.class))).thenReturn(1);

        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingCheckoutMockEnabled(service, true);

        var result = service.createSubscriptionCheckout(
                "user_pro_trial",
                "user@example.com",
                IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY,
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_pro_trial");

        assertNotNull(result.getSessionId());
        assertEquals(299, result.getQuotedAmountCents());
        verify(planQuotaService).resetFromPaidInvoice(
                eq("user_pro_trial"),
                anyString(),
                eq(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY),
                any(Instant.class),
                any(Instant.class),
                anyString(),
                eq(IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL));
        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        assertEquals(IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL, orderCaptor.getValue().getOrderType());
        assertEquals(
                IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY,
                current.getPendingPlanCode());
        assertNotNull(current.getStripeSubscriptionId());
    }

    @Test
    void recoveredPaidCycleAllowsAddonQuoteAndActualCheckoutEvenWhenTechnicallyCanceled() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setTier("basic");
        subscription.setStatus("canceled");
        subscription.setCurrency("usd");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_123");

        AddonPackageDefEntity addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_detection_5");
        addon.setFeatureCode("ai_detection");
        addon.setStripePriceId("price_addon_detection_5");
        addon.setQuotaAmount(20000L);
        addon.setValidityMonths(2);
        addon.setPriceCents(499);
        addon.setCurrency("usd");
        addon.setIsActive(true);

        when(userSubscriptionMapper.selectByUserForUpdate("user_5")).thenReturn(subscription);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(addonPackageDefMapper.selectOne(any(Wrapper.class))).thenReturn(addon);

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutAttempts = 1;
        setStripeSecretKey(service, "sk_test_123");
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "PAID", false,
                "pro", "pro_monthly", 100L, 100L, 0L, "usd", null, null, null, List.of(), "PENDING", null, null);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_5", "sub_123")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(false, true, Instant.now().minusSeconds(60), Instant.now().plusSeconds(86400), summary));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "paymentRecoveryAccessService", resolver);
        assertEquals(499, service.getPurchaseQuote("user_5", "addon", "addon_detection_5").getAmountCents());


        var result = service.createAddonCheckout(
                "user_5",
                "user@example.com",
                "addon_detection_5",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_5");

        assertEquals("cs_test_retried", result.getSessionId());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getEnabled());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getDescription()
                .contains("addon_detection_5"));
        assertEquals("addon",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("purchase_type"));
        assertEquals("addon_detection_5",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("addon_code"));

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals("addon", order.getOrderType());
        assertEquals("pending", order.getStatus());
        assertEquals("cs_test_retried", order.getStripeSessionId());
        assertEquals("sub_123", order.getStripeSubscriptionId());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"open", "paid", "unknown", "expired", "fulfilled", "processing", "wrongOwner", "olderPaid"})
    void addonRetryOnlyReusesSameUnpaidSnapshot(String scenario) throws Exception {
        var store = new CheckoutOrderTestStore();
        var subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setTier("basic");
        subscription.setStatus("active");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_123");
        var addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_detection_5");
        addon.setFeatureCode("ai_detection");
        addon.setStripePriceId("price_addon_detection_5");
        addon.setQuotaAmount(20000L);
        addon.setValidityMonths(2);
        addon.setPriceCents(499);
        addon.setCurrency("usd");
        addon.setIsActive(true);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any())).thenReturn(subscription);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_5")).thenReturn(subscription);
        when(addonPackageDefMapper.selectOne(any())).thenReturn(addon);
        var service = new TestBillingDomainService();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "rechargeOrderMapper", store.orders);
        service.checkoutAttempts = 1;
        setStripeSecretKey(service, "sk_test_123");
        for (int i = "olderPaid".equals(scenario) ? 1 : 0; i >= 0; i--) {
            var page = new Session();
            page.setId("cs_addon" + i);
            page.setCustomer("cus_123");
            page.setClientReferenceId("wrongOwner".equals(scenario) ? "other" : "user_5");
            page.setStatus("expired".equals(scenario) ? "expired" : "processing".equals(scenario) || i==1 ? "complete" : "open");
            page.setPaymentStatus("paid".equals(scenario) || i==1 ? "paid" : "unknown".equals(scenario) ? null : "unpaid");
            page.setCurrency("usd");
            page.setAmountSubtotal(499L);
            page.setUrl("https://checkout.stripe.test/old");
            page.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond());
            var price = new com.stripe.model.Price(); price.setId("price_addon_detection_5");
            var line = new com.stripe.model.LineItem(); line.setPrice(price); line.setQuantity(1L);
            var items = new com.stripe.model.LineItemCollection(); items.setData(List.of(line)); page.setLineItems(items);
            service.sessionsById.put(page.getId(), page);
            store.db.update("""
                    INSERT INTO recharge_orders (clerk_user_id,order_type,addon_code,feature_code,quota_amount,
                    validity_months_snapshot,stripe_session_id,stripe_subscription_id,status,currency,price_cents)
                    VALUES('user_5','addon','addon_detection_5','ai_detection',20000,2,?,'sub_123',?,'usd',499)
                    """,page.getId(),"fulfilled".equals(scenario) ? "completed" : "pending");
        }
        java.util.function.Supplier<String> checkout = () -> service.createAddonCheckout(
                "user_5", "user@example.com", "addon_detection_5", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null).getSessionId();
        if ("open".equals(scenario)) assertEquals("cs_addon0",checkout.get());
        else if (List.of("expired", "fulfilled").contains(scenario)) assertEquals("cs_test_retried",checkout.get());
        else assertThrows(BillingDomainException.class, checkout::get);
        if (!List.of("expired", "fulfilled").contains(scenario)) assertNull(service.lastCheckoutParams);
    }

    @Test
    void createAddonCheckoutEnablesInvoiceCreationForHostedInvoice() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setTier("basic");
        subscription.setStatus("active");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_123");

        AddonPackageDefEntity addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_detection_5");
        addon.setFeatureCode("ai_detection");
        addon.setStripePriceId("price_addon_detection_5");
        addon.setQuotaAmount(20000L);
        addon.setValidityMonths(2);
        addon.setPriceCents(499);
        addon.setCurrency("usd");
        addon.setIsActive(true);

        when(userSubscriptionMapper.selectByUserForUpdate("user_5")).thenReturn(subscription);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(addonPackageDefMapper.selectOne(any(Wrapper.class))).thenReturn(addon);

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutAttempts = 1;
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createAddonCheckout(
                "user_5",
                "user@example.com",
                "ADDON_DETECTION_5",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_5");

        assertEquals("cs_test_retried", result.getSessionId());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getEnabled());
        assertTrue(service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getDescription()
                .contains("addon_detection_5"));
        assertEquals("addon",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("purchase_type"));
        assertEquals("addon_detection_5",
                service.lastCheckoutParams.getInvoiceCreation().getInvoiceData().getMetadata().get("addon_code"));

        ArgumentCaptor<RechargeOrderEntity> orderCaptor = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(orderCaptor.capture());
        RechargeOrderEntity order = orderCaptor.getValue();
        assertEquals("addon", order.getOrderType());
        assertEquals("addon_detection_5", order.getAddonCode());
        assertEquals("addon_detection_5", service.lastCheckoutParams.getMetadata().get("addon_code"));
        assertEquals("pending", order.getStatus());
        assertEquals("cs_test_retried", order.getStripeSessionId());
        assertEquals("sub_123", order.getStripeSubscriptionId());
    }

    @Test
    void createAddonCheckoutRejectsNonPositiveValiditySnapshot() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setStatus("active");
        subscription.setStripeCustomerId("cus_123");
        subscription.setStripeSubscriptionId("sub_123");
        AddonPackageDefEntity addon = new AddonPackageDefEntity();
        addon.setAddonCode("addon_detection_5");
        addon.setFeatureCode("ai_detection");
        addon.setStripePriceId("price_addon_detection_5");
        addon.setQuotaAmount(20000L);
        addon.setValidityMonths(0);
        addon.setPriceCents(499);
        addon.setCurrency("usd");
        addon.setIsActive(true);
        when(userSubscriptionMapper.selectByUserForUpdate("user_5")).thenReturn(subscription);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(addonPackageDefMapper.selectOne(any(Wrapper.class))).thenReturn(addon);
        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createAddonCheckout(
                        "user_5",
                        "user@example.com",
                        "addon_detection_5",
                        "http://localhost:3001/payment-success",
                        "http://localhost:3001/payment-canceled",
                        "resume_tok_5"));

        assertEquals("INVALID_ADDON_SNAPSHOT", exception.getCode());
        assertEquals(0, service.checkoutAttempts);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void historicalRenewalDoesNotDisplayTheBackfillTimeAsPaymentTime() {
        var order = new RechargeOrderEntity();
        order.setOrderNo("RO_historical");
        order.setOrderType("subscription_renewal");
        order.setPriceCents(2299);
        order.setCurrency("sgd");
        order.setStatus("review_required");
        order.setFailureReason(StripeBillingWebhookService.HISTORICAL_RENEWAL_REVIEW);
        order.setCreatedAt(LocalDateTime.parse("2027-03-10T08:00:00"));
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        assertNull(service().getBillingRecords("user_1",null,null).getItems().get(0).getPaidAt());
        order.setPaidAt(LocalDateTime.parse("2027-02-01T08:00:00"));
        assertEquals(order.getPaidAt(),service().getBillingRecords("user_1",null,null).getItems().get(0).getPaidAt());
    }

    @Test
    void getBillingRecordsMapsLocalOrdersWithoutStripeIdentifiers() {
        RechargeOrderEntity paid = new RechargeOrderEntity();
        paid.setOrderNo("RO202606150001");
        paid.setOrderType("subscription_initial");
        paid.setStatus("completed");
        paid.setPriceCents(98214);
        paid.setCurrency("php");
        paid.setPaidAt(LocalDateTime.parse("2026-06-15T08:00:00"));
        paid.setStripeSessionId("cs_should_not_leak");
        paid.setStripeInvoiceId("in_should_not_leak");

        RechargeOrderEntity failed = new RechargeOrderEntity();
        failed.setOrderNo("RO202606160001");
        failed.setOrderType("subscription_initial");
        failed.setStatus("failed");
        failed.setPriceCents(1999);
        failed.setCurrency("usd");
        failed.setCreatedAt(LocalDateTime.parse("2026-06-16T08:00:00"));
        failed.setStripeSessionId("cs_failed_should_not_open");

        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(paid, failed));

        var records = service().getBillingRecords("user_1", null, null).getItems();

        assertEquals(2, records.size());
        assertEquals("RO202606150001", records.get(0).getId());
        assertEquals(LocalDateTime.parse("2026-06-15T08:00:00"), records.get(0).getPaidAt());
        assertEquals(98214, records.get(0).getAmountCents());
        assertEquals("php", records.get(0).getCurrency());
        assertEquals("completed", records.get(0).getStatus());
        assertEquals("subscription_initial", records.get(0).getOrderType());
        assertTrue(records.get(0).isHostedInvoiceAvailable());
        assertEquals("RO202606160001", records.get(1).getId());
        assertEquals(LocalDateTime.parse("2026-06-16T08:00:00"), records.get(1).getPaidAt());
        assertFalse(records.get(1).isHostedInvoiceAvailable());
    }

    @Test
    void getBillingRecordsMarksMockStripeReferencesAsInvoiceUnavailable() {
        RechargeOrderEntity mockPaid = new RechargeOrderEntity();
        mockPaid.setOrderNo("RO202606250001");
        mockPaid.setOrderType("subscription_initial");
        mockPaid.setStatus("completed");
        mockPaid.setPriceCents(9588);
        mockPaid.setCurrency("usd");
        mockPaid.setPaidAt(LocalDateTime.parse("2026-06-25T01:26:38"));
        mockPaid.setStripeSessionId("mock_cs_123");
        mockPaid.setStripeSubscriptionId("mock_sub_123");

        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(mockPaid));

        var records = service().getBillingRecords("user_1", null, null).getItems();

        assertEquals(1, records.size());
        assertFalse(records.get(0).isHostedInvoiceAvailable());
    }

    @Test
    void getBillingRecordsMarksLegacyRechargeWithoutStoredInvoiceAsUnavailable() {
        RechargeOrderEntity legacyRecharge = new RechargeOrderEntity();
        legacyRecharge.setOrderNo("RO202604170321172E88DF");
        legacyRecharge.setOrderType("legacy_recharge");
        legacyRecharge.setStatus("completed");
        legacyRecharge.setPriceCents(2399);
        legacyRecharge.setCurrency("usd");
        legacyRecharge.setPaidAt(LocalDateTime.parse("2026-04-17T03:21:18"));
        legacyRecharge.setStripeSessionId("cs_live_like_legacy");
        legacyRecharge.setStripeSubscriptionId("sub_live_like_legacy");

        RechargeOrderEntity legacyWithStoredInvoice = new RechargeOrderEntity();
        legacyWithStoredInvoice.setOrderNo("RO202604170321172E88E0");
        legacyWithStoredInvoice.setOrderType("legacy_recharge");
        legacyWithStoredInvoice.setStatus("completed");
        legacyWithStoredInvoice.setPriceCents(2399);
        legacyWithStoredInvoice.setCurrency("usd");
        legacyWithStoredInvoice.setPaidAt(LocalDateTime.parse("2026-04-17T03:22:18"));
        legacyWithStoredInvoice.setStripeInvoiceId("in_legacy_invoice");

        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(
                legacyRecharge,
                legacyWithStoredInvoice));

        var records = service().getBillingRecords("user_1", null, null).getItems();

        assertEquals(2, records.size());
        assertEquals("legacy_recharge", records.get(0).getOrderType());
        assertFalse(records.get(0).isHostedInvoiceAvailable());
        assertTrue(records.get(1).isHostedInvoiceAvailable());
    }

    @Test
    void getBillingRecordsReturnsNextCursorForAdditionalPages() {
        List<RechargeOrderEntity> firstQueryRows = new java.util.ArrayList<>();
        for (int i = 0; i < 51; i++) {
            RechargeOrderEntity order = new RechargeOrderEntity();
            order.setId(100L - i);
            order.setOrderNo("RO20260615" + String.format("%04d", i));
            order.setOrderType("subscription_initial");
            order.setStatus("completed");
            order.setPriceCents(999);
            order.setCurrency("usd");
            order.setPaidAt(LocalDateTime.parse("2026-06-15T08:00:00").minusMinutes(i));
            order.setCreatedAt(LocalDateTime.parse("2026-06-15T07:00:00").minusMinutes(i));
            firstQueryRows.add(order);
        }

        RechargeOrderEntity secondPageOrder = new RechargeOrderEntity();
        secondPageOrder.setId(49L);
        secondPageOrder.setOrderNo("RO202606150051");
        secondPageOrder.setOrderType("subscription_initial");
        secondPageOrder.setStatus("completed");
        secondPageOrder.setPriceCents(999);
        secondPageOrder.setCurrency("usd");
        secondPageOrder.setPaidAt(LocalDateTime.parse("2026-06-15T07:09:00"));
        secondPageOrder.setCreatedAt(LocalDateTime.parse("2026-06-15T06:09:00"));

        when(rechargeOrderMapper.selectList(any(Wrapper.class)))
                .thenReturn(firstQueryRows)
                .thenReturn(List.of(secondPageOrder));

        var firstPage = service().getBillingRecords("user_1", null, 50);

        assertEquals(50, firstPage.getItems().size());
        assertNotNull(firstPage.getNextCursor());

        var secondPage = service().getBillingRecords("user_1", firstPage.getNextCursor(), 50);

        assertEquals(1, secondPage.getItems().size());
        assertEquals("RO202606150051", secondPage.getItems().get(0).getId());
        assertNull(secondPage.getNextCursor());

        ArgumentCaptor<Wrapper> queryCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(rechargeOrderMapper, times(2)).selectList(queryCaptor.capture());
        String firstPageSql = queryCaptor.getAllValues().get(0).getCustomSqlSegment();
        String secondPageSql = queryCaptor.getAllValues().get(1).getCustomSqlSegment();
        assertTrue(firstPageSql.contains("ORDER BY COALESCE(paid_at, created_at, updated_at) DESC, id DESC"));
        assertTrue(secondPageSql.contains("COALESCE(paid_at, created_at, updated_at) <"));
    }

    @Test
    void createSubscriptionCheckoutIgnoresMockSubscriptionWhenStripeIsConfigured() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(19L);
        subscription.setClerkUserId("user_5");
        subscription.setTier("basic");
        subscription.setPlanCode("basic_yearly");
        subscription.setStatus("active");
        subscription.setStripeCustomerId("cus_deleted");
        subscription.setStripeSubscriptionId("mock_sub_123");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");
        plan.setStripePriceId("price_plus_yearly");
        plan.setPriceCents(19188);
        plan.setCurrency("usd");
        plan.setIsActive(true);

        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate(subscription.getClerkUserId())).thenReturn(subscription);
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createSubscriptionCheckout(
                "user_5",
                "user@example.com",
                "plus_yearly",
                "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled",
                "resume_tok_5");

        assertEquals("cs_test_retried", result.getSessionId());
        assertEquals("session", result.getCheckoutKind());
        assertEquals(19188, result.getQuotedAmountCents());
        assertEquals(2, service.checkoutAttempts);
    }

    @Test
    void createBillingHostedInvoiceRetrievesStripeHostedInvoiceForOwnedRecord() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(21L);
        order.setOrderNo("RO202606150001");
        order.setStripeInvoiceId("in_123");

        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createBillingHostedInvoice("user_1", "RO202606150001");

        assertEquals("https://invoice.stripe.com/i/test_123", result.getUrl());
        assertEquals("in_123", service.lastRetrievedInvoiceId);
        assertEquals(1, service.invoiceRetrieveAttempts);
    }

    @Test
    void createBillingHostedInvoiceRejectsRecordWithoutInvoice() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(22L);
        order.setOrderNo("RO202606160001");

        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createBillingHostedInvoice("user_1", "RO202606160001"));

        assertEquals("BILLING_INVOICE_NOT_AVAILABLE", exception.getCode());
        assertEquals(0, service.invoiceRetrieveAttempts);
    }

    @Test
    void createBillingHostedInvoiceFallsBackToCheckoutSessionInvoice() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(23L);
        order.setOrderNo("RO202606170001");
        order.setStripeSessionId("cs_123");

        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);

        TestBillingDomainService service = new TestBillingDomainService();
        service.checkoutSessionInvoiceId = "in_from_session";
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createBillingHostedInvoice("user_1", "RO202606170001");

        assertEquals("https://invoice.stripe.com/i/test_123", result.getUrl());
        assertEquals("cs_123", service.lastRetrievedCheckoutSessionId);
        assertEquals("in_from_session", service.lastRetrievedInvoiceId);
        assertEquals(1, service.checkoutSessionRetrieveAttempts);
        assertEquals(0, service.subscriptionRetrieveAttempts);
    }

    @Test
    void createBillingHostedInvoiceFallsBackToSubscriptionLatestInvoice() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(24L);
        order.setOrderNo("RO202606180001");
        order.setStripeSubscriptionId("sub_123");

        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);

        TestBillingDomainService service = new TestBillingDomainService();
        service.subscriptionLatestInvoiceId = "in_from_subscription";
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createBillingHostedInvoice("user_1", "RO202606180001");

        assertEquals("https://invoice.stripe.com/i/test_123", result.getUrl());
        assertEquals("sub_123", service.lastRetrievedSubscriptionId);
        assertEquals("in_from_subscription", service.lastRetrievedInvoiceId);
        assertEquals(1, service.subscriptionRetrieveAttempts);
    }

    @Test
    void createBillingPortalSessionUsesStoredCustomerAndSafeReturnUrl() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(15L);
        subscription.setClerkUserId("user_1");
        subscription.setStripeCustomerId("cus_portal_123");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        var result = service.createBillingPortalSession(
                "user_1",
                "http://localhost:3001/dashboard?account=billing");

        assertEquals("https://billing.stripe.com/p/session/test_123", result.getUrl());
        assertEquals("cus_portal_123", service.lastPortalParams.getCustomer());
        assertEquals(
                "http://localhost:3001/dashboard?account=billing",
                service.lastPortalParams.getReturnUrl());
        assertEquals(1, service.portalAttempts);
    }

    @Test
    void createBillingPortalSessionUsesMockPortalUrlWhenStripeIsNotConfigured() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(16L);
        subscription.setClerkUserId("user_2");
        subscription.setStripeCustomerId("cus_portal_mock");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_xxx");
        setBillingPortalMockUrl(service, "return-url");

        var result = service.createBillingPortalSession(
                "user_2",
                "http://localhost:3001/dashboard?account=billing");

        assertEquals(
                "http://localhost:3001/dashboard?account=billing&mockBillingPortal=stripe",
                result.getUrl());
        assertEquals(0, service.portalAttempts);
    }

    @Test
    void mockBillingPortalReturnUrlDoesNotDuplicateMarker() throws Exception {
        BillingDomainServiceImpl service = service();
        setBillingPortalMockUrl(service, "return-url");

        assertEquals(
                "http://localhost:3001/dashboard?mockBillingPortal=stripe",
                service.resolveMockBillingPortalUrl(
                        "http://localhost:3001/dashboard?mockBillingPortal=stripe",
                        "cus_portal_mock"));
    }

    @Test
    void createBillingPortalSessionRejectsMissingStripeCustomer() throws Exception {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(17L);
        subscription.setClerkUserId("user_3");

        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(subscription);

        TestBillingDomainService service = new TestBillingDomainService();
        setStripeSecretKey(service, "sk_test_123");

        BillingDomainException exception = assertThrows(
                BillingDomainException.class,
                () -> service.createBillingPortalSession(
                        "user_3",
                        "http://localhost:3001/dashboard"));

        assertEquals("STRIPE_CUSTOMER_NOT_FOUND", exception.getCode());
        assertEquals(0, service.portalAttempts);
    }

    @Test
    void clearStoredStripeCustomerLeavesInMemoryCustomerWhenCompareAndClearDidNotMatch() {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(14L);
        subscription.setStripeCustomerId("cus_stale");
        when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(0);

        BillingDomainServiceImpl service = service();
        boolean cleared = service.clearStoredStripeCustomer(subscription);

        assertFalse(cleared);
        assertEquals("cus_stale", subscription.getStripeCustomerId());
    }

    @Test
    void brazilQuoteBindsTrialAndRenewalBeforeAnyStripeWrite() throws Exception {
        regionalConfiguration.setEnabled(true);
        var trial = plan("pro_trial_to_monthly", "pro", "month", 299);
        trial.setStripePriceId("price_trial"); trial.setCurrency("usd"); trial.setIsActive(true);
        trial.setOfferKind("pro_paid_trial"); trial.setTrialDays(7); trial.setConvertsToPlanCode("pro_monthly");
        var monthly = plan("pro_monthly", "pro", "month", 7999);
        monthly.setStripePriceId("price_monthly"); monthly.setCurrency("usd"); monthly.setIsActive(true);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial, monthly);
        when(regionalPrices.retrieve("price_trial", false)).thenReturn(regionalPrice("price_trial", "week", 299, 499));
        when(regionalPrices.retrieve("price_monthly", false)).thenReturn(regionalPrice("price_monthly", "month", 7999, 39999));
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("BR")) {
            var quote = service().getPurchaseQuote("user_br", "subscription", "pro_trial_to_monthly");
            assertEquals("brl", quote.getCurrency()); assertEquals(499, quote.getAmountCents());
            assertEquals(39999, quote.getRenewalAmountCents()); assertEquals("brl", quote.getRenewalCurrency());
            assertEquals(7, quote.getTrialDays());
            verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
            verify(userSubscriptionMapper, never()).update(any(), any());
            assertEquals(299, trial.getPriceCents()); assertEquals("usd", trial.getCurrency());
        }
    }

    @Test
    void brazilConversionPhasesKeepSevenDayBoundaryAndCurrencyWhenFlagIsOff() throws Exception {
        var service = new TestBillingDomainService();
        var subscription = new Subscription(); subscription.setId("sub_br"); subscription.setCurrency("brl");
        subscription.setCurrentPeriodStart(1700000000L); subscription.setCurrentPeriodEnd(1700604800L);
        var item = new com.stripe.model.SubscriptionItem(); item.setQuantity(1L);
        var price = new com.stripe.model.Price(); price.setId("price_trial"); item.setPrice(price);
        var items = new com.stripe.model.SubscriptionItemCollection(); items.setData(List.of(item)); subscription.setItems(items);
        var conversion = plan("pro_monthly", "pro", "month", 39999); conversion.setCurrency("brl"); conversion.setStripePriceId("price_monthly");
        var schedule = new SubscriptionSchedule(); schedule.setId("sub_sched_br"); service.updatedScheduleToReturn = schedule;
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service, "applyIntroTrialConversionPhases", schedule, subscription, conversion, "user_br", "pro_monthly");
        var phases = service.lastScheduleUpdateParams.getPhases();
        assertEquals(2, phases.size()); assertEquals("brl", phases.get(0).getCurrency()); assertEquals("brl", phases.get(1).getCurrency());
        assertEquals(604800L, (Long) phases.get(0).getEndDate() - (Long) phases.get(0).getStartDate());
        assertEquals(phases.get(0).getEndDate(), phases.get(1).getStartDate());
        assertEquals("price_monthly", phases.get(1).getItems().get(0).getPrice());
    }

    @Test
    void enabledRegionalPricingRejectsUnrestrictedPortalBeforeCreatingSession() throws Exception {
        regionalConfiguration.setEnabled(true);
        var user = new UserSubscriptionEntity(); user.setStripeCustomerId("cus_owned");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(user);
        var service = new TestBillingDomainService(); setStripeSecretKey(service, "sk_test_123");
        assertEquals("PRICING_CURRENCY_UNAVAILABLE", assertThrows(BillingDomainException.class,
            () -> service.createBillingPortalSession("user_1", "http://localhost:3001/pricing")).getCode());
        assertEquals(0, service.portalAttempts);
    }

    @Test
    void brlCheckoutUpdatesOwnedCustomerEmailAndPersistsConfirmedCurrency() throws Exception {
        regionalConfiguration.setEnabled(true);
        var plan = plan("pro_monthly", "pro", "month", 7999); plan.setCurrency("usd"); plan.setStripePriceId("price_monthly"); plan.setIsActive(true);
        var user = new UserSubscriptionEntity(); user.setId(71L); user.setClerkUserId("user_br"); user.setTier("free"); user.setStatus("free"); user.setStripeCustomerId("cus_owned");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(user);
        when(userSubscriptionMapper.selectByUserForUpdate("user_br")).thenReturn(user);
        when(regionalPrices.retrieve("price_monthly", false)).thenReturn(regionalPrice("price_monthly", "month", 7999, 39999));
        when(regionalPrices.retrieve("price_monthly", true)).thenReturn(regionalPrice("price_monthly", "month", 7999, 39999));
        var service = new TestBillingDomainService(); service.checkoutAttempts = 1; setStripeSecretKey(service, "sk_test_123");
        var pending = new RechargeOrderEntity(); pending.setId(72L); pending.setClerkUserId("user_br"); pending.setPlanCode("pro_monthly");
        pending.setCurrency("usd"); pending.setPriceCents(7999); pending.setStripeSessionId("cs_old_usd"); pending.setStatus("pending");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pending));
        var old = new Session(); old.setId("cs_old_usd"); old.setStatus("open"); old.setPaymentStatus("unpaid"); old.setUrl("https://checkout.stripe.test/old-usd");
        old.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond()); old.setClientReferenceId("user_br"); old.setCurrency("usd"); old.setAmountSubtotal(7999L);
        var oldLine = new com.stripe.model.LineItem(); var oldPrice = new com.stripe.model.Price(); oldPrice.setId("price_monthly"); oldLine.setPrice(oldPrice); oldLine.setQuantity(1L);
        var oldLines = new com.stripe.model.LineItemCollection(); oldLines.setData(List.of(oldLine)); old.setLineItems(oldLines); service.checkoutSnapshotToRetrieve = old;
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("BR")) {
            var quote = service.getPurchaseQuote("user_br", "subscription", "pro_monthly");
            com.studyagent.service.domain.billing.BillingPricingContext.confirm(quote.getCurrency(), quote.getAmountCents(), quote.getQuoteVersion());
            service.createSubscriptionCheckout("user_br", "verified+location_BR@example.com", "pro_monthly", "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
            assertEquals("cs_old_usd", service.expiredCheckoutSessionId);
            assertEquals("brl", service.lastCheckoutParams.getCurrency());
            assertEquals(SessionCreateParams.Mode.SUBSCRIPTION, service.lastCheckoutParams.getMode());
            assertEquals("price_monthly", service.lastCheckoutParams.getLineItems().get(0).getPrice());
            assertEquals(1L, service.lastCheckoutParams.getLineItems().get(0).getQuantity());
            assertEquals("verified+location_BR@example.com", service.lastCustomerUpdateParams.getEmail());
            // 购买国家随 checkout 落到 session 与 subscription metadata，webhook 回填合同。
            assertEquals("BR", service.lastCheckoutParams.getMetadata().get("pricing_country"));
            assertEquals("BR", service.lastCheckoutParams.getSubscriptionData().getMetadata().get("pricing_country"));
            var saved = ArgumentCaptor.forClass(RechargeOrderEntity.class); verify(rechargeOrderMapper).insert(saved.capture());
            assertEquals("brl", saved.getValue().getCurrency()); assertEquals(39999, saved.getValue().getPriceCents());
        }
    }

    @Test
    void travelingKrwMemberAddonQuoteKeepsContractCurrency() throws Exception {
        regionalConfiguration.setEnabled(true);
        var user = new UserSubscriptionEntity(); user.setClerkUserId("user_kr"); user.setPlanCode("pro_monthly"); user.setTier("pro"); user.setStatus("active"); user.setStripeSubscriptionId("sub_kr");
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(user);
        var addon = new AddonPackageDefEntity(); addon.setAddonCode("extra"); addon.setValidityMonths(1); addon.setFeatureCode("humanizer"); addon.setQuotaAmount(1000L); addon.setStripePriceId("price_extra"); addon.setCurrency("usd"); addon.setPriceCents(999); addon.setIsActive(true);
        when(addonPackageDefMapper.selectOne(any(Wrapper.class))).thenReturn(addon);
        var price = new com.stripe.model.Price(); price.setId("price_extra"); price.setActive(true); price.setLivemode(false); price.setCurrency("usd"); price.setUnitAmount(999L);
        var won = new com.stripe.model.Price.CurrencyOption(); won.setUnitAmount(12300L); price.setCurrencyOptions(Map.of("krw", won));
        when(regionalPrices.retrieve("price_extra", false)).thenReturn(price);
        var service = new TestBillingDomainService(); service.subscriptionToRetrieve = new Subscription(); service.subscriptionToRetrieve.setCurrency("krw");
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("BR")) {
            var quote = service.getPurchaseQuote("user_kr", "addon", "extra"); assertEquals("krw", quote.getCurrency()); assertEquals(12300, quote.getAmountCents());
        }
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("US")) {
            var quote = service.getPurchaseQuote("user_kr", "addon", "extra"); assertEquals("krw", quote.getCurrency()); assertEquals(12300, quote.getAmountCents());
        }
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void krwAmountsFormatAsMainUnitsWithoutHundredDivision() {
        // A02：KRW 等零小数币种最小单位即主单位，2490 必须展示为 ₩2,490 而非先除以 100。
        var service = service();
        String krw = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "formatBillingMoney", 2490, "krw");
        assertEquals("₩2,490", krw);
        // 两位小数币种维持旧契约：分→元除以 100。
        String usd = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "formatBillingMoney", 7999, "usd");
        assertEquals("$79.99", usd);
    }

    @Test
    void sameAmountTrialsInDifferentZonesCarryDistinctQuoteFingerprints() throws Exception {
        // A03：DE/IT 试用同额同币种，指纹 v2 的 zone context 必须把两区分开。
        regionalConfiguration.setEnabled(true);
        var zoneMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class);
        var routeMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class);
        var priceMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class);
        var aliasMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class);
        when(zoneMapper.selectList(any())).thenReturn(List.of(
                zoneRow("Z060", "Europe DE", true), zoneRow("Z061", "Europe IT", true)));
        when(routeMapper.selectList(any())).thenReturn(List.of(
                routeRow("DE", "Z060"), routeRow("IT", "Z061")));
        when(priceMapper.selectList(any())).thenReturn(List.of(
                trialBinding("Z060", "price_de_trial"),
                monthlyBinding("Z060", "price_de_monthly"),
                trialBinding("Z061", "price_it_trial"),
                monthlyBinding("Z061", "price_it_monthly")));
        when(aliasMapper.selectList(any())).thenReturn(List.of());
        var zonePricing = new ZonePricingSelectionService(
                new ZonePricingCatalog(zoneMapper, routeMapper, priceMapper, aliasMapper, 60), regionalPricing);
        var service = new BillingDomainServiceImpl(
                subscriptionPlanMapper, addonPackageDefMapper, studyPassProductMapper, studyPassMapper,
                userSubscriptionMapper, rechargeOrderMapper, planQuotaService, userRepository,
                quotaVipAccessService, userSubscriptionBootstrapService,
                regionalPricing, zonePricing, rolloutService,
                org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class));
        var trial = plan("pro_trial_to_monthly", "pro", "month", 299);
        trial.setStripePriceId("price_trial_usd"); trial.setCurrency("usd"); trial.setIsActive(true);
        trial.setOfferKind("pro_paid_trial"); trial.setTrialDays(7); trial.setConvertsToPlanCode("pro_monthly");
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(trial);
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trial));
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(regionalPrices.retrieve("price_de_trial", false)).thenReturn(eurPrice("price_de_trial", "week", 99L));
        when(regionalPrices.retrieve("price_it_trial", false)).thenReturn(eurPrice("price_it_trial", "week", 99L));
        when(regionalPrices.retrieve("price_de_monthly", false)).thenReturn(eurPrice("price_de_monthly", "month", 1499L));
        when(regionalPrices.retrieve("price_it_monthly", false)).thenReturn(eurPrice("price_it_monthly", "month", 1499L));

        String deVersion;
        String itVersion;
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("DE")) {
            var deQuote = service.getPurchaseQuote("user_zone", "subscription", "pro_trial_to_monthly");
            assertEquals("eur", deQuote.getCurrency());
            assertEquals(99, deQuote.getAmountCents());
            assertEquals(1499, deQuote.getRenewalAmountCents());
            // 计费周期是 Stripe 的 week/1（7 天试用）。
            assertEquals("week", deQuote.getBillingInterval());
            // 目录契约保持 month（前端按 month 匹配 Pro Trial 卡片），两者不可混用。
            var trialPlan = service.getCatalog().getPlans().stream()
                    .filter(plan -> "pro_trial_to_monthly".equals(plan.getPlanCode()))
                    .findFirst().orElseThrow();
            assertEquals("month", trialPlan.getBillingInterval());
            assertEquals(99, trialPlan.getPriceCents());
            assertEquals("eur", trialPlan.getCurrency());
            deVersion = deQuote.getQuoteVersion();
        }
        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("IT")) {
            var itQuote = service.getPurchaseQuote("user_zone", "subscription", "pro_trial_to_monthly");
            assertEquals(99, itQuote.getAmountCents());
            itVersion = itQuote.getQuoteVersion();
        }
        assertNotEquals(deVersion, itVersion);
    }

    @Test
    void countriesOutsideBandsPriceFromDefaultOnePointZeroBand() throws Exception {
        // 区外/无可信国家：默认 Z100（1.00 档）$29.99，新用户永远看不到 legacy $79.99。
        regionalConfiguration.setEnabled(true);
        var zoneMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class);
        var routeMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class);
        var priceMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class);
        var aliasMapper = org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class);
        when(zoneMapper.selectList(any())).thenReturn(List.of(zoneRow("Z100", "默认 1.00 档", true)));
        when(routeMapper.selectList(any())).thenReturn(List.of());
        var defaultBinding = monthlyBinding("Z100", "price_pro_2999");
        defaultBinding.setUsdDefaultAmountMinor(2999);
        defaultBinding.setCurrencyAmounts("{\"usd\":{\"amountMinor\":2999}}");
        when(priceMapper.selectList(any())).thenReturn(List.of(defaultBinding));
        when(aliasMapper.selectList(any())).thenReturn(List.of());
        var zonePricing = new ZonePricingSelectionService(
                new ZonePricingCatalog(zoneMapper, routeMapper, priceMapper, aliasMapper, 60), regionalPricing);
        var service = new BillingDomainServiceImpl(
                subscriptionPlanMapper, addonPackageDefMapper, studyPassProductMapper, studyPassMapper,
                userSubscriptionMapper, rechargeOrderMapper, planQuotaService, userRepository,
                quotaVipAccessService, userSubscriptionBootstrapService,
                regionalPricing, zonePricing, rolloutService,
                org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class));
        var plan = plan("pro_monthly", "pro", "month", 7999);
        plan.setStripePriceId("price_pro_legacy"); plan.setCurrency("usd"); plan.setIsActive(true);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(regionalPrices.retrieve("price_pro_2999", false)).thenReturn(usdPrice("price_pro_2999", "month", 2999L));

        try (var scope = com.studyagent.service.domain.billing.BillingPricingContext.open("ZZ")) {
            var quote = service.getPurchaseQuote("user_outside", "subscription", "pro_monthly");
            assertEquals("usd", quote.getCurrency());
            assertEquals(2999, quote.getAmountCents());
        }
    }

    @Test
    void cheaperMonthlyTargetChargesFullMonthlyAmountDespiteAnnualCredit() {
        // A08：年付 Plus 转（更便宜的）月付 Pro，按目标周期全额计价，不进年付折抵分支。
        var plusYearly = plan("plus_yearly", "plus", "year", 11999);
        var proMonthly = plan("pro_monthly", "pro", "month", 799);
        java.time.LocalDateTime now = java.time.LocalDateTime.now();
        UpgradeChargeQuote charge = UpgradeChargeCalculator.quote(plusYearly, proMonthly,
                now.minusDays(10), now.plusMonths(11), now, 11999, "in_annual");
        assertEquals(799, charge.getAmountCents());
        assertEquals("monthly_full", charge.getChargeType());
        assertEquals("target_monthly_full", charge.getPricingFormula());
        assertEquals(0, charge.getRemainingAnnualMonthsExcludingCurrent());
    }

    private com.stripe.model.Price regionalPrice(String id, String interval, long usd, long brl) {
        var price = new com.stripe.model.Price(); price.setId(id); price.setCurrency("usd"); price.setUnitAmount(usd);
        price.setActive(true); price.setLivemode(false);
        var recurring = new com.stripe.model.Price.Recurring(); recurring.setInterval(interval); recurring.setIntervalCount(1L); price.setRecurring(recurring);
        var option = new com.stripe.model.Price.CurrencyOption(); option.setUnitAmount(brl); price.setCurrencyOptions(Map.of("brl", option)); return price;
    }

    /** A03/默认档用：独立区绑定集。 */
    private static PricingZoneEntity zoneRow(String zoneCode, String label, boolean active) {
        PricingZoneEntity zone = new PricingZoneEntity();
        zone.setZoneCode(zoneCode);
        zone.setLabel(label);
        zone.setActiveVersion("regional-20261018-v1");
        zone.setIsActive(active);
        return zone;
    }

    private static PricingCountryRouteEntity routeRow(String country, String zoneCode) {
        PricingCountryRouteEntity route = new PricingCountryRouteEntity();
        route.setCountryCode(country);
        route.setZoneCode(zoneCode);
        route.setCurrency("eur");
        route.setLabel(country);
        route.setIsEnabled(true);
        return route;
    }

    private static PricingZonePriceEntity trialBinding(String zoneCode, String trialPriceId) {
        PricingZonePriceEntity binding = new PricingZonePriceEntity();
        binding.setZoneCode(zoneCode);
        binding.setPriceVersion("regional-20261018-v1");
        binding.setSkuCode("pro_trial_to_monthly");
        binding.setSkuKind("subscription_plan");
        binding.setStripePriceId(trialPriceId);
        binding.setPriceType("recurring");
        binding.setBillingInterval("week");
        binding.setIntervalCount(1);
        binding.setUsdDefaultAmountMinor(299);
        binding.setCurrencyAmounts("{\"eur\":{\"amountMinor\":99}}");
        binding.setRenewalSkuCode("pro_monthly");
        binding.setIsActive(true);
        return binding;
    }

    private static PricingZonePriceEntity monthlyBinding(String zoneCode, String monthlyPriceId) {
        PricingZonePriceEntity binding = new PricingZonePriceEntity();
        binding.setZoneCode(zoneCode);
        binding.setPriceVersion("regional-20261018-v1");
        binding.setSkuCode("pro_monthly");
        binding.setSkuKind("subscription_plan");
        binding.setStripePriceId(monthlyPriceId);
        binding.setPriceType("recurring");
        binding.setBillingInterval("month");
        binding.setIntervalCount(1);
        binding.setUsdDefaultAmountMinor(7999);
        binding.setCurrencyAmounts("{\"eur\":{\"amountMinor\":1499}}");
        binding.setIsActive(true);
        return binding;
    }

    private static com.stripe.model.Price eurPrice(String id, String interval, long eur) {
        var price = new com.stripe.model.Price();
        price.setId(id); price.setCurrency("eur"); price.setUnitAmount(eur);
        price.setActive(true); price.setLivemode(false);
        var recurring = new com.stripe.model.Price.Recurring(); recurring.setInterval(interval); recurring.setIntervalCount(1L); price.setRecurring(recurring);
        return price;
    }

    private static com.stripe.model.Price usdPrice(String id, String interval, long amount) {
        var price = new com.stripe.model.Price();
        price.setId(id); price.setCurrency("usd"); price.setUnitAmount(amount);
        price.setActive(true); price.setLivemode(false);
        var recurring = new com.stripe.model.Price.Recurring(); recurring.setInterval(interval); recurring.setIntervalCount(1L); price.setRecurring(recurring);
        return price;
    }

    private BillingDomainServiceImpl service() {
        return new BillingDomainServiceImpl(
                subscriptionPlanMapper,
                addonPackageDefMapper,
                studyPassProductMapper,
                studyPassMapper,
                userSubscriptionMapper,
                rechargeOrderMapper,
                planQuotaService,
                userRepository,
                quotaVipAccessService,
                userSubscriptionBootstrapService,
                    regionalPricing, zonePricing, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class));
    }

    private void setStripeSecretKey(BillingDomainServiceImpl service, String value) throws Exception {
        var field = BillingDomainServiceImpl.class.getDeclaredField("stripeSecretKey");
        field.setAccessible(true);
        field.set(service, value);
    }

    private void setBillingPortalMockUrl(BillingDomainServiceImpl service, String value) throws Exception {
        var field = BillingDomainServiceImpl.class.getDeclaredField("billingPortalMockUrl");
        field.setAccessible(true);
        field.set(service, value);
    }

    private void setBillingCheckoutMockEnabled(BillingDomainServiceImpl service, boolean value) throws Exception {
        var field = BillingDomainServiceImpl.class.getDeclaredField("billingCheckoutMockEnabled");
        field.setAccessible(true);
        field.set(service, value);
    }

    @Test
    void canceledTrialCheckoutRecordsUsageWithoutRebuildingConversion() {
        var service = new TestBillingDomainService();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "introTrialEnabled", true);
        var current = new UserSubscriptionEntity();
        current.setId(88L);
        current.setClerkUserId("user_1");
        current.setStripeSubscriptionId("sub_trial");
        current.setStripeCustomerId("cus_trial");
        current.setPlanCode("pro_trial_to_monthly");
        current.setStatus("active");
        current.setCancelAtPeriodEnd(true);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        service.fulfillIntroTrialSubscription("user_1", "cus_trial", "sub_trial");

        assertNotNull(current.getIntroTrialUsedAt());
        assertNotNull(service.lastCustomerUpdateParams);
        assertEquals(0, service.createdSchedules);
        assertEquals(0, service.updatedSchedules);
        assertEquals(Boolean.TRUE, current.getCancelAtPeriodEnd());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"sub_new,intro", "sub_trial,standard"})
    void oldTrialFulfillmentDoesNotTouchReplacementOrConvertedPlan(String subscription, String phase) {
        var service = new TestBillingDomainService();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "introTrialEnabled", true);
        var current = new UserSubscriptionEntity();
        current.setStripeSubscriptionId(subscription);
        current.setSubscriptionPhase(phase);
        current.setPlanCode("standard".equals(phase) ? "pro_monthly" : "pro_trial_to_monthly");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        service.fulfillIntroTrialSubscription("user_1", "cus_trial", "sub_trial");
        assertNull(service.lastCustomerUpdateParams);
        assertEquals(0, service.createdSchedules);
        assertEquals(0, service.updatedSchedules);
    }

    private class TestBillingDomainService extends BillingDomainServiceImpl {
        private int checkoutAttempts;
        private int portalAttempts;
        private int invoiceRetrieveAttempts;
        private int checkoutSessionRetrieveAttempts;
        private int subscriptionRetrieveAttempts;
        private int createdCustomers;
        private com.stripe.exception.StripeException customerCreationFailure;
        private SessionCreateParams lastCheckoutParams;
        private com.stripe.param.billingportal.SessionCreateParams lastPortalParams;
        private String lastRetrievedInvoiceId;
        private String lastRetrievedCheckoutSessionId;
        private String lastRetrievedSubscriptionId;
        private String checkoutSessionInvoiceId;
        private String checkoutSessionSubscriptionId;
        private String checkoutSessionStatus;
        private Session checkoutSnapshotToRetrieve;
        private String checkoutSessionUrl;
        private Long checkoutSessionExpiresAt;
        private String expiredCheckoutSessionId;
        private String subscriptionLatestInvoiceId = "in_latest_paid";
        private Subscription subscriptionToRetrieve;
        private SubscriptionSchedule existingScheduleToRetrieve;
        private SubscriptionSchedule replacementScheduleToCreate;
        private SubscriptionSchedule updatedScheduleToReturn;
        private String releasedScheduleId;
        private Boolean preservedCancelDate;
        private int createdSchedules;
        private int updatedSchedules;
        private SubscriptionScheduleUpdateParams lastScheduleUpdateParams;
        private RequestOptions lastScheduleUpdateOptions;
        private com.stripe.param.CustomerUpdateParams lastCustomerUpdateParams;
        private SubscriptionUpdateParams lastSubscriptionUpdateParams;
        private RequestOptions lastSubscriptionUpdateOptions;
        private List<Invoice> openInvoicesToReturn = List.of();
        private final List<String> voidedInvoiceIds = new java.util.ArrayList<>();
        private Integer lastCreatedInvoiceItemAmount;
        private String lastCreatedInvoiceItemDescription;
        private int createdInvoiceCount;
        private com.stripe.exception.StripeException scheduleUpdateFailure;
        private boolean applyScheduleUpdateBeforeFailure;
        private int scheduleUpdateAttempts;
        private com.stripe.exception.StripeException scheduleRetrieveFailure;
        private final java.util.Map<String, SubscriptionSchedule> storedSchedules = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Invoice> invoicesById = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, com.stripe.model.Charge> chargesById = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, Session> sessionsById = new java.util.LinkedHashMap<>();
        private final java.util.Map<String, com.stripe.model.PaymentIntent> paymentIntentsById = new java.util.LinkedHashMap<>();
        private List<Invoice> customerInvoices = List.of();

        private TestBillingDomainService() {
            this(zonePricing);
        }

        private TestBillingDomainService(ZonePricingSelectionService pricingSelection) {
            super(
                    subscriptionPlanMapper,
                    addonPackageDefMapper,
                    studyPassProductMapper,
                    studyPassMapper,
                    userSubscriptionMapper,
                    rechargeOrderMapper,
                    planQuotaService,
                    userRepository,
                    quotaVipAccessService,
                    userSubscriptionBootstrapService,
                    regionalPricing, pricingSelection, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class));
        }

        @Override
        com.stripe.model.Product retrieveStripeProduct(String productId) {
            var product = new com.stripe.model.Product();
            product.setId(productId);
            return product;
        }

        @Override
        Customer retrieveStripeCustomer(String id) {
            Customer customer = new Customer();
            customer.setId(id);
            customer.setEmail("user@example.com");
            customer.setMetadata(java.util.Map.of());
            return customer;
        }

        @Override
        Customer updateStripeCustomer(Customer customer, com.stripe.param.CustomerUpdateParams params) { lastCustomerUpdateParams = params; return customer; }

        @Override
        Customer createStripeCustomer(CustomerCreateParams params) throws com.stripe.exception.StripeException {
            createdCustomers++;
            if (customerCreationFailure != null) {
                throw customerCreationFailure;
            }
            Customer customer = new Customer();
            customer.setId("cus_recreated");
            return customer;
        }

        @Override
        Session createStripeCheckoutSession(SessionCreateParams params) throws com.stripe.exception.StripeException {
            checkoutAttempts++;
            lastCheckoutParams = params;
            if (checkoutAttempts == 1) {
                throw new InvalidRequestException(
                        "No such customer: 'cus_deleted'",
                        "customer",
                        "req_123",
                        "resource_missing",
                        404,
                        null);
            }
            Session session = new Session();
            session.setId("cs_test_retried");
            session.setUrl("https://checkout.stripe.com/c/pay/cs_test_retried");
            session.setExpiresAt(123456789L);
            session.setSubscription("sub_new");
            return session;
        }

        @Override
        Session createStripeCheckoutSession(SessionCreateParams params, RequestOptions options)
                throws com.stripe.exception.StripeException {
            lastCheckoutParams = params;
            Session session = new Session();
            session.setId("cs_test_manual_upgrade");
            session.setUrl("https://checkout.stripe.com/c/pay/cs_test_manual_upgrade");
            session.setExpiresAt(123456789L);
            return session;
        }

        com.stripe.model.billingportal.Session createStripeBillingPortalSession(
                com.stripe.param.billingportal.SessionCreateParams params)
                throws com.stripe.exception.StripeException {
            portalAttempts++;
            lastPortalParams = params;
            com.stripe.model.billingportal.Session session = new com.stripe.model.billingportal.Session();
            session.setUrl("https://billing.stripe.com/p/session/test_123");
            return session;
        }

        @Override
        Invoice retrieveStripeInvoice(String invoiceId) throws com.stripe.exception.StripeException {
            invoiceRetrieveAttempts++;
            lastRetrievedInvoiceId = invoiceId;
            if (invoicesById.containsKey(invoiceId)) {
                return invoicesById.get(invoiceId);
            }
            Invoice invoice = new Invoice();
            invoice.setId(invoiceId);
            invoice.setHostedInvoiceUrl("https://invoice.stripe.com/i/test_123");
            invoice.setAmountPaid(11988L);
            invoice.setSubtotal(11988L);
            return invoice;
        }

        @Override
        com.stripe.model.Charge retrieveStripeCharge(String chargeId) throws com.stripe.exception.StripeException {
            if (chargesById.containsKey(chargeId)) {
                return chargesById.get(chargeId);
            }
            com.stripe.model.Charge charge = new com.stripe.model.Charge();
            charge.setId(chargeId);
            charge.setAmountRefunded(0L);
            return charge;
        }

        @Override
        Session retrieveStripeCheckoutSession(String sessionId) throws com.stripe.exception.StripeException {
            checkoutSessionRetrieveAttempts++;
            lastRetrievedCheckoutSessionId = sessionId;
            if (sessionsById.containsKey(sessionId)) {
                return sessionsById.get(sessionId);
            }
            if (checkoutSnapshotToRetrieve != null) return checkoutSnapshotToRetrieve;
            Session session = new Session();
            session.setId(sessionId);
            session.setInvoice(checkoutSessionInvoiceId);
            session.setSubscription(checkoutSessionSubscriptionId);
            session.setStatus(checkoutSessionStatus);
            session.setPaymentStatus("unpaid");
            if ("cs_old_upgrade".equals(sessionId)) session.setClientReferenceId("user_1");
            if ("cs_old_plan_open".equals(sessionId)) session.setClientReferenceId("user_6");
            if ("cs_concurrent_open".equals(sessionId)) {
                session.setClientReferenceId("user_concurrent_first_checkout"); session.setCurrency("usd"); session.setAmountSubtotal(1999L);
                var price = new com.stripe.model.Price(); price.setId("price_basic_monthly");
                var item = new com.stripe.model.LineItem(); item.setPrice(price); item.setQuantity(1L);
                var lines = new com.stripe.model.LineItemCollection(); lines.setData(List.of(item)); session.setLineItems(lines);
            }
            if ("cs_existing_open".equals(sessionId)) {
                session.setClientReferenceId("user_5"); session.setCurrency("usd"); session.setAmountSubtotal(19188L);
                var price = new com.stripe.model.Price(); price.setId("price_plus_yearly");
                var item = new com.stripe.model.LineItem(); item.setPrice(price); item.setQuantity(1L);
                var lines = new com.stripe.model.LineItemCollection(); lines.setData(List.of(item)); session.setLineItems(lines);
            }
            session.setUrl(checkoutSessionUrl);
            session.setExpiresAt(checkoutSessionExpiresAt);
            return session;
        }

        @Override
        Session expireStripeCheckoutSession(Session session) {
            expiredCheckoutSessionId = session.getId();
            session.setStatus("expired");
            return session;
        }

        @Override
        com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String paymentIntentId)
                throws com.stripe.exception.StripeException {
            if (paymentIntentsById.containsKey(paymentIntentId)) {
                return paymentIntentsById.get(paymentIntentId);
            }
            return null;
        }

        @Override
        List<Invoice> listStripeCustomerInvoices(String customerId) {
            return customerInvoices;
        }

        @Override
        Subscription retrieveStripeSubscription(String subscriptionId) throws com.stripe.exception.StripeException {
            subscriptionRetrieveAttempts++;
            lastRetrievedSubscriptionId = subscriptionId;
            if (subscriptionToRetrieve != null) {
                return subscriptionToRetrieve;
            }
            Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
            subscription.setId(subscriptionId);
            subscription.setSchedule(null);
            subscription.setLatestInvoice(subscriptionLatestInvoiceId);
            return subscription;
        }

        @Override
        Subscription updateStripeSubscription(Subscription subscription, SubscriptionUpdateParams params)
                throws com.stripe.exception.StripeException {
            lastSubscriptionUpdateParams = params;
            if (params.getCancelAtPeriodEnd() != null) {
                subscription.setCancelAtPeriodEnd((Boolean) params.getCancelAtPeriodEnd());
            }
            return subscription;
        }

        @Override
        SubscriptionSchedule retrieveStripeSubscriptionSchedule(String scheduleId) throws com.stripe.exception.StripeException {
            if (scheduleRetrieveFailure != null) {
                throw scheduleRetrieveFailure;
            }
            if (storedSchedules.containsKey(scheduleId)) {
                return storedSchedules.get(scheduleId);
            }
            if (updatedScheduleToReturn != null && scheduleId != null
                    && scheduleId.equals(updatedScheduleToReturn.getId())) {
                return updatedScheduleToReturn;
            }
            if (existingScheduleToRetrieve != null && scheduleId != null
                    && scheduleId.equals(existingScheduleToRetrieve.getId())) {
                return existingScheduleToRetrieve;
            }
            return existingScheduleToRetrieve;
        }

        @Override
        SubscriptionSchedule createStripeSubscriptionSchedule(
                SubscriptionScheduleCreateParams params,
                RequestOptions options) {
            createdSchedules++;
            if (replacementScheduleToCreate != null && replacementScheduleToCreate.getId() != null) {
                if (replacementScheduleToCreate.getSubscription() == null) {
                    replacementScheduleToCreate.setSubscription(params.getFromSubscription());
                }
                storedSchedules.put(replacementScheduleToCreate.getId(), replacementScheduleToCreate);
                if (replacementScheduleToCreate.getSubscription() != null && subscriptionToRetrieve != null) {
                    subscriptionToRetrieve.setSchedule(replacementScheduleToCreate.getId());
                }
            }
            return replacementScheduleToCreate;
        }

        @Override
        SubscriptionSchedule updateStripeSubscriptionSchedule(
                SubscriptionSchedule schedule,
                SubscriptionScheduleUpdateParams params,
                RequestOptions options) throws com.stripe.exception.StripeException {
            if (params.getMetadata() instanceof Map<?, ?> marker && marker.containsKey("intro_resume_schedule")) {
                var metadata = new java.util.HashMap<String, String>();
                marker.forEach((key, value) -> metadata.put(key.toString(), value.toString()));
                schedule.setMetadata(metadata);
                return schedule;
            }
            scheduleUpdateAttempts++;
            lastScheduleUpdateParams = params;
            lastScheduleUpdateOptions = options;
            if (scheduleUpdateFailure != null) {
                if (applyScheduleUpdateBeforeFailure) {
                    SubscriptionSchedule applied = applyScheduleParams(schedule, params);
                    storedSchedules.put(applied.getId(), applied);
                }
                throw scheduleUpdateFailure;
            }
            updatedSchedules++;
            SubscriptionSchedule target = updatedScheduleToReturn != null ? updatedScheduleToReturn : schedule;
            SubscriptionSchedule applied = applyScheduleParams(target, params);
            storedSchedules.put(applied.getId(), applied);
            return applied;
        }

        private SubscriptionSchedule applyScheduleParams(
                SubscriptionSchedule schedule,
                SubscriptionScheduleUpdateParams params) {
            SubscriptionSchedule applied = new SubscriptionSchedule();
            applied.setId(schedule == null ? "sub_sched_updated" : schedule.getId());
            applied.setStatus("active");
            if (schedule != null && subscriptionToRetrieve != null) {
                applied.setSubscription(subscriptionToRetrieve.getId());
                subscriptionToRetrieve.setSchedule(applied.getId());
                applied.setEndBehavior(params.getEndBehavior().getValue());
                subscriptionToRetrieve.setCancelAtPeriodEnd(false);
                subscriptionToRetrieve.setCancelAt(params.getEndBehavior() == SubscriptionScheduleUpdateParams.EndBehavior.CANCEL
                        ? subscriptionToRetrieve.getCurrentPeriodEnd() : null);
            }
            Object metadataObject = params.getMetadata();
            if (metadataObject instanceof java.util.Map<?, ?> rawMetadata) {
                java.util.Map<String, String> metadata = new java.util.LinkedHashMap<>();
                for (java.util.Map.Entry<?, ?> entry : rawMetadata.entrySet()) {
                    metadata.put(String.valueOf(entry.getKey()),
                            entry.getValue() == null ? null : entry.getValue().toString());
                }
                applied.setMetadata(metadata);
            }
            java.util.List<SubscriptionSchedule.Phase> phases = new java.util.ArrayList<>();
            if (params.getPhases() != null) {
                for (SubscriptionScheduleUpdateParams.Phase source : params.getPhases()) {
                    SubscriptionSchedule.Phase phase = new SubscriptionSchedule.Phase();
                    phase.setStartDate(asLong(source.getStartDate()));
                    phase.setEndDate(asLong(source.getEndDate()));
                    if (phase.getEndDate() == null && phase.getStartDate() != null) {
                        var start = Instant.ofEpochSecond(phase.getStartDate()).atOffset(java.time.ZoneOffset.UTC);
                        String price = String.valueOf(source.getItems().get(0).getPrice());
                        phase.setEndDate((price.contains("year") ? start.plusYears(1) : start.plusMonths(1)).toEpochSecond());
                    }
                    phase.setCurrency(source.getCurrency() == null ? null : source.getCurrency().toString());
                    Object trialEnd = source.getTrialEnd();
                    phase.setTrialEnd(trialEnd instanceof Long value ? value : null);
                    if (source.getItems() != null) {
                        java.util.List<SubscriptionSchedule.Phase.Item> items = new java.util.ArrayList<>();
                        for (SubscriptionScheduleUpdateParams.Phase.Item item : source.getItems()) {
                            SubscriptionSchedule.Phase.Item copy = new SubscriptionSchedule.Phase.Item();
                            Object price = item.getPrice();
                            copy.setPrice(price == null ? null : price.toString());
                            copy.setQuantity(item.getQuantity());
                            items.add(copy);
                        }
                        phase.setItems(items);
                    }
                    phases.add(phase);
                }
            }
            applied.setPhases(phases);
            if (!phases.isEmpty()) {
                SubscriptionSchedule.CurrentPhase currentPhase = new SubscriptionSchedule.CurrentPhase();
                currentPhase.setStartDate(phases.get(0).getStartDate());
                currentPhase.setEndDate(phases.get(0).getEndDate());
                applied.setCurrentPhase(currentPhase);
            }
            return applied;
        }

        private Long asLong(Object value) {
            if (value instanceof Long l) return l;
            if (value instanceof Number n) return n.longValue();
            if (value instanceof String s) {
                try { return Long.parseLong(s); } catch (NumberFormatException ignored) { return null; }
            }
            return null;
        }

        @Override
        SubscriptionSchedule releaseStripeSubscriptionSchedule(
                SubscriptionSchedule schedule,
                SubscriptionScheduleReleaseParams params) {
            if (releasedScheduleId == null) {
                releasedScheduleId = schedule.getId();
                preservedCancelDate = params.getPreserveCancelDate();
            }
            storedSchedules.remove(schedule.getId());
            if (subscriptionToRetrieve != null) {
                subscriptionToRetrieve.setSchedule(null);
            }
            return schedule;
        }

        @Override
        Subscription updateStripeSubscription(
                Subscription subscription,
                SubscriptionUpdateParams params,
                RequestOptions options) {
            lastSubscriptionUpdateParams = params;
            lastSubscriptionUpdateOptions = options;
            subscription.setCancelAtPeriodEnd(false);
            return subscription;
        }

        @Override
        List<Invoice> listOpenSubscriptionInvoices(String subscriptionId) {
            return openInvoicesToReturn;
        }

        @Override
        Invoice voidStripeInvoice(String invoiceId) {
            voidedInvoiceIds.add(invoiceId);
            Invoice invoice = new Invoice();
            invoice.setId(invoiceId);
            return invoice;
        }

        @Override
        InvoiceItem createStripeInvoiceItem(
                String customerId,
                String subscriptionId,
                Integer amountCents,
                String currency,
                String description,
                String idempotencyKey) {
            lastCreatedInvoiceItemAmount = amountCents;
            lastCreatedInvoiceItemDescription = description;
            InvoiceItem item = new InvoiceItem();
            item.setId("ii_created");
            return item;
        }

        @Override
        Invoice createStripeSubscriptionInvoice(
                String customerId,
                String subscriptionId,
                String idempotencyKey) {
            createdInvoiceCount++;
            Invoice invoice = new Invoice();
            invoice.setId("in_created");
            return invoice;
        }
    }

    private SubscriptionPlanEntity plan(String planCode, String tier, String billingInterval, int priceCents) {
        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode(planCode);
        plan.setTier(tier);
        plan.setBillingInterval(billingInterval);
        plan.setPriceCents(priceCents);
        return plan;
    }

    private UserSubscriptionEntity incompleteIntroTrialSubscription(String clerkUserId) {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setId(901L);
        subscription.setClerkUserId(clerkUserId);
        subscription.setTier("pro");
        subscription.setPlanCode("pro_trial_to_monthly");
        subscription.setStatus("incomplete");
        subscription.setStripeCustomerId("cus_pending");
        subscription.setStripeSubscriptionId("sub_pending");
        return subscription;
    }

    private SubscriptionPlanEntity introTrialPlan() {
        SubscriptionPlanEntity plan = plan("pro_trial_to_monthly", "pro", "month", 299);
        plan.setCurrency("usd");
        plan.setStripePriceId("price_trial");
        plan.setStripeProductId("prod_trial");
        plan.setIsActive(true);
        plan.setOfferKind("pro_paid_trial");
        plan.setTrialDays(7);
        plan.setConvertsToPlanCode("pro_monthly");
        return plan;
    }

    private SubscriptionPlanEntity conversionPlan() {
        SubscriptionPlanEntity plan = plan("pro_monthly", "pro", "month", 2999);
        plan.setCurrency("usd");
        plan.setStripePriceId("price_monthly");
        plan.setStripeProductId("prod_pro");
        plan.setIsActive(true);
        return plan;
    }

    private void stubOpenResumableCheckout(
            TestBillingDomainService service,
            UserSubscriptionEntity subscription,
            SubscriptionPlanEntity plan,
            String orderType) {
        RechargeOrderEntity pending = new RechargeOrderEntity();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "introTrialEnabled", true);
        pending.setId(902L);
        pending.setClerkUserId(subscription.getClerkUserId());
        pending.setOrderType(orderType);
        pending.setPlanCode(plan.getPlanCode());
        pending.setStatus("pending");
        pending.setStripeSessionId("cs_test_pending_resume");
        pending.setPriceCents(plan.getPriceCents());
        pending.setCurrency(plan.getCurrency());
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pending));

        Session session = new Session();
        session.setId("cs_test_pending_resume");
        session.setPaymentStatus("unpaid");
        session.setStatus("open");
        session.setUrl("https://checkout.stripe.test/resume");
        session.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond());
        session.setClientReferenceId(subscription.getClerkUserId());
        session.setCurrency(plan.getCurrency());
        session.setAmountSubtotal((long) plan.getPriceCents());
        var price = new com.stripe.model.Price();
        price.setId(plan.getStripePriceId());
        var item = new com.stripe.model.LineItem();
        item.setPrice(price);
        item.setQuantity(1L);
        var lines = new com.stripe.model.LineItemCollection();
        lines.setData(List.of(item));
        session.setLineItems(lines);
        service.checkoutSnapshotToRetrieve = session;
    }

    private Subscription subscription(
            String subscriptionId,
            String scheduleId,
            String priceId,
            Long periodStart,
            Long periodEnd) {
        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId(subscriptionId);
        subscription.setSchedule(scheduleId);
        subscription.setCancelAtPeriodEnd(false);
        subscription.setCurrentPeriodStart(periodStart);
        subscription.setCurrentPeriodEnd(periodEnd);
        subscription.setLatestInvoice("in_latest_paid");

        Price price = new Price();
        price.setId(priceId);
        var recurring = new Price.Recurring();
        recurring.setInterval(priceId != null && priceId.contains("year") ? "year" : "month");
        price.setRecurring(recurring);
        SubscriptionItem item = new SubscriptionItem();
        item.setId("si_123");
        item.setPrice(price);
        item.setQuantity(1L);

        SubscriptionItemCollection items = new SubscriptionItemCollection();
        items.setData(List.of(item));
        subscription.setItems(items);
        return subscription;
    }

    private SubscriptionSchedule schedule(String scheduleId) {
        SubscriptionSchedule schedule = new SubscriptionSchedule();
        schedule.setId(scheduleId);
        schedule.setStatus("active");
        schedule.setEndBehavior("release");
        return schedule;
    }

    private SubscriptionSchedule scheduleWithPhases(String scheduleId, SubscriptionSchedule.Phase... phases) {
        SubscriptionSchedule schedule = schedule(scheduleId);
        schedule.setPhases(List.of(phases));
        if (phases.length > 0) {
            SubscriptionSchedule.CurrentPhase currentPhase = new SubscriptionSchedule.CurrentPhase();
            currentPhase.setStartDate(phases[0].getStartDate());
            currentPhase.setEndDate(phases[0].getEndDate());
            schedule.setCurrentPhase(currentPhase);
        }
        return schedule;
    }

    private SubscriptionSchedule.Phase phase(
            Long start, Long end, String priceId, Long quantity, Long trialEnd) {
        SubscriptionSchedule.Phase phase = new SubscriptionSchedule.Phase();
        phase.setStartDate(start);
        phase.setEndDate(end);
        phase.setTrialEnd(trialEnd);
        SubscriptionSchedule.Phase.Item item = new SubscriptionSchedule.Phase.Item();
        item.setPrice(priceId);
        item.setQuantity(quantity);
        phase.setItems(List.of(item));
        return phase;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void failedTrialCancellationMustNotLeaveBareWeeklyRenewal(boolean readTimeout) throws Exception {
        var current = stubLegacyProBadgeAccount();
        var initial = canceledTrial(current);
        initial.resumeSubscription("user_badge", "sub_badge");
        var remote = initial.subscriptionToRetrieve;
        assertEquals("sched_resume", remote.getSchedule());
        assertEquals("week", remote.getItems().getData().get(0).getPrice().getRecurring().getInterval());
        // A successful release followed by a failed read or an unconfirmed update.
        TestBillingDomainService retry = new TestBillingDomainService() {
            private boolean timedOut;
            @Override
            Subscription retrieveStripeSubscription(String id) throws com.stripe.exception.StripeException {
                if (readTimeout && !timedOut && remote.getSchedule() == null) {
                    timedOut = true;
                    throw new com.stripe.exception.ApiConnectionException("timeout after release");
                }
                return super.retrieveStripeSubscription(id);
            }

            @Override
            Subscription updateStripeSubscription(Subscription sub, SubscriptionUpdateParams params)
                    throws com.stripe.exception.StripeException {
                return readTimeout ? super.updateStripeSubscription(sub, params) : sub;
            }
        };
        setStripeSecretKey(retry, "sk_test_123");
        retry.subscriptionToRetrieve = remote;
        retry.existingScheduleToRetrieve = initial.storedSchedules.get("sched_resume");
        try {
            retry.cancelAtPeriodEnd("user_badge");
        } catch (BillingDomainException failure) {
            assertEquals("STRIPE_ERROR", failure.getCode());
        }
        assertEquals("sched_resume", retry.releasedScheduleId);
        assertEquals(Boolean.TRUE, retry.preservedCancelDate);
        assertTrue(Boolean.TRUE.equals(remote.getCancelAtPeriodEnd())
                || remote.getCurrentPeriodEnd().equals(remote.getCancelAt()),
                "Uncancelled weekly price without a conversion schedule");
    }

    @Test
    void newDowngradeAfterReleaseNeedsFreshCreationKey() throws Exception {
        var keys = new java.util.ArrayList<String>();
        TestBillingDomainService service = new TestBillingDomainService() {
            @Override
            SubscriptionSchedule createStripeSubscriptionSchedule(
                    SubscriptionScheduleCreateParams params, RequestOptions options) {
                keys.add(options.getIdempotencyKey());
                return super.createStripeSubscriptionSchedule(params, options);
            }
        };
        prepareReviewDowngrade(service);
        service.downgradeSubscription("user_1", "basic_monthly");
        service.cancelAtPeriodEnd("user_1");
        assertEquals("sched_first", service.releasedScheduleId);
        assertNull(service.subscriptionToRetrieve.getSchedule());
        service.replacementScheduleToCreate = schedule("sched_second");
        service.downgradeSubscription("user_1", "basic_monthly");
        assertEquals(2, keys.size());
        org.junit.jupiter.api.Assertions.assertNotEquals(keys.get(0), keys.get(1),
                "Stripe can return the cached creation response for the already released schedule");
    }

    private UserSubscriptionEntity prepareConvertedTrialSchedule(TestBillingDomainService service) throws Exception {
        var current = prepareReviewDowngrade(service);
        var sub = service.subscriptionToRetrieve;
        long start = sub.getCurrentPeriodStart(), end = sub.getCurrentPeriodEnd();
        var schedule = scheduleWithPhases("sched_intro",
                phase(start - 7L * 86400, start, "price_week", 1L, null),
                phase(start, end, "price_pro_monthly", 1L, null));
        schedule.setSubscription(sub.getId());
        schedule.setMetadata(Map.of("clerk_user_id", "user_1", "pending_plan_code", "pro_monthly",
                "change_type", "intro_trial_conversion"));
        schedule.getCurrentPhase().setStartDate(start);
        schedule.getCurrentPhase().setEndDate(end);
        service.existingScheduleToRetrieve = schedule;
        sub.setSchedule(schedule.getId());
        current.setStripeScheduleId(schedule.getId());
        return current;
    }

    @Test
    void finishedTrialPhaseShouldNotBlockNextDowngrade() throws Exception {
        var service = new TestBillingDomainService();
        prepareConvertedTrialSchedule(service);
        assertEquals("basic_monthly", service.downgradeSubscription("user_1", "basic_monthly").getPendingPlanCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void downgradeImmediatelyAfterPaidIntroConversion(boolean subscriptionUpdatedFirst) throws Exception {
        var service = new TestBillingDomainService();
        var current = prepareConvertedTrialSchedule(service);
        var sub = service.subscriptionToRetrieve;
        current.setPlanCode("pro_trial_to_monthly");
        current.setSubscriptionPhase("intro");
        current.setPendingPlanCode("pro_monthly");
        current.setPendingEffectiveAt(current.getCurrentPeriodStart());
        var webhook = org.mockito.Mockito.mock(StripeBillingWebhookService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        var formal = plan("pro_monthly", "pro", "month", 7999);
        if (subscriptionUpdatedFirst) {
            webhook.applySubscription(current, sub, formal, false, false, null, null, LocalDateTime.now());
            assertEquals("pro_trial_to_monthly", current.getPlanCode());
            assertEquals("pro_monthly", current.getPendingPlanCode());
        }
        webhook.applySubscription(current, sub, formal, false, true,
                sub.getCurrentPeriodStart(), sub.getCurrentPeriodEnd(), LocalDateTime.now());
        assertEquals("pro_monthly", current.getPlanCode());
        assertNull(current.getPendingPlanCode());
        assertNull(current.getPendingEffectiveAt());
        assertEquals("sched_intro", current.getStripeScheduleId());
        assertEquals("basic_monthly", service.downgradeSubscription("user_1", "basic_monthly").getPendingPlanCode());
        assertEquals("sched_intro", service.releasedScheduleId);
        assertEquals("sched_first", current.getStripeScheduleId());
    }

    @Test
    void paidIntroConversionMustNotAuthorizeReplacementOfAnUnknownSchedule() throws Exception {
        var service = new TestBillingDomainService();
        var current = prepareConvertedTrialSchedule(service);
        current.setStripeScheduleId("sched_other");
        current.setPlanCode("pro_trial_to_monthly");
        current.setSubscriptionPhase("intro");
        current.setPendingPlanCode("pro_monthly");
        var webhook = org.mockito.Mockito.mock(StripeBillingWebhookService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        webhook.applySubscription(current, service.subscriptionToRetrieve, plan("pro_monthly", "pro", "month", 7999),
                false, true, null, null, LocalDateTime.now());
        assertNull(current.getStripeScheduleId());
        assertThrows(BillingDomainException.class, () -> service.downgradeSubscription("user_1", "basic_monthly"));
        assertNull(service.releasedScheduleId);
    }

    private UserSubscriptionEntity prepareReviewDowngrade(TestBillingDomainService service) throws Exception {
        var current = downgradeCurrentSubscription("user_1", "sub_review", "pro_monthly", "pro");
        var source = plan("pro_monthly", "pro", "month", 7999);
        var target = plan("basic_monthly", "basic", "month", 1999);
        for (var plan : List.of(source, target)) {
            plan.setCurrency("usd");
            plan.setIsActive(true);
            plan.setStripePriceId("price_" + plan.getPlanCode());
        }
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(target, source, target, source);
        setStripeSecretKey(service, "sk_test_123");
        var start = Instant.now().minusSeconds(86400).atOffset(java.time.ZoneOffset.UTC);
        current.setCurrentPeriodStart(start.toLocalDateTime().withNano(0));
        current.setCurrentPeriodEnd(start.plusMonths(1).toLocalDateTime().withNano(0));
        service.subscriptionToRetrieve = subscription("sub_review", null, "price_pro_monthly",
                start.toEpochSecond(), start.plusMonths(1).toEpochSecond());
        service.subscriptionToRetrieve.setStatus("active");
        service.replacementScheduleToCreate = schedule("sched_first");
        return current;
    }

    @Test
    void weeklyTrialCancellationSecuresEndBeforeReleaseAndCanResume() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.resumeSubscription("user_badge", "sub_badge");
        var remote = service.subscriptionToRetrieve;
        service.cancelAtPeriodEnd("user_badge");
        assertEquals(Boolean.TRUE, service.preservedCancelDate);
        assertEquals(remote.getCurrentPeriodEnd(), remote.getCancelAt());
        assertNull(remote.getSchedule());
        assertEquals(Boolean.TRUE, current.getCancelAtPeriodEnd());
        assertNull(current.getPendingPlanCode());
        service.replacementScheduleToCreate = scheduleWithPhases("sched_next",
                phase(remote.getCurrentPeriodStart(), remote.getCurrentPeriodEnd(), "price_week", 1L, null));
        service.resumeSubscription("user_badge", "sub_badge");
        assertEquals("sched_next", remote.getSchedule());
        assertEquals("pro_monthly", current.getPendingPlanCode());
        assertNull(remote.getCancelAt());
    }

    @Test
    void cancelAfterScheduledSwitchPreservesInvoiceEvidenceOnlyAtTheBoundary() throws Exception {
        for (boolean switched : List.of(false, true)) {
            var service = new TestBillingDomainService();
            var current = downgradeCurrentSubscription("user_1", "sub_review", "pro_monthly", "pro");
            current.setCurrentPeriodStart(LocalDateTime.of(2027, 3, 28, 6, 0));
            current.setCurrentPeriodEnd(current.getCurrentPeriodStart().plusMonths(1));
            when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
            setStripeSecretKey(service, "sk_test_123");
            var remote = subscription("sub_review", null, "price_pro_monthly",
                    current.getCurrentPeriodStart().toEpochSecond(java.time.ZoneOffset.UTC),
                    current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC));
            remote.setStatus("active");
            service.subscriptionToRetrieve = remote;
            current.setStripeScheduleId("sched_due");
            current.setPendingPlanCode("basic_monthly");
            current.setPendingEffectiveAt(switched ? current.getCurrentPeriodStart() : current.getCurrentPeriodEnd());
            remote.setSchedule("sched_due");
            remote.setLatestInvoice("in_settled_before_cancel");
            if (switched) remote.getItems().getData().get(0).getPrice().setId("price_basic_monthly");
            service.existingScheduleToRetrieve = schedule("sched_due");
            service.existingScheduleToRetrieve.setSubscription(remote.getId());
            service.cancelAtPeriodEnd("user_1");
            assertNull(current.getStripeScheduleId());
            assertTrue(current.getCancelAtPeriodEnd());
            assertEquals(switched ? "basic_monthly" : null, current.getPendingPlanCode());
            assertEquals(switched ? current.getCurrentPeriodStart() : null, current.getPendingEffectiveAt());
        }
    }

    @Test
    void interruptedTrialCancellationCanResumeAfterProtectedPhaseWrite() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.resumeSubscription("user_badge", "sub_badge");
        var remote = service.subscriptionToRetrieve;
        service.scheduleUpdateFailure = new com.stripe.exception.ApiConnectionException("lost after update");
        service.applyScheduleUpdateBeforeFailure = true;
        assertThrows(BillingDomainException.class, () -> service.cancelAtPeriodEnd("user_badge"));
        assertNull(service.releasedScheduleId);
        assertEquals(remote.getCurrentPeriodEnd(), remote.getCancelAt());
        service.scheduleUpdateFailure = null;
        service.replacementScheduleToCreate = scheduleWithPhases("sched_after_timeout",
                phase(remote.getCurrentPeriodStart(), remote.getCurrentPeriodEnd(), "price_week", 1L, null));
        service.resumeSubscription("user_badge", "sub_badge");
        assertEquals("sched_after_timeout", remote.getSchedule());
        assertEquals("pro_monthly", current.getPendingPlanCode());
        assertNull(remote.getCancelAt());
        assertFalse(remote.getCancelAtPeriodEnd());
    }

    @Test
    void missingTrialIntervalMustNotReleaseBeforeVerification() throws Exception {
        var current = stubLegacyProBadgeAccount();
        var service = canceledTrial(current);
        service.resumeSubscription("user_badge", "sub_badge");
        var remote = service.subscriptionToRetrieve;
        remote.getItems().getData().get(0).getPrice().setRecurring(null);
        assertThrows(BillingDomainException.class, () -> service.cancelAtPeriodEnd("user_badge"));
        assertNull(service.releasedScheduleId);
        assertEquals("sched_resume", remote.getSchedule());
    }

    private class RenewalFixture {
        final UserSubscriptionEntity current = downgradeCurrentSubscription("user_1", "sub_due", "pro_monthly", "pro");
        final Invoice invoice = new Invoice();
        final Subscription remote;
        final List<String> actions = new java.util.ArrayList<>();
        boolean failAfterPause;
        boolean failPauseReadback;
        boolean paymentWins;
        boolean crossBoundary;
        boolean loseCancellationResponse;
        int updates;
        boolean losePreferenceResponse;
        boolean paymentReadTimeout;
        boolean unconfirmedPreference;
        final TestBillingDomainService service = new TestBillingDomainService() {
            @Override
            protected long resolveBusinessNowEpoch(Subscription sub) {
                return sub.getCurrentPeriodStart() + 1;
            }

            @Override
            Subscription updateStripeSubscription(Subscription sub, SubscriptionUpdateParams params)
                    throws com.stripe.exception.StripeException {
                updates++;
                if (crossBoundary) sub.setLatestInvoice("in_due");
                if (unconfirmedPreference) {
                    var reply = new Subscription();
                    reply.setCancelAtPeriodEnd(true);
                    return reply;
                }
                var updated = super.updateStripeSubscription(sub, params);
                if (losePreferenceResponse) throw new com.stripe.exception.ApiConnectionException("preference response lost");
                return updated;
            }

            @Override
            Invoice retrieveStripeInvoice(String id) throws com.stripe.exception.StripeException {
                if (failPauseReadback && actions.contains("pause"))
                    throw new com.stripe.exception.ApiConnectionException("readback unavailable");
                return super.retrieveStripeInvoice(id);
            }

            @Override
            com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String paymentId) throws StripeException {
                if (paymentReadTimeout) throw new com.stripe.exception.ApiConnectionException("payment read timeout");
                return super.retrieveStripePaymentIntent(paymentId);
            }

            @Override
            void pauseUnattemptedRenewal(Invoice target) throws com.stripe.exception.StripeException {
                actions.add("pause");
                invoice.setAutoAdvance(false);
                invoice.setMetadata(Map.of("cancel_before_collection", remote.getId()));
                if (paymentWins) {
                    invoice.setStatus("paid");
                    invoice.setAmountPaid(10999L);
                }
                if (failAfterPause) throw new com.stripe.exception.ApiConnectionException("pause response lost");
            }

            @Override
            Invoice voidStripeInvoice(String id) {
                assertEquals(invoice.getId(), id);
                actions.add("void");
                invoice.setStatus("void");
                return invoice;
            }

            @Override
            void syncEndedRenewal(UserSubscriptionEntity entity, Subscription canceled) {
                var gateway = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingQuotaGateway.class);
                org.springframework.beans.factory.ObjectProvider<com.studyagent.service.domain.billing.BillingQuotaGateway>
                        provider = org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
                when(provider.getIfAvailable()).thenReturn(gateway);
                String previousPlan = entity.getPlanCode();
                new StripeBillingWebhookService(null, userSubscriptionMapper, subscriptionPlanMapper, null,
                        rechargeOrderMapper, null, provider, null, null, null, regionalPricing, zonePricing)
                        .applyConfirmedCancellation(entity, canceled);
                verify(gateway).clearPlanQuota(eq("user_1"), eq("sub_due"), eq(previousPlan),
                        eq("subscription:sub_due:deleted"), any(), any(), any());
                verify(gateway).pauseAddons("user_1", "sub_due", "subscription:sub_due:pause-addons");
            }

            @Override
            void endUnpaidSubscription(Subscription sub, SubscriptionSchedule schedule)
                    throws com.stripe.exception.StripeException {
                assertFalse(invoice.getAutoAdvance());
                assertEquals(sub.getSchedule(), schedule == null ? null : schedule.getId());
                actions.add(schedule == null ? "cancel-subscription" : "cancel-schedule");
                remote.setStatus("canceled");
                remote.setSchedule(null);
                if (loseCancellationResponse) throw new com.stripe.exception.ApiConnectionException("cancel response lost");
            }
        };

        RenewalFixture(boolean scheduled) throws Exception {
            service.renewalTasks = org.mockito.Mockito.mock(RenewalCancellationTasks.class);
            org.mockito.Mockito.lenient().when(service.renewalTasks.lockClaim(any())).thenReturn(true);
            setStripeSecretKey(service, "sk_test_123");
            current.setStripeCustomerId("cus_due");
            current.setCurrentPeriodTimeZone("UTC");
            when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(current);
            String price = scheduled ? "price_basic_yearly" : "price_pro_monthly";
            long start = current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC);
            long end = current.getCurrentPeriodEnd().plusMonths(scheduled ? 12 : 1).toEpochSecond(java.time.ZoneOffset.UTC);
            remote = subscription("sub_due", scheduled ? "sched_due" : null, price, start, end);
            remote.setStatus("active");
            remote.setCustomer("cus_due");
            remote.setLatestInvoice("in_due");
            service.subscriptionToRetrieve = remote;
            if (scheduled) {
                current.setPendingPlanCode("basic_yearly");
                current.setPendingEffectiveAt(current.getCurrentPeriodEnd());
                current.setStripeScheduleId("sched_due");
                service.existingScheduleToRetrieve = schedule("sched_due");
                service.existingScheduleToRetrieve.setSubscription(remote.getId());
            }
            invoice.setId("in_due");
            invoice.setSubscription(remote.getId());
            invoice.setCustomer("cus_due");
            invoice.setCollectionMethod("charge_automatically");
            invoice.setBillingReason(scheduled ? "subscription_update" : "subscription_cycle");
            invoice.setStatus("draft");
            invoice.setAmountDue(10999L);
            invoice.setAmountRemaining(10999L);
            invoice.setStartingBalance(0L);
            invoice.setAmountPaid(0L);
            invoice.setAttempted(false);
            invoice.setAttemptCount(0L);
            invoice.setPaid(false);
            invoice.setAutoAdvance(true);
            addInvoiceLine(invoice, price, start, end, "sgd");
            invoice.getLines().setHasMore(false);
            var line = invoice.getLines().getData().get(0);
            line.setSubscriptionItem("si_123");
            line.setType("subscription");
            line.setSubscription(remote.getId());
            line.setProration(false);
            line.setQuantity(1L);
            service.invoicesById.put(invoice.getId(), invoice);
        }
    }

    @Test
    void cancelBeforeFirstCollectionStopsScheduledYearAndClearsUnpaidAccess() throws Exception {
        var f = new RenewalFixture(true);
        var result = f.service.cancelAtPeriodEnd("user_1");
        assertEquals(List.of("pause", "cancel-schedule"), f.actions);
        assertEquals("draft", f.invoice.getStatus());
        assertNull(f.service.releasedScheduleId);
        assertNull(f.current.getPendingPlanCode());
        assertNull(f.current.getStripeSubscriptionId());
        assertEquals("free", result.getStatus());
        assertFalse(result.getCanConsumePaidEntitlements());
    }

    @Test
    void cancelUnattemptedOpenRenewalVoidsBeforeEndingSubscription() throws Exception {
        var f = new RenewalFixture(false);
        f.invoice.setStatus("open");
        var intent = new com.stripe.model.PaymentIntent();
        intent.setId("pi_fresh");
        intent.setStatus("requires_confirmation");
        intent.setAmountReceived(0L);
        f.invoice.setPaymentIntent(intent.getId());
        f.service.paymentIntentsById.put(intent.getId(), intent);
        f.service.cancelAtPeriodEnd("user_1");
        assertEquals(List.of("pause", "void", "cancel-subscription"), f.actions);
    }

    @Test
    void retryAfterLostPauseResponseClosesOnlyTheMarkedRenewal() throws Exception {
        var f = new RenewalFixture(true);
        f.failAfterPause = true;
        f.failPauseReadback = true;
        assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"));
        assertFalse(f.invoice.getAutoAdvance());
        assertNull(f.service.releasedScheduleId);
        f.failAfterPause = false;
        f.failPauseReadback = false;
        f.service.cancelAtPeriodEnd("user_1");
        assertEquals(List.of("pause", "cancel-schedule"), f.actions);
    }

    @Test
    void paidOrAttemptedRenewalsKeepPeriodEndCancellationAndDowngradeEvidence() throws Exception {
        for (String scenario : List.of("paid", "processing", "failed", "payment-race", "zero")) {
            var f = new RenewalFixture(true);
            f.invoice.setStatus("open");
            switch (scenario) {
                case "paid" -> {
                    f.invoice.setStatus("paid");
                    f.invoice.setAmountPaid(10999L);
                }
                case "processing" -> {
                    var intent = new com.stripe.model.PaymentIntent();
                    intent.setId("pi_processing");
                    intent.setStatus("processing");
                    f.invoice.setPaymentIntent(intent.getId());
                    f.service.paymentIntentsById.put(intent.getId(), intent);
                }
                case "failed" -> {
                    f.invoice.setAttempted(true);
                    f.invoice.setAttemptCount(1L);
                }
                case "payment-race" -> f.paymentWins = true;
                case "zero" -> f.invoice.setAmountDue(0L);
            }
            f.service.cancelAtPeriodEnd("user_1");
            assertEquals(f.paymentWins ? List.of("pause") : List.of(), f.actions, scenario);
            assertTrue(f.current.getCancelAtPeriodEnd(), scenario);
            assertEquals("basic_yearly", f.current.getPendingPlanCode(), scenario);
            assertEquals("sub_due", f.current.getStripeSubscriptionId(), scenario);
        }
    }

    @Test
    void rejectUnverifiedRenewalWithoutEndingPaidAccessOrReleasingSchedule() throws Exception {
        for (String scenario : List.of("paid-through", "customer", "invoice", "price", "period", "mixed", "balance", "proration", "reservation")) {
            var f = new RenewalFixture(true);
            var line = f.invoice.getLines().getData().get(0);
            switch (scenario) {
                case "paid-through" -> f.current.setCurrentPeriodEnd(f.current.getCurrentPeriodEnd().plusDays(7));
                case "customer" -> f.invoice.setCustomer("cus_elsewhere");
                case "invoice" -> f.invoice.setSubscription("sub_other");
                case "price" -> line.getPrice().setId("price_other");
                case "period" -> line.getPeriod().setStart(f.remote.getCurrentPeriodStart() - 86400);
                case "mixed" -> f.invoice.getLines().setHasMore(true);
                case "balance" -> f.invoice.setStartingBalance(100L);
                case "proration" -> line.setProration(true);
                case "reservation" -> f.current.setPendingEffectiveAt(null);
            }
            assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"), scenario);
            assertTrue(f.actions.isEmpty(), scenario);
            assertNull(f.service.releasedScheduleId, scenario);
        }
    }

    @Test
    void alreadyMirroredMonthlyRenewalAndRenewalDuringCancelAreStopped() throws Exception {
        for (boolean during : List.of(true, false)) {
            var f = new RenewalFixture(false);
            if (during) {
                f.crossBoundary = true;
                f.remote.setLatestInvoice("in_old");
            } else {
                f.current.setCurrentPeriodStart(f.current.getCurrentPeriodEnd());
                f.current.setCurrentPeriodEnd(f.current.getCurrentPeriodStart().plusMonths(1));
            }
            f.service.cancelAtPeriodEnd("user_1");
            assertEquals(List.of("pause", "cancel-subscription"), f.actions);
            assertNull(f.current.getCurrentPeriodEnd());
        }
    }

    @Test
    void interruptedCancellationCannotResumeWhileInvoiceIsPaused() throws Exception {
        var f = new RenewalFixture(false);
        f.failAfterPause = true;
        f.failPauseReadback = true;
        assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"));
        f.failPauseReadback = false;
        assertThrows(BillingDomainException.class, () -> f.service.resumeSubscription("user_1", "sub_due"));
        assertNull(f.service.lastSubscriptionUpdateParams);
    }

    @Test
    void lostCancelResponseThenScheduleCallbackCanStillReconcileWithoutSecondCancellation() throws Exception {
        var f = new RenewalFixture(true);
        f.loseCancellationResponse = true;
        assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"));
        f.current.setPendingPlanCode(null);
        f.current.setPendingEffectiveAt(null);
        f.current.setStripeScheduleId(null);
        assertEquals("free", f.service.cancelAtPeriodEnd("user_1").getStatus());
        assertEquals(List.of("pause", "cancel-schedule"), f.actions);
    }

    @Test
    void cancelDuringFirstRenewalAfterPaidRecoveryDoesNotJustToggleNextYear() throws Exception {
        var f = new RenewalFixture(true);
        var coordinator = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        f.current.setPaymentRecoveryId(91L);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "paymentRecoveryService", coordinator);
        var resolver = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "paymentRecoveryAccessService", resolver);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(f.current);
        f.current.setCurrentPeriodEnd(f.current.getCurrentPeriodEnd().plusHours(8));
        f.current.setCurrentPeriodTimeZone("Asia/Shanghai");
        var next = new SubscriptionRecoveryStripeGateway.Snapshot(f.invoice, f.remote, f.service.existingScheduleToRetrieve,
                f.invoice.getLines().getData(), null, null, Instant.ofEpochSecond(f.remote.getCurrentPeriodStart()));
        when(coordinator.followingRenewal("user_1", 91L)).thenReturn(next);
        org.mockito.Mockito.doAnswer(invocation -> {
            f.current.setPaymentRecoveryId(null);
            return null;
        }).when(coordinator).releasePaidCycle(f.current, next);
        var manager = org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "transactionManager", manager);
        assertEquals("free", f.service.cancelAtPeriodEnd("user_1").getStatus());
        assertEquals(List.of("pause", "cancel-schedule"), f.actions);
        verify(coordinator).releasePaidCycle(f.current, next);
        verify(coordinator, never()).setCancellationPreference("user_1", 91L, true);
    }

    @Test void lostPauseResponseWithoutAnotherClickLeavesUnpaidMembershipActive() throws Exception {
        var f = new RenewalFixture(true);
        // The paid period ended at the switch. Stripe applied auto_advance=false,
        // then the client lost the response. The customer does not click again.
        f.failAfterPause = true;
        assertEquals(f.current.getCurrentPeriodEnd().toEpochSecond(java.time.ZoneOffset.UTC),
                f.remote.getCurrentPeriodStart());
        assertTrue(f.service.resolveBusinessNowEpoch(f.remote) > f.remote.getCurrentPeriodStart());
        try {
            f.service.cancelAtPeriodEnd("user_1");
        } catch (BillingDomainException lostResponse) {
            // The exception alone cannot undo the remote write.
        }
        assertFalse(f.invoice.getAutoAdvance());
        assertEquals(0L, f.invoice.getAmountPaid());
        assertFalse("active".equals(f.remote.getStatus()) && f.service.isPaidMember("user_1"),
                "First collection is paused, but the remote subscription and local paid access are both active.");
    }

    @Test
    void backgroundReconcilesPausedDraftAfterDoubleTimeoutWithoutAnotherClick() throws Exception {
        var f = new RenewalFixture(true);
        f.failAfterPause = true;
        f.failPauseReadback = true;
        assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"));
        verify(f.service.renewalTasks).remember("user_1", "sub_due", "in_due");
        verify(f.service.renewalTasks, never()).finished(any(), any(), any());
        f.failPauseReadback = false;
        var manager = org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "transactionManager", manager);
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(f.current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(f.current);
        var task = new RenewalCancellationTasks.Task("user_1", "sub_due", "in_due", 0);
        f.service.reconcileRenewalCancellation(task);
        f.service.reconcileRenewalCancellation(task);
        assertEquals(List.of("pause", "cancel-schedule"), f.actions);
        assertEquals("canceled", f.remote.getStatus());
        assertEquals("free", f.current.getTier());
        assertNull(f.current.getPendingPlanCode());
        verify(f.service.renewalTasks).finished("user_1", "sub_due", "in_due");
    }


    /** Exercise the actual task row and transaction proxy, including a worker waiting on a user lock. */
    private class PaidRace extends RenewalFixture {
        final org.springframework.jdbc.core.JdbcTemplate db;
        final RenewalCancellationTasks.Task task = new RenewalCancellationTasks.Task("user_1", "sub_due", "in_due", 0);

        PaidRace() throws Exception {
            super(false);
            var ds = new org.springframework.jdbc.datasource.DriverManagerDataSource(
                    "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
            db = new org.springframework.jdbc.core.JdbcTemplate(ds);
            db.execute("""
                    CREATE TABLE renewal_cancellation_tasks (
                        invoice_id VARCHAR(255) PRIMARY KEY, subscription_id VARCHAR(255) NOT NULL,
                        clerk_user_id VARCHAR(255) NOT NULL, next_run_at TIMESTAMP,
                        attempts INT NOT NULL DEFAULT 0, last_error VARCHAR(160))
                    """);
            var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds);
            org.springframework.test.util.ReflectionTestUtils.setField(service, "transactionManager", manager);
            org.springframework.beans.factory.ObjectProvider<BillingDomainServiceImpl> provider =
                    org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);
            org.mockito.Mockito.lenient().when(provider.getObject()).thenReturn(service);
            var factory = new org.springframework.aop.framework.ProxyFactory(new RenewalCancellationTasks(db, provider));
            factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager,
                    new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()));
            service.renewalTasks = (RenewalCancellationTasks) factory.getProxy();
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(current);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);
            current.setCancelAtPeriodEnd(false);
            invoice.setStatus("open");
            invoice.setCurrency("usd");
            invoice.getLines().getData().get(0).setCurrency("usd");
            failAfterPause = true;
            failPauseReadback = true;
            assertThrows(BillingDomainException.class, () -> service.cancelAtPeriodEnd("user_1"));
            assertEquals(1, tasks());
            failPauseReadback = false;
            invoice.setStatus("paid");
            invoice.setPaid(true);
            invoice.setAttempted(true);
            invoice.setAttemptCount(1L);
            invoice.setAmountPaid(invoice.getAmountDue());
            invoice.setAmountRemaining(0L);
            invoice.setCharge("ch_paid");
        }

        int tasks() {
            return db.queryForObject("SELECT COUNT(*) FROM renewal_cancellation_tasks", Integer.class);
        }

        void runWorker() {
            db.update("UPDATE renewal_cancellation_tasks SET next_run_at=NOW()");
            service.renewalTasks.reconcile();
        }
    }

    @Test
    void paidBeforeWorkerStopsOnlyNextRenewalAndNeverRewritesEntitlements() throws Exception {
        for (boolean marked : List.of(true, false)) {
            var f = new PaidRace();
            if (!marked) f.invoice.setMetadata(Map.of());
            var oldEnd = f.current.getCurrentPeriodEnd();
            f.runWorker();
            f.runWorker();
            assertEquals(0, f.tasks());
            assertTrue(f.remote.getCancelAtPeriodEnd());
            assertTrue(f.current.getCancelAtPeriodEnd());
            assertEquals("active", f.remote.getStatus());
            assertEquals("pro", f.current.getTier());
            assertEquals(oldEnd, f.current.getCurrentPeriodEnd());
            assertEquals(List.of("pause"), f.actions);
            assertEquals(1, f.updates);
        }
    }

    @Test
    void paidCancellationUsesLiveReadbackAndRetriesOnlyIfUnconfirmed() throws Exception {
        var f = new PaidRace();
        f.unconfirmedPreference = true;
        f.runWorker();
        assertEquals(1, f.tasks());
        assertFalse(f.current.getCancelAtPeriodEnd());
        f.unconfirmedPreference = false;
        f.losePreferenceResponse = true;
        f.runWorker();
        assertEquals(0, f.tasks());
        assertTrue(f.current.getCancelAtPeriodEnd());
        assertTrue(f.remote.getCancelAtPeriodEnd());
        assertEquals(2, f.updates);
    }

    @Test
    void paidCancellationAcceptsAlreadyConfirmedPeriodEndWithoutAnotherWrite() throws Exception {
        var f = new PaidRace();
        f.remote.setCancelAtPeriodEnd(true);
        f.remote.setCancelAt(f.remote.getCurrentPeriodEnd());
        f.runWorker();
        assertEquals(0, f.tasks());
        assertTrue(f.current.getCancelAtPeriodEnd());
        assertEquals(0, f.updates);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"partial", "attempted", "invoice", "customer",
            "schedule", "custom-end", "period", "price", "marker", "upgrade", "zero"})
    void paidCancellationNeverGuessesOwnershipOrSettlement(String scenario) throws Exception {
        var f = new PaidRace();
        switch (scenario) {
            case "partial" -> f.invoice.setAmountRemaining(1L);
            case "attempted" -> { f.invoice.setPaid(false); f.invoice.setStatus("open"); }
            case "invoice" -> f.remote.setLatestInvoice("in_later");
            case "customer" -> f.invoice.setCustomer("cus_other");
            case "schedule" -> f.remote.setSchedule("sched_later");
            case "custom-end" -> f.remote.setCancelAt(f.remote.getCurrentPeriodEnd() - 60);
            case "period" -> f.remote.setCurrentPeriodEnd(f.remote.getCurrentPeriodEnd() + 60);
            case "price" -> f.invoice.getLines().getData().get(0).getPrice().setId("price_other");
            case "marker" -> f.invoice.setMetadata(Map.of(UnattemptedRenewal.MARKER, "sub_other"));
            case "upgrade" -> f.current.setPendingUpgradeOrderNo("order_later");
            case "zero" -> { f.invoice.setAmountDue(0L); f.invoice.setAmountPaid(0L); }
        }
        f.runWorker();
        assertEquals(1, f.tasks());
        assertEquals(0, f.updates);
        assertEquals("active", f.remote.getStatus());
        assertFalse(f.current.getCancelAtPeriodEnd());
        assertEquals(List.of("pause"), f.actions);
    }

    @Test
    void acceptedResumeSurvivesLostResponseAndOuterRollback() throws Exception {
        var f = new PaidRace();
        f.remote.setCancelAtPeriodEnd(true);
        f.current.setCancelAtPeriodEnd(true);
        f.losePreferenceResponse = true;
        assertThrows(BillingDomainException.class, () -> f.service.resumeSubscription("user_1", "sub_due"));
        assertEquals(0, f.tasks());
        f.runWorker();
        assertFalse(f.remote.getCancelAtPeriodEnd());
        assertEquals(1, f.updates);
    }

    @Test
    void staleWorkerCannotOverrideExplicitResumeEvenIfRenewalWasAlreadyOn() throws Exception {
        var f = new PaidRace();
        f.db.update("UPDATE renewal_cancellation_tasks SET attempts=1");
        f.service.resumeSubscription("user_1", "sub_due");
        assertEquals(0, f.tasks());
        f.service.reconcileRenewalCancellation(f.task);
        assertFalse(f.remote.getCancelAtPeriodEnd());
        assertFalse(f.current.getCancelAtPeriodEnd());
        assertEquals(0, f.updates);
    }

    @Test
    void successfulCancellationRetryRetiresEvenAnEscalatedTask() throws Exception {
        var f = new PaidRace();
        f.db.update("UPDATE renewal_cancellation_tasks SET attempts=10,next_run_at=NULL");
        f.service.cancelAtPeriodEnd("user_1");
        assertTrue(f.remote.getCancelAtPeriodEnd());
        assertEquals(0, f.tasks());
        f.service.resumeSubscription("user_1", "sub_due");
        f.runWorker();
        assertFalse(f.remote.getCancelAtPeriodEnd());
    }

    @Test
    void backgroundMustNotCancelAnUnmarkedChangedOrPaidInvoice() throws Exception {
        for (String scenario : List.of("unmarked", "other-invoice", "paid", "other-subscription")) {
            var f = new RenewalFixture(false);
            f.failAfterPause = true;
            f.failPauseReadback = true;
            assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1"));
            f.failPauseReadback = false;
            when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(f.current);
            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(f.current);
            var manager = org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
            org.springframework.test.util.ReflectionTestUtils.setField(f.service, "transactionManager", manager);
            var task = new RenewalCancellationTasks.Task("user_1", "sub_due", "in_due", 0);
            switch (scenario) {
                case "unmarked" -> f.invoice.setMetadata(Map.of());
                case "other-invoice" -> f.remote.setLatestInvoice("in_other");
                case "paid" -> { f.invoice.setStatus("paid"); f.invoice.setAmountPaid(10999L); }
                case "other-subscription" -> f.current.setStripeSubscriptionId("sub_new");
            }
            if ("other-subscription".equals(scenario)) f.service.reconcileRenewalCancellation(task);
            else assertThrows(BillingDomainException.class, () -> f.service.reconcileRenewalCancellation(task));
            assertEquals(List.of("pause"), f.actions, scenario);
            assertEquals("active", f.remote.getStatus(), scenario);
            assertEquals("pro", f.current.getTier(), scenario);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void independentStaleReplacementMustNotReturnSameQuote(boolean stale) throws Exception {
        var fixture=recoveryCheckoutFixture();
        var first=fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume"));
        var active=fixture.coordinator().replacement("user_recovery",first.getOrderNo());
        when(fixture.coordinator().activeReplacement("user_recovery",91L)).thenReturn(active);
        // Model a checkout from another tab at the prior price. The remote page mirrors this saved order.
        if (stale) fixture.order().get().setPriceCents(fixture.quote().getAmountCents()-100);
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(fixture.order().get());
        if (stale) {
            var ex=assertThrows(BillingDomainException.class,()->
                fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume")));
            if (ex instanceof com.studyagent.service.domain.billing.BillingPricingException changed)
                assertFalse("PRICING_QUOTE_CHANGED".equals(ex.getCode())
                    && fixture.quote().getQuoteVersion().equals(changed.getQuote().getQuoteVersion()),
                    "Existing checkout mismatch was reported as an identical new quote");
        } else {
            var again=fixture.service().createRecoveryReplacementCheckout("user_recovery",null,fixture.command("resume"));
            assertEquals(first.getSessionId(),again.getSessionId());
        }
        verify(fixture.coordinator(),times(1)).reserveReplacement(eq("user_recovery"),eq(91L),any(),any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={
            "expired", "incomplete_expired", "processing", "missing_proof", "in_flight", "renewal", "trial",
            "lost_race", "paid", "wrong_user", "wrong_customer", "other_sub", "other_invoice", "conflict",
            "history_missing", "history_paid", "history_more", "payment_missing", "capturable", "received",
            "charge_pending", "charge_success", "charge_missing", "charge_more", "event", "late_order",
            "unbound", "old_pending", "not_void", "active", "canceled", "no_customer", "no_sub", "timeout",
            "session_timeout", "session_missing", "malformed", "balance", "no_attempt", "multiple", "wrong_plan", "upgrade", "replacement", "one_time", "legacy_trial"})
    void independentRepurchaseAfterUnpaidCheckout(String state) throws Exception {
        var member = new UserSubscriptionEntity();
        member.setId(30L);
        member.setClerkUserId("user_expired");
        member.setTier("basic");
        member.setPlanCode("basic_monthly");
        member.setStripeCustomerId("cus_123");
        member.setStatus("incomplete_expired");
        member.setStripeSubscriptionId("sub_old");
        var target = plan("plus_monthly", "plus", "month", 3999);
        target.setStripePriceId("price_plus_monthly");
        target.setIsActive(true);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(target);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(member);
        when(userSubscriptionMapper.selectByUserForUpdate("user_expired")).thenReturn(member);
        var old = new RechargeOrderEntity();
        old.setId(1L);
        old.setClerkUserId("user_expired");
        old.setStripeSessionId("cs_old");
        old.setStripeSubscriptionId("sub_old");
        old.setOrderType("subscription_initial");
        old.setPlanCode("basic_monthly");
        old.setStatus("failed");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(old));
        var page = new Session();
        page.setId("cs_old");
        page.setMode("subscription");
        page.setPaymentStatus("unpaid");
        page.setStatus("complete");
        page.setClientReferenceId("user_expired");
        page.setSubscription("sub_old");
        page.setCustomer("cus_123");
        page.setInvoice("in_old");
        var metadata = Map.of("clerk_user_id", "user_expired", "plan_code", "basic_monthly", "purchase_type", "subscription");
        page.setMetadata(metadata);
        var remote = new Subscription();
        remote.setId("sub_old");
        remote.setCustomer("cus_123");
        remote.setStatus("incomplete_expired");
        remote.setLatestInvoice("in_old");
        remote.setMetadata(metadata);
        var bill = new Invoice();
        bill.setId("in_old");
        bill.setSubscription("sub_old");
        bill.setCustomer("cus_123");
        bill.setStatus("void");
        bill.setAmountPaid(0L);
        bill.setPaid(false);
        bill.setBillingReason("subscription_create");
        bill.setPaymentIntent("pi_old");
        var pi = new com.stripe.model.PaymentIntent();
        pi.setCustomer("cus_123");
        pi.setId("pi_old");
        pi.setInvoice("in_old");
        pi.setStatus("canceled");
        pi.setAmountReceived(0L);
        pi.setAmountCapturable(0L);
        pi.setLatestCharge("ch_old");
        var failed = new com.stripe.model.Charge();
        failed.setId("ch_old");
        failed.setCustomer("cus_123");
        failed.setInvoice("in_old");
        failed.setPaymentIntent("pi_old");
        failed.setStatus("failed");
        failed.setPaid(false);
        failed.setCaptured(false);
        failed.setAmountCaptured(0L);
        var charges = new com.stripe.model.ChargeCollection();
        charges.setData(List.of(failed));
        charges.setHasMore(false);
        var history = InitialPaymentHistory.JSON.fromJson("""
                {"object":"list","has_more":false,"data":[{"invoice":"in_old","status":"canceled","amount_paid":null,
                  "payment":{"type":"payment_intent","payment_intent":"pi_old"}}]}
                """, InitialPaymentHistory.class);
        var shop = new TestBillingDomainService() {
            @Override Session retrieveStripeCheckoutSession(String id) throws StripeException {
                if ("session_timeout".equals(state)) throw new com.stripe.exception.ApiConnectionException("offline");
                if ("session_missing".equals(state)) return null;
                return super.retrieveStripeCheckoutSession(id);
            }
            @Override InitialPaymentHistory initialPaymentHistory(String invoice) throws StripeException {
                assertEquals("in_old", invoice);
                if ("malformed".equals(state)) throw new com.google.gson.JsonSyntaxException("malformed allocation");
                if ("timeout".equals(state)) throw new com.stripe.exception.ApiConnectionException("offline");
                return history;
            }
            @Override com.stripe.model.ChargeCollection initialPaymentCharges(String payment) {
                assertEquals("pi_old", payment);
                return charges;
            }
        };
        TestBillingDomainService checkout = shop;
        setStripeSecretKey(shop, "sk_test_123");
        checkout.checkoutAttempts = 1;
        checkout.sessionsById.put("cs_old", page);
        checkout.subscriptionToRetrieve = remote;
        checkout.invoicesById.put("in_old", bill);
        checkout.paymentIntentsById.put("pi_old", pi);
        var inbox = org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripeWebhookEventMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(shop, "studyPaymentEvents", inbox);
        switch (state) {
            case "expired" -> page.setStatus("expired");
            case "processing" -> { old.setStatus("pending"); remote.setStatus("incomplete"); bill.setStatus("open"); }
            case "missing_proof" -> { bill.setPaymentIntent(null); bill.setBillingReason(null); page.setMetadata(null); }
            case "in_flight" -> pi.setStatus("processing");
            case "renewal" -> bill.setBillingReason("subscription_cycle");
            case "trial" -> old.setOrderType(IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL);
            case "legacy_trial" -> old.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
            case "one_time" -> old.setOrderType(IntroTrialPlans.ORDER_TYPE_PRO_TRIAL_ONCE);
            case "upgrade" -> old.setOrderType("subscription_upgrade_manual");
            case "replacement" -> old.setOrderType("subscription_replacement");
            case "wrong_plan" -> old.setPlanCode("basic_yearly");
            case "paid" -> bill.setAmountPaid(1L);
            case "wrong_user" -> page.setClientReferenceId("other");
            case "wrong_customer" -> bill.setCustomer("cus_other");
            case "other_sub" -> old.setStripeSubscriptionId("sub_other");
            case "other_invoice" -> remote.setLatestInvoice("in_other");
            case "conflict" -> old.setStripePaymentIntentId("pi_other");
            case "history_missing" -> history.data = List.of();
            case "history_paid" -> history.data.get(0).status = "paid";
            case "history_more" -> history.hasMore = true;
            case "multiple" -> history.data = List.of(history.data.get(0), history.data.get(0));
            case "payment_missing" -> checkout.paymentIntentsById.clear();
            case "capturable" -> pi.setAmountCapturable(1L);
            case "received" -> pi.setAmountReceived(1L);
            case "charge_pending" -> failed.setStatus("pending");
            case "charge_success" -> failed.setPaid(true);
            case "balance" -> failed.setBalanceTransaction("txn_other");
            case "charge_missing" -> charges.setData(List.of());
            case "charge_more" -> charges.setHasMore(true);
            case "event" -> when(inbox.hasInitialPaymentEvidence("cs_old", "in_old", "pi_old")).thenReturn(true);
            case "late_order" -> when(rechargeOrderMapper.selectCount(any())).thenReturn(1L);
            case "unbound" -> { old.setStripeSubscriptionId(null); bill.setPaymentIntent(null); }
            case "old_pending" -> old.setStatus("pending");
            case "not_void" -> bill.setStatus("open");
            case "active", "canceled" -> remote.setStatus(state);
            case "no_customer" -> member.setStripeCustomerId(null);
            case "no_sub" -> page.setSubscription(null);
            case "no_attempt" -> { pi.setLatestCharge(null); charges.setData(List.of()); }
        }
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.update(isNull(), any()))
                .thenReturn("lost_race".equals(state) ? 0 : 1);
        org.junit.jupiter.api.function.Executable buy = () -> shop.createSubscriptionCheckout("user_expired",
                "user@example.com", "plus_monthly", "http://localhost:3001/payment-success",
                "http://localhost:3001/payment-canceled", null);
        if (List.of("expired", "incomplete_expired", "unbound", "old_pending", "no_attempt").contains(state)) {
            org.junit.jupiter.api.Assertions.assertDoesNotThrow(buy);
            assertEquals(2, checkout.checkoutAttempts);
            verify(rechargeOrderMapper).update(isNull(), any());
        } else {
            assertEquals("SUBSCRIPTION_CHANGE_PENDING", assertThrows(BillingDomainException.class, buy).getCode());
            assertEquals(1, checkout.checkoutAttempts);
            if (!"lost_race".equals(state)) verify(rechargeOrderMapper, never()).update(isNull(), any());
        }
        assertNull(checkout.expiredCheckoutSessionId);
    }

    @Test void initialPaymentHistoryUsesVersionedReadAndRealSdkDecoder() throws Exception {
        var client = new com.stripe.net.HttpClient() {
            @Override public com.stripe.net.StripeResponse request(com.stripe.net.StripeRequest req) {
                assertEquals("GET", req.method().name());
                assertEquals("/v1/invoice_payments", req.url().getPath());
                assertTrue(req.url().getQuery().contains("invoice=in_old"));
                assertEquals("2025-12-15.clover", req.headers().firstValue("Stripe-Version").orElseThrow());
                return new com.stripe.net.StripeResponse(200, com.stripe.net.HttpHeaders.of(Map.of()), """
                        {"object":"list","has_more":false,"data":[{"invoice":"in_old","status":"canceled",
                          "payment":{"type":"payment_intent","payment_intent":"pi_test"}}]}
                        """);
            }
        };
        var history = InitialPaymentHistory.read("in_old", new com.stripe.net.LiveStripeResponseGetter(client),
                RequestOptions.builder().setApiKey("sk_test_offline"));
        assertEquals("pi_test", history.soleCanceledIntent("in_old"));
        assertNull(history.soleCanceledIntent("in_other"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"cs_missing","absent","blank"})
    void reviewAgainMissingLocalSessionMustBeDiscoverable(String evidence) throws Exception {
        var m=new UserSubscriptionEntity();
        m.setId(30L);m.setClerkUserId("user_expired");m.setTier("basic");m.setPlanCode("basic_monthly");
        m.setStripeCustomerId("cus_123");m.setStatus("incomplete_expired");m.setStripeSubscriptionId("sub_old");
        var plan=plan("plus_monthly","plus","month",3999);plan.setStripePriceId("price_plus_monthly");plan.setIsActive(true);
        when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(m);
        when(userSubscriptionMapper.selectByUserForUpdate("user_expired")).thenReturn(m);
        var order=new RechargeOrderEntity();order.setId(1L);order.setClerkUserId("user_expired");
        order.setOrderType("subscription_initial");order.setStatus("failed");order.setPlanCode("basic_monthly");
        order.setStripeSubscriptionId("sub_old");
        order.setStripeSessionId("absent".equals(evidence)?null:"blank".equals(evidence)?"":evidence);
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        var shop=new TestBillingDomainService(){
            @Override Session retrieveStripeCheckoutSession(String id){return null;}
        };
        setStripeSecretKey(shop,"sk_test_unit");
        var tx=org.mockito.Mockito.mock(org.springframework.transaction.PlatformTransactionManager.class);
        org.springframework.test.util.ReflectionTestUtils.setField(shop,"transactionManager",tx);
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            assertEquals("SUBSCRIPTION_CHANGE_PENDING",assertThrows(BillingDomainException.class,()->
                shop.createSubscriptionCheckout("user_expired","user@example.com","plus_monthly",
                  "http://localhost:3001/payment-success","http://localhost:3001/payment-canceled",null)).getCode());
            var syncs=org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations();
            for(var sync:syncs)sync.afterCompletion(org.springframework.transaction.support.TransactionSynchronization.STATUS_ROLLED_BACK);
            verify(rechargeOrderMapper).flagInitialCheckoutReview(eq(1L),eq("user_expired"),
                eq(order.getStripeSessionId()),eq("failed"),eq("cs_missing".equals(evidence) ? "LOOKUP_FAILED" : "MISSING_SESSION"));
        } finally {org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();}
    }


    @Test
    void resumeCannotReleaseAStaleSchedule() throws Exception {
        var f = new PaidRace();
        f.service.cancelAtPeriodEnd("user_1");
        f.current.setStripeScheduleId("sub_sched_other");
        var failure = assertThrows(BillingDomainException.class,
                () -> f.service.resumeSubscription("user_1", "sub_due"));
        assertEquals("PAYMENT_PROCESSING", failure.getCode());
        assertTrue(f.remote.getCancelAtPeriodEnd());
    }

    @Test
    void resumeRejectsMissingOrStaleConsentBeforeStripe() {
        for (String expected : new String[] { null, "", "  " }) {
            var failure = assertThrows(BillingDomainException.class,
                    () -> new TestBillingDomainService().resumeSubscription("user_1", expected));
            assertEquals("PAYMENT_PROCESSING", failure.getCode());
        }
        org.mockito.Mockito.verifyNoInteractions(userSubscriptionMapper);
    }

    @Test
    void resumeMustNotFollowAReplacementWhileWaitingForTheLock() throws Exception {
        var f = new PaidRace();
        f.service.cancelAtPeriodEnd("user_1");
        assertTrue(f.remote.getCancelAtPeriodEnd());
        var shown = downgradeCurrentSubscription("user_1", "sub_previous", "pro_monthly", "pro");
        shown.setCancelAtPeriodEnd(true);
        org.springframework.test.util.ReflectionTestUtils.setField(f.service, "paymentRecoveryAccessService",
                org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class));
        org.mockito.Mockito.doReturn(shown).when(userSubscriptionMapper).selectOne(any(Wrapper.class));
        org.mockito.Mockito.doReturn(f.current).when(userSubscriptionMapper).selectByUserForUpdate("user_1");
        org.mockito.Mockito.clearInvocations(userSubscriptionMapper);
        var failure = assertThrows(BillingDomainException.class,
                () -> f.service.resumeSubscription("user_1", "sub_previous"));
        assertEquals("PAYMENT_PROCESSING", failure.getCode());
        var order = org.mockito.Mockito.inOrder(userSubscriptionMapper);
        order.verify(userSubscriptionMapper).selectOne(any(Wrapper.class));
        order.verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
        assertTrue(f.remote.getCancelAtPeriodEnd());
    }

    @Test void simulationCannotSpendExpiredMembershipAllowance() {
        var member=stubLegacyProBadgeAccount();
        var end=com.studyagent.common.datetime.DateTimeFormats.now().minusMinutes(20);
        member.setCurrentPeriodStart(end.minusMonths(1)); member.setCurrentPeriodEnd(end);
        member.setQuotaPeriodStart(end.minusMonths(1)); member.setQuotaPeriodEnd(end);
        member.setCurrentPeriodTimeZone("Asia/Shanghai"); member.setQuotaPeriodTimeZone("Asia/Shanghai");
        var plan=plan("pro_monthly","pro","month",7999);plan.setAssignmentQuota(3L);
        plan.setAllowedOutputTypes("[]");
        org.mockito.Mockito.doReturn(plan).when(subscriptionPlanMapper).selectOne(any(Wrapper.class));
        var pass=org.mockito.Mockito.mock(SimulationPassService.class);
        org.mockito.Mockito.lenient().when(pass.access(eq("user_badge"),org.mockito.ArgumentMatchers.anyBoolean())).thenReturn(new SimulationPassService.Access(false,false,false,"simulation_lab_7d",null,199,"usd",7,false));
        var ds=new org.springframework.jdbc.datasource.DriverManagerDataSource("jdbc:h2:mem:"+java.util.UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db=new org.springframework.jdbc.core.JdbcTemplate(ds);
        db.execute("CREATE TABLE verla_sessions (conversation_id BIGINT, kind VARCHAR(50), status VARCHAR(30), created_at TIMESTAMP)");
        db.execute("CREATE TABLE verla_conversations (id BIGINT, user_id VARCHAR(50),status VARCHAR(30))");
        for(int i=1;i<=4;i++)db.update("INSERT INTO verla_conversations VALUES(?,'user_badge','active')",i);
        var billing=service();
        var resolver=new SimulationEntitlementService(billing,pass,org.mockito.Mockito.mock(SimulationTrialGrantService.class),
            org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class),db);
        String write="INSERT INTO verla_sessions VALUES(?,'SIMULATION','SUCCEEDED',?)";
        db.update(write,1,end.minusDays(5)); db.update(write,2,end.minusDays(3));
        assertTrue(billing.getCurrentSubscription("user_badge").getCanConsumePaidEntitlements());
        for(int i=3;i<=4;i++) {
            assertEquals(0L,resolver.resolve("user_badge").remaining());
            assertFalse(resolver.resolve("user_badge").canCreate());
            db.update(write,i,end.plusMinutes(i*2));
        }
        assertEquals(4,db.queryForObject("SELECT COUNT(*) FROM verla_sessions",Integer.class));
        assertEquals(0L,resolver.resolve("user_badge").remaining());
        assertFalse(resolver.resolve("user_badge").canCreate());
    }

    private static final LocalDateTime RENEWAL_START = LocalDateTime.of(2027, 1, 15, 0, 0);

    private RenewalFixture annualRenewal(String outcome) throws Exception {
        var f = new RenewalFixture(false);
        ReflectionTestUtils.setField(f.service, "studyPaymentEvents",
                mock(com.studyagent.infra.mapper.StripeWebhookEventMapper.class));
        ReflectionTestUtils.setField(f.service, "paymentRecoveryAccessService", mock(PaymentRecoveryAccessService.class));
        var user = f.current;
        user.setPlanCode("basic_yearly");
        user.setTier("basic");
        user.setCancelAtPeriodEnd(false);
        user.setCurrentPeriodStart(RENEWAL_START.minusYears(1));
        user.setCurrentPeriodEnd(RENEWAL_START);
        user.setQuotaPeriodStart(RENEWAL_START.minusMonths(1));
        user.setQuotaPeriodEnd(RENEWAL_START);
        user.setQuotaPeriodTimeZone("UTC");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(user);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(user);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.update(isNull(), any(Wrapper.class))).thenReturn(1);

        var target = plan("basic_yearly", "basic", "year", 10999);
        target.setAssignmentQuota(3L);
        target.setAllowedOutputTypes("[]");
        target.setCurrency("sgd");
        target.setStripePriceId("price_basic_yearly");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(target);
        var remote = f.remote;
        remote.setCurrentPeriodStart(RENEWAL_START.toEpochSecond(ZoneOffset.UTC));
        remote.setCurrentPeriodEnd(RENEWAL_START.plusYears(1).toEpochSecond(ZoneOffset.UTC));
        remote.setCurrency("sgd");
        var price = remote.getItems().getData().get(0).getPrice();
        price.setId(target.getStripePriceId());
        price.getRecurring().setInterval("year");
        price.getRecurring().setIntervalCount(1L);
        var bill = f.invoice;
        bill.setCurrency("sgd");
        var line = bill.getLines().getData().get(0);
        line.setPrice(price);
        line.getPeriod().setStart(remote.getCurrentPeriodStart());
        line.getPeriod().setEnd(remote.getCurrentPeriodEnd());
        if (!"draft".equals(outcome)) {
            bill.setStatus("open");
            bill.setAttempted(true);
            bill.setAttemptCount(1L);
            var pi = new com.stripe.model.PaymentIntent();
            pi.setId("pi_due");
            pi.setStatus("processing");
            pi.setAmountReceived(0L);
            bill.setPaymentIntent(pi.getId());
            f.service.paymentIntentsById.put(pi.getId(), pi);
            switch (outcome) {
                case "partial" -> {
                    bill.setAmountPaid(1000L);
                    bill.setAmountRemaining(9999L);
                }
                case "paid" -> {
                    bill.setPaid(true);
                    bill.setStatus("paid");
                    bill.setAmountPaid(10999L);
                    bill.setAmountRemaining(0L);
                    pi.setStatus("succeeded");
                    pi.setAmountReceived(10999L);
                    pi.setCustomer("cus_due");
                    pi.setCurrency("sgd");
                }
                case "past_due" -> {
                    remote.setStatus("past_due");
                    pi.setStatus("requires_payment_method");
                }
                case "processing" -> { }
                default -> throw new AssertionError(outcome);
            }
        }
        return f;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"processing", "partial", "paid", "draft", "past_due"})
    void annualStopDoesNotGrantUnsettledRenewal(String outcome) throws Exception {
        var f = annualRenewal(outcome);
        var clock = mock(RecoveryTestClockSupport.class);
        when(clock.localTime("user_1", "sub_due", "cus_due"))
                .thenReturn(RENEWAL_START.plusMinutes(20).toInstant(ZoneOffset.UTC));
        var recovery = mock(PaymentRecoveryAccessService.class);
        ReflectionTestUtils.setField(f.service, "paymentRecoveryAccessService", recovery);
        var pass = mock(SimulationPassService.class);
        when(pass.access("user_1", true)).thenReturn(new SimulationPassService.Access(
                false, false, false, "simulation_lab_7d", null, 199, "usd", 7, false));
        var sim = new SimulationEntitlementService(f.service, pass, mock(SimulationTrialGrantService.class),
                recovery, mock(org.springframework.jdbc.core.JdbcTemplate.class));
        ReflectionTestUtils.setField(sim, "testClock", clock);
        assertFalse(sim.resolve("user_1").canCreate());

        var after = f.service.cancelAtPeriodEnd("user_1", "sub_due");
        if ("draft".equals(outcome)) {
            assertEquals("free", after.getStatus());
            assertNull(after.getStripeSubscriptionId());
            return;
        }
        assertTrue(after.getCancelAtPeriodEnd());
        if ("past_due".equals(outcome)) {
            assertFalse(after.getCanConsumePaidEntitlements());
            assertFalse(f.service.isPaidMember("user_1"));
            return;
        }

        var balances = mock(UserAiQuotaMapper.class);
        var ledgers = mock(QuotaLedgerMapper.class);
        var row = new UserAiQuotaEntity();
        row.setId(42L);
        row.setClerkUserId("user_1");
        row.setFeatureCode("task_create");
        row.setVersion(1);
        row.setPlanPeriodStart(RENEWAL_START.minusMonths(1).plusHours(8));
        row.setPlanPeriodEnd(RENEWAL_START.plusHours(8));
        row.setFreeBalance(0L);
        row.setPlanBalance(0L);
        row.setPaidBalance(0L);
        when(balances.selectOne(any(Wrapper.class))).thenReturn(row);
        org.mockito.Mockito.lenient().when(balances.update(isNull(), any(Wrapper.class))).thenReturn(1);
        org.mockito.Mockito.lenient().when(balances.updateById(any(UserAiQuotaEntity.class))).thenReturn(1);
        org.mockito.Mockito.lenient().when(ledgers.insert(any(QuotaLedgerEntity.class))).thenReturn(1);
        var quota = new PlanQuotaServiceImpl(subscriptionPlanMapper, mock(AiFeatureDefsMapper.class),
                balances, ledgers, userSubscriptionMapper);
        ReflectionTestUtils.setField(quota, "paymentRecoveryAccessService", recovery);
        ReflectionTestUtils.setField(quota, "recoveryTestClockSupport", clock);
        var eligibility = sim.resolve("user_1");
        quota.refreshPlanQuotaIfNeeded("user_1", "task_create");
        if ("paid".equals(outcome)) {
            assertTrue(eligibility.canCreate());
            assertEquals(3L, eligibility.remaining());
            assertEquals(RENEWAL_START.plusHours(8), eligibility.periodStart());
            assertEquals(RENEWAL_START.plusMonths(1).plusHours(8), eligibility.periodEnd());
            assertEquals(RENEWAL_START.plusYears(1), f.current.getCurrentPeriodEnd());
            assertEquals(3L, row.getPlanBalance());
            var captor = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
            verify(ledgers).insert(captor.capture());
            assertEquals("plan_refresh", captor.getValue().getLedgerType());
        } else {
            org.junit.jupiter.api.Assertions.assertAll(
                    () -> assertFalse(eligibility.canCreate()),
                    () -> assertEquals(0L, eligibility.remaining()),
                    () -> assertEquals(0L, row.getPlanBalance()),
                    () -> assertEquals(RENEWAL_START, f.current.getCurrentPeriodEnd()),
                    () -> assertEquals(RENEWAL_START.minusYears(1), f.current.getCurrentPeriodStart()),
                    () -> assertNull(row.getPlanPeriodEnd()));
            var expired = ArgumentCaptor.forClass(QuotaLedgerEntity.class);
            verify(ledgers).insert(expired.capture());
            assertEquals("plan_expired", expired.getValue().getLedgerType());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"already_stopped", "resume", "cross", "missing",
            "foreign", "wrong_period", "amount_remaining", "manual", "old_valid", "lost_reply",
            "processing_payment", "short_payment", "review", "refund", "dispute", "missing_payment", "payment_timeout"})
    void changingPreferenceCannotExtendUnverifiedPeriod(String scenario) throws Exception {
        var f = annualRenewal(switch (scenario) {
            case "foreign", "wrong_period", "amount_remaining", "manual", "processing_payment",
                    "short_payment", "review", "refund", "dispute", "missing_payment", "payment_timeout" -> "paid";
            default -> "processing";
        });
        switch (scenario) {
            case "already_stopped" -> f.remote.setCancelAtPeriodEnd(true);
            case "resume" -> {
                f.current.setCancelAtPeriodEnd(true);
                f.remote.setCancelAtPeriodEnd(true);
            }
            case "cross" -> {
                f.remote.setLatestInvoice((String) null);
                f.crossBoundary = true;
            }
            case "missing" -> f.remote.setLatestInvoice((String) null);
            case "foreign" -> f.invoice.setSubscription("sub_other");
            case "wrong_period" -> f.invoice.getLines().getData().get(0).getPeriod()
                    .setEnd(f.remote.getCurrentPeriodEnd() - 1);
            case "amount_remaining" -> f.invoice.setAmountRemaining(1L);
            case "manual" -> f.invoice.setPaidOutOfBand(true);
            case "processing_payment" -> f.service.paymentIntentsById.get("pi_due").setStatus("processing");
            case "short_payment" -> f.service.paymentIntentsById.get("pi_due").setAmountReceived(1000L);
            case "missing_payment" -> f.service.paymentIntentsById.clear();
            case "payment_timeout" -> f.paymentReadTimeout = true;
            case "review" -> {
                var order = new RechargeOrderEntity();
                order.setStatus("review_required");
                order.setStripeSubscriptionId("sub_due");
                order.setClerkUserId("user_1");
                when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
            }
            case "refund", "dispute" -> {
                var events = mock(com.studyagent.infra.mapper.StripeWebhookEventMapper.class);
                ReflectionTestUtils.setField(f.service, "studyPaymentEvents", events);
                if ("refund".equals(scenario)) when(events.hasInvoiceRefund("in_due", "pi_due")).thenReturn(true);
                else when(events.hasPaymentDispute("pi_due")).thenReturn(true);
            }
            case "old_valid" -> {
                f.current.setCurrentPeriodStart(RENEWAL_START.minusYears(1).plusDays(1));
                f.current.setCurrentPeriodEnd(RENEWAL_START.plusDays(1));
            }
            case "lost_reply" -> {
                f.losePreferenceResponse = true;
                assertThrows(BillingDomainException.class, () -> f.service.cancelAtPeriodEnd("user_1", "sub_due"));
                f.losePreferenceResponse = false;
            }
        }
        var previousEnd = f.current.getCurrentPeriodEnd();
        var previousStart = f.current.getCurrentPeriodStart();
        boolean resume = "resume".equals(scenario);
        if (resume) f.service.resumeSubscription("user_1", "sub_due");
        else f.service.cancelAtPeriodEnd("user_1", "sub_due");
        assertEquals(!resume, f.current.getCancelAtPeriodEnd());
        assertEquals(!resume, f.remote.getCancelAtPeriodEnd());
        assertEquals(previousStart, f.current.getCurrentPeriodStart());
        assertEquals(previousEnd, f.current.getCurrentPeriodEnd());
        assertEquals("UTC", f.current.getCurrentPeriodTimeZone());
        assertEquals("already_stopped".equals(scenario) ? 0 : 1, f.updates);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"processing", "partial", "paid"})
    void preferenceCannotReactivateUnpaidYearAlreadyMirroredAsPastDue(String outcome) throws Exception {
        var f = annualRenewal(outcome);
        f.current.setStatus("past_due");
        f.current.setCurrentPeriodStart(RENEWAL_START);
        f.current.setCurrentPeriodEnd(RENEWAL_START.plusYears(1));
        var result = f.service.cancelAtPeriodEnd("user_1", "sub_due");
        assertTrue(result.getCancelAtPeriodEnd());
        assertEquals("paid".equals(outcome), result.getCanConsumePaidEntitlements());
        assertEquals("paid".equals(outcome) ? "active" : "past_due", f.current.getStatus());
    }

    @Test
    void stoppedAnnualRenewalStaysRestrictedAfterFailureAndRecoveryTakeover() throws Exception {
        var f = annualRenewal("processing");
        assertTrue(f.service.cancelAtPeriodEnd("user_1", "sub_due").getCancelAtPeriodEnd());
        // The failure handler now owns this invoice. A repeated stop must use its durable action.
        f.current.setStatus("past_due");
        f.current.setPaymentRecoveryId(91L);
        var summary = new com.studyagent.service.domain.billing.PaymentRecoverySummary("91", "OPEN_MANUAL", true,
                "basic", "basic_yearly", 10999L, 0L, 10999L, "sgd", null, null, null, List.of(), "PENDING", null, null);
        var resolver = mock(PaymentRecoveryAccessService.class);
        when(resolver.resolve("user_1", "sub_due")).thenReturn(
                new com.studyagent.service.domain.billing.PaymentRecoveryAccess(true, false, null, null, summary));
        var coordinator = mock(SubscriptionPaymentRecoveryService.class);
        ReflectionTestUtils.setField(f.service, "paymentRecoveryAccessService", resolver);
        ReflectionTestUtils.setField(f.service, "paymentRecoveryService", coordinator);
        var result = f.service.cancelAtPeriodEnd("user_1", "sub_due");
        verify(coordinator).setCancellationPreference("user_1", 91L, true);
        assertFalse(result.getCanConsumePaidEntitlements());
        assertFalse(result.getCanRefreshPlan());
        assertTrue(result.getCancelAtPeriodEnd());
        assertEquals(RENEWAL_START, f.current.getCurrentPeriodEnd());
        assertEquals(1, f.updates);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"paid", "partial"})
    void resumeAcrossInvoiceChangeRechecksNewInvoice(String outcome) throws Exception {
        var f = annualRenewal(outcome);
        f.current.setCancelAtPeriodEnd(true);
        f.remote.setCancelAtPeriodEnd(true);
        f.remote.setLatestInvoice((String) null);
        f.crossBoundary = true;
        var result = f.service.resumeSubscription("user_1", "sub_due");
        assertFalse(result.getCancelAtPeriodEnd());
        assertEquals("paid".equals(outcome) ? RENEWAL_START.plusYears(1) : RENEWAL_START,
                f.current.getCurrentPeriodEnd());
    }
}
