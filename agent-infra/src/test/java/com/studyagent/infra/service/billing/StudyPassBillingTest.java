package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.studyagent.infra.entity.StripeWebhookEventEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.mapper.StripeWebhookEventMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionStatus;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.util.ReflectionTestUtils.setField;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.StudyPassEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.stripe.model.checkout.Session;
import com.stripe.param.checkout.SessionCreateParams;
import java.time.Instant;
import com.studyagent.infra.entity.StudyPassProductEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.StudyPassMapper;
import com.studyagent.infra.mapper.StudyPassProductMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingStudyPass;
import com.studyagent.service.domain.billing.SubscriptionResult;
import com.studyagent.service.domain.quota.PlanQuotaService;
import com.studyagent.service.domain.quota.QuotaVipAccessService;
import com.studyagent.service.domain.user.UserRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.any;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 题库通行证的契约边界。
 *
 * <p>重点覆盖两件容易写错的事：通行证不得被当成会员权益（不放行任何工具额度），
 * 以及重复投递/重复购买不得延长或复制有效期。
 */
@ExtendWith(MockitoExtension.class)
class StudyPassBillingTest {
    private static final String PASS_CODE = "study_pass_30d";
    private static final String USER = "user_study_pass";

    @org.junit.jupiter.api.BeforeEach
    void successfulOrderInsert() {
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.insert(any(RechargeOrderEntity.class))).thenReturn(1);
    }

    @BeforeAll
    static void initTableInfo() {
        MybatisPlusTableInfoTestHelper.initTableInfo(RechargeOrderEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(StudyPassEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(StudyPassProductEntity.class);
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

    /** 空目录的 zone 选价：全部反查为空，测试走 legacy 路径。 */
    private final ZonePricingSelectionService zonePricing = new ZonePricingSelectionService(
            new ZonePricingCatalog(
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZoneMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingCountryRouteMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.PricingZonePriceMapper.class),
                    org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripePriceAliasMapper.class),
                    60),
            new com.studyagent.infra.service.billing.BillingPricingService(
                    org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class),
                    new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()));

    private final com.studyagent.infra.service.billing.SubscriptionPriceRolloutService rolloutService =
            org.mockito.Mockito.mock(com.studyagent.infra.service.billing.SubscriptionPriceRolloutService.class);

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
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing, rolloutService, org.mockito.Mockito.mock(com.studyagent.service.domain.user.ClerkClient.class)) {
            @Override com.stripe.model.Customer retrieveStripeCustomer(String id) {
                var customer = new com.stripe.model.Customer(); customer.setId(id); customer.setEmail("user@example.com");
                customer.setMetadata(java.util.Map.of("clerk_user_id", USER)); return customer;
            }
        };
    }

    private void setStripeSecretKey(BillingDomainServiceImpl service, String value) throws Exception {
        var field = BillingDomainServiceImpl.class.getDeclaredField("stripeSecretKey");
        field.setAccessible(true);
        field.set(service, value);
    }

    private StudyPassProductEntity sellableProduct(Integer priceCents, Integer validityDays) {
        StudyPassProductEntity product = new StudyPassProductEntity();
        product.setPassCode(PASS_CODE);
        product.setStripeProductId("prod_study_pass");
        product.setStripePriceId("price_study_pass");
        product.setPriceCents(priceCents);
        product.setCurrency("usd");
        product.setValidityDays(validityDays);
        product.setIsActive(true);
        return product;
    }

    private StudyPassEntity passExpiringIn(long days) {
        StudyPassEntity pass = new StudyPassEntity();
        pass.setClerkUserId(USER);
        pass.setPassCode(PASS_CODE);
        pass.setStatus("active");
        pass.setStartedAt(LocalDateTime.now().minusDays(30));
        pass.setExpiresAt(LocalDateTime.now().plusDays(days));
        return pass;
    }

    // ---------------- catalog ----------------

    @Test
    void getCatalogExposesActiveStudyPass() {
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(studyPassProductMapper.selectList(any(Wrapper.class)))
                .thenReturn(List.of(sellableProduct(99, 30)));

        BillingStudyPass studyPass = service().getCatalog().getStudyPass();

        assertNotNull(studyPass);
        assertEquals(PASS_CODE, studyPass.getPassCode());
        assertEquals(99, studyPass.getPriceCents());
        assertEquals(30, studyPass.getValidityDays());
        assertEquals("price_study_pass", studyPass.getStripePriceId());
    }

    @Test
    void getCatalogExposesMonthlyBillingInterval() {
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        var product = sellableProduct(99, 30);
        product.setBillingType("subscription");
        when(studyPassProductMapper.selectList(any(Wrapper.class))).thenReturn(List.of(product));
        assertEquals("month", service().getCatalog().getStudyPass().getBillingInterval());
    }

    @Test
    void getCatalogOmitsStudyPassWhenNotSellable() {
        when(subscriptionPlanMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(addonPackageDefMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
        when(studyPassProductMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

        // 未启用 = 前端完全不展示售卖入口，这是 Stripe Price 就绪前的守门方式。
        assertNull(service().getCatalog().getStudyPass());
    }

    // ---------------- checkout guards ----------------

    @Test
    void createStudyPassCheckoutRejectsWhilePassIsActive() throws Exception {
        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_study_pass");
        when(studyPassProductMapper.selectOne(any(Wrapper.class)))
                .thenReturn(sellableProduct(99, 30));
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(passExpiringIn(5));
        stubUserLock();

        BillingDomainException error = assertThrows(
                BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER, "a@b.com", PASS_CODE, null, null, null));

        assertEquals("STUDY_PASS_ALREADY_ACTIVE", error.getCode());
    }

    @Test
    void createStudyPassCheckoutRejectsWhenPriceIsMissing() throws Exception {
        stubUserLock();
        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_study_pass");
        StudyPassProductEntity unconfigured = sellableProduct(99, 30);
        unconfigured.setStripePriceId(null);
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(unconfigured);

        BillingDomainException error = assertThrows(
                BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER, "a@b.com", PASS_CODE, null, null, null));

        assertEquals("STUDY_PASS_PRICE_NOT_CONFIGURED", error.getCode());
    }

    @Test
    void createStudyPassCheckoutRejectsWhenPassIsNotSellable() throws Exception {
        stubUserLock();
        BillingDomainServiceImpl service = service();
        setStripeSecretKey(service, "sk_test_study_pass");
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(null);

        BillingDomainException error = assertThrows(
                BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER, "a@b.com", PASS_CODE, null, null, null));

        assertEquals("STUDY_PASS_NOT_SELLABLE", error.getCode());
    }

    // ---------------- fulfillment ----------------

    @Test
    void fulfillCreatesAFreshThirtyDayWindow() {
        stubFulfillmentOrder();
        when(studyPassMapper.selectCount(any(Wrapper.class))).thenReturn(0L);
        when(studyPassProductMapper.selectOne(any(Wrapper.class)))
                .thenReturn(sellableProduct(99, 30));

        service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_study_pass", "pi_study_pass");

        ArgumentCaptor<StudyPassEntity> captor = ArgumentCaptor.forClass(StudyPassEntity.class);
        verify(studyPassMapper).insert(captor.capture());
        StudyPassEntity saved = captor.getValue();

        assertEquals(USER, saved.getClerkUserId());
        assertEquals(PASS_CODE, saved.getPassCode());
        assertEquals("active", saved.getStatus());
        assertEquals("cs_study_pass", saved.getStripeCheckoutSessionId());
        assertEquals("pi_study_pass", saved.getStripePaymentIntentId());
        // 独立计算 30 天，不读取也不累加任何已有记录。
        assertEquals(30L, ChronoUnit.DAYS.between(saved.getStartedAt(), saved.getExpiresAt()));
        assertNull(saved.getUpgradeCreditUsedAt());
    }

    @Test
    void fulfillDoesNotAccumulateOnAnExpiredPass() {
        stubFulfillmentOrder();
        when(studyPassMapper.selectCount(any(Wrapper.class))).thenReturn(0L);
        when(studyPassProductMapper.selectOne(any(Wrapper.class)))
                .thenReturn(sellableProduct(99, 30));

        LocalDateTime before = LocalDateTime.now();
        service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_second", "pi_second");

        ArgumentCaptor<StudyPassEntity> captor = ArgumentCaptor.forClass(StudyPassEntity.class);
        verify(studyPassMapper).insert(captor.capture());
        StudyPassEntity saved = captor.getValue();

        // 新窗口从本次购买开始，而不是从上一张通行证的到期日顺延。
        assertTrue(!saved.getStartedAt().isBefore(before));
        assertEquals(30L, ChronoUnit.DAYS.between(saved.getStartedAt(), saved.getExpiresAt()));
    }

    @Test
    void fulfillIsIdempotentForTheSameCheckoutSession() {
        stubFulfillmentOrder();
        when(studyPassMapper.selectCount(any(Wrapper.class))).thenReturn(1L);

        service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_replayed", "pi_replayed");

        verify(studyPassMapper, never()).insert(any(StudyPassEntity.class));
    }

    // ---------------- upgrade credit ----------------

    @Test
    void consumeUpgradeCreditMarksItUsed() {
        StudyPassEntity pass = passExpiringIn(10);
        pass.setId(42L);
        when(studyPassMapper.selectById(42L)).thenReturn(pass);

        service().consumeStudyPassUpgradeCredit(42L);

        verify(studyPassMapper).updateById(pass);
        assertNotNull(pass.getUpgradeCreditUsedAt());
    }

    @Test
    void consumeUpgradeCreditIsIdempotentAndDoesNotRetroactivelyApply() {
        LocalDateTime originalUse = LocalDateTime.now().minusDays(3);
        StudyPassEntity pass = passExpiringIn(10);
        pass.setId(42L);
        pass.setUpgradeCreditUsedAt(originalUse);
        when(studyPassMapper.selectById(42L)).thenReturn(pass);

        service().consumeStudyPassUpgradeCredit(42L);

        verify(studyPassMapper, never()).updateById(any(StudyPassEntity.class));
        assertEquals(originalUse, pass.getUpgradeCreditUsedAt());
    }

    // ---------------- account entitlement ----------------

    @Test
    void paidMonthlyPassAccountReturnsInvoiceInstantsAcrossMidnight() {
        stubFreeAccount();
        var pass = recurringPass();
        pass.setBillingIntervalDays(null);
        pass.setLastPaidInvoiceId("in_month");
        var start = LocalDateTime.of(2027, 6, 30, 18, 15);
        pass.setStartedAt(start);
        pass.setExpiresAt(start.plusMonths(1));
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(pass);
        var result = service().getCurrentSubscription(USER);
        assertTrue(result.getCanReadStudyLibrary());
        var account = result.getStudyPass();
        assertFalse(account.getPurchasable());
        assertInvoiceInstant(start, account.getStartedAt());
        assertInvoiceInstant(start.plusMonths(1), account.getExpiresAt());
        assertEquals(start, pass.getStartedAt());
        assertEquals(start.plusMonths(1), pass.getExpiresAt());
    }

    private void assertInvoiceInstant(LocalDateTime storedUtc, LocalDateTime apiValue) {
        var encoded = com.studyagent.common.datetime.DateTimeFormats.formatApi(apiValue);
        assertEquals(storedUtc.toInstant(java.time.ZoneOffset.UTC), java.time.OffsetDateTime.parse(encoded).toInstant());
    }

    @Test
    void cancelThirtyDayPassKeepsPaidInvoiceInstants() throws Exception {
        var pass = recurringPass();
        pass.setLastPaidInvoiceId("in_30");
        var service = recurringService(pass);
        var canceled = recurringSubscription();
        canceled.setCancelAtPeriodEnd(true);
        doReturn(canceled).when(service).cancelStudyStripe("sub_pass", true);
        var account = service.cancelStudyPassAtPeriodEnd(USER);
        assertTrue(account.getCancelAtPeriodEnd());
        assertTrue(account.getActive());
        assertInvoiceInstant(pass.getStartedAt(), account.getStartedAt());
        assertInvoiceInstant(pass.getExpiresAt(), account.getExpiresAt());
    }

    @Test
    void canceledInvoicePeriodRetainsExactTimesWithoutRestoringAccess() {
        stubFreeAccount();
        var pass = recurringPass();
        pass.setLastPaidInvoiceId("in_ended");
        pass.setStatus("canceled");
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(null, pass);
        var result = service().getCurrentSubscription(USER);
        assertFalse(result.getCanReadStudyLibrary());
        var view = result.getStudyPass();
        assertFalse(view.getActive());
        assertTrue(view.getPurchasable());
        assertInvoiceInstant(pass.getStartedAt(), view.getStartedAt());
        assertInvoiceInstant(pass.getExpiresAt(), view.getExpiresAt());
    }

    @Test
    void localOrUnprovenPassTimesAreNotReinterpretedAsInvoicePeriods() {
        stubFreeAccount();
        var replaced = recurringPass();
        replaced.setStatus("superseded");
        replaced.setLastPaidInvoiceId("in_conflict");
        var refunded = recurringPass();
        refunded.setStatus("refunded");
        refunded.setLastPaidInvoiceId("in_refund");
        for (var pass : List.of(passExpiringIn(1), recurringPass(), replaced, refunded)) {
            when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(null, pass);
            var view = service().getCurrentSubscription(USER).getStudyPass();
            assertEquals(pass.getStartedAt(), view.getStartedAt());
            assertEquals(pass.getExpiresAt(), view.getExpiresAt());
        }
    }

    @Test
    void activePassGrantsReadingWithoutPaidEntitlements() {
        stubFreeAccount();
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(passExpiringIn(10));

        SubscriptionResult result = service().getCurrentSubscription(USER);

        assertTrue(result.getCanReadStudyLibrary());
        // 通行证绝不能被当成会员：不放行任何工具额度。
        assertEquals(Boolean.FALSE, result.getCanConsumePaidEntitlements());
        assertEquals("free", result.getTier());
        assertNotNull(result.getStudyPass());
        assertEquals(Boolean.TRUE, result.getStudyPass().getActive());
        assertEquals(Boolean.FALSE, result.getStudyPass().getUpgradeCreditAvailable());
        assertEquals(Boolean.FALSE, result.getStudyPass().getPurchasable());
    }

    @Test
    void expiredPassKeepsDisplayDataButGrantsNothing() {
        stubFreeAccount();
        StudyPassEntity expired = passExpiringIn(-3);
        // 第一次查询找有效通行证（无），第二次查询找最近一条（已过期）。
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(null, expired);

        SubscriptionResult result = service().getCurrentSubscription(USER);

        assertEquals(Boolean.FALSE, result.getCanReadStudyLibrary());
        assertNotNull(result.getStudyPass());
        assertEquals(Boolean.FALSE, result.getStudyPass().getActive());
        assertEquals(Boolean.TRUE, result.getStudyPass().getPurchasable());
        assertEquals(Boolean.FALSE, result.getStudyPass().getUpgradeCreditAvailable());
    }

    @Test
    void readerWithoutAnyPassHasNoStudyPassPayload() {
        stubFreeAccount();
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(null);

        SubscriptionResult result = service().getCurrentSubscription(USER);

        assertEquals(Boolean.FALSE, result.getCanReadStudyLibrary());
        assertNull(result.getStudyPass());
    }

    private void stubUserLock() {
        UserSubscriptionEntity user = new UserSubscriptionEntity();
        user.setClerkUserId(USER);
        user.setStripeCustomerId("cus_study");
        when(userSubscriptionMapper.selectByUserForUpdate(USER)).thenReturn(user);
    }

    private RechargeOrderEntity stubFulfillmentOrder() {
        stubUserLock();
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(12L);
        order.setClerkUserId(USER);
        order.setPackageCode(PASS_CODE);
        order.setStatus("pending");
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
        return order;
    }

    @Test
    void fulfillsSnapshotEvenAfterProductIsRemovedFromSale() {
        RechargeOrderEntity order = stubFulfillmentOrder();
        order.setBizContext("{\"validityDays\":30}");
        assertTrue(service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_paid", "pi_paid"));
        verify(studyPassProductMapper, never()).selectOne(any(Wrapper.class));
        ArgumentCaptor<StudyPassEntity> saved = ArgumentCaptor.forClass(StudyPassEntity.class);
        verify(studyPassMapper).insert(saved.capture());
        assertEquals(12L, saved.getValue().getOrderId());
        assertEquals(30L, ChronoUnit.DAYS.between(saved.getValue().getStartedAt(), saved.getValue().getExpiresAt()));
    }

    @Test
    void legacyFulfillmentDoesNotFilterInactiveProducts() {
        stubFulfillmentOrder();
        StudyPassProductEntity retired = sellableProduct(99, 30);
        retired.setIsActive(false);
        retired.setStripePriceId(null);
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenAnswer(invocation -> {
            Wrapper<?> query = invocation.getArgument(0);
            assertFalse(query.getSqlSegment().contains("is_active"));
            return retired;
        });
        assertTrue(service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_legacy", "pi_legacy"));
    }

    @Test
    void secondPaidSessionRequiresRefundWithoutGrantingOrExtending() {
        RechargeOrderEntity order = stubFulfillmentOrder();
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(passExpiringIn(15));
        assertFalse(service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_second", "pi_second"));
        assertEquals("refund_pending", order.getStatus());
        verify(studyPassMapper, never()).insert(any(StudyPassEntity.class));
    }

    @Test
    void refundedSessionReplayCannotGrantAfterFirstPassExpires() {
        RechargeOrderEntity order = stubFulfillmentOrder();
        order.setStatus("refunded");
        assertFalse(service().fulfillStudyPassPayment(USER, PASS_CODE, "cs_refunded", "pi_refunded"));
        verify(studyPassMapper, never()).insert(any(StudyPassEntity.class));
    }

    @Test
    void freshCheckoutPersistsDurationSnapshot() throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99, 30));
        BillingDomainServiceImpl service = spy(service());
        setStripeSecretKey(service, "sk_test_study");
        Session session = new Session();
        session.setId("cs_new");
        session.setUrl("https://checkout.stripe.com/c/pay/cs_new");
        doReturn(session).when(service).createStripeCheckoutSession(any(SessionCreateParams.class));
        service.createStudyPassCheckout(USER, "user@example.com", PASS_CODE,
                "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
        ArgumentCaptor<RechargeOrderEntity> order = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).updateById(order.capture());
        assertEquals("{\"validityDays\":30}", order.getValue().getBizContext());
        assertEquals("study_pass", order.getValue().getOrderType());
        org.mockito.InOrder calls = org.mockito.Mockito.inOrder(userSubscriptionMapper, studyPassProductMapper);
        calls.verify(userSubscriptionMapper).selectByUserForUpdate(USER);
        calls.verify(studyPassProductMapper).selectOne(any(Wrapper.class));
    }

    @Test
    void studyPassRetriesOnlyShareTheProviderKeyWithinOneAttempt() throws Exception {
        var service = service();
        var guard = org.mockito.Mockito.mock(CheckoutCreationGuard.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"checkoutGuard",guard);
        var reservation = new StudyPassEntity();
        reservation.setPurchaseKey("stable");
        for (String id : List.of("first","first","next")) {
            service.createStudyCheckout(SessionCreateParams.builder().setCustomer("cus_study").setClientReferenceId(USER)
                    .putMetadata("checkout_attempt_id",id).putMetadata("purchase_type","study_pass").build(),reservation);
        }
        var keys = ArgumentCaptor.forClass(String.class);
        verify(guard,org.mockito.Mockito.times(3)).create(any(),any(),any(),any(),keys.capture(),any(),any());
        assertEquals(keys.getAllValues().get(0), keys.getAllValues().get(1));
        org.junit.jupiter.api.Assertions.assertNotEquals(keys.getAllValues().get(0),keys.getAllValues().get(2));
    }

    @Test
    void expiredLatestPassCannotHideEarlierPaidPage() throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99,30));
        var store = new CheckoutOrderTestStore();
        var service = spy(service());
        org.springframework.test.util.ReflectionTestUtils.setField(service,"rechargeOrderMapper",store.orders);
        setStripeSecretKey(service,"sk_test_study");
        for (int i=1; i<=2; i++) {
            String id = "cs_pass" + i;
            store.db.update("""
                    INSERT INTO recharge_orders(clerk_user_id,order_type,status,stripe_session_id,created_at)
                    VALUES(?,'study_pass','pending',?,?)
                    """,USER,id, LocalDateTime.of(2026,12,i,0,0));
            var page = new Session();
            page.setId(id);
            page.setClientReferenceId(USER);
            page.setStatus(i==1 ? "complete" : "expired");
            page.setPaymentStatus(i==1 ? "paid" : "unpaid");
            org.mockito.Mockito.lenient().doReturn(page).when(service).retrieveStripeCheckoutSession(id);
        }
        org.mockito.Mockito.lenient().doThrow(new AssertionError("a new page must not be created"))
                .when(service).createStripeCheckoutSession(any(SessionCreateParams.class));
        assertEquals("STUDY_PASS_PAYMENT_PENDING", assertThrows(BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER,"user@example.com",PASS_CODE,"http://localhost:3001/payment-success","http://localhost:3001/payment-canceled",null)).getCode());
        assertEquals(2,store.db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'",Integer.class));
        verify(service,never()).createStripeCheckoutSession(any(SessionCreateParams.class));
    }

    @Test
    void repeatCheckoutReusesOpenSessionUnderUserLock() throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99, 30));
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setStripeSessionId("cs_pending");
        order.setClerkUserId(USER); order.setCurrency("usd"); order.setPriceCents(99);
        order.setStatus("pending");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        Session session = new Session();
        session.setId("cs_pending");
        session.setClientReferenceId(USER); session.setCurrency("usd"); session.setAmountSubtotal(99L);
        var price = new com.stripe.model.Price(); price.setId("price_study_pass");
        var line = new com.stripe.model.LineItem(); line.setPrice(price); line.setQuantity(1L);
        var lines = new com.stripe.model.LineItemCollection(); lines.setData(List.of(line)); session.setLineItems(lines);
        session.setStatus("open");
        session.setPaymentStatus("unpaid");
        session.setUrl("https://checkout.stripe.com/c/pay/cs_pending");
        session.setExpiresAt(Instant.now().plusSeconds(1800).getEpochSecond());
        BillingDomainServiceImpl service = spy(service());
        setStripeSecretKey(service, "sk_test_study");
        doReturn(session).when(service).retrieveStripeCheckoutSession("cs_pending");
        assertEquals("cs_pending", service.createStudyPassCheckout(USER, "user@example.com", PASS_CODE, null, null, null).getSessionId());
        org.mockito.InOrder calls = org.mockito.Mockito.inOrder(userSubscriptionMapper, rechargeOrderMapper);
        calls.verify(userSubscriptionMapper).selectByUserForUpdate(USER);
        calls.verify(rechargeOrderMapper).selectList(any(Wrapper.class));
        verify(service, never()).createStripeCheckoutSession(any(SessionCreateParams.class));
    }

    @Test
    void studyPassWithMissingSessionDoesNotCreateAnotherCheckout() throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99, 30));
        var order = new RechargeOrderEntity();
        order.setClerkUserId(USER);
        order.setStatus("pending");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        var service = spy(service());
        setStripeSecretKey(service, "sk_test_study");
        assertEquals("STUDY_PASS_PAYMENT_PENDING", assertThrows(BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER, "user@example.com", PASS_CODE, null, null, null)).getCode());
        verify(service, never()).createStripeCheckoutSession(any(SessionCreateParams.class));
    }

    @Test
    void paidButUnfulfilledCheckoutBlocksNewCheckout() throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99, 30));
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setStripeSessionId("cs_paid");
        order.setClerkUserId(USER);
        order.setStatus("pending");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        Session session = new Session();
        session.setId("cs_paid");
        session.setClientReferenceId(USER);
        session.setPaymentStatus("paid");
        session.setStatus("complete");
        BillingDomainServiceImpl service = spy(service());
        setStripeSecretKey(service, "sk_test_study");
        doReturn(session).when(service).retrieveStripeCheckoutSession("cs_paid");
        assertEquals("STUDY_PASS_PAYMENT_PENDING", assertThrows(BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER, "user@example.com", PASS_CODE, null, null, null)).getCode());
        verify(service, never()).createStripeCheckoutSession(any(SessionCreateParams.class));
    }

    private void stubFreeAccount() {
        when(userSubscriptionMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        when(userRepository.findByClerkUserId(anyString())).thenReturn(Optional.empty());
        when(quotaVipAccessService.isQuotaVip(anyString())).thenReturn(false);
    }

    private com.stripe.model.Subscription recurringSubscription() {
        var sub = new com.stripe.model.Subscription();
        sub.setId("sub_pass"); sub.setCustomer("cus_pass"); sub.setStatus("active");
        sub.setCancelAtPeriodEnd(false);
        sub.setMetadata(java.util.Map.of("purchase_type", "study_pass", "clerk_user_id", USER,
                "pass_code", PASS_CODE, "purchase_key", "purchase"));
        return sub;
    }

    private StudyPassEntity recurringPass() {
        var pass = passExpiringIn(10);
        pass.setId(42L); pass.setPurchaseKey("purchase"); pass.setStripeSubscriptionId("sub_pass");
        pass.setStripePriceId("price_pass"); pass.setRenewalPriceCents(99); pass.setRenewalCurrency("usd");
        pass.setBillingIntervalDays(30);
        return pass;
    }

    private com.stripe.model.Invoice paidInvoice(String id, int daysFromNow) {
        var invoice = new com.stripe.model.Invoice();
        invoice.setId(id); invoice.setSubscription("sub_pass"); invoice.setPaid(true);
        invoice.setPaymentIntent("pi_" + id); invoice.setAmountPaid(99L); invoice.setCurrency("usd");
        var transitions = new com.stripe.model.Invoice.StatusTransitions();
        transitions.setPaidAt(Instant.now().getEpochSecond()); invoice.setStatusTransitions(transitions);
        var price = new com.stripe.model.Price(); price.setId("price_pass"); price.setUnitAmount(99L); price.setCurrency("usd");
        var recurring = new com.stripe.model.Price.Recurring(); recurring.setInterval("day"); recurring.setIntervalCount(30L);
        price.setRecurring(recurring);
        var line = new com.stripe.model.InvoiceLineItem(); line.setType("subscription"); line.setProration(false);
        line.setPrice(price); line.setCurrency("usd");
        var period = new com.stripe.model.InvoiceLineItem.Period();
        period.setEnd(Instant.now().plus(daysFromNow, ChronoUnit.DAYS).getEpochSecond());
        period.setStart(period.getEnd() - 30 * 86400); line.setPeriod(period);
        var lines = new com.stripe.model.InvoiceLineItemCollection(); lines.setData(List.of(line)); invoice.setLines(lines);
        return invoice;
    }

    private BillingDomainServiceImpl recurringService(StudyPassEntity pass) throws Exception {
        var service = spy(service());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "studyPaymentEvents",
                org.mockito.Mockito.mock(com.studyagent.infra.mapper.StripeWebhookEventMapper.class));
        var owner = new UserSubscriptionEntity(); owner.setClerkUserId(USER); owner.setTier("free"); owner.setStripeCustomerId("cus_pass");
        when(userSubscriptionMapper.selectByUserForUpdate(USER)).thenReturn(owner);
        when(studyPassMapper.selectOne(any(Wrapper.class))).thenReturn(pass);
        doReturn(recurringSubscription()).when(service).retrieveStudySubscription("sub_pass");
        return service;
    }

    @Test
    void brlMonthlyPaymentUsesCurrencyOptionAndPreservesDiscountedReceipt() throws Exception {
        var pass = recurringPass();
        pass.setBillingIntervalDays(null);
        pass.setRenewalCurrency("brl"); pass.setRenewalPriceCents(499);
        var service = recurringService(pass);
        var invoice = paidInvoice("in_brl", 40);
        invoice.setCurrency("brl"); invoice.setAmountPaid(350L);
        var line = invoice.getLines().getData().get(0);
        line.setCurrency("brl"); line.getPrice().getRecurring().setInterval("month");
        line.getPrice().getRecurring().setIntervalCount(1L);
        var expanded = new com.stripe.model.Price();
        expanded.setId("price_pass"); expanded.setCurrency("usd"); expanded.setUnitAmount(99L);
        var brl = new com.stripe.model.Price.CurrencyOption(); brl.setUnitAmount(499L);
        expanded.setCurrencyOptions(java.util.Map.of("brl", brl));
        doReturn(expanded).when(service).retrieveStudyPrice("price_pass");
        doReturn(invoice).when(service).retrieveStudyInvoice("in_brl");

        assertTrue(service.syncStudyPassSubscription("sub_pass", "in_brl", "pi_in_brl"));

        assertEquals("active", pass.getStatus());
        assertEquals("in_brl", pass.getLastPaidInvoiceId());
        assertEquals(LocalDateTime.ofInstant(Instant.ofEpochSecond(line.getPeriod().getEnd()), java.time.ZoneOffset.UTC), pass.getExpiresAt());
        var receipt = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(receipt.capture());
        assertEquals("brl", receipt.getValue().getCurrency());
        assertEquals(350, receipt.getValue().getPriceCents());
    }

    @Test
    void brlPaymentRejectsWrongCurrencyOptionEvenWhenDefaultAmountMatches() throws Exception {
        var pass = recurringPass(); pass.setRenewalCurrency("brl");
        var service = recurringService(pass);
        var invoice = paidInvoice("in_wrong_brl", 40); invoice.setCurrency("brl");
        var line = invoice.getLines().getData().get(0); line.setCurrency("brl");
        var brl = new com.stripe.model.Price.CurrencyOption(); brl.setUnitAmount(499L);
        line.getPrice().setCurrencyOptions(java.util.Map.of("brl", brl));
        doReturn(invoice).when(service).retrieveStudyInvoice("in_wrong_brl");
        var originalEnd = pass.getExpiresAt();

        assertThrows(IllegalStateException.class, () -> service.syncStudyPassSubscription("sub_pass", "in_wrong_brl"));
        assertEquals(originalEnd, pass.getExpiresAt());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void brlPaymentWithoutCurrencyOptionCannotFallBackToUsd() throws Exception {
        var pass = recurringPass(); pass.setRenewalCurrency("brl");
        var service = recurringService(pass);
        var invoice = paidInvoice("in_missing_brl", 40); invoice.setCurrency("brl");
        var line = invoice.getLines().getData().get(0); line.setCurrency("brl");
        doReturn(line.getPrice()).when(service).retrieveStudyPrice("price_pass");
        doReturn(invoice).when(service).retrieveStudyInvoice("in_missing_brl");

        assertThrows(BillingDomainException.class, () -> service.syncStudyPassSubscription("sub_pass", "in_missing_brl"));
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void paidRenewalsAdvanceOnceAndOlderInvoicesCannotShortenAccess() throws Exception {
        var pass = recurringPass(); var service = recurringService(pass);
        var newer = paidInvoice("in_new", 40); var older = paidInvoice("in_old", 10);
        doReturn(newer).when(service).retrieveStudyInvoice("in_new");
        doReturn(older).when(service).retrieveStudyInvoice("in_old");
        java.util.Map<String, RechargeOrderEntity> receipts = new java.util.HashMap<>();
        org.mockito.Mockito.doAnswer(call -> {
            RechargeOrderEntity receipt = call.getArgument(0); receipts.put(receipt.getStripeInvoiceId(), receipt); return 1;
        }).when(rechargeOrderMapper).insert(any(RechargeOrderEntity.class));
        service.syncStudyPassSubscription("sub_pass", "in_new", "pi_in_new");
        LocalDateTime paidEnd = pass.getExpiresAt();
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(receipts.get("in_new"));
        service.syncStudyPassSubscription("sub_pass", "in_new", "pi_in_new");
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(null);
        service.syncStudyPassSubscription("sub_pass", "in_old");
        assertEquals(paidEnd, pass.getExpiresAt()); assertEquals("in_new", pass.getLastPaidInvoiceId());
        verify(rechargeOrderMapper, org.mockito.Mockito.times(2)).insert(any(RechargeOrderEntity.class));
        org.mockito.Mockito.verifyNoInteractions(planQuotaService);
    }

    @Test
    void subscriptionNotificationsAloneNeverExtendAccess() throws Exception {
        var pass = recurringPass(); var service = recurringService(pass); var end = pass.getExpiresAt();
        service.syncStudyPassSubscription("sub_pass", null);
        assertEquals(end, pass.getExpiresAt());
        org.mockito.Mockito.verifyNoInteractions(rechargeOrderMapper, planQuotaService);
    }

    @Test
    void lateFirstPaymentForSupersededPassIsRefundedWithoutReactivation() throws Exception {
        var pass = recurringPass(); pass.setStatus("superseded"); var service = recurringService(pass);
        var invoice = paidInvoice("in_late", 30);
        doReturn(invoice).when(service).retrieveStudyInvoice("in_late");
        doReturn(recurringSubscription()).when(service).cancelStudyStripe("sub_pass", false);
        var refund = new com.stripe.model.Refund();
        refund.setId("re_pass"); refund.setAmount(99L); refund.setCurrency("usd");
        refund.setPaymentIntent(invoice.getPaymentIntent()); refund.setStatus("succeeded");
        doReturn(refund).when(service).refundConflictingStudyInvoice(invoice, "sub_pass");
        service.syncStudyPassSubscription("sub_pass", "in_late", "pi_in_late");
        assertEquals("superseded", pass.getStatus());
        verify(service).refundConflictingStudyInvoice(invoice, "sub_pass");
        verify(rechargeOrderMapper).updateById(org.mockito.ArgumentMatchers.argThat((RechargeOrderEntity o) -> "refunded".equals(o.getStatus())));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","failed","mismatch","timeout"})
    void supersededPassWithUnknownRefundNeverReissuesIt(String result) throws Exception {
        var pass=recurringPass();
        pass.setStatus("superseded");
        var service=recurringService(pass);
        var invoice=paidInvoice("in_late",30);
        doReturn(invoice).when(service).retrieveStudyInvoice("in_late");
        doReturn(recurringSubscription()).when(service).cancelStudyStripe("sub_pass",false);
        var refund=new com.stripe.model.Refund();
        refund.setId("re_pending"); refund.setPaymentIntent(invoice.getPaymentIntent()); refund.setCurrency("usd");
        refund.setAmount("mismatch".equals(result) ? 1L : 99L);
        refund.setStatus("mismatch".equals(result) ? "succeeded" : result);
        if ("timeout".equals(result))
            org.mockito.Mockito.doThrow(new com.stripe.exception.ApiConnectionException("timeout"))
                    .when(service).refundConflictingStudyInvoice(invoice,"sub_pass");
        else doReturn(refund).when(service).refundConflictingStudyInvoice(invoice,"sub_pass");
        service.syncStudyPassSubscription("sub_pass", "in_late", "pi_in_late");
        var receipt=ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).updateById(receipt.capture());
        assertEquals("review_required",receipt.getValue().getStatus());
        String review=receipt.getValue().getFailureReason();
        assertTrue(review.startsWith("checkout_refund_"));
        when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(receipt.getValue());
        service.syncStudyPassSubscription("sub_pass", "in_late", "pi_in_late");
        verify(service).refundConflictingStudyInvoice(invoice,"sub_pass");
        assertEquals(review,receipt.getValue().getFailureReason());
        assertEquals("superseded",pass.getStatus());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"review_required","refund_pending","quota_failed","paid"})
    void unresolvedPassReceiptBlocksRepurchase(String state) throws Exception {
        stubUserLock();
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(sellableProduct(99,30));
        var order = new RechargeOrderEntity();
        order.setClerkUserId(USER);
        order.setStatus(state);
        order.setStripeSessionId("cs_pending");
        when(rechargeOrderMapper.selectList(any(Wrapper.class))).thenReturn(List.of(order));
        var service = spy(service());
        setStripeSecretKey(service,"sk_test_study");
        assertEquals("STUDY_PASS_PAYMENT_PENDING",assertThrows(BillingDomainException.class,
                () -> service.createStudyPassCheckout(USER,"user@example.com",PASS_CODE,null,null,null)).getCode());
        verify(service, never()).retrieveStripeCheckoutSession(any());
        verify(service, never()).createStripeCheckoutSession(any(SessionCreateParams.class));
    }

    @Test
    void invoiceFromAnotherSubscriptionCannotGrantAccess() throws Exception {
        var pass = recurringPass(); var service = recurringService(pass);
        var invoice = paidInvoice("in_wrong", 30); invoice.setSubscription("sub_other");
        doReturn(invoice).when(service).retrieveStudyInvoice("in_wrong");
        assertThrows(IllegalStateException.class, () -> service.syncStudyPassSubscription("sub_pass", "in_wrong"));
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void cancellationRetainsPaidAccessAndIsIdempotent() throws Exception {
        var pass = recurringPass(); var service = recurringService(pass); var end = pass.getExpiresAt();
        var canceled = recurringSubscription(); canceled.setCancelAtPeriodEnd(true);
        doReturn(canceled).when(service).cancelStudyStripe("sub_pass", true);
        var account = service.cancelStudyPassAtPeriodEnd(USER);
        assertTrue(account.getActive());
        assertEquals(30, account.getBillingIntervalDays());
        assertNull(account.getBillingInterval());
        doReturn(canceled).when(service).retrieveStudySubscription("sub_pass");
        service.cancelStudyPassAtPeriodEnd(USER);
        assertEquals(end, pass.getExpiresAt()); assertEquals("active", pass.getStatus());
        verify(service, org.mockito.Mockito.times(1)).cancelStudyStripe("sub_pass", true);
    }

    @Test
    void memberPurchaseEndsPassAndStopsItsRenewal() throws Exception {
        var pass = recurringPass(); var service = spy(service());
        when(userSubscriptionMapper.selectByUserForUpdate(USER)).thenReturn(new UserSubscriptionEntity());
        when(studyPassMapper.selectList(any(Wrapper.class))).thenReturn(List.of(pass));
        doReturn(recurringSubscription()).when(service).cancelStudyStripe("sub_pass", false);
        service.supersedeStudyPasses(USER);
        assertEquals("superseded", pass.getStatus()); assertTrue(pass.getCancelAtPeriodEnd());
        assertFalse(pass.getExpiresAt().isAfter(LocalDateTime.now()));
    }

    @Test
    void newPassCheckoutUsesSubscriptionModeAndImmutablePurchaseMetadata() throws Exception {
        stubUserLock();
        var product = sellableProduct(99, 30); product.setBillingType("subscription");
        when(studyPassProductMapper.selectOne(any(Wrapper.class))).thenReturn(product);
        var service = spy(service()); setStripeSecretKey(service, "sk_test_study");
        var price = paidInvoice("in", 30).getLines().getData().get(0).getPrice();
        price.setActive(true); price.setCurrency("usd"); price.setProduct(product.getStripeProductId());
        price.getRecurring().setInterval("month"); price.getRecurring().setIntervalCount(1L);
        doReturn(price).when(service).retrieveStudyPrice(product.getStripePriceId());
        var session = new Session(); session.setId("cs_recurring"); session.setUrl("https://checkout.stripe.com/c/pay/test");
        doReturn(session).when(service).createStudyCheckout(any(SessionCreateParams.class), any(StudyPassEntity.class));
        service.createStudyPassCheckout(USER, "user@example.com", PASS_CODE.toUpperCase(java.util.Locale.ROOT), "http://localhost:3001/payment-success", "http://localhost:3001/payment-canceled", null);
        var params = ArgumentCaptor.forClass(SessionCreateParams.class);
        var pass = ArgumentCaptor.forClass(StudyPassEntity.class);
        verify(service).createStudyCheckout(params.capture(), pass.capture());
        assertEquals(SessionCreateParams.Mode.SUBSCRIPTION, params.getValue().getMode());
        assertEquals(pass.getValue().getPurchaseKey(), params.getValue().getSubscriptionData().getMetadata().get("purchase_key"));
        assertEquals(PASS_CODE,pass.getValue().getPassCode());
        assertEquals(PASS_CODE,params.getValue().getMetadata().get("pass_code"));
        assertEquals("pending", pass.getValue().getStatus());
        assertEquals(99, pass.getValue().getRenewalPriceCents());
        assertNull(pass.getValue().getBillingIntervalDays());
    }

    @Test
    void recurringCatalogAcceptsCalendarMonthPriceAndRejectsThirtyDayPrice() throws Exception {
        var service = spy(service()); var product = sellableProduct(99, 30);
        var price = paidInvoice("in", 30).getLines().getData().get(0).getPrice();
        price.setActive(true); price.setCurrency("usd"); price.setProduct(product.getStripeProductId());
        doReturn(price).when(service).retrieveStudyPrice(product.getStripePriceId());
        assertThrows(BillingDomainException.class, () -> service.validateStudyPassRecurringPrice(product));
        price.getRecurring().setInterval("month"); price.getRecurring().setIntervalCount(1L);
        service.validateStudyPassRecurringPrice(product);
    }

    @Test
    void monthlyPaidInvoiceExtendsAccessButThirtyDayInvoiceDoesNot() throws Exception {
        var pass = recurringPass(); pass.setBillingIntervalDays(null);
        var service = recurringService(pass);
        var monthly = paidInvoice("in_month", 40);
        monthly.getLines().getData().get(0).getPrice().getRecurring().setInterval("month");
        monthly.getLines().getData().get(0).getPrice().getRecurring().setIntervalCount(1L);
        var paidPeriod = monthly.getLines().getData().get(0).getPeriod();
        paidPeriod.setStart(Instant.ofEpochSecond(paidPeriod.getEnd()).atZone(java.time.ZoneOffset.UTC)
                .minusMonths(1).toEpochSecond());
        doReturn(monthly).when(service).retrieveStudyInvoice("in_month");
        service.syncStudyPassSubscription("sub_pass", "in_month", "pi_in_month");
        assertEquals("in_month", pass.getLastPaidInvoiceId());
        assertEquals(LocalDateTime.ofInstant(Instant.ofEpochSecond(paidPeriod.getEnd()), java.time.ZoneOffset.UTC), pass.getExpiresAt());
        var wrong = paidInvoice("in_day", 70);
        doReturn(wrong).when(service).retrieveStudyInvoice("in_day");
        assertThrows(IllegalStateException.class, () -> service.syncStudyPassSubscription("sub_pass", "in_day"));
    }

    @Test
    void monthlyAccountDerivesCadenceFromExistingSubscriptionSnapshot() throws Exception {
        var pass = recurringPass(); pass.setBillingIntervalDays(null);
        var service = recurringService(pass);
        var canceled = recurringSubscription(); canceled.setCancelAtPeriodEnd(true);
        doReturn(canceled).when(service).cancelStudyStripe("sub_pass", true);
        var account = service.cancelStudyPassAtPeriodEnd(USER);
        assertEquals("month", account.getBillingInterval());
        assertNull(account.getBillingIntervalDays());
    }

    @Test
    void cancellationCannotTargetAnotherOwnersSubscription() throws Exception {
        var pass = recurringPass(); var service = recurringService(pass);
        service.retrieveStudySubscription("sub_pass").setCustomer("cus_other");
        assertThrows(IllegalStateException.class, () -> service.cancelStudyPassAtPeriodEnd(USER));
        verify(service, never()).cancelStudyStripe(anyString(), org.mockito.ArgumentMatchers.anyBoolean());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "study_pass,checkout.session.completed,local",
            "study_pass,checkout.session.async_payment_succeeded,local",
            "pro_trial_once,checkout.session.completed,local",
            "pro_trial_once,checkout.session.async_payment_succeeded,local",
            "study_pass,checkout.session.completed,clean",
            "pro_trial_once,checkout.session.completed,clean",
            "study_pass,checkout.session.completed,won",
            "study_pass,checkout.session.completed,lost",
            "pro_trial_once,checkout.session.completed,won",
            "pro_trial_once,checkout.session.completed,lost",
            "pro_trial_once,checkout.session.completed,existing_pass",
            "pro_trial_once,checkout.session.completed,existing_member",
            "study_pass,checkout.session.completed,during",
            "pro_trial_once,checkout.session.completed,during",
            "study_pass,invoice.paid,local",
            "study_pass,invoice.payment_succeeded,local",
            "study_pass,invoice_payment.paid,local"
    })
    void b63DisputeBeforeCheckout(String product, String type, String scenario) throws Exception {
        boolean disputed = !"clean".equals(scenario);
        boolean during = "during".equals(scenario);
        MybatisPlusTableInfoTestHelper.initTableInfo(StripeWebhookEventEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(SubscriptionPlanEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(UserSubscriptionEntity.class);
        var inbox = mock(StripeWebhookEventMapper.class);
        var gateway = mock(SubscriptionRecoveryStripeGateway.class);
        var tx = mock(PlatformTransactionManager.class);
        var status = mock(TransactionStatus.class);
        var provider = mock(ObjectProvider.class);
        var handler = new StripeBillingWebhookService(inbox, userSubscriptionMapper, subscriptionPlanMapper,
                addonPackageDefMapper, rechargeOrderMapper, mock(com.studyagent.common.analytics.AnalyticsService.class),
                mock(ObjectProvider.class), mock(ObjectProvider.class), provider, tx,
                mock(BillingPricingService.class), zonePricing);
        setField(handler, "refundGateway", gateway);
        setField(handler, "paymentRecoveryService", mock(SubscriptionPaymentRecoveryService.class));

        boolean study = "study_pass".equals(product);
        boolean checkout = type.startsWith("checkout.");
        long amount = study ? 99 : 299;
        var invoice = paidInvoice("in_b63", 30);
        invoice.setCustomer("cus_pass"); invoice.setStatus("paid"); invoice.setAmountRemaining(0L);
        var pass = recurringPass();
        pass.setStatus("pending"); pass.setExpiresAt(LocalDateTime.now().minusDays(1)); pass.setOrderId(63L);
        var order = new RechargeOrderEntity();
        order.setId(63L); order.setStatus("pending"); order.setClerkUserId(USER);
        order.setOrderType(product); order.setStripeSessionId("cs_b63"); order.setPriceCents((int)amount);
        order.setCurrency("usd"); order.setPackageCode(study ? PASS_CODE : product);
        if (checkout) {
            var domain = study ? recurringService(pass) : spy(service());
            lenient().when(provider.getIfAvailable()).thenReturn(domain);
            lenient().when(tx.getTransaction(any())).thenReturn(status);
            setField(domain, "studyPaymentEvents", inbox);
            if (study) {
                doReturn(invoice).when(domain).retrieveStudyInvoice("in_b63");
                lenient().when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(null, order, null, order);
            } else {
                setField(domain, "introTrialEnabled", true);
                var owner = new UserSubscriptionEntity(); owner.setId(63L); owner.setTier("free");
                owner.setClerkUserId(USER); owner.setStripeCustomerId("cus_pass");
                if ("existing_member".equals(scenario)) {
                    owner.setPlanCode("basic_monthly"); owner.setTier("basic"); owner.setStatus("active");
                    owner.setStripeSubscriptionId("sub_active");
                }
                lenient().when(userSubscriptionMapper.selectByUserForUpdate(USER)).thenReturn(owner);
                var plan = new SubscriptionPlanEntity(); plan.setTier("pro"); plan.setPlanCode(product); plan.setTrialDays(7);
                lenient().when(subscriptionPlanMapper.selectOne(any(Wrapper.class))).thenReturn(plan);
                lenient().when(rechargeOrderMapper.selectOne(any(Wrapper.class))).thenReturn(order);
                lenient().when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
                if ("existing_pass".equals(scenario)) when(studyPassMapper.selectList(any())).thenReturn(List.of(pass));
                if (!disputed || during) doReturn(new com.stripe.model.Customer()).when(domain).updateStripeCustomer(any(),any());
            }
        }
        if (disputed && !scenario.startsWith("existing_")) {
            var row = new StripeWebhookEventEntity(); row.setEventId("evt_dispute_b63");
            row.setEventType("charge.dispute.created"); row.setStatus("received"); row.setObjectId("dp_b63");
            row.setPayloadJson("""
                    {"id":"evt_dispute_b63","type":"charge.dispute.created","data":{"object":{"id":"dp_b63",
                    "object":"dispute","status":"needs_response","charge":"ch_b63","payment_intent":"pi_in_b63",
                    "currency":"usd","amount":%d}}}
                    """.formatted(amount));
            var dispute = com.stripe.net.ApiResource.GSON.fromJson(com.google.gson.JsonParser.parseString(row.getPayloadJson())
                    .getAsJsonObject().getAsJsonObject("data").get("object"), com.stripe.model.Dispute.class);
            var charge = new com.stripe.model.Charge(); charge.setId("ch_b63"); charge.setStatus("succeeded");
            charge.setCustomer("cus_pass"); charge.setCurrency("usd"); charge.setAmount(amount); charge.setAmountCaptured(amount);
            charge.setPaid(true); charge.setCaptured(true); charge.setRefunded(false); charge.setAmountRefunded(0L);
            charge.setPaymentIntent("pi_in_b63"); charge.setDisputed(true); if (study) charge.setInvoice("in_b63");
            if (during) {
                var calls = new java.util.concurrent.atomic.AtomicInteger();
                when(inbox.invoiceDisputes("pi_in_b63")).thenAnswer(invocation ->
                        calls.incrementAndGet() >= (study ? 4 : 3) ? List.of(row) : List.of());
            } else if ("local".equals(scenario)) {
                when(inbox.invoiceDisputes("pi_in_b63")).thenReturn(List.of(row));
            } else {
                dispute.setStatus(scenario);
                when(gateway.paymentDisputes("pi_in_b63")).thenReturn(List.of(dispute));
            }
            lenient().when(gateway.readDispute("dp_b63")).thenReturn(dispute);
            lenient().when(gateway.readCharge("ch_b63")).thenReturn(charge);
            if (study) lenient().when(gateway.readInvoiceHeader("in_b63")).thenReturn(invoice);
        }
        String obj = checkout ? """
            {"object":"checkout.session","id":"cs_b63","customer":"cus_pass","status":"complete",
             "client_reference_id":"%s","payment_status":"paid","amount_total":%d,"currency":"usd",%s
             "metadata":{"purchase_type":"%s","clerk_user_id":"%s","pass_code":"%s","plan_code":"%s"}}
            """.formatted(USER,amount,study ? """
                "mode":"subscription","subscription":"sub_pass","invoice":"in_b63",
                """ : """
                "mode":"payment","payment_intent":"pi_in_b63",
                """,product,USER,PASS_CODE,product) : "invoice_payment.paid".equals(type) ? """
            {"object":"invoice_payment","id":"ip_b63","invoice":"in_b63","status":"paid","amount_paid":99,
             "currency":"usd","payment":{"type":"payment_intent","payment_intent":"pi_in_b63"}}
            """ : """
            {"object":"invoice","id":"in_b63","customer":"cus_pass","subscription":"sub_pass","status":"paid",
             "amount_paid":99,"currency":"usd","payment_intent":"pi_in_b63","paid":true}
            """;
        String json = """
            {"id":"evt_paid_b63","object":"event","api_version":"2023-10-16","type":"%s","data":{"object":%s}}
            """.formatted(type,obj);
        var event = com.stripe.net.ApiResource.GSON.fromJson(json, com.stripe.model.Event.class);
        var received = new StripeWebhookEventEntity(); received.setEventId(event.getId()); received.setEventType(type);
        received.setAttemptCount(0); received.setStatus("received"); received.setPayloadJson(json);
        var processing = new StripeWebhookEventEntity(); processing.setEventId(event.getId()); processing.setEventType(type);
        processing.setAttemptCount(1); processing.setStatus("processing"); processing.setPayloadJson(json);
        lenient().when(inbox.selectById(event.getId())).thenReturn(null,received,processing);
        var states = new java.util.ArrayList<Object>();
        lenient().when(inbox.update(isNull(), any())).thenAnswer(call -> {
            LambdaUpdateWrapper<?> w=call.getArgument(1); states.addAll(w.getParamNameValuePairs().values()); return 1;
        });
        assertTrue(handler.supports(event));
        assertEquals(!disputed, handler.process(event), states.toString());
        if (!checkout) {
            assertTrue(states.contains("review_required"));
            assertTrue(states.toString().contains("Invoice held for dispute: in_b63/pi_in_b63/dp_b63"), states.toString());
            verifyNoInteractions(studyPassMapper, planQuotaService);
            return;
        }
        if (disputed) {
            assertTrue(states.contains("review_required"), states.toString());
            verify(tx, never()).commit(any());
            if (during) {
                verify(tx, org.mockito.Mockito.atLeastOnce()).rollback(status);
                if (study) verify(studyPassMapper).updateById(pass);
                else verify(planQuotaService).resetFromPaidInvoice(eq(USER),eq("pi_in_b63"),eq(product),any(),any(),
                        eq("cs_b63"),eq(product));
            } else {
                verifyNoInteractions(planQuotaService);
                assertEquals("pending", pass.getStatus());
            }
            return;
        }
        assertTrue(states.contains("succeeded"));
        verify(tx).commit(status);
        verify(gateway).paymentDisputes("pi_in_b63");
        if (study) {
            verify(tx).rollback(status);
            verify(gateway).hasPaymentRefund("pi_in_b63");
            assertEquals("completed",order.getStatus()); assertEquals("pi_in_b63",order.getStripePaymentIntentId());
            verify(studyPassMapper).updateById(pass);
            assertEquals("active",pass.getStatus()); assertEquals("in_b63",pass.getLastPaidInvoiceId());
            assertTrue(pass.getExpiresAt().isAfter(LocalDateTime.now().plusDays(28)));
        } else {
            verify(planQuotaService).resetFromPaidInvoice(eq(USER),eq("pi_in_b63"),eq(product),any(),any(),
                    eq("cs_b63"),eq(product));
            var update = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(rechargeOrderMapper).update(isNull(),update.capture());
            assertTrue(update.getValue().getParamNameValuePairs().containsValue("completed"));
        }
    }

}
