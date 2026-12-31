package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;
import com.stripe.Stripe;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.checkout.Session;
import com.stripe.model.Charge;
import com.stripe.model.Event;
import com.stripe.model.Invoice;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionSchedule;
import com.stripe.param.SubscriptionUpdateParams;
import com.studyagent.infra.entity.AddonPackageDefEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.StripeWebhookEventEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.StripeWebhookEventMapper;
import com.studyagent.infra.mapper.SubscriptionPlanMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingQuotaGateway;
import com.studyagent.service.domain.billing.BillingReviewNotifyRequest;
import com.studyagent.service.domain.billing.BillingRobotNotifyGateway;
import com.studyagent.service.domain.billing.IntroTrialPlans;
import com.studyagent.service.domain.quota.AddonGrantSnapshot;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class StripeBillingWebhookServiceTest {
    @BeforeAll
    static void initTableInfo() {
        MybatisPlusTableInfoTestHelper.initTableInfo(RechargeOrderEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(UserSubscriptionEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(StripeWebhookEventEntity.class);
        MybatisPlusTableInfoTestHelper.initTableInfo(SubscriptionPlanEntity.class);
    }

    @Mock
    private StripeWebhookEventMapper webhookEventMapper;
    @Mock
    private UserSubscriptionMapper userSubscriptionMapper;
    @Mock
    private SubscriptionPlanMapper subscriptionPlanMapper;
    @Mock
    private AddonPackageDefMapper addonPackageDefMapper;
    @Mock
    private RechargeOrderMapper rechargeOrderMapper;
    @Mock
    private AnalyticsService analyticsService;
    @Mock
    private BillingQuotaGateway billingQuotaGateway;
    @Mock
    private ObjectProvider<BillingQuotaGateway> quotaGatewayProvider;
    @Mock
    private ObjectProvider<BillingRobotNotifyGateway> billingRobotNotifyGatewayProvider;
    @Mock
    private ObjectProvider<BillingDomainService> billingDomainServiceProvider;
    @Mock
    private PlatformTransactionManager transactionManager;
    @Mock
    private TransactionStatus transactionStatus;

    /** 空目录 fixture：区反查永远 miss，全部走 legacy 路径，基线用例不受影响。 */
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

    @Test
    void unpaidStudyPassNeverGrantsEntitlement() throws Exception {
        Session session = new Session();
        session.setId("cs_study");
        session.setPaymentStatus("unpaid");
        session.setMetadata(Map.of("purchase_type", "study_pass", "clerk_user_id", "user_1", "pass_code", "study_pass_30d"));
        invokeHandleCheckoutCompleted(service(), session);
        verify(billingDomainServiceProvider, never()).getIfAvailable();
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void duplicateStudyPassPaymentRefundsWithoutMarkingCompleted() throws Exception {
        BillingDomainService domain = org.mockito.Mockito.mock(BillingDomainService.class);
        when(billingDomainServiceProvider.getIfAvailable()).thenReturn(domain);
        when(domain.fulfillStudyPassPayment("user_1", "study_pass_30d", "cs_study", "pi_study"))
                .thenReturn(false);
        StripeBillingWebhookService handler = org.mockito.Mockito.spy(service());
        var passOrder = new RechargeOrderEntity();
        passOrder.setOrderType("study_pass"); passOrder.setStatus("pending");
        passOrder.setPackageCode("study_pass_30d"); passOrder.setClerkUserId("user_1");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(passOrder);
        org.mockito.Mockito.doReturn(true).when(handler).unrefundedPayment("pi_study","usd",99L);
        org.mockito.Mockito.doReturn(confirmedRefund("pi_study",99L)).when(handler).createCheckoutRefund(
                "pi_study","cs_study","study-pass-refund");
        Session session = new Session();
        session.setId("cs_study");
        session.setPaymentStatus("paid");
        session.setPaymentIntent("pi_study");
        session.setAmountTotal(99L);
        session.setCurrency("usd");
        session.setMetadata(Map.of("purchase_type", "study_pass", "clerk_user_id", "user_1", "pass_code", "study_pass_30d"));
        List<Object> updates = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updates.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        invokeHandleCheckoutCompleted(handler, session);
        verify(handler).createCheckoutRefund("pi_study","cs_study","study-pass-refund");
        assertTrue(updates.contains("refunded"));
        assertFalse(updates.contains("completed"));
    }

    @Test
    void recurringStudyCheckoutDelegatesInvoiceWithoutLegacyOrQuotaFulfillment() throws Exception {
        var domain = org.mockito.Mockito.mock(BillingDomainService.class);
        when(billingDomainServiceProvider.getIfAvailable()).thenReturn(domain);
        when(domain.syncStudyPassSubscription("sub_pass", "in_pass")).thenReturn(true);
        var session = new Session(); session.setId("cs_pass"); session.setPaymentStatus("paid");
        session.setSubscription("sub_pass"); session.setInvoice("in_pass");
        session.setMetadata(Map.of("purchase_type", "study_pass", "clerk_user_id", "user_1", "pass_code", "pass"));
        invokeHandleCheckoutCompleted(service(), session);
        verify(domain).syncStudyPassSubscription("sub_pass", "in_pass");
        verify(domain, never()).fulfillStudyPassPayment(any(), any(), any(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway, userSubscriptionMapper);
    }

    @Test
    void passInvoiceIsRoutedBeforeMembershipPlanAndQuotaResolution() throws Exception {
        var domain = org.mockito.Mockito.mock(BillingDomainService.class);
        when(billingDomainServiceProvider.getIfAvailable()).thenReturn(domain);
        when(domain.syncStudyPassSubscription("sub_pass", "in_pass")).thenReturn(true);
        var sub = new Subscription(); sub.setId("sub_pass"); sub.setMetadata(Map.of("purchase_type", "study_pass"));
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doReturn(sub).when(handler).retrieveStripeSubscription("sub_pass");
        var invoice = new Invoice(); invoice.setId("in_pass"); invoice.setSubscription("sub_pass");
        invokeHandleInvoicePaid(handler, invoice, "sub_pass", 100L);
        verify(domain).syncStudyPassSubscription("sub_pass", "in_pass");
        verify(userSubscriptionMapper).selectByStripeSubscriptionId("sub_pass");
        org.mockito.Mockito.verifyNoMoreInteractions(userSubscriptionMapper);
        org.mockito.Mockito.verifyNoInteractions(subscriptionPlanMapper, billingQuotaGateway);
    }

    @Test
    void supportsSubscriptionLifecycleEvents() {
        Event event = event("invoice.paid", "invoice", null);
        assertTrue(service().supports(event));
    }

    @Test
    void receiveStoresRawPayloadForInternalRetry() throws Exception {
        Event event = event("customer.subscription.updated", "subscription", null);

        var method = StripeBillingWebhookService.class.getDeclaredMethod("receive", Event.class);
        method.setAccessible(true);
        method.invoke(service(), event);

        ArgumentCaptor<StripeWebhookEventEntity> captor =
                ArgumentCaptor.forClass(StripeWebhookEventEntity.class);
        verify(webhookEventMapper).insert(captor.capture());
        assertTrue(captor.getValue().getPayloadJson().contains("customer.subscription.updated"));
        assertNull(captor.getValue().getNextRetryAt());
    }

    @Test
    void webhookRetryBackoffIsBounded() {
        LocalDateTime failedAt = LocalDateTime.parse("2026-07-15T10:00:00");

        assertEquals(failedAt.plusMinutes(1),
                StripeBillingWebhookService.calculateNextRetryAt(failedAt, 1));
        assertEquals(failedAt.plusMinutes(60),
                StripeBillingWebhookService.calculateNextRetryAt(failedAt, 20));
    }

    @Test
    void duplicatePaymentIntentCannotSelectAnArbitraryOrderForRefund() {
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(new RechargeOrderEntity(), new RechargeOrderEntity()));
        assertReviewRequired(reversalEvent("evt_duplicate_refund", "charge.refunded", "charge",
                "\"payment_intent\":\"pi_duplicate\",\"amount\":9900,\"amount_refunded\":9900,\"refunded\":true"));
        org.mockito.Mockito.verifyNoInteractions(userSubscriptionMapper, billingQuotaGateway);
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void unmappedRefundEventRequiresReviewWithoutRetryFailure() {
        Event event = reversalEvent(
                "evt_unmapped_refund",
                "charge.refunded",
                "charge",
                "\"payment_intent\":\"pi_external\",\"amount\":9900,"
                        + "\"amount_refunded\":9900,\"refunded\":true");
        when(billingRobotNotifyGatewayProvider.getIfAvailable())
                .thenReturn(org.mockito.Mockito.mock(BillingRobotNotifyGateway.class));

        assertReviewRequired(event);

        verify(billingRobotNotifyGatewayProvider.getIfAvailable())
                .notifyBillingReviewRequired(any());
    }

    @Test
    void unmappedDisputeEventRequiresReviewWithoutRetryFailure() {
        Event event = reversalEvent(
                "evt_unmapped_dispute",
                "charge.dispute.created",
                "dispute",
                "\"payment_intent\":\"pi_external\",\"charge\":\"ch_external\","
                        + "\"amount\":9900,\"status\":\"needs_response\"");

        assertReviewRequired(event);
    }

    @Test
    void unmappedCreditNoteEventRequiresReviewWithoutRetryFailure() {
        Event event = reversalEvent(
                "evt_unmapped_credit_note",
                "credit_note.created",
                "credit_note",
                "\"invoice\":\"in_external\",\"status\":\"issued\"");

        assertReviewRequired(event);
    }

    @Test
    void matchedCreditNoteMarksOrderForReviewAndSendsAlert() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(41L);
        order.setOrderType("subscription_renewal");
        order.setStripeInvoiceId("in_credit_note");
        order.setStatus("completed");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        BillingRobotNotifyGateway notifyGateway =
                org.mockito.Mockito.mock(BillingRobotNotifyGateway.class);
        when(billingRobotNotifyGatewayProvider.getIfAvailable()).thenReturn(notifyGateway);
        Event event = reversalEvent(
                "evt_matched_credit_note",
                "credit_note.created",
                "credit_note",
                "\"invoice\":\"in_credit_note\",\"status\":\"issued\"");

        invokeHandle(service(), event);

        verify(rechargeOrderMapper).update(isNull(), any());
        ArgumentCaptor<BillingReviewNotifyRequest> notification =
                ArgumentCaptor.forClass(BillingReviewNotifyRequest.class);
        verify(notifyGateway).notifyBillingReviewRequired(notification.capture());
        assertEquals("evt_matched_credit_note", notification.getValue().getStripeEventId());
        assertEquals("review_required", notification.getValue().getStatus());
        assertEquals("obj_external", notification.getValue().getObjectId());
    }

    @Test
    void retryWorkerDoesNotCountEventThatWasNotClaimed() {
        Event event = event("invoice.paid", "invoice", null);
        StripeWebhookEventEntity due = webhookEvent(event, "failed");
        when(webhookEventMapper.selectList(any())).thenReturn(List.of(due));
        when(webhookEventMapper.update(isNull(), any())).thenReturn(0);

        assertEquals(0, service().retryDueEvents(10));
    }

    @Test
    void retryWorkerSelectsFailedAndStaleReceivedOrProcessingEvents() {
        when(webhookEventMapper.selectList(any())).thenReturn(List.of());

        assertEquals(0, service().retryDueEvents(10));

        ArgumentCaptor<Wrapper> queryCaptor = ArgumentCaptor.forClass(Wrapper.class);
        verify(webhookEventMapper).selectList(queryCaptor.capture());
        LambdaQueryWrapper<?> query = (LambdaQueryWrapper<?>) queryCaptor.getValue();
        String sql = query.getCustomSqlSegment();
        List<Object> values = new ArrayList<>(query.getParamNameValuePairs().values());
        assertTrue(values.contains("failed"));
        assertTrue(values.contains("received"));
        assertTrue(values.contains("processing"));
        assertTrue(sql.contains("next_retry_at"));
        assertTrue(sql.contains("received_at"));
        assertTrue(sql.contains("processing_started_at"));
    }

    @Test
    void staleProcessingClaimComparesOriginalProcessingTimestamp() throws Exception {
        Event event = event("invoice.paid", "invoice", null);
        StripeWebhookEventEntity stale = webhookEvent(event, "processing");
        stale.setProcessingStartedAt(LocalDateTime.now().minusMinutes(10));
        when(webhookEventMapper.update(isNull(), any())).thenReturn(1);

        assertTrue(invokeClaim(service(), stale));

        ArgumentCaptor<LambdaUpdateWrapper<StripeWebhookEventEntity>> updateCaptor =
                ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(webhookEventMapper).update(isNull(), updateCaptor.capture());
        assertTrue(updateCaptor.getValue().getSqlSegment().contains("processing_started_at"));
    }

    @Test
    void supportsInvoicePaymentSucceededEvents() {
        Event event = event("invoice.payment_succeeded", "invoice", null);
        assertTrue(service().supports(event));
    }

    @Test
    void supportsInvoicePaymentPaidEvents() {
        Event event = event("invoice_payment.paid", "invoice_payment", null);
        assertTrue(service().supports(event));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"refund.created","refund.updated","refund.failed","charge.refund.updated"})
    void acceptsRefundProgressForRecovery(String type) {
        assertTrue(service().supports(event(type, "refund", null)));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"open", "partial", "unpaid", "missing", "wrong_invoice"})
    void invoicePaymentRequiresTheSettledOriginalInvoice(String scenario) throws Exception {
        var handler = org.mockito.Mockito.spy(service());
        var paid = new Invoice();
        paid.setId("in_due");
        paid.setSubscription("sub_due");
        org.mockito.Mockito.lenient().doThrow(new AssertionError("Subscription read before settlement"))
                .when(handler).retrieveStripeSubscription(any());
        paid.setPaymentIntent("pi_paid");
        paid.setStatus("paid");
        paid.setPaid(true);
        switch (scenario) {
            case "open" -> { paid.setStatus("open"); paid.setAmountPaid(0L); }
            case "partial" -> paid.setAmountRemaining(500L);
            case "unpaid" -> paid.setPaid(false);
            case "missing" -> paid.setStatus(null);
            case "wrong_invoice" -> paid.setId("in_other");
        }
        var gateway = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.mockito.Mockito.when(gateway.readInvoiceHeader("in_due")).thenReturn(paid);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "refundGateway", gateway);
        var event = reversalEvent("evt_one_payment", "invoice_payment.paid", "invoice_payment", "\"invoice\":\"in_due\"");
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        var states = prepareRoutedInbox(event);
        try (var stripe = org.mockito.Mockito.mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve("in_due")).thenReturn(paid);
            if ("wrong_invoice".equals(scenario)) {
                assertFalse(handler.process(event));
                assertTrue(states.contains("review_required"));
            } else {
                var ex = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> handler.process(event));
                assertTrue(ex.getMessage().contains("in_due"));
                assertTrue(states.contains("failed"));
            }
        }
        if ("wrong_invoice".equals(scenario)) {
            verify(transactionManager, never()).getTransaction(any());
        } else {
            verify(transactionManager).rollback(transactionStatus);
        }
        verify(handler, never()).retrieveStripeSubscription(any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void chargeRefundedAdjustsAddonGrantFromCumulativeRefund() throws Exception {
        RechargeOrderEntity order = addonOrder("cs_refunded");
        order.setStripePaymentIntentId("pi_refunded");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        String json = """
                {
                  "id":"evt_charge_refunded",
                  "object":"event",
                  "created":1781696510,
                  "api_version":"2023-10-16",
                  "type":"charge.refunded",
                  "data":{"object":{
                    "id":"ch_refunded",
                    "object":"charge",
                    "payment_intent":"pi_refunded",
                    "amount":9900,
                    "amount_refunded":9900,
                    "refunded":true
                  }}
                }
                """;
        Event event = com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);

        assertTrue(service().supports(event));
        invokeHandle(service(), event);

        verify(billingQuotaGateway).adjustAddonForRefund(
                "pi_refunded", "charge:ch_refunded:9900", 9900L, 9900L);
        verify(rechargeOrderMapper).update(isNull(), any());
    }

    @Test
    void disputeCreatedFreezesAddonGrant() throws Exception {
        RechargeOrderEntity order = addonOrder("cs_disputed");
        order.setStripePaymentIntentId("pi_disputed");
        order.setStatus("completed");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        String json = """
                {
                  "id":"evt_dispute_created",
                  "object":"event",
                  "created":1781696510,
                  "api_version":"2023-10-16",
                  "type":"charge.dispute.created",
                  "data":{"object":{
                    "id":"dp_1",
                    "object":"dispute",
                    "payment_intent":"pi_disputed",
                    "charge":"ch_disputed",
                    "amount":9900,
                    "status":"needs_response"
                  }}
                }
                """;
        Event event = com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);

        assertTrue(service().supports(event));
        invokeHandle(service(), event);

        verify(billingQuotaGateway).freezeAddonForDispute("pi_disputed", "dp_1");
        verify(rechargeOrderMapper).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"won_then_created","older_grant","refunded","review_required","other_dispute","credit_refunded","credit_disputed","refund_before_won"})
    void financialCallbacksCannotOverwriteProtectedReceipts(String scenario) {
        var order = new RechargeOrderEntity();
        order.setId(123L);
        order.setOrderType("subscription_renewal");
        order.setClerkUserId("user_1");
        order.setStripeSubscriptionId("sub_disputed");
        order.setStripeInvoiceId("in_first");
        order.setStripePaymentIntentId("pi_first");
        order.setPlanCode("plus_monthly");
        order.setStatus(switch (scenario) {
            case "refunded", "credit_refunded" -> "refunded";
            case "review_required" -> "review_required";
            case "credit_disputed", "other_dispute", "refund_before_won" -> "disputed";
            default -> "completed";
        });
        if ("won_then_created".equals(scenario)) order.setFailureReason("dispute_won:obj_external");
        if ("other_dispute".equals(scenario)) order.setFailureReason("charge.dispute.created:dp_other");
        if ("refund_before_won".equals(scenario)) {
            order.setFailureReason("charge.dispute.created:obj_external");
            org.mockito.Mockito.lenient().when(webhookEventMapper.hasInvoiceRefund("in_first","pi_first")).thenReturn(true);
        }
        var current = activeSubscription();
        current.setId(111L);
        current.setPlanCode("plus_monthly");
        current.setStripeSubscriptionId("sub_disputed");
        var mocks = org.mockito.Mockito.lenient();
        mocks.when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        mocks.when(rechargeOrderMapper.selectCurrentGrantInvoiceId("user_1","sub_disputed"))
                .thenReturn("older_grant".equals(scenario) ? "in_later" : "in_first");
        mocks.when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        mocks.when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        mocks.when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        boolean freeze = "older_grant".equals(scenario) || "won_then_created".equals(scenario);
        var event = scenario.startsWith("credit_")
                ? reversalEvent("evt_cn","credit_note.updated","credit_note","\"invoice\":\"in_first\"")
                : reversalEvent("evt_dp",freeze ? "charge.dispute.created" : "charge.dispute.closed","dispute",
                    "\"charge\":\"ch_first\",\"payment_intent\":\"pi_first\",\"status\":\""+(freeze?"needs_response":"won")+"\"");
        var failure = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandle(service(),event));
        assertEquals("ReviewRequiredException", failure.getCause().getClass().getSimpleName());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        verify(userSubscriptionMapper,org.mockito.Mockito.never()).update(isNull(),any());
        verify(rechargeOrderMapper,org.mockito.Mockito.never()).update(isNull(),any());
    }

    @Test
    void secondVerifiedWinForSameDisputeIsIdempotent() throws Exception {
        var order = addonOrder("cs_won");
        order.setStatus("completed");
        order.setFailureReason("dispute_won:obj_external");
        order.setStripePaymentIntentId("pi_won");
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        invokeHandle(service(), reversalEvent("evt_reinstated", "charge.dispute.funds_reinstated", "dispute",
                "\"charge\":\"ch_won\",\"payment_intent\":\"pi_won\",\"status\":\"won\""));
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        verify(rechargeOrderMapper,never()).update(isNull(),any());
    }

    @Test
    void subscriptionDisputeFreezesPaidAccessAndAddons() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(78L);
        order.setOrderType("subscription_renewal");
        order.setClerkUserId("user_1");
        order.setStripePaymentIntentId("pi_subscription_dispute");
        order.setStatus("completed");
        order.setPlanCode("plus_monthly");
        order.setStripeInvoiceId("in_current");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(rechargeOrderMapper.selectCurrentGrantInvoiceId("user_1","sub_disputed")).thenReturn("in_current");
        order.setStripeSubscriptionId("sub_disputed");
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));

        UserSubscriptionEntity current = activeSubscription();
        current.setId(89L);
        current.setPlanCode("plus_monthly");
        current.setStripeSubscriptionId("sub_disputed");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        List<Object> subscriptionUpdateValues = new ArrayList<>();
        when(userSubscriptionMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            subscriptionUpdateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        Event event = reversalEvent(
                "evt_subscription_dispute",
                "charge.dispute.created",
                "dispute",
                "\"payment_intent\":\"pi_subscription_dispute\","
                        + "\"charge\":\"ch_subscription_dispute\","
                        + "\"amount\":1999,\"status\":\"needs_response\"");

        invokeHandle(service(), event);

        assertTrue(subscriptionUpdateValues.contains("unpaid"));
        verify(billingQuotaGateway).pauseAddons(
                "user_1",
                "sub_disputed",
                "dispute:obj_external:pause-addons");
        verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
    }

    @Test
    void subscriptionDisputeWonRestoresAuthoritativeAccessAndAddons() throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(79L);
        order.setOrderType("subscription_renewal");
        order.setStatus("disputed");
        order.setClerkUserId("user_1");
        order.setStripePaymentIntentId("pi_subscription_dispute_won");
        order.setPlanCode("plus_monthly");
        order.setFailureReason("charge.dispute.created:obj_external");
        when(rechargeOrderMapper.selectCurrentGrantInvoiceId("user_1","sub_disputed")).thenReturn("in_paid_during_dispute");
        order.setStripeInvoiceId("in_paid_during_dispute");
        order.setStripeSubscriptionId("sub_disputed");
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);

        UserSubscriptionEntity current = activeSubscription();
        current.setId(90L);
        current.setPlanCode("plus_monthly");
        current.setStripeCustomerId("cus_disputed");
        current.setStatus("unpaid");
        current.setStripeSubscriptionId("sub_disputed");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_monthly");
        plan.setTier("plus");
        plan.setStripePriceId("price_plus");
        plan.setBillingInterval("month");
        Subscription authoritative = new Subscription();
        authoritative.setCurrency("usd");
        authoritative.setId("sub_disputed");
        authoritative.setCustomer("cus_disputed");
        authoritative.setStatus("active");
        authoritative.setMetadata(Map.of("clerk_user_id", "user_1"));
        authoritative.setLatestInvoice("in_paid_during_dispute");
        authoritative.setCurrentPeriodStart(1782864000L);
        authoritative.setCurrentPeriodEnd(1785542400L);
        SubscriptionItem item = new SubscriptionItem();
        Price price = new Price();
        price.setId("price_plus");
        item.setPrice(price);
        authoritative.setItems(new com.stripe.model.SubscriptionItemCollection());
        authoritative.getItems().setData(List.of(item));

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return authoritative;
            }

            @Override
            Invoice retrieveStripeInvoice(String invoiceId) {
                Invoice invoice = new Invoice();
                invoice.setId(invoiceId);
                invoice.setStatus("paid");
                invoice.setPaid(true);
                invoice.setSubscription("sub_disputed");
                return invoice;
            }
        };
        Event event = reversalEvent(
                "evt_subscription_dispute_won",
                "charge.dispute.closed",
                "dispute",
                "\"payment_intent\":\"pi_subscription_dispute_won\","
                        + "\"charge\":\"ch_subscription_dispute_won\","
                        + "\"amount\":1999,\"status\":\"won\"");

        invokeHandle(service, event);

        verify(userSubscriptionMapper, org.mockito.Mockito.atLeastOnce())
                .selectByUserForUpdate("user_1");
        verify(userSubscriptionMapper).update(isNull(), any());
        verify(billingQuotaGateway, never()).resetFromPaidInvoice(
                any(), any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway).resumeEligibleAddons(
                "user_1",
                "sub_disputed",
                "dispute:obj_external:resume-addons");
    }

    @Test
    void annualReplayAfterLocalRollbackMustNotRefundAppliedSwitch() {
        var h = annualTransferFixture("valid");
        var original = h.order.getBizContext();
        var db = new org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder()
                .generateUniqueName(true)
                .setType(org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType.H2)
                .build();
        try {
            var jdbc = new org.springframework.jdbc.core.JdbcTemplate(db);
            jdbc.execute("create table upgrade_op (context varchar(16000))");
            jdbc.update("insert into upgrade_op values (?)", original);
            org.springframework.test.util.ReflectionTestUtils.setField(h.service, "transactionManager",
                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(db));
            org.springframework.test.util.ReflectionTestUtils.setField(h.service, "webhookRetryMaxAttempts", 8);
            var event = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_a","type":"checkout.session.completed","object":"event","created":1781696510,
                     "api_version":"2023-10-16","data":{"object":{"id":"cs_pro","object":"checkout.session",
                     "payment_status":"paid","payment_intent":"pi_pro","metadata":{"purchase_type":"subscription_upgrade_manual",
                     "clerk_user_id":"user_1","upgrade_order_no":"RO_PRO_PAID"}}}}
                    """, Event.class);
            var evt = webhookEvent(event, "received");
            when(webhookEventMapper.selectById("evt_a")).thenReturn(evt);
            when(webhookEventMapper.update(isNull(), any())).thenReturn(1);
            when(rechargeOrderMapper.selectOne(any())).thenReturn(h.order);
            // Back the snapshot write with a real transaction. Stripe state is outside it.
            org.mockito.Mockito.doAnswer(invocation -> {
                LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
                wrapper.getSqlSet();
                wrapper.getSqlSegment();
                for (var value : wrapper.getParamNameValuePairs().values()) {
                    h.updateValues.add(value);
                    if (value instanceof String json && json.contains("paid_annual_upgrade_start")) {
                        jdbc.update("update upgrade_op set context = ?", json);
                    }
                }
                return 1;
            }).when(rechargeOrderMapper).update(isNull(), any());
            h.order.setStatus("checkout_created");
            org.mockito.Mockito.doThrow(new RuntimeException("quota storage outage")).when(h.billingQuotaGateway)
                    .grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
            org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () -> h.service.process(event));
            assertTrue(h.switched.get());
            assertTrue(h.order.getBizContext().contains("paid_annual_upgrade_start"));
            assertTrue(h.updateValues.contains(h.order.getBizContext()));
            assertEquals(h.order.getOrderNo(), h.switchedSubscription.getMetadata().get("manual_upgrade_order_no"));
            h.order.setBizContext(jdbc.queryForObject("select context from upgrade_op", String.class));
            assertEquals(original, h.order.getBizContext());
            evt.setStatus("failed");
            h.order.setStatus("checkout_created");
            h.subscription.setMetadata(h.switchedSubscription.getMetadata());
            h.subscription.setStatus(h.switchedSubscription.getStatus());
            h.subscription.setItems(h.switchedSubscription.getItems());
            h.subscription.setTrialEnd(h.switchedSubscription.getTrialEnd());
            h.subscription.setCurrentPeriodEnd(h.switchedSubscription.getCurrentPeriodEnd());
            h.subscription.setLatestInvoice("in_pro_zero");
            h.current.setPlanCode("plus_yearly");
            h.current.setStatus("active");
            h.current.setCurrentPeriodStart(h.periodStart);
            h.current.setCurrentPeriodEnd(h.periodEnd);
            var subEvent = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_b","type":"customer.subscription.updated","object":"event","created":1781696520,
                     "api_version":"2023-10-16","data":{"object":{"id":"sub_annual","object":"subscription"}}}
                    """, Event.class);
            when(webhookEventMapper.selectById("evt_b")).thenReturn(webhookEvent(subEvent, "received"));
            var technical = new Invoice();
            technical.setId("in_pro_zero"); technical.setSubscription("sub_annual"); technical.setAmountPaid(0L);
            technical.setTotal(0L); technical.setStatus("paid"); technical.setAmountRemaining(0L);
            var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
            when(refunds.readInvoiceHeader("in_pro_zero")).thenReturn(technical);
            org.springframework.test.util.ReflectionTestUtils.setField(h.service,"refundGateway",refunds);
            h.service.process(subEvent);
            assertEquals("pro_yearly", h.current.getPlanCode());
            h.switched.set(false);
            h.service.process(event);
            assertFalse(h.refunded.get());
            assertFalse(h.switched.get());
            assertTrue(h.updateValues.contains("review_required"));
            verify(h.billingQuotaGateway).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
        } finally {
            db.shutdown();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"review_required", "checkout_created", "switch_failed", "quota_failed"})
    void technicalInvoiceMustNotGrantWhileUpgradeUnderReview(String status) throws Exception {
        var h = new AnnualSwitchHarness();
        h.order.setStatus(status);
        h.subscription.setItems(h.switchedSubscription.getItems());
        h.subscription.setStatus("trialing");
        var metadata = new java.util.HashMap<>(Map.of("clerk_user_id", "user_1",
                "paid_annual_upgrade_start", String.valueOf(h.startEpoch)));
        if (!"review_required".equals(status)) metadata.put("manual_upgrade_order_no", h.order.getOrderNo());
        h.subscription.setMetadata(metadata);
        h.subscription.setTrialEnd(h.endEpoch);
        var invoice = h.invoices.get("in_plus_zero_new");
        invoice.setBillingReason("subscription_update");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(i -> {
            LambdaQueryWrapper<?> q = i.getArgument(0);
            q.getSqlSegment();
            if (!q.getParamNameValuePairs().containsValue("subscription_upgrade_manual")) return null;
            if (!"review_required".equals(status)) assertTrue(q.getParamNameValuePairs().containsValue(h.order.getOrderNo()));
            return h.order;
        });
        invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch);
        verify(h.billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "2024-01-31T02:00, 2024-02-29T02:00",
            "2024-02-29T02:00, 2024-03-29T02:00",
            "2025-01-31T02:00, 2025-02-28T02:00"
    })
    void annualCreditRollsOverWithTheQuotaWindow(LocalDateTime start, LocalDateTime boundary) {
        var h = new AnnualSwitchHarness();
        var zone = java.time.ZoneId.of("Asia/Shanghai");
        var startUtc = LocalDateTime.ofInstant(start.atZone(zone).toInstant(), ZoneOffset.UTC);
        var boundaryUtc = LocalDateTime.ofInstant(boundary.atZone(zone).toInstant(), ZoneOffset.UTC);
        var before = UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, startUtc, startUtc.plusYears(1),
                boundaryUtc.minusSeconds(1), 63159, "in_plus", 56741, zone);
        var after = UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, startUtc, startUtc.plusYears(1),
                boundaryUtc, 63159, "in_plus", 56741, zone);
        assertEquals(11, before.getRemainingAnnualMonthsExcludingCurrent());
        assertEquals(10, after.getRemainingAnnualMonthsExcludingCurrent());
    }

    @Test
    void annualCreditMustFollowQuotaMonthAtUtcMonthEnd() {
        var h = new AnnualSwitchHarness();
        var start = LocalDateTime.of(2026, 4, 30, 18, 0);
        var end = start.plusYears(1);
        var now = LocalDateTime.of(2026, 5, 30, 20, 0);
        var remote = h.subscription;
        remote.setCurrentPeriodStart(start.toEpochSecond(ZoneOffset.UTC));
        remote.setCurrentPeriodEnd(end.toEpochSecond(ZoneOffset.UTC));
        remote.setTrialEnd(remote.getCurrentPeriodEnd());
        remote.setMetadata(Map.of("clerk_user_id", "user_1", "paid_annual_upgrade_start", String.valueOf(remote.getCurrentPeriodStart())));
        h.service.applySubscription(h.current, remote, h.plusPlan, false, false, null, null, now);
        assertEquals(LocalDateTime.of(2026, 6, 1, 2, 0), h.current.getQuotaPeriodEnd());
        var quotaZone = BillingPeriodTimes.quotaZone(h.current, ZoneOffset.UTC);
        var quotaStart = BillingPeriodTimes.utcQuotaStart(h.current, ZoneOffset.UTC);
        var q = UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, quotaStart, end, now,
                63159, "in_plus", 56741, quotaZone);
        assertEquals(11, q.getRemainingAnnualMonthsExcludingCurrent());
        assertEquals(116892, q.getAmountCents());
        var boundary = UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, quotaStart, end,
                LocalDateTime.of(2026, 5, 31, 18, 0), 63159, "in_plus", 56741, quotaZone);
        assertEquals(10, boundary.getRemainingAnnualMonthsExcludingCurrent());
        assertEquals(126884, boundary.getAmountCents());
        var legacy = UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, quotaStart, end, now,
                63159, "in_plus", 56741, ZoneOffset.UTC);
        assertEquals(10, legacy.getRemainingAnnualMonthsExcludingCurrent());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"current", "initial", "old_renewal", "newer_grant", "transferred", "remote_changed", "partial_review", "cancel_committed", "canceled_other_invoice"})
    void fullRefundOfCurrentSubscriptionInvoiceCancelsCurrentSubscription(String scenario) throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(77L);
        order.setOrderType("initial".equals(scenario) ? "subscription_initial" : "subscription_renewal");
        order.setOrderNo("RO_invoice");
        order.setStatus("partial_review".equals(scenario) ? "review_required" : "completed");
        order.setPriceCents(1999);
        order.setCurrency("usd");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_monthly");
        order.setStripePaymentIntentId("pi_subscription_refund");
        order.setStripeSubscriptionId("sub_current");
        order.setStripeInvoiceId("in_current");
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        UserSubscriptionEntity current = activeSubscription();
        current.setId(88L);
        current.setStripeSubscriptionId("sub_current");
        current.setPlanCode("old_renewal".equals(scenario) ? "pro_yearly" : "plus_monthly");
        var start = LocalDateTime.of(2026, 1, 1, 0, 0);
        current.setCurrentPeriodStart(start);
        current.setCurrentPeriodEnd(start.plusMonths(1));
        current.setCurrentPeriodTimeZone("UTC");
        current.setStripeCustomerId("cus_current");
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectCurrentGrantInvoiceId("user_1", "sub_current"))
                .thenReturn("newer_grant".equals(scenario) ? null : "in_current");
        if ("transferred".equals(scenario)) {
            when(rechargeOrderMapper.countOtherTransfers("user_1", "sub_current", "RO_invoice", "in_current"))
                    .thenReturn(1);
        }
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        AtomicBoolean canceledInStripe = new AtomicBoolean(false);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                Subscription subscription = new Subscription();
                subscription.setCurrency("usd");
                subscription.setCustomer("cus_current");
                subscription.setStatus(scenario.startsWith("cancel") ? "canceled" : "active");
                subscription.setCurrentPeriodStart(start.toEpochSecond(ZoneOffset.UTC));
                subscription.setCurrentPeriodEnd(start.plusMonths(1).toEpochSecond(ZoneOffset.UTC));
                var items = new com.stripe.model.SubscriptionItemCollection();
                var item = new SubscriptionItem();
                var price = new com.stripe.model.Price();
                price.setId("price_plus");
                item.setPrice(price);
                items.setData(List.of(item));
                subscription.setItems(items);
                subscription.setId(subscriptionId);
                subscription.setLatestInvoice("canceled_other_invoice".equals(scenario) ? "in_other" : "in_current");
                return subscription;
            }

            @Override
            ResolvedSubscriptionPlan resolveSubscriptionPlan(Subscription subscription) {
                var plan = new SubscriptionPlanEntity();
                plan.setPlanCode("remote_changed".equals(scenario) ? "pro_monthly" : "plus_monthly");
                return ResolvedSubscriptionPlan.legacy(plan);
            }

            @Override
            Subscription cancelStripeSubscription(Subscription subscription) {
                canceledInStripe.set(true);
                subscription.setStatus("canceled");
                return subscription;
            }
        };
        String json = """
                {"id":"evt_subscription_refund","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"charge.refunded","data":{"object":{
                   "id":"ch_subscription_refund","object":"charge",
                   "payment_intent":"pi_subscription_refund","amount":1999,"currency":"usd","customer":"cus_current",
                   "amount_refunded":1999,"refunded":true}}}
                """;

        invokeHandle(service, com.stripe.net.ApiResource.GSON.fromJson(json, Event.class));

        if (!"current".equals(scenario) && !"initial".equals(scenario) && !"cancel_committed".equals(scenario)) {
            assertFalse(canceledInStripe.get());
            org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
            return;
        }
        verify(billingQuotaGateway).clearPlanQuota(
                "user_1", "sub_current", "plus_monthly", "refund:ch_subscription_refund:plan");
        verify(billingQuotaGateway).pauseAddons(
                "user_1", "sub_current", "refund:ch_subscription_refund:addons");
        verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
        verify(userSubscriptionMapper).update(isNull(), any());
        assertEquals(!"cancel_committed".equals(scenario), canceledInStripe.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"current", "old_plus", "old_basic", "missing_target",
            "next_period", "remote_plan", "remote_period", "wrong_customer", "recovery", "auto_refunded",
            "newer_grant", "no_grant", "partial", "remote_currency", "wrong_amount",
            "legacy_failure_first", "legacy_failure_last", "old_with_failure"})
    void fullManualUpgradeRefundRequiresCurrentEntitlement(String scenario) throws Exception {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(78L);
        order.setOrderType("subscription_upgrade_manual");
        order.setClerkUserId("user_1");
        order.setOrderNo("RO_upgrade");
        order.setPlanCode("plus_yearly");
        order.setTargetPlanCode("pro_yearly");
        if ("old_plus".equals(scenario) || "old_with_failure".equals(scenario)) order.setTargetPlanCode("plus_yearly");
        if ("old_basic".equals(scenario)) order.setTargetPlanCode("basic_yearly");
        if ("missing_target".equals(scenario)) order.setTargetPlanCode(null);
        order.setStatus("auto_refunded".equals(scenario) ? "refunded" : "completed");
        order.setPriceCents("wrong_amount".equals(scenario) ? 10000 : 9588);
        order.setCurrency("usd");
        var start = LocalDateTime.of(2026, 1, 1, 0, 0);
        order.setPaidAt(start.plusDays(10));
        order.setUpgradeEffectiveAt(start);
        order.setStripePaymentIntentId("pi_manual_upgrade_refund");
        order.setStripeSubscriptionId("sub_current");
        var failed = legacyFailure(order);
        when(rechargeOrderMapper.selectList(any())).thenReturn(switch (scenario) {
            case "legacy_failure_first", "old_with_failure" -> List.of(failed, order);
            case "legacy_failure_last" -> List.of(order, failed);
            default -> List.of(order);
        });
        UserSubscriptionEntity current = activeSubscription();
        current.setId(89L);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectCurrentUpgradeOrderNo("user_1", "sub_current"))
                .thenReturn("newer_grant".equals(scenario) ? "RO_new" : "no_grant".equals(scenario) ? null : "RO_upgrade");
        current.setStripeSubscriptionId("sub_current");
        current.setPlanCode("pro_yearly");
        current.setStripeCustomerId("cus_current");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart("next_period".equals(scenario) ? start.plusYears(1) : start);
        current.setCurrentPeriodEnd(start.plusYears(1));
        if ("recovery".equals(scenario)) current.setPaymentRecoveryId(99L);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        AtomicBoolean canceledInStripe = new AtomicBoolean(false);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                Subscription subscription = new Subscription();
                subscription.setCurrency("remote_currency".equals(scenario) ? "hkd" : "usd");
                subscription.setCustomer("cus_current");
                subscription.setStatus("trialing");
                subscription.setCurrentPeriodStart(start.toEpochSecond(ZoneOffset.UTC));
                subscription.setCurrentPeriodEnd(start.plusYears(1).toEpochSecond(ZoneOffset.UTC)
                        + ("remote_period".equals(scenario) ? 1 : 0));
                var items = new com.stripe.model.SubscriptionItemCollection();
                var item = new com.stripe.model.SubscriptionItem();
                var price = new com.stripe.model.Price();
                price.setId("price_pro");
                item.setPrice(price);
                items.setData(List.of(item));
                subscription.setItems(items);
                subscription.setId(subscriptionId);
                subscription.setLatestInvoice("in_unrelated");
                return subscription;
            }

            @Override
            ResolvedSubscriptionPlan resolveSubscriptionPlan(Subscription subscription) {
                var plan = new SubscriptionPlanEntity();
                plan.setPlanCode("remote_plan".equals(scenario) ? "plus_yearly" : "pro_yearly");
                return ResolvedSubscriptionPlan.legacy(plan);
            }

            @Override
            Subscription cancelStripeSubscription(Subscription subscription) {
                canceledInStripe.set(true);
                subscription.setStatus("canceled");
                return subscription;
            }
        };
        String json = """
                {"id":"evt_manual_upgrade_refund","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"charge.refunded","data":{"object":{
                   "id":"ch_manual_upgrade_refund","object":"charge",
                   "payment_intent":"pi_manual_upgrade_refund","amount":9588,"currency":"usd","customer":"cus_current",
                   "amount_refunded":9588,"refunded":true}}}
                """;

        if ("partial".equals(scenario)) json = json.replace("amount_refunded\":9588", "amount_refunded\":1000")
                .replace("refunded\":true", "refunded\":false");
        if ("wrong_customer".equals(scenario)) json = json.replace("cus_current", "cus_other");
        invokeHandle(service, com.stripe.net.ApiResource.GSON.fromJson(json, Event.class));

        if (!"current".equals(scenario) && !scenario.startsWith("legacy_failure_")) {
            assertFalse(canceledInStripe.get());
            assertEquals("active", current.getStatus());
            org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
            verify(userSubscriptionMapper, never()).update(isNull(), any());
            if ("auto_refunded".equals(scenario)) {
                verify(rechargeOrderMapper, never()).update(isNull(), any());
            } else {
                var update = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
                verify(rechargeOrderMapper).update(isNull(), update.capture());
                assertTrue(update.getValue().getParamNameValuePairs().containsValue("review_required"));
            }
            return;
        }
        verify(billingQuotaGateway).clearPlanQuota(
                "user_1", "sub_current", "pro_yearly", "refund:ch_manual_upgrade_refund:plan");
        verify(billingQuotaGateway).pauseAddons(
                "user_1", "sub_current", "refund:ch_manual_upgrade_refund:addons");
        verify(userSubscriptionMapper).update(isNull(), any());
        assertTrue(canceledInStripe.get());
    }


    private RechargeOrderEntity legacyFailure(RechargeOrderEntity paid) {
        var failed = new RechargeOrderEntity();
        failed.setOrderNo("RO_855");
        failed.setOrderType("legacy_recharge");
        failed.setStatus("failed");
        failed.setPackageCode("unknown");
        failed.setQuotaAmount(0L);
        failed.setClerkUserId(paid.getClerkUserId());
        failed.setPriceCents(paid.getPriceCents());
        failed.setCurrency(paid.getCurrency());
        failed.setStripePaymentIntentId(paid.getStripePaymentIntentId());
        return failed;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"user", "price", "paid", "invoice", "package", "third"})
    void ambiguousUpgradeRefundStillRequiresReview(String conflict) {
        var order = new RechargeOrderEntity();
        order.setOrderNo("RO_854");
        order.setOrderType("subscription_upgrade_manual");
        order.setStatus("completed");
        order.setPaidAt(LocalDateTime.of(2026, 12, 23, 21, 0));
        order.setClerkUserId("user_1");
        order.setStripePaymentIntentId("pi_retry");
        order.setStripeSubscriptionId("sub_current");
        order.setPriceCents(12017);
        order.setCurrency("sgd");
        var failed = legacyFailure(order);
        switch (conflict) {
            case "user" -> failed.setClerkUserId("other");
            case "price" -> failed.setPriceCents(11000);
            case "paid" -> failed.setPaidAt(order.getPaidAt());
            case "invoice" -> failed.setStripeInvoiceId("in_other");
            case "package" -> failed.setPackageCode("credits_pack");
        }
        when(rechargeOrderMapper.selectList(any())).thenReturn("third".equals(conflict)
                ? List.of(order, failed, new RechargeOrderEntity()) : List.of(order, failed));
        assertReviewRequired(reversalEvent("evt_duplicate_refund", "charge.refunded", "charge",
                "\"payment_intent\":\"pi_retry\",\"amount\":12017,\"currency\":\"sgd\",\"amount_refunded\":12017,\"refunded\":true"));
        org.mockito.Mockito.verifyNoInteractions(userSubscriptionMapper, billingQuotaGateway);
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2023-10-16", "2025-03-31.basil"})
    void lateConfiguredScheduleMustNotReplaceNewSchedule(String version) throws Exception {
        String payload = """
                {"id":"evt_sched","type":"subscription_schedule.updated","object":"event","created":1781696510,
                 "api_version":"%s","data":{"object":{"id":"sched_old","object":"subscription_schedule",
                 "subscription":"sub_current","status":"active","metadata":{"intro_resume_schedule":"sched_old",
                 "change_type":"intro_trial_conversion","pending_plan_code":"pro_monthly"}}}}
                """.formatted(version);
        Event event = com.stripe.net.ApiResource.GSON.fromJson(payload, Event.class);
        var current = activeSubscription();
        current.setId(88L);
        current.setStripeSubscriptionId("sub_current");
        current.setStripeScheduleId("sched_new");
        current.setPendingPlanCode("plus_monthly");
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_current")).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var webhook = org.mockito.Mockito.spy(service());
        var remote = new Subscription();
        remote.setId("sub_current");
        remote.setSchedule("sched_new");
        org.mockito.Mockito.doReturn(remote).when(webhook).retrieveStripeSubscription("sub_current");
        invokeHandle(webhook, event);
        assertEquals("sched_new", current.getStripeScheduleId());
        assertEquals("plus_monthly", current.getPendingPlanCode());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "active", "not_started", "released", "canceled", "aborted", "completed"})
    void scheduleRechecksSubscriptionAfterWaitingForCancellation(String status) throws Exception {
        var before = activeSubscription();
        before.setStripeScheduleId("sched_old");
        var after = activeSubscription();
        after.setStripeSubscriptionId("sub_replacement");
        after.setStripeScheduleId("sched_new");
        after.setPendingPlanCode("plus_monthly");
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_active")).thenReturn(before);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(after);
        var event = new SubscriptionSchedule();
        event.setId("sched_old");
        if ("released".equals(status)) event.setReleasedSubscription("sub_active");
        else event.setSubscription("sub_active");
        event.setStatus(status);

        var webhook = org.mockito.Mockito.spy(service());
        webhook.handleSubscriptionScheduleEvent(event);

        var locks = org.mockito.Mockito.inOrder(userSubscriptionMapper);
        locks.verify(userSubscriptionMapper).selectByStripeSubscriptionId("sub_active");
        locks.verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
        verify(webhook, never()).retrieveStripeSubscription(any());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        assertEquals("sched_new", after.getStripeScheduleId());
        assertEquals("plus_monthly", after.getPendingPlanCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"newRecovery","newCustomer","otherOwner","unchanged"})
    void terminalScheduleRechecksOwnershipAfterRecoveryRouting(String scenario) {
        var before = activeSubscription();
        before.setStripeCustomerId("cus_1");
        var current = activeSubscription();
        current.setId(11L);
        current.setStripeCustomerId("newCustomer".equals(scenario) ? "cus_other" : "cus_1");
        current.setStripeScheduleId("sched_target");
        current.setPendingPlanCode("basic_monthly");
        if ("newRecovery".equals(scenario)) current.setPaymentRecoveryId(9L);
        if ("otherOwner".equals(scenario)) current.setClerkUserId("other");
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_active")).thenReturn(before);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var event = new SubscriptionSchedule();
        event.setId("sched_target");
        event.setCustomer("cus_1");
        event.setSubscription("sub_active");
        event.setStatus("canceled");
        service().handleSubscriptionScheduleEvent(event);
        if ("unchanged".equals(scenario)) {
            assertNull(current.getStripeScheduleId());
            assertNull(current.getPendingPlanCode());
            verify(userSubscriptionMapper).update(isNull(), any());
        } else {
            assertEquals("sched_target", current.getStripeScheduleId());
            assertEquals("basic_monthly", current.getPendingPlanCode());
            verify(userSubscriptionMapper, never()).update(isNull(), any());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"released", "canceled", "aborted", "completed"})
    void terminalScheduleCannotClearDifferentBinding(String status) {
        var current = activeSubscription();
        current.setStripeScheduleId("sched_new");
        current.setPendingPlanCode("basic_monthly");
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_active")).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var old = new SubscriptionSchedule();
        old.setId("sched_old");
        old.setStatus(status);
        old.setReleasedSubscription("sub_active");
        service().handleSubscriptionScheduleEvent(old);
        assertEquals("sched_new", current.getStripeScheduleId());
        assertEquals("basic_monthly", current.getPendingPlanCode());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        old.setId("sched_new");
        service().handleSubscriptionScheduleEvent(old);
        assertNull(current.getStripeScheduleId());
        assertNull(current.getPendingPlanCode());
        verify(userSubscriptionMapper).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void currentScheduleUsesVerifiedTermsInsteadOfTheEventSnapshot(boolean finalPhase) throws Exception {
        var current = activeSubscription();
        current.setStripeScheduleId("sched_old");
        current.setPendingEffectiveAt(LocalDateTime.of(2026, 1, 1, 0, 0));
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_active")).thenReturn(current);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var webhook = org.mockito.Mockito.spy(service());
        var remote = new Subscription();
        remote.setId("sub_active");
        remote.setSchedule("sched_new");
        org.mockito.Mockito.doReturn(remote).when(webhook).retrieveStripeSubscription("sub_active");
        var event = new SubscriptionSchedule();
        event.setId("sched_new");
        event.setStatus("active");
        event.setSubscription("sub_active");
        event.setMetadata(Map.of("pending_plan_code", "pro_monthly"));
        var fresh = new SubscriptionSchedule();
        fresh.setId(event.getId());
        fresh.setStatus("active");
        fresh.setSubscription("sub_active");
        fresh.setMetadata(Map.of("pending_plan_code", "basic_yearly", "change_type", "downgrade"));
        var phase = new SubscriptionSchedule.CurrentPhase();
        var source = new SubscriptionSchedule.Phase();
        source.setEndDate(1803643200L);
        var target = new SubscriptionSchedule.Phase();
        target.setStartDate(1803643200L);
        target.setEndDate(1835179200L);
        fresh.setPhases(List.of(source, target));
        phase.setEndDate(finalPhase ? target.getEndDate() : source.getEndDate());
        fresh.setCurrentPhase(phase);
        org.mockito.Mockito.doReturn(fresh).when(webhook).retrieveStripeSubscriptionSchedule("sched_new");
        if (finalPhase) {
            current.setStripeScheduleId(null);
            current.setPendingEffectiveAt(null);
            webhook.handleSubscriptionScheduleEvent(event);
            verify(userSubscriptionMapper, never()).update(isNull(), any());
            assertNull(current.getPendingEffectiveAt());
            return;
        }
        webhook.handleSubscriptionScheduleEvent(event);
        assertEquals("sched_new", current.getStripeScheduleId());
        assertEquals("basic_yearly", current.getPendingPlanCode());
        assertEquals(LocalDateTime.ofEpochSecond(1803643200L, 0, ZoneOffset.UTC), current.getPendingEffectiveAt());
        verify(userSubscriptionMapper).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void lateTechnicalInvoiceMustNotRewindSecondUpgrade(boolean latestAdvanced) throws Exception {
        var h = new AnnualSwitchHarness();
        h.order.setStatus("completed");
        h.subscription.setItems(h.switchedSubscription.getItems());
        h.subscription.setStatus("trialing");
        h.subscription.setTrialEnd(h.endEpoch);
        h.subscription.setLatestInvoice(latestAdvanced ? "in_pro_zero" : "in_plus_zero_new");
        h.subscription.setMetadata(Map.of("clerk_user_id", "user_1",
                "paid_annual_upgrade_start", String.valueOf(h.startEpoch), "manual_upgrade_order_no", h.order.getOrderNo()));
        h.service.applySubscription(h.current, h.subscription, h.proPlan, false, false, null, null, LocalDateTime.now());
        var invoice = h.invoices.get("in_plus_zero_new");
        invoice.setBillingReason("subscription_update");
        invoice.setPeriodStart(h.startEpoch - 86400L);
        invoice.setPeriodEnd(h.endEpoch - 86400L);
        var lines = new com.stripe.model.InvoiceLineItemCollection();
        var line = new com.stripe.model.InvoiceLineItem();
        var oldPrice = new Price();
        oldPrice.setId("price_plus_yearly");
        line.setPrice(oldPrice);
        var period = new com.stripe.model.InvoiceLineItem.Period();
        period.setStart(h.startEpoch - 86400L);
        period.setEnd(h.endEpoch - 86400L);
        line.setPeriod(period);
        lines.setData(List.of(line));
        invoice.setLines(lines);
        if (!latestAdvanced) {
            when(rechargeOrderMapper.selectOne(any())).thenAnswer(i -> {
                LambdaQueryWrapper<?> q = i.getArgument(0);
                q.getSqlSegment();
                return q.getParamNameValuePairs().containsValue("subscription_upgrade_manual") ? h.order : null;
            });
        }
        invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch - 86400L);
        assertEquals(h.periodEnd, h.current.getCurrentPeriodEnd());
        assertEquals("Asia/Shanghai", h.current.getQuotaPeriodTimeZone());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"live", "snapshot", "parent"})
    void unmatchedMarkedTechnicalInvoiceMustNotGrant(String marker) throws Exception {
        var h = new AnnualSwitchHarness();
        h.subscription.setItems(h.switchedSubscription.getItems());
        h.subscription.setStatus("trialing");
        h.subscription.setTrialEnd(h.endEpoch);
        h.subscription.setMetadata("live".equals(marker)
                ? Map.of("clerk_user_id", "user_1", "manual_upgrade_order_no", "RO_UNKNOWN")
                : Map.of("clerk_user_id", "user_1"));
        String details = """
                "subscription_details":{"subscription":"sub_annual","metadata":{"manual_upgrade_order_no":"RO_UNKNOWN"}}
                """;
        String subscription = "\"subscription\":\"sub_annual\"";
        String binding = switch (marker) {
            case "parent" -> "\"parent\":{" + details + "}";
            case "snapshot" -> subscription + "," + details;
            default -> subscription;
        };
        h.addInvoice("in_pro_zero", 0, 0, "hkd", "sub_annual", null);
        h.subscription.setLatestInvoice("in_pro_zero");
        String version = "parent".equals(marker) ? "2025-03-31.basil" : "2023-10-16";
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_unmatched","object":"event","created":%d,"api_version":"%s","type":"invoice.paid",
                 "data":{"object":{"id":"in_pro_zero","object":"invoice",%s,
                 "billing_reason":"subscription_update","paid":true,"amount_paid":0,"subtotal":0,"total":0}}}
                """.formatted(h.startEpoch, version, binding), Event.class);
        assertReviewRequired(event, h.service);
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"subscription_initial", "subscription_renewal",
            "subscription_intro_trial", "subscription_upgrade", "subscription_upgrade_manual", "concurrent"})
    void latePartialRefundMustNotReopenRefundedRenewal(String variant) throws Exception {
        boolean concurrent = "concurrent".equals(variant);
        var order = new RechargeOrderEntity();
        order.setId(77L);
        order.setStatus(concurrent ? "completed" : "refunded");
        order.setOrderType(concurrent ? "subscription_renewal" : variant);
        order.setStripePaymentIntentId("pi_refund");
        order.setStripeInvoiceId("in_refund");
        order.setStripeSubscriptionId("sub_current");
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_late","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"charge.refunded","data":{"object":{
                   "id":"ch_refund","object":"charge","payment_intent":"pi_refund","amount":1999,
                   "amount_refunded":1000,"refunded":false}}}
                """, Event.class);
        invokeHandle(service(), event);
        if (concurrent) {
            // The read saw completed, but a full refund committed before the conditional update.
            var update = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(rechargeOrderMapper).update(isNull(), update.capture());
            assertTrue(update.getValue().getSqlSegment().contains("status <>"));
            assertTrue(update.getValue().getParamNameValuePairs().containsValue("refunded"));
        } else {
            verify(rechargeOrderMapper, never()).update(isNull(), any());
        }
        verify(billingRobotNotifyGatewayProvider, never()).getIfAvailable();
    }

    @Test
    void delayedTrialResumeMarkerDoesNotRestoreReleasedSchedule() {
        var marker = new SubscriptionSchedule();
        marker.setId("sched_resume");
        marker.setSubscription("sub_current");
        marker.setStatus("active");
        marker.setMetadata(Map.of("intro_resume_schedule", marker.getId()));
        var webhook = service();
        webhook.handleSubscriptionScheduleEvent(marker);
        org.mockito.Mockito.verifyNoInteractions(userSubscriptionMapper);
        marker.setStatus("released");
        marker.setSubscription(null);
        marker.setReleasedSubscription("sub_current");
        webhook.handleSubscriptionScheduleEvent(marker);
        verify(userSubscriptionMapper).selectByStripeSubscriptionId("sub_current");
        verify(userSubscriptionMapper, never()).selectByUserForUpdate(any());
    }

    @Test
    void supportsSubscriptionScheduleEvents() {
        Event event = event("subscription_schedule.updated", "subscription_schedule", null);
        assertTrue(service().supports(event));
    }

    @Test
    void invoicePaidRetriesReuseExistingInvoiceOrderBeforePendingOrder() throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, false);
        var completed = checkoutOrder(140L, "cs_funded", "basic_monthly");
        completed.setStatus("completed");
        completed.setStripeInvoiceId("in_due");
        completed.setStripeSubscriptionId("sub_due");
        var pending = checkoutOrder(141L, "cs_unpaid", "basic_monthly");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            var values = q.getParamNameValuePairs().values();
            if (values.contains("in_due")) return completed;
            return values.contains("subscription_initial") ? pending : null;
        });
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(f.handler(), f.event());
        verify(f.handler(), never()).initialSession(any());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void invoicePaidKeepsPendingOrderWhenInvoiceNotSeenYet() throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, false);
        var pending = checkoutOrder(130L, "cs_funded", "basic_monthly");
        pending.setStripeSubscriptionId("sub_due");
        var session = initialSessionFixture("cs_funded", pending.getPlanCode());
        f.subscription().setMetadata(session.getMetadata());
        org.mockito.Mockito.doReturn(session).when(f.handler()).initialSession("sub_due");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue("cs_funded") ? pending : null;
        });
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(f.handler(), f.event());
        var write = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(rechargeOrderMapper).update(isNull(), write.capture());
        write.getValue().getSqlSegment();
        assertTrue(write.getValue().getParamNameValuePairs().values()
                .containsAll(List.of(130L, "completed", "in_due", "sub_due")));
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void paidInvoiceGrantTypeDistinguishesInitialSubscriptionFromRenewal() {
        Invoice initialInvoice = new Invoice();
        initialInvoice.setBillingReason("subscription_create");
        Invoice renewalInvoice = new Invoice();
        renewalInvoice.setBillingReason("subscription_cycle");

        assertEquals("subscription_initial",
                StripeBillingWebhookService.resolvePaidInvoiceGrantType(initialInvoice, null));
        assertEquals("subscription_renewal",
                StripeBillingWebhookService.resolvePaidInvoiceGrantType(renewalInvoice, null));
    }

    @Test
    void stalePaidEventIsIgnoredAfterSubscriptionWasCanceledLater() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setStatus("canceled");
        existing.setLastSyncedAt(java.time.LocalDateTime.parse("2026-06-27T14:27:48"));

        assertTrue(StripeBillingWebhookService.shouldIgnorePaidInvoiceSync(
                existing,
                "sub_old",
                java.time.LocalDateTime.parse("2026-06-27T14:21:37").toEpochSecond(java.time.ZoneOffset.UTC)));
    }

    @Test
    void subscriptionEventWatermarkRejectsOlderOrDuplicateEventsButNotSameSecondPeers() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setLastStripeEventCreatedAt(200L);
        existing.setLastStripeEventId("evt_newer");

        assertTrue(StripeBillingWebhookService.isStaleSubscriptionEvent(
                existing, 199L, "evt_older_time"));
        assertFalse(StripeBillingWebhookService.isStaleSubscriptionEvent(
                existing, 200L, "evt_earlier_id"));
        assertTrue(StripeBillingWebhookService.isStaleSubscriptionEvent(
                existing, 200L, "evt_newer"));
        assertFalse(StripeBillingWebhookService.isStaleSubscriptionEvent(
                existing, 200L, "evt_z_later_id"));
        assertFalse(StripeBillingWebhookService.isStaleSubscriptionEvent(
                existing, 201L, "evt_later_time"));
    }

    @Test
    void invoiceFailureDoesNotDowngradeWhenStripeSubscriptionIsActive() throws Exception {
        UserSubscriptionEntity existing = activeSubscription();
        existing.setId(91L);
        existing.setStripeSubscriptionId("sub_recovered");
        when(userSubscriptionMapper.selectOne(any())).thenReturn(existing);
        when(userSubscriptionMapper.selectByUserForUpdate(existing.getClerkUserId()))
                .thenReturn(existing);

        Subscription authoritative = new Subscription();
        authoritative.setCurrency("usd");
        authoritative.setId("sub_recovered");
        authoritative.setStatus("active");

        List<Object> updateValues = new ArrayList<>();
        when(userSubscriptionMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return authoritative;
            }
        };
        Invoice invoice = new Invoice();
        invoice.setId("in_old_failure");

        invokeHandleInvoiceFailed(
                service,
                invoice,
                "invoice.payment_failed",
                "sub_recovered",
                200L,
                "evt_old_failure");

        assertFalse(updateValues.contains("past_due"));
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void invoiceFailureDoesNotReleaseOpenSubscriptionDisputeHold() throws Exception {
        UserSubscriptionEntity existing = activeSubscription();
        existing.setId(92L);
        existing.setStatus("unpaid");
        existing.setStripeSubscriptionId("sub_disputed");
        when(userSubscriptionMapper.selectOne(any())).thenReturn(existing);
        when(userSubscriptionMapper.selectByUserForUpdate(existing.getClerkUserId()))
                .thenReturn(existing);

        RechargeOrderEntity disputed = new RechargeOrderEntity();
        disputed.setOrderType("subscription_renewal");
        disputed.setStatus("disputed");
        disputed.setStripeSubscriptionId("sub_disputed");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(disputed);

        Subscription authoritative = new Subscription();
        authoritative.setCurrency("usd");
        authoritative.setId("sub_disputed");
        authoritative.setStatus("past_due");
        List<Object> updateValues = new ArrayList<>();
        when(userSubscriptionMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return authoritative;
            }
        };
        Invoice invoice = new Invoice();
        invoice.setId("in_failure_during_dispute");

        invokeHandleInvoiceFailed(
                service,
                invoice,
                "invoice.payment_failed",
                "sub_disputed",
                201L,
                "evt_failure_during_dispute");

        assertFalse(updateValues.contains("past_due"));
        assertFalse(updateValues.contains("active"));
    }

    @Test
    void paidInvoiceDoesNotReleaseOpenSubscriptionDisputeHold() throws Exception {
        UserSubscriptionEntity existing = activeSubscription();
        existing.setId(93L);
        existing.setStatus("unpaid");
        existing.setStripeSubscriptionId("sub_disputed");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(existing);

        RechargeOrderEntity disputed = new RechargeOrderEntity();
        disputed.setOrderType("subscription_renewal");
        disputed.setStatus("disputed");
        disputed.setStripeSubscriptionId("sub_disputed");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(disputed);
        Subscription authoritative = new Subscription();
        authoritative.setCurrency("usd");
        authoritative.setId("sub_disputed");
        authoritative.setStatus("active");
        authoritative.setMetadata(Map.of("clerk_user_id", "user_1"));
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return authoritative;
            }
        };
        Invoice invoice = new Invoice();
        invoice.setId("in_paid_during_dispute");
        invoice.setSubscription("sub_disputed");

        invokeHandleInvoicePaid(service, invoice, "sub_disputed", 202L);

        verify(billingQuotaGateway, never()).resetFromPaidInvoice(
                any(), any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(
                any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway, never()).resumeEligibleAddons(
                any(), any(), any());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
    }

    @Test
    void paidInvoiceDoesNotGrantEntitlementsWhenAuthoritativeSubscriptionIsCanceled() throws Exception {
        UserSubscriptionEntity existing = activeSubscription();
        existing.setId(94L);
        existing.setPlanCode("plus_monthly");
        existing.setStripeSubscriptionId("sub_canceled");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(existing);
        when(rechargeOrderMapper.selectOne(any())).thenReturn(null);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Subscription authoritative = new Subscription();
        authoritative.setCurrency("usd");
        authoritative.setId("sub_canceled");
        authoritative.setStatus("canceled");
        authoritative.setMetadata(Map.of("clerk_user_id", "user_1"));
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return authoritative;
            }
        };
        Invoice invoice = new Invoice();
        invoice.setId("in_historical_paid");
        invoice.setSubscription("sub_canceled");

        invokeHandleInvoicePaid(service, invoice, "sub_canceled", 203L);

        verify(billingQuotaGateway, never()).resetFromPaidInvoice(
                any(), any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(
                any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway, never()).resumeEligibleAddons(
                any(), any(), any());
        verify(billingQuotaGateway).clearPlanQuota(
                eq("user_1"),
                eq("sub_canceled"),
                eq("plus_monthly"),
                eq("subscription:sub_canceled:deleted"),
                any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "customer.subscription.updated,true,true",
            "customer.subscription.created,true,true",
            "customer.subscription.created,false,true",
            "customer.subscription.created,false,false"
    })
    void subscriptionEventCannotOverwriteCancellationCommittedWhileCallbackWaits(
            String type, boolean alreadyBound, boolean ownerInEvent) throws Exception {
        var current = activeSubscription();
        current.setStripeSubscriptionId("sub_active");
        current.setCancelAtPeriodEnd(false);
        var locked = new AtomicBoolean();
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_active"))
                .thenReturn(alreadyBound ? current : null);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenAnswer(call -> {
            // The cancel request holds this row from schedule release through Stripe confirmation.
            if (locked.compareAndSet(false, true)) current.setCancelAtPeriodEnd(true);
            return current;
        });
        var plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_monthly");
        plan.setTier("plus");
        plan.setBillingInterval("month");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doAnswer(call -> {
            var remote = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"sub_active","status":"active","customer":"cus_123","currency":"usd",
                     "current_period_start":1781696510,"current_period_end":1784288510,
                     "metadata":{"clerk_user_id":"user_1"},"items":{"data":[{"price":{"id":"price_plus"}}]}}
                    """, Subscription.class);
            remote.setCancelAtPeriodEnd(locked.get());
            return remote;
        }).when(handler).retrieveStripeSubscription("sub_active");
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_release","object":"event","created":1781696510,"api_version":"2023-10-16",
                 "type":"%s","data":{"object":{"id":"sub_active",
                 "object":"subscription","cancel_at_period_end":false,"metadata":%s}}}
                """.formatted(type, ownerInEvent ? "{\"clerk_user_id\":\"user_1\"}" : "{}"), Event.class);
        invokeHandle(handler, event);
        assertEquals(Boolean.TRUE, current.getCancelAtPeriodEnd());
        assertNull(current.getStripeScheduleId());
        verify(handler, org.mockito.Mockito.times(alreadyBound || ownerInEvent ? 1 : 2))
                .retrieveStripeSubscription("sub_active");
    }

    @Test
    void firstCreatedEventCanBindAnUnsubscribedCustomer() throws Exception {
        var current = new UserSubscriptionEntity();
        current.setId(88L);
        current.setClerkUserId("user_1");
        current.setStatus("free");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var plan = new SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly");
        plan.setBillingInterval("month");
        plan.setTier("pro");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        var handler = org.mockito.Mockito.spy(service());
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_first","object":"event","created":1781696510,"api_version":"2023-10-16",
                 "type":"customer.subscription.created","data":{"object":{"id":"sub_new",
                 "object":"subscription","metadata":{"clerk_user_id":"user_1"}}}}
                """, Event.class);
        var remote = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_new","status":"active","customer":"cus_new","currency":"sgd",
                 "current_period_start":1781696510,"current_period_end":1784288510,
                 "metadata":{"clerk_user_id":"user_1"},"items":{"data":[{"price":{"id":"price_pro"}}]}}
                """, Subscription.class);
        org.mockito.Mockito.doReturn(remote).when(handler).retrieveStripeSubscription("sub_new");
        invokeHandle(handler, event);
        assertEquals("sub_new", current.getStripeSubscriptionId());
        assertEquals("pro_monthly", current.getPlanCode());
        assertEquals("active", current.getStatus());
    }

    @Test
    void lateCreatedEventCannotMoveTheNewSubscriptionsWatermark() throws Exception {
        var current = activeSubscription();
        current.setStripeScheduleId("sched_new");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_old","object":"event","created":1781696510,"api_version":"2023-10-16",
                 "type":"customer.subscription.created","data":{"object":{"id":"sub_old",
                 "object":"subscription","metadata":{"clerk_user_id":"user_1"}}}}
                """, Event.class);
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.lenient().doThrow(new AssertionError("unrelated subscription"))
                .when(handler).retrieveStripeSubscription("sub_old");
        invokeHandle(handler, event);
        verify(handler, never()).retrieveStripeSubscription(any());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        assertEquals("sub_active", current.getStripeSubscriptionId());
        assertEquals("sched_new", current.getStripeScheduleId());
    }

    @Test
    void subscriptionUpdatedUsesAuthoritativeRemoteCanceledStateAtSameTimestamp() throws Exception {
        UserSubscriptionEntity existing = activeSubscription();
        existing.setId(88L);
        existing.setPlanCode("plus_monthly");
        existing.setTier("plus");
        existing.setLastStripeEventCreatedAt(1781696510L);
        existing.setLastStripeEventId("evt_z_previously_processed");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(existing);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        List<Object> updateValues = new ArrayList<>();
        when(userSubscriptionMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        AtomicBoolean retrievedRemote = new AtomicBoolean(false);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                retrievedRemote.set(true);
                Subscription remote = new Subscription();
        remote.setCurrency("usd");
                remote.setId(subscriptionId);
                remote.setCustomer("cus_123");
                remote.setStatus("canceled");
                remote.setMetadata(Map.of("clerk_user_id", "user_1", "pricing_country", "DE"));
                return remote;
            }
        };
        String json = """
                {"id":"evt_active_same_second","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"customer.subscription.updated","data":{"object":{
                   "id":"sub_active","object":"subscription","customer":"cus_123","status":"active",
                   "metadata":{"clerk_user_id":"user_1"},
                   "items":{"object":"list","data":[{"id":"si_1","object":"subscription_item",
                     "price":{"id":"price_plus","object":"price"}}]}}}}
                """;

        invokeSyncSubscriptionEvent(
                service,
                com.stripe.net.ApiResource.GSON.fromJson(json, Event.class),
                false,
                false);

        assertTrue(retrievedRemote.get());
        assertTrue(updateValues.contains("canceled"));
        assertFalse(updateValues.contains("active"));
        // 购买国家从订阅 metadata 回填到合同列，后续换 IP 不影响定档。
        assertEquals("DE", existing.getPricingCountry());
        assertTrue(updateValues.contains("DE"), "update wrapper must persist pricing_country");
        verify(billingQuotaGateway).clearPlanQuota(
                eq("user_1"), eq("sub_active"), eq("plus_monthly"),
                eq("subscription:sub_active:deleted"), any(), any(), any());
    }

    @Test
    void stalePaidEventIsIgnoredWhenDifferentSubscriptionIsAlreadyCurrent() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setStatus("active");
        existing.setStripeSubscriptionId("sub_current");

        assertTrue(StripeBillingWebhookService.shouldIgnorePaidInvoiceSync(
                existing,
                "sub_old",
                null));
    }

    @Test
    void currentPaidEventIsNotIgnoredForSameSubscription() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setStatus("active");
        existing.setStripeSubscriptionId("sub_current");
        existing.setLastSyncedAt(java.time.LocalDateTime.parse("2026-06-27T14:20:00"));

        assertFalse(StripeBillingWebhookService.shouldIgnorePaidInvoiceSync(
                existing,
                "sub_current",
                java.time.LocalDateTime.parse("2026-06-27T14:21:37").toEpochSecond(java.time.ZoneOffset.UTC)));
    }

    @Test
    void supportsOnlyV2CheckoutMetadata() {
        Event addon = event("checkout.session.completed", "checkout.session", "addon");
        Event manualUpgrade = event("checkout.session.completed", "checkout.session", "subscription_upgrade_manual");
        Event legacy = event("checkout.session.completed", "checkout.session", null);

        assertTrue(service().supports(addon));
        assertTrue(service().supports(manualUpgrade));
        assertFalse(service().supports(legacy));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"completed,past_due", "completed,active", "refunded,active", "partially_refunded,active",
            "refund_pending,active", "review_required,active"})
    void addonPaidReplayCannotDecideThePurchaseAgain(String status,String membership) throws Exception {
        var order = addonOrder("cs_replay");
        order.setStatus(status);
        order.setStripePaymentIntentId("pi_test_async_paid");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        var member = activeSubscription();
        member.setStatus(membership);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(member);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(member);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.lenient().doThrow(new AssertionError("An old payment must not be refunded on replay"))
                .when(handler).createCheckoutRefund(any(),any(),any());
        invokeHandle(handler, checkoutEvent("checkout.session.async_payment_succeeded","cs_replay","paid"));
        verify(rechargeOrderMapper,never()).update(isNull(),any());
        verify(billingQuotaGateway, never()).grantAddonFromCheckout(any(),any(AddonGrantSnapshot.class),any(),any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"completed","refunded","review_required","partially_refunded"})
    void historicalStudyPassPaidReplayDoesNotRepeatFulfillmentOrRefund(String status) throws Exception {
        var order = new RechargeOrderEntity();
        order.setStatus(status);
        order.setOrderType("study_pass");
        order.setStripeSessionId("cs_study");
        order.setClerkUserId("user_1");
        order.setPackageCode("study_pass_30d");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        var session = new Session();
        session.setId("cs_study");
        session.setPaymentStatus("paid");
        session.setPaymentIntent("pi_study");
        session.setAmountTotal(99L);
        session.setCurrency("usd");
        session.setMetadata(Map.of("purchase_type","study_pass","clerk_user_id","user_1","pass_code","study_pass_30d"));
        invokeHandleCheckoutCompleted(service(),session);
        verify(billingDomainServiceProvider,never()).getIfAvailable();
        verify(rechargeOrderMapper,never()).update(isNull(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","failed","requires_action","canceled","partial","wrong_pi","wrong_currency","succeeded"})
    void ineligibleAddonChecksTheRefundReceiptBeforeClosing(String outcome) throws Exception {
        var order = addonOrder("cs_refund_outcome");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        var member = activeSubscription();
        member.setStatus("past_due");
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(member);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(member);
        List<Object> updates = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(call -> {
            LambdaUpdateWrapper<?> wrapper = call.getArgument(1);
            updates.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        var receipt = new com.stripe.model.Refund();
        receipt.setId("re_addon");
        receipt.setStatus(List.of("partial","wrong_pi","wrong_currency").contains(outcome) ? "succeeded" : outcome);
        receipt.setCurrency("wrong_currency".equals(outcome) ? "sgd" : "usd");
        receipt.setAmount("partial".equals(outcome) ? 100L : 9900L);
        receipt.setPaymentIntent("wrong_pi".equals(outcome) ? "pi_other" : "pi_test_async_paid");
        try (var refunds = org.mockito.Mockito.mockStatic(com.stripe.model.Refund.class)) {
            refunds.when(() -> com.stripe.model.Refund.create(any(com.stripe.param.RefundCreateParams.class),
                    any(com.stripe.net.RequestOptions.class))).thenReturn(receipt);
            invokeHandle(service(), checkoutEvent("checkout.session.async_payment_succeeded","cs_refund_outcome","paid"));
        }
        boolean confirmed = "succeeded".equals(outcome);
        assertTrue(updates.contains(confirmed ? "refunded" : "review_required"));
        assertFalse(updates.contains(confirmed ? "review_required" : "refunded"));
        if (!confirmed) assertTrue(updates.toString().contains("re_addon"));
        verify(billingQuotaGateway,never()).grantAddonFromCheckout(any(),any(AddonGrantSnapshot.class),any(),any(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"addon","study_pass"})
    void rolledBackAutomaticRefundNeverGrantsReplayedCheckout(String type) throws Exception {
        var order = addonOrder("cs_reversed");
        order.setOrderType(type);
        order.setPackageCode("study_pass_30d");
        var page = new Session();
        page.setId("cs_reversed"); page.setPaymentIntent("pi_reversed"); page.setPaymentStatus("paid");
        page.setAmountTotal(9900L); page.setCurrency("usd");
        page.setMetadata(Map.of("purchase_type",type,"clerk_user_id","user_1",
                "pass_code","study_pass_30d","addon_code","addon_assignment_3"));
        var intent = new com.stripe.model.PaymentIntent();
        intent.setId("pi_reversed"); intent.setStatus("succeeded"); intent.setAmountReceived(9900L);
        intent.setLatestCharge("ch_reversed"); intent.setCurrency("usd");
        var charge = new com.stripe.model.Charge();
        charge.setId("ch_reversed"); charge.setPaymentIntent("pi_reversed");
        charge.setPaid(true); charge.setCaptured(true); charge.setDisputed(false);
        charge.setAmountCaptured(9900L); charge.setCurrency("usd");
        charge.setRefunded(true); charge.setAmountRefunded(9900L);
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(activeSubscription());
        when(rechargeOrderMapper.update(isNull(),any())).thenAnswer(call -> {
            LambdaUpdateWrapper<?> wrapper = call.getArgument(1);
            assertTrue(wrapper.getParamNameValuePairs().containsValue("review_required"));
            return 1;
        });
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doReturn(intent).when(handler).retrieveStripePaymentIntent("pi_reversed");
        org.mockito.Mockito.doReturn(charge).when(handler).retrieveStripeCharge("ch_reversed");
        invokeHandleCheckoutCompleted(handler,page);
        verify(rechargeOrderMapper).update(isNull(),any());
        verify(handler,never()).createCheckoutRefund(any(),any(),any());
        verify(billingDomainServiceProvider,never()).getIfAvailable();
        verify(quotaGatewayProvider,never()).getIfAvailable();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"refunded,old,false","review_required,checkout_refund_pending:re_test,false",
            "refund_pending,pending,false","review_required,credit_note:cn_test,true","completed,ok,true"})
    void chargeAfterCheckoutReviewOnlyAdjustsFulfilledAddons(String status,String reason,boolean adjust) throws Exception {
        var order=addonOrder("cs_addon");
        order.setStatus("pending"); order.setStripePaymentIntentId("pi_confirm");
        var current=addonOrder("cs_addon");
        current.setStripePaymentIntentId("pi_confirm"); current.setStatus(status); current.setFailureReason(reason);
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));
        when(rechargeOrderMapper.selectOne(any())).thenReturn(current);
        if (adjust) when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var charge=new com.stripe.model.Charge();
        charge.setPaymentIntent("pi_confirm"); charge.setId("ch_test");
        charge.setAmount(9900L); charge.setAmountRefunded(9900L);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(),"handleChargeRefunded","evt_test",charge);
        verify(billingQuotaGateway,org.mockito.Mockito.times(adjust ? 1 : 0))
                .adjustAddonForRefund("pi_confirm","charge:ch_test:9900",9900L,9900L);
        verify(rechargeOrderMapper,org.mockito.Mockito.times(adjust ? 1 : 0)).update(isNull(),any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "confirmed", "paid", "processing", "received", "wrongOwner", "wrongOrder", "wrongContract",
            "wrongType", "wrongIntent", "wrongAttempt", "wrongRemoteOrder", "paidAt", "completed",
            "initialMetadata", "trialMetadata", "legacy", "readTimeout", "chargePaid"
    })
    void asyncUpgradeFailureCannotUnblockAnUnverifiedPayment(String scenario) throws Exception {
        var store = new CheckoutOrderTestStore();
        String state = "completed".equals(scenario) ? "completed" : "checkout_created";
        store.db.update("""
                INSERT INTO recharge_orders (order_no,clerk_user_id,order_type,status,stripe_session_id,
                       stripe_subscription_id,stripe_payment_intent_id,paid_at)
                VALUES (?,?,?,?, 'cs_async', ?, ?, ?)
                """, "wrongOrder".equals(scenario) ? "RO_other" : "RO_test",
                "wrongOwner".equals(scenario) ? "other" : "user_1",
                "wrongType".equals(scenario) ? "addon" : "subscription_upgrade_manual", state,
                "wrongContract".equals(scenario) ? "sub_other" : "sub_current",
                "wrongIntent".equals(scenario) ? "pi_other" : "pi_async",
                "paidAt".equals(scenario) ? LocalDateTime.now() : null);
        String type = switch (scenario) {
            case "initialMetadata" -> "subscription";
            case "trialMetadata" -> "subscription_intro_trial";
            default -> "subscription_upgrade_manual";
        };
        String json = """
                {"id":"cs_async","object":"checkout.session","mode":"payment","status":"complete","payment_status":"unpaid",
                 "customer":"cus_1","client_reference_id":"user_1","payment_intent":"pi_async",
                 "metadata":{"purchase_type":"%s","clerk_user_id":"user_1","upgrade_order_no":"RO_test",
                   "current_subscription_id":"sub_current"%s}}
                """.formatted(type, "legacy".equals(scenario) ? "" : ",\"checkout_attempt_id\":\"attempt_one\"");
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_async","type":"checkout.session.async_payment_failed","data":{"object":%s}}
                """.formatted(json), Event.class);
        var remote = com.stripe.net.ApiResource.GSON.fromJson(json, Session.class);
        var intent = new com.stripe.model.PaymentIntent();
        intent.setId("pi_async"); intent.setStatus("canceled"); intent.setAmountReceived(0L);
        if ("paid".equals(scenario)) remote.setPaymentStatus("paid");
        if ("processing".equals(scenario)) intent.setStatus("processing");
        if ("received".equals(scenario)) intent.setAmountReceived(250L);
        if ("wrongAttempt".equals(scenario)) remote.getMetadata().put("checkout_attempt_id", "attempt_two");
        if ("wrongRemoteOrder".equals(scenario)) remote.getMetadata().put("upgrade_order_no", "RO_other");
        var handler = org.mockito.Mockito.spy(service());
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "rechargeOrderMapper", store.orders);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "transactionManager",
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(store.dataSource));
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "paymentRecoveryService", recovery);
        org.mockito.Mockito.lenient().doReturn(remote).when(handler).retrieveStripeCheckoutSession("cs_async");
        org.mockito.Mockito.lenient().doReturn(intent).when(handler).retrieveStripePaymentIntent("pi_async");
        if ("chargePaid".equals(scenario)) {
            var charge = new com.stripe.model.Charge();
            intent.setLatestCharge("ch_async"); charge.setId("ch_async"); charge.setPaymentIntent("pi_async");
            charge.setPaid(true); charge.setStatus("succeeded");
            org.mockito.Mockito.lenient().doReturn(charge).when(handler).retrieveStripeCharge("ch_async");
        }
        var inbox = prepareRoutedInbox(event);
        assertTrue(handler.supports(event));
        if ("readTimeout".equals(scenario)) {
            org.mockito.Mockito.doThrow(new com.stripe.exception.ApiConnectionException("read timeout"))
                    .doReturn(remote).when(handler).retrieveStripeCheckoutSession("cs_async");
            org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> handler.process(event));
            assertTrue(inbox.contains("failed"));
            assertEquals("checkout_created", store.db.queryForObject("SELECT status FROM recharge_orders", String.class));
            var stored = webhookEvent(event, "failed");
            stored.setAttemptCount(1);
            when(webhookEventMapper.selectList(any())).thenReturn(List.of(stored));
            assertEquals(1, handler.retryDueEvents(1));
        } else {
            handler.process(event);
        }
        verify(recovery, org.mockito.Mockito.atLeastOnce()).tryProcessEvent(event);
        boolean confirmed = "confirmed".equals(scenario) || "readTimeout".equals(scenario);
        assertEquals(confirmed ? "failed" : state, store.db.queryForObject("SELECT status FROM recharge_orders", String.class));
        if (confirmed) {
            assertTrue(inbox.contains("succeeded"));
            assertTrue(BillingDomainServiceImpl.membershipCheckoutOrders(store.orders, "user_1", true).isEmpty());
        } else {
            org.mockito.Mockito.verifyNoInteractions(analyticsService);
            if ("processing".equals(scenario) || "paid".equals(scenario) || "received".equals(scenario)) {
                assertEquals(1, BillingDomainServiceImpl.membershipCheckoutOrders(store.orders, "user_1", true).size());
            }
        }
    }

    @Test void recurringAsyncFailureDoesNotReleaseTheCheckoutBeforeSubscriptionTermination() {
        var session = new Session();
        session.setId("cs_pass"); session.setSubscription("sub_pass"); session.setMode("subscription");
        session.setPaymentStatus("unpaid");
        session.setMetadata(Map.of("purchase_type","study_pass","clerk_user_id","user_1"));
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(),"handleCheckoutAsyncPaymentFailed",
                "checkout.session.async_payment_failed",session);
        verify(rechargeOrderMapper,never()).update(isNull(),any());
    }

    @Test
    void addonUsesVerifiedInvoiceRatherThanCheckoutStartOrDelivery() throws Exception {
        var receipt = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"in_original","payment_intent":"pi_paid","amount_paid":9900,"amount_remaining":0,"currency":"usd",
                 "customer":"cus_1","paid":true,"status":"paid","status_transitions":{"paid_at":1700000293}}
                """, Invoice.class);
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doReturn(receipt).when(handler).retrieveStripeInvoice("in_original");
        var page = new Session();
        page.setId("cs_addon"); page.setMode("payment"); page.setStatus("complete"); page.setInvoice("in_original");
        page.setPaymentStatus("paid"); page.setCreated(1700000000L); page.setCurrency("usd");
        page.setAmountTotal(9900L); page.setCustomer("cus_1"); page.setPaymentIntent("pi_paid");
        page.setMetadata(Map.of("clerk_user_id","user_1"));
        var order = addonOrder("cs_addon");
        assertEquals(Instant.ofEpochSecond(1700000293L),handler.resolveAddonPaidAt("user_1",page,order));
        receipt.setPaymentIntent("pi_other");
        var before = Instant.now().minusSeconds(1);
        assertFalse(handler.resolveAddonPaidAt("user_1",page,order).isBefore(before));
        org.mockito.Mockito.doThrow(new com.stripe.exception.ApiConnectionException("timeout"))
                .when(handler).retrieveStripeInvoice("in_original");
        assertFalse(handler.resolveAddonPaidAt("user_1",page,order).isBefore(before));
    }

    @Test
    void missingAddonPaymentTimeStartsAtFirstFulfillmentInsteadOfPageCreation() {
        var page = new Session();
        page.setCreated(1600000000L);
        var before = Instant.now().minusSeconds(1);
        var time = service().resolveAddonPaidAt("user_1",page,addonOrder("cs_missing"));
        assertFalse(time.isBefore(before));
        assertFalse(time.isAfter(Instant.now()));
    }

    @Test
    void asyncAddonPaymentSuccessUsesNormalFulfillment() throws Exception {
        when(rechargeOrderMapper.selectOne(any())).thenReturn(addonOrder("cs_test_async_paid"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(activeSubscription());
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Event event = checkoutEvent(
                "checkout.session.async_payment_succeeded",
                "cs_test_async_paid",
                "paid");

        invokeHandle(verifiedAddonHandler(), event);

        verify(billingQuotaGateway).grantAddonFromCheckout(
                eq("user_1"),
                eq(new AddonGrantSnapshot(42L, "addon_assignment_3", "task_create", 3L, 2)),
                eq("cs_test_async_paid"),
                eq("pi_test_async_paid"),
                any());
    }

    @Test
    void asyncAddonPaymentFailureMarksOrderFailedWithoutGrant() throws Exception {
        Event event = checkoutEvent(
                "checkout.session.async_payment_failed",
                "cs_test_async_failed",
                "unpaid");

        invokeHandle(service(), event);

        verify(rechargeOrderMapper).update(isNull(), any());
        verify(billingQuotaGateway, never()).grantAddonFromCheckout(
                any(), any(AddonGrantSnapshot.class), any(), any(), any());
    }

    @Test
    void paidAddonWithMissingSnapshotIsRefundedWithoutGrant() {
        RechargeOrderEntity order = addonOrder("cs_missing_snapshot");
        order.setValidityMonthsSnapshot(null);
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        AtomicBoolean refunded = new AtomicBoolean(false);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            com.stripe.model.Refund createCheckoutRefund(String paymentIntentId, String stripeSessionId, String prefix) {
                assertEquals("addon-refund",prefix);
                refunded.set(true);
                return confirmedRefund(paymentIntentId,9900L);
            }
        };
        Event event = checkoutEvent(
                "checkout.session.async_payment_succeeded",
                "cs_missing_snapshot",
                "paid");
        List<Object> orderUpdateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            orderUpdateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        assertDoesNotThrow(() -> invokeHandle(service, event));

        assertTrue(refunded.get());
        assertTrue(orderUpdateValues.contains("refunded"));
        assertTrue(orderUpdateValues.contains("missing_addon_order_snapshot"));
        verify(billingQuotaGateway, never()).grantAddonFromCheckout(
                any(), any(AddonGrantSnapshot.class), any(), any(), any());
    }

    @Test
    void paidAddonWithoutLocalOrderIsRefundedWithoutDeadLetterRetry() {
        AtomicBoolean refunded = new AtomicBoolean(false);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            com.stripe.model.Refund createCheckoutRefund(String paymentIntentId, String stripeSessionId, String prefix) {
                assertEquals("addon-refund",prefix);
                refunded.set(true);
                return confirmedRefund(paymentIntentId,9900L);
            }
        };
        Event event = checkoutEvent(
                "checkout.session.async_payment_succeeded",
                "cs_missing_order",
                "paid");

        assertDoesNotThrow(() -> invokeHandle(service, event));

        assertTrue(refunded.get());
        verify(billingQuotaGateway, never()).grantAddonFromCheckout(
                any(), any(AddonGrantSnapshot.class), any(), any(), any());
    }

    @Test
    void paymentFailureGraceEndsThreeDaysAfterFailure() {
        LocalDateTime failedAt = LocalDateTime.parse("2026-07-15T10:00:00");

        assertEquals(
                LocalDateTime.parse("2026-07-18T10:00:00"),
                StripeBillingWebhookService.calculateGraceEnd(failedAt, 3));
    }

    @Test
    void addonCheckoutUsesSimulationTimeWhenStripeTestClockIsAhead() throws Exception {
        String originalApiKey = Stripe.apiKey;
        Stripe.apiKey = "sk_test_123";
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId("user_1");
        subscription.setStripeSubscriptionId("sub_test_clock");
        subscription.setStatus("active");
        when(userSubscriptionMapper.selectByUser("user_1")).thenReturn(subscription);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(subscription);

        when(rechargeOrderMapper.selectOne(any())).thenReturn(addonOrder("cs_addon_1"));

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
                subscription.setTestClock("clock_123");
                return subscription;
            }

            @Override
            boolean unrefundedPayment(String paymentIntentId, String currency, Long total) { return true; }

            @Override
            Long retrieveTestClockFrozenTime(String testClockId) {
                return LocalDateTime.parse("2026-07-10T12:00:00")
                        .toEpochSecond(ZoneOffset.UTC);
            }
        };

        Session session = new Session();
        session.setId("cs_addon_1");
        session.setClientReferenceId("user_1");
        session.setPaymentStatus("paid");
        session.setPaymentIntent("pi_addon_1");
        session.setAmountTotal(9900L);
        session.setCurrency("usd");
        session.setCreated(LocalDateTime.parse("2026-07-01T08:00:00").toEpochSecond(ZoneOffset.UTC));
        session.setMetadata(Map.of(
                "purchase_type", "addon",
                "addon_code", "addon_assignment_3",
                "clerk_user_id", "user_1"
        ));

        try {
            invokeHandleCheckoutCompleted(service, session);

            verify(billingQuotaGateway).grantAddonFromCheckout(
                    eq("user_1"),
                    eq(new AddonGrantSnapshot(42L, "addon_assignment_3", "task_create", 3L, 2)),
                    eq("cs_addon_1"),
                    eq("pi_addon_1"),
                    eq(Instant.parse("2026-07-10T12:00:00Z")));
        } finally {
            Stripe.apiKey = originalApiKey;
        }
    }

    @Test
    void manualUpgradeUsesStripeTestClockAsBillingNow() {
        String originalApiKey = Stripe.apiKey;
        Stripe.apiKey = "sk_test_123";
        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setTestClock("clock_upgrade");

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Long retrieveTestClockFrozenTime(String testClockId) {
                return LocalDateTime.parse("2028-07-17T05:20:39")
                        .toEpochSecond(ZoneOffset.UTC);
            }
        };

        try {
            assertEquals(
                    LocalDateTime.parse("2028-07-17T05:20:39"),
                    service.resolveStripeSubscriptionNow(
                            subscription,
                            LocalDateTime.parse("2026-07-18T05:20:39")));
        } finally {
            Stripe.apiKey = originalApiKey;
        }
    }

    @Test
    void resolvesInvoiceSubscriptionIdFromCloverParentDetails() {
        String json = """
                {
                  "id": "evt_test",
                  "object": "event",
                  "api_version": "2025-12-15.clover",
                  "type": "invoice.paid",
                  "data": {
                    "object": {
                      "id": "in_test",
                      "object": "invoice",
                      "subscription": null,
                      "parent": {
                        "subscription_details": {
                          "subscription": "sub_parent"
                        },
                        "type": "subscription_details"
                      },
                      "lines": {
                        "object": "list",
                        "data": [
                          {
                            "id": "il_test",
                            "object": "line_item",
                            "parent": {
                              "subscription_item_details": {
                                "subscription": "sub_line",
                                "subscription_item": "si_test"
                              },
                              "type": "subscription_item_details"
                            }
                          }
                        ]
                      }
                    },
                    "previous_attributes": null
                  }
                }
                """;
        Event event = com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);

        assertEquals("sub_parent", service().resolveInvoiceSubscriptionId(event));
    }

    @Test
    void resolvesSubscriptionPeriodFromCloverSubscriptionItem() {
        String json = """
                {
                  "id": "evt_test",
                  "object": "event",
                  "api_version": "2025-12-15.clover",
                  "type": "customer.subscription.updated",
                  "data": {
                    "object": {
                      "id": "sub_test",
                      "object": "subscription",
                      "items": {
                        "object": "list",
                        "data": [
                          {
                            "id": "si_test",
                            "object": "subscription_item",
                            "current_period_start": 1781696510,
                            "current_period_end": 1813232510
                          }
                        ]
                      },
                      "status": "active"
                    }
                  }
                }
                """;
        Event event = com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);

        assertEquals(1781696510L, service().resolveSubscriptionPeriodStart(event));
        assertEquals(1813232510L, service().resolveSubscriptionPeriodEnd(event));
    }

    @Test
    void resolvesSubscriptionUpdateBillingReasonAsUpgrade() {
        Invoice invoice = new Invoice();
        invoice.setBillingReason("subscription_update");

        assertEquals("subscription_upgrade", service().resolveInvoiceOrderType(invoice));
        assertTrue(service().isSubscriptionUpgradeInvoice(invoice, null));
    }

    @Test
    void clearPendingUpgradeStateResetsPendingPlanCode() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setId(20L);
        entity.setPendingPlanCode("plus_monthly");
        entity.setPendingUpgradeOrderNo("RO202606230001");

        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setOrderType("subscription_upgrade_manual");

        StripeBillingWebhookService service = service();
        service.clearPendingUpgradeState(entity, order, "invoice.payment_failed");

        assertNull(entity.getPendingPlanCode());
        assertNull(entity.getPendingUpgradeOrderNo());
        verify(userSubscriptionMapper).update(isNull(), any());
    }

    @Test
    void markManualUpgradeOrderSwitching_marksOrderSwitchingInsteadOfPaid() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(30L);

        StripeBillingWebhookService service = service();
        service.markManualUpgradeOrderSwitching(order, "cs_test_123", "pi_test_123");

        verify(rechargeOrderMapper).update(isNull(), any());
    }

    @Test
    void manualUpgradeSwitchFailurePersistsRetryableOrderWithoutThrowing() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(31L);
        order.setOrderNo("RO_TEST_CLOCK_FAILURE");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_monthly");
        order.setTargetPlanCode("pro_monthly");
        order.setStripeSubscriptionId("sub_test_clock");
        order.setUpgradeChargeType("monthly_full");

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStatus("active");
        current.setPlanCode("plus_monthly");
        current.setStripeSubscriptionId("sub_test_clock");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("usd"); currentPlan.setPriceCents(299);
        currentPlan.setPlanCode("plus_monthly");
        currentPlan.setBillingInterval("month");
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("usd"); targetPlan.setPriceCents(7999);
        targetPlan.setPlanCode("pro_monthly");
        targetPlan.setBillingInterval("month");
        targetPlan.setStripePriceId("price_pro_monthly");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(currentPlan, targetPlan);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_test_clock");
        subscription.setStatus("active");
        SubscriptionItem item = new SubscriptionItem();
        item.setId("si_test_clock");
        item.setQuantity(1L);
        subscription.setItems(new com.stripe.model.SubscriptionItemCollection());
        subscription.getItems().setData(List.of(item));

        List<Object> updateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return subscription;
            }

            @Override
            boolean upgradePaymentAvailable(String id, String currency) { return true; }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) throws InvalidRequestException {
                throw new InvalidRequestException(
                        "trial_end must be in the future",
                        "trial_end",
                        "req_test_clock",
                        "invalid_request_error",
                        400,
                        null);
            }
        };

        assertFalse(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_paid_upgrade",
                "pi_paid_upgrade"));
        assertTrue(updateValues.contains("switch_failed"));
        assertTrue(updateValues.stream()
                .filter(String.class::isInstance)
                .map(String.class::cast)
                .anyMatch(value -> value.contains("trial_end must be in the future")));
    }

    @Test
    void paidProTrialUpgradeActivatesFormalProAndClearsConversionTarget() {
        var fixture = paidProTrialUpgrade();
        var current = fixture.current();
        var service = fixture.handler();
        var order = fixture.order();
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        assertTrue(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_trial_upgrade",
                "pi_trial_upgrade"));

        assertEquals(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY, current.getPlanCode());
        assertEquals("pro", current.getTier());
        assertEquals(IntroTrialPlans.PHASE_STANDARD, current.getSubscriptionPhase());
        assertNull(current.getPendingPlanCode());
        assertNull(current.getPendingEffectiveAt());
        verify(billingQuotaGateway).grantUpgradeFromCheckout(
                eq("user_1"),
                eq("sub_trial"),
                eq(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY),
                any(),
                any(),
                eq("RO_TRIAL_UPGRADE"));
        verify(billingQuotaGateway, never()).clearPlanQuota(any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"interrupted", "success", "releaseTimeout", "userStopped",
            "missingMarker", "changedMarker", "foreign", "unattached", "wrongPrice", "wrongResult"})
    void interruptedPaidTrialSwitchPreservesOriginalEndAfterRelease(String scenario) throws Exception {
        var fixture = paidProTrialUpgrade();
        var remote = fixture.remote();
        long end = Instant.now().getEpochSecond() + 16 * 60;
        long start = end - 7 * 86400;
        remote.setCurrentPeriodStart(start);
        remote.setCurrentPeriodEnd(end);
        remote.setCancelAtPeriodEnd(false);
        remote.setSchedule("unattached".equals(scenario) ? null : "sched_trial");
        var recurring = new Price.Recurring();
        recurring.setInterval("week");
        remote.getItems().getData().get(0).getPrice().setRecurring(recurring);
        var current = fixture.current();
        current.setStripeScheduleId(remote.getSchedule());
        current.setCurrentPeriodStart(LocalDateTime.ofEpochSecond(start, 0, ZoneOffset.UTC));
        current.setCurrentPeriodEnd(LocalDateTime.ofEpochSecond(end, 0, ZoneOffset.UTC));
        current.setPendingEffectiveAt(current.getCurrentPeriodEnd());

        var schedule = org.mockito.Mockito.spy(new SubscriptionSchedule());
        schedule.setId(remote.getSchedule());
        schedule.setSubscription("foreign".equals(scenario) ? "sub_other" : remote.getId());
        schedule.setStatus("active");
        schedule.setEndBehavior("release");
        schedule.setMetadata(Map.of("clerk_user_id", "user_1",
                "change_type", IntroTrialPlans.SCHEDULE_CHANGE_TYPE_INTRO_CONVERSION));
        var week = trialUpgradePhase(start, end, "price_pro_trial_monthly");
        schedule.setPhases(List.of(week, trialUpgradePhase(end, end + 30 * 86400, "price_pro_monthly")));
        org.mockito.Mockito.lenient().doAnswer(call -> {
            com.stripe.param.SubscriptionScheduleUpdateParams params = call.getArgument(0);
            assertEquals("cancel", params.getEndBehavior().getValue());
            assertEquals(1, params.getPhases().size());
            assertEquals(end, params.getPhases().get(0).getEndDate());
            schedule.setEndBehavior("cancel");
            schedule.setMetadata((Map<String, String>) params.getMetadata());
            var phaseMarker = params.getPhases().get(0).getMetadata().get("upgrade_trial_stop");
            assertEquals("RO_TRIAL_UPGRADE:" + end, phaseMarker);
            if (!"missingMarker".equals(scenario))
                remote.setMetadata(Map.of("clerk_user_id", "user_1", "upgrade_trial_stop", phaseMarker));
            schedule.setPhases(List.of(week));
            remote.setCancelAt(end);
            return schedule;
        }).when(schedule).update(any(com.stripe.param.SubscriptionScheduleUpdateParams.class), any());
        org.mockito.Mockito.lenient().doAnswer(call -> {
            com.stripe.param.SubscriptionScheduleReleaseParams params = call.getArgument(0);
            if (!Boolean.TRUE.equals(params.getPreserveCancelDate())) remote.setCancelAt(null);
            remote.setSchedule(null);
            schedule.setStatus("released");
            if ("changedMarker".equals(scenario)) remote.setMetadata(Map.of("upgrade_trial_stop","another_order"));
            if ("releaseTimeout".equals(scenario) || "userStopped".equals(scenario))
                throw new com.stripe.exception.ApiConnectionException("release response lost");
            return schedule;
        }).when(schedule).release(any(com.stripe.param.SubscriptionScheduleReleaseParams.class));

        var handler = org.mockito.Mockito.spy(fixture.handler());
        var price = org.mockito.Mockito.mock(BillingPricingService.class);
        org.mockito.Mockito.lenient().when(price.amount(any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyBoolean(), any()))
                .thenAnswer(call -> {
                    if (call.getArgument(2) == null && "wrongPrice".equals(scenario))
                        throw BillingPricingService.unavailable("not a formal price");
                    return call.getArgument(2) == null ? 7999 : (Integer)call.getArgument(2);
                });
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "pricingService", price);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var switches = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.lenient().doAnswer(call -> {
            SubscriptionUpdateParams params = call.getArgument(1);
            if (params.getItems() == null || ((java.util.List<?>) params.getItems()).isEmpty()) {
                remote.setCancelAt((Long) params.getCancelAt());
                remote.setMetadata((Map<String,String>)params.getMetadata());
                return remote;
            }
            switches.incrementAndGet();
            assertEquals(end, remote.getCancelAt());
            assertEquals(com.stripe.param.common.EmptyParam.EMPTY, params.getCancelAt());
            assertNull(params.getCancelAtPeriodEnd());
            if ("interrupted".equals(scenario) || "unattached".equals(scenario))
                throw new com.stripe.exception.ApiConnectionException("price update not sent");
            Subscription updated = (Subscription) call.callRealMethod();
            var target = new Price.Recurring();
            target.setInterval("wrongResult".equals(scenario) ? "week" : "month");
            target.setIntervalCount(1L);
            updated.getItems().getData().get(0).getPrice().setRecurring(target);
            updated.setCancelAtPeriodEnd(false);
            updated.setMetadata(Map.of("clerk_user_id", "user_1", "manual_upgrade_order_no",fixture.order().getOrderNo()));
            return updated;
        }).when(handler).updateStripeSubscription(any(), any(), any());
        try (var schedules = org.mockito.Mockito.mockStatic(SubscriptionSchedule.class)) {
            schedules.when(() -> SubscriptionSchedule.retrieve("sched_trial")).thenReturn(schedule);
            boolean success = "success".equals(scenario);
            assertEquals(success,handler.attemptManualUpgradeSwitch(fixture.order(), "user_1", "cs_trial_upgrade", "pi_trial_upgrade"));
            if ("foreign".equals(scenario) || "wrongPrice".equals(scenario) || "missingMarker".equals(scenario)) {
                assertEquals("sched_trial", remote.getSchedule());
                assertEquals(0, switches.get());
            } else {
                assertNull(remote.getSchedule());
                assertEquals(end, remote.getCancelAt(), "The weekly price must stop at the original trial end");
            }
            if ("releaseTimeout".equals(scenario) || "userStopped".equals(scenario)) {
                assertEquals(0, switches.get());
                if ("userStopped".equals(scenario)) remote.setCancelAtPeriodEnd(true);
                success = "releaseTimeout".equals(scenario);
                assertEquals(success,handler.attemptManualUpgradeSwitch(fixture.order(), "user_1", "cs_trial_upgrade", "pi_trial_upgrade"));
                verify(schedule, org.mockito.Mockito.times(1)).release(any(com.stripe.param.SubscriptionScheduleReleaseParams.class));
            }
            if (success) {
                assertEquals(1, switches.get());
                verify(billingQuotaGateway).grantUpgradeFromCheckout(any(),any(),any(),any(),any(),eq("RO_TRIAL_UPGRADE"));
                assertNull(current.getPendingPlanCode());
            } else {
                if ("changedMarker".equals(scenario) || "userStopped".equals(scenario)) assertEquals(0, switches.get());
                if (List.of("userStopped","foreign","missingMarker","changedMarker","wrongPrice","wrongResult").contains(scenario)) {
                    var writes = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
                    verify(rechargeOrderMapper, org.mockito.Mockito.atLeastOnce()).update(isNull(), writes.capture());
                    assertTrue(writes.getValue().getParamNameValuePairs().containsValue("review_required"));
                }
                if ("interrupted".equals(scenario) || "unattached".equals(scenario)) {
                    assertEquals(1, switches.get());
                    var writes = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
                    verify(rechargeOrderMapper, org.mockito.Mockito.atLeastOnce()).update(isNull(), writes.capture());
                    assertTrue(writes.getValue().getParamNameValuePairs().containsValue("switch_failed"));
                }
                org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
            }
        }
    }

    private SubscriptionSchedule.Phase trialUpgradePhase(long start, long end, String price) {
        var phase = new SubscriptionSchedule.Phase();
        phase.setStartDate(start);
        phase.setEndDate(end);
        var item = new SubscriptionSchedule.Phase.Item();
        item.setPrice(price);
        item.setQuantity(1L);
        phase.setItems(List.of(item));
        return phase;
    }

    private record PaidTrialUpgrade(StripeBillingWebhookService handler, RechargeOrderEntity order,
                                    UserSubscriptionEntity current, Subscription remote) {}

    private PaidTrialUpgrade paidProTrialUpgrade() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(33L);
        order.setOrderNo("RO_TRIAL_UPGRADE");
        order.setClerkUserId("user_1");
        order.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        order.setTargetPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        order.setStripeSubscriptionId("sub_trial");
        order.setUpgradeChargeType("monthly_full");
        order.setQuotedAmountCents(7999);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(41L);
        current.setClerkUserId("user_1");
        current.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        current.setTier("pro");
        current.setStatus("active");
        current.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
        current.setPendingPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        current.setPendingEffectiveAt(LocalDateTime.parse("2026-07-01T10:00:00"));
        current.setStripeSubscriptionId("sub_trial");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-01T10:00:00"));
        current.setQuotaPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));

        SubscriptionPlanEntity trialPlan = new SubscriptionPlanEntity();
        trialPlan.setCurrency("usd"); trialPlan.setPriceCents(299);
        trialPlan.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        trialPlan.setTier("pro");
        trialPlan.setBillingInterval("month");
        trialPlan.setStripePriceId("price_pro_trial_monthly");

        SubscriptionPlanEntity proPlan = new SubscriptionPlanEntity();
        proPlan.setCurrency("usd"); proPlan.setPriceCents(7999);
        proPlan.setPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        proPlan.setTier("pro");
        proPlan.setBillingInterval("month");
        proPlan.setStripePriceId("price_pro_monthly");

        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(trialPlan, proPlan, proPlan);
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);

        Subscription trialSubscription = new Subscription();
        trialSubscription.setCurrency("usd");
        trialSubscription.setId("sub_trial");
        trialSubscription.setStatus("active");
        trialSubscription.setMetadata(Map.of("clerk_user_id", "user_1"));
        SubscriptionItem trialItem = new SubscriptionItem();
        trialItem.setId("si_trial");
        trialItem.setQuantity(1L);
        Price trialPrice = new Price();
        trialPrice.setId("price_pro_trial_monthly");
        trialItem.setPrice(trialPrice);
        trialSubscription.setItems(new com.stripe.model.SubscriptionItemCollection());
        trialSubscription.getItems().setData(List.of(trialItem));

        Subscription switched = new Subscription();
        switched.setCurrency("usd");
        switched.setId("sub_trial");
        switched.setStatus("trialing");
        switched.setMetadata(Map.of("clerk_user_id", "user_1"));
        switched.setCurrentPeriodStart(1782907167L);
        switched.setCurrentPeriodEnd(1785499167L);
        SubscriptionItem switchedItem = new SubscriptionItem();
        switchedItem.setId("si_trial");
        switchedItem.setQuantity(1L);
        Price switchedPrice = new Price();
        switchedPrice.setId("price_pro_monthly");
        switchedItem.setPrice(switchedPrice);
        switched.setItems(new com.stripe.model.SubscriptionItemCollection());
        switched.getItems().setData(List.of(switchedItem));

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return trialSubscription;
            }

            @Override
            boolean upgradePaymentAvailable(String id, String currency) { return true; }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) throws com.stripe.exception.StripeException {
                return switched;
            }
        };

        return new PaidTrialUpgrade(service, order, current, trialSubscription);
    }

    @Test
    void paidTrialBuyOfLowerTierReplacesQuotaInsteadOfStacking() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(34L);
        order.setOrderNo("RO_TRIAL_LOWER_TIER");
        order.setClerkUserId("user_1");
        order.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        order.setTargetPlanCode("plus_monthly");
        order.setStripeSubscriptionId("sub_trial");
        order.setUpgradeChargeType("monthly_full");
        order.setQuotedAmountCents(3999);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setId(42L);
        current.setClerkUserId("user_1");
        current.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        current.setTier("pro");
        current.setStatus("active");
        current.setSubscriptionPhase(IntroTrialPlans.PHASE_INTRO);
        current.setPendingPlanCode(IntroTrialPlans.PRO_CONVERSION_PLAN_CODE_MONTHLY);
        current.setPendingEffectiveAt(LocalDateTime.parse("2026-07-01T10:00:00"));
        current.setStripeSubscriptionId("sub_trial");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-07-01T10:00:00"));
        current.setQuotaPeriodStart(LocalDateTime.parse("2026-06-24T10:00:00"));

        SubscriptionPlanEntity trialPlan = new SubscriptionPlanEntity();
        trialPlan.setCurrency("usd"); trialPlan.setPriceCents(299);
        trialPlan.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        trialPlan.setTier("pro");
        trialPlan.setBillingInterval("month");
        trialPlan.setStripePriceId("price_pro_trial_monthly");

        SubscriptionPlanEntity plusPlan = new SubscriptionPlanEntity();
        plusPlan.setCurrency("usd"); plusPlan.setPriceCents(3999);
        plusPlan.setPlanCode("plus_monthly");
        plusPlan.setTier("plus");
        plusPlan.setBillingInterval("month");
        plusPlan.setStripePriceId("price_plus_monthly");

        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(trialPlan, plusPlan, plusPlan);
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Subscription trialSubscription = new Subscription();
        trialSubscription.setCurrency("usd");
        trialSubscription.setId("sub_trial");
        trialSubscription.setStatus("active");
        trialSubscription.setMetadata(Map.of("clerk_user_id", "user_1"));
        SubscriptionItem trialItem = new SubscriptionItem();
        trialItem.setId("si_trial");
        trialItem.setQuantity(1L);
        Price trialPrice = new Price();
        trialPrice.setId("price_pro_trial_monthly");
        trialItem.setPrice(trialPrice);
        trialSubscription.setItems(new com.stripe.model.SubscriptionItemCollection());
        trialSubscription.getItems().setData(List.of(trialItem));

        Subscription switched = new Subscription();
        switched.setCurrency("usd");
        switched.setId("sub_trial");
        switched.setStatus("trialing");
        switched.setMetadata(Map.of("clerk_user_id", "user_1"));
        switched.setCurrentPeriodStart(1782907167L);
        switched.setCurrentPeriodEnd(1785499167L);
        SubscriptionItem switchedItem = new SubscriptionItem();
        switchedItem.setId("si_trial");
        switchedItem.setQuantity(1L);
        Price switchedPrice = new Price();
        switchedPrice.setId("price_plus_monthly");
        switchedItem.setPrice(switchedPrice);
        switched.setItems(new com.stripe.model.SubscriptionItemCollection());
        switched.getItems().setData(List.of(switchedItem));

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return trialSubscription;
            }

            @Override
            boolean upgradePaymentAvailable(String id, String currency) { return true; }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) {
                return switched;
            }
        };

        assertTrue(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_trial_lower_tier",
                "pi_trial_lower_tier"));

        assertEquals("plus_monthly", current.getPlanCode());
        assertEquals("plus", current.getTier());
        assertEquals(IntroTrialPlans.PHASE_STANDARD, current.getSubscriptionPhase());
        assertNull(current.getPendingPlanCode());
        verify(billingQuotaGateway).clearPlanQuota(
                eq("user_1"),
                eq("sub_trial"),
                eq("plus_monthly"),
                eq("manual-upgrade-lower-tier:RO_TRIAL_LOWER_TIER"));
        verify(billingQuotaGateway).grantUpgradeFromCheckout(
                eq("user_1"),
                eq("sub_trial"),
                eq("plus_monthly"),
                any(),
                any(),
                eq("RO_TRIAL_LOWER_TIER"));
    }

    @Test
    void paidManualUpgradeWithChangedSourcePlanIsRefundedWithoutSwitching() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(32L);
        order.setOrderNo("RO_STALE_UPGRADE");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_monthly");
        order.setTargetPlanCode("pro_monthly");
        order.setStripeSubscriptionId("sub_current");
        order.setStripePaymentIntentId("pi_stale_upgrade");
        order.setBizContext("""
                {
                  "source_invoice_id":"null",
                  "current_net_paid_cents":0,
                  "old_period_start":"2026-07-01T00:00",
                  "old_period_end":"2026-08-01T00:00"
                }
                """);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStatus("active");
        current.setPlanCode("basic_monthly");
        current.setStripeSubscriptionId("sub_current");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-07-01T00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-08-01T00:00"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_current");
        AtomicBoolean refunded = new AtomicBoolean(false);
        AtomicBoolean switched = new AtomicBoolean(false);
        List<Object> updateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return subscription;
            }

            @Override
            String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId) {
                refunded.set(true);
                return null;
            }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) {
                switched.set(true);
                return source;
            }
        };

        assertFalse(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_stale_upgrade",
                "pi_stale_upgrade"));
        assertTrue(refunded.get());
        assertFalse(switched.get());
        assertTrue(updateValues.contains("refunded"));
        assertTrue(updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("source_plan_changed")));
    }

    @Test
    void paidManualUpgradeWithCorruptQuoteSnapshotIsRefundedWithoutSwitching() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(34L);
        order.setOrderNo("RO_CORRUPT_UPGRADE_SNAPSHOT");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_monthly");
        order.setTargetPlanCode("pro_monthly");
        order.setStripeSubscriptionId("sub_current");
        order.setStripePaymentIntentId("pi_corrupt_upgrade");
        order.setBizContext("{\"current_net_paid_cents\":1999}");

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStatus("active");
        current.setPlanCode("plus_monthly");
        current.setStripeSubscriptionId("sub_current");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_current");
        AtomicBoolean refunded = new AtomicBoolean(false);
        AtomicBoolean switched = new AtomicBoolean(false);
        List<Object> updateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return subscription;
            }

            @Override
            String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId) {
                refunded.set(true);
                return null;
            }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) {
                switched.set(true);
                return source;
            }
        };

        assertFalse(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_corrupt_upgrade",
                "pi_corrupt_upgrade"));
        assertTrue(refunded.get());
        assertFalse(switched.get());
        assertTrue(updateValues.contains("refunded"));
        assertTrue(updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("quote_snapshot_invalid")));
    }

    @Test
    void paidManualUpgradeDuringDisputeIsRefundedWithoutSwitchingOrQuotaGrant() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(35L);
        order.setOrderNo("RO_UPGRADE_DURING_DISPUTE");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_monthly");
        order.setTargetPlanCode("pro_monthly");
        order.setStripeSubscriptionId("sub_disputed");
        order.setStripePaymentIntentId("pi_upgrade_during_dispute");
        order.setBizContext("""
                {
                  "source_invoice_id":"null",
                  "current_net_paid_cents":0,
                  "old_period_start":"2026-07-01T00:00",
                  "old_period_end":"2026-08-01T00:00"
                }
                """);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStatus("unpaid");
        current.setPlanCode("plus_monthly");
        current.setStripeSubscriptionId("sub_disputed");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-07-01T00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2026-08-01T00:00"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_disputed");
        AtomicBoolean refunded = new AtomicBoolean(false);
        AtomicBoolean switched = new AtomicBoolean(false);
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return subscription;
            }

            @Override
            String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId) {
                refunded.set(true);
                return null;
            }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) {
                switched.set(true);
                return source;
            }
        };

        assertFalse(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_upgrade_during_dispute",
                "pi_upgrade_during_dispute"));
        assertTrue(refunded.get());
        assertFalse(switched.get());
        verify(quotaGatewayProvider, never()).getIfAvailable();
    }

    @Test
    void paidAnnualUpgradeWithChangedSourceInvoiceIsRefundedWithoutSwitching() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(33L);
        order.setOrderNo("RO_STALE_ANNUAL_UPGRADE");
        order.setClerkUserId("user_1");
        order.setPlanCode("plus_yearly");
        order.setTargetPlanCode("pro_yearly");
        order.setStripeSubscriptionId("sub_annual");
        order.setStripePaymentIntentId("pi_stale_annual_upgrade");
        order.setBizContext("""
                {
                  "source_invoice_id":"in_original_quote",
                  "current_net_paid_cents":11988,
                  "old_period_start":"2026-01-01T00:00",
                  "old_period_end":"2027-01-01T00:00"
                }
                """);

        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStatus("active");
        current.setPlanCode("plus_yearly");
        current.setStripeSubscriptionId("sub_annual");
        current.setCurrentPeriodStart(LocalDateTime.parse("2026-01-01T00:00"));
        current.setCurrentPeriodEnd(LocalDateTime.parse("2027-01-01T00:00"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("usd"); currentPlan.setPriceCents(299);
        currentPlan.setPlanCode("plus_yearly");
        currentPlan.setStripePriceId("price_plus_yearly");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(currentPlan);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_annual");
        subscription.setLatestInvoice("in_newer_cycle");
        subscription.setCurrentPeriodStart(LocalDateTime.parse("2026-01-01T00:00").toEpochSecond(ZoneOffset.UTC));
        subscription.setCurrentPeriodEnd(LocalDateTime.parse("2027-01-01T00:00").toEpochSecond(ZoneOffset.UTC));
        SubscriptionItem item = new SubscriptionItem();
        Price price = new Price();
        price.setId("price_plus_yearly");
        item.setPrice(price);
        subscription.setItems(new com.stripe.model.SubscriptionItemCollection());
        subscription.getItems().setData(List.of(item));

        AtomicBoolean refunded = new AtomicBoolean(false);
        AtomicBoolean switched = new AtomicBoolean(false);
        List<Object> updateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                return subscription;
            }

            @Override
            String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId) {
                refunded.set(true);
                return null;
            }

            @Override
            Subscription updateStripeSubscription(
                    Subscription source,
                    SubscriptionUpdateParams params,
                    com.stripe.net.RequestOptions options) {
                switched.set(true);
                return source;
            }
        };

        assertFalse(service.attemptManualUpgradeSwitch(
                order,
                "user_1",
                "cs_stale_annual_upgrade",
                "pi_stale_annual_upgrade"));
        assertTrue(refunded.get());
        assertFalse(switched.get());
        assertTrue(updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("source_invoice_changed")));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"valid","refund","dispute","changed_transfer","changed_quote","wrong_months"})
    void annualTransferIsVerifiedAgainAtPayment(String scenario) {
        var h = annualTransferFixture(scenario);
        boolean ok = "valid".equals(scenario);
        assertEquals(ok,h.service.attemptManualUpgradeSwitch(h.order,"user_1","cs_pro","pi_pro"));
        assertEquals(ok,h.switched.get());
        assertFalse(h.refunded.get());
        if (!ok) {
            assertTrue(h.updateValues.contains("review_required"));
            verify(h.billingQuotaGateway,never()).grantUpgradeFromCheckout(any(),any(),any(),any(),any(),any());
        }
    }

    @Test
    void unpaidUpgradeCannotSwitchOrResumeRenewal() throws Exception {
        Session session = new Session();
        session.setMetadata(Map.of("purchase_type", "subscription_upgrade_manual",
                "clerk_user_id", "user_1", "upgrade_order_no", "RO_UNPAID"));
        session.setPaymentStatus("unpaid");
        invokeHandleCheckoutCompleted(service(), session);
        org.mockito.Mockito.verifyNoInteractions(rechargeOrderMapper, userSubscriptionMapper);
    }

    @Test
    void paidUpgradeOnlyClearsTheCancellationSeenAtCheckout() {
        for (Long checkoutCancellation : List.of(100L, 99L, 0L)) {
            var h = new AnnualSwitchHarness();
            var context = com.google.gson.JsonParser.parseString(h.newVersionSnapshot("in_plus_zero_new")).getAsJsonObject();
            if (checkoutCancellation > 0) context.addProperty("checkout_canceled_at", checkoutCancellation);
            h.order.setBizContext(context.toString());
            h.subscription.setCancelAtPeriodEnd(true);
            h.subscription.setCanceledAt(100L);
            assertTrue(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
            if (checkoutCancellation == 100L) assertEquals(false, h.sentParams.getCancelAtPeriodEnd());
            else assertNull(h.sentParams.getCancelAtPeriodEnd());
        }
    }

    @Test
    void creditedUpgradeRestartsQuotaEvenWhenProviderRetainsOriginalPeriodStart() {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(h.newVersionSnapshot("in_plus_zero_new"));
        var before = Instant.now().getEpochSecond();
        assertTrue(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        var start = ArgumentCaptor.forClass(Instant.class);
        var end = ArgumentCaptor.forClass(Instant.class);
        verify(h.billingQuotaGateway).grantUpgradeFromCheckout(eq("user_1"), eq("sub_annual"),
                eq("pro_yearly"), start.capture(), end.capture(), eq("RO_PRO_PAID"));
        assertTrue(start.getValue().getEpochSecond() >= before);
        var utc = start.getValue().atOffset(ZoneOffset.UTC);
        assertEquals(utc.plusYears(1).toEpochSecond(), h.sentParams.getTrialEnd());
        assertEquals(start.getValue().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)
                .plusMonths(1).toInstant(), end.getValue());
        assertEquals(SubscriptionUpdateParams.ProrationBehavior.NONE, h.sentParams.getProrationBehavior());
        var mirrored = new UserSubscriptionEntity();
        h.service.applySubscription(mirrored, h.switchedSubscription, h.proPlan, false, false, null, null, LocalDateTime.now());
        assertEquals(h.periodStart, mirrored.getCurrentPeriodStart());
        assertEquals(utc.plusYears(1).toLocalDateTime(), mirrored.getCurrentPeriodEnd());
        assertEquals(start.getValue(), mirrored.getQuotaPeriodStart().atZone(java.time.ZoneId.of(mirrored.getQuotaPeriodTimeZone())).toInstant());
        assertEquals(com.studyagent.service.domain.billing.IntroTrialPlans.PHASE_STANDARD, mirrored.getSubscriptionPhase());
        LocalDateTime nextWindow = mirrored.getQuotaPeriodEnd();
        mirrored.setQuotaPeriodStart(nextWindow);
        mirrored.setQuotaPeriodEnd(nextWindow.plusMonths(1));
        h.switchedSubscription.setCancelAtPeriodEnd(true);
        h.service.applySubscription(mirrored, h.switchedSubscription, h.proPlan, false, false, null, null, nextWindow);
        assertEquals(nextWindow, mirrored.getQuotaPeriodStart());
        assertTrue(mirrored.getCancelAtPeriodEnd());
        h.switchedSubscription.setCancelAtPeriodEnd(false);
        h.switchedSubscription.setCurrentPeriodStart(utc.plusYears(1).toEpochSecond());
        h.switchedSubscription.setCurrentPeriodEnd(utc.plusYears(2).toEpochSecond());
        h.switchedSubscription.setStatus("active");
        h.service.applySubscription(mirrored, h.switchedSubscription, h.proPlan, false, false, null, null, LocalDateTime.now());
        assertEquals(utc.plusYears(1).toLocalDateTime(), mirrored.getQuotaPeriodStart());
        assertFalse(h.refunded.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void annualUpgradeTimeoutKeepsOriginalBoundaryAndNeverRefundsAppliedSwitch(boolean applied) {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(h.newVersionSnapshot("in_plus_zero_new"));
        h.failSwitch = true;
        assertFalse(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        assertTrue(h.updateValues.contains("switch_failed"));
        var first = h.sentParams;
        assertTrue(h.updateValues.contains(h.order.getBizContext()));
        h.order.setStatus("switch_failed");
        h.failSwitch = false;
        h.sentParams = null;
        if (applied) h.subscription.setMetadata((Map<String, String>) first.getMetadata());
        assertEquals(!applied, h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        assertFalse(h.refunded.get());
        if (applied) {
            assertNull(h.sentParams);
            assertTrue(h.updateValues.contains("review_required"));
            verify(h.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
        } else {
            assertEquals(first.getTrialEnd(), h.sentParams.getTrialEnd());
            assertEquals(first.getMetadata(), h.sentParams.getMetadata());
        }
    }

    @Test
    void legacyAnnualStartAndRemoteTargetCannotProveAnUnappliedCheckout() {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(h.newVersionSnapshot("in_plus_zero_new"));
        h.current.setPlanCode("pro_yearly");
        h.subscription.setItems(h.switchedSubscription.getItems());
        h.subscription.setMetadata(Map.of("paid_annual_upgrade_start", String.valueOf(h.startEpoch)));
        assertFalse(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        assertFalse(h.refunded.get());
        assertFalse(h.switched.get());
        assertTrue(h.updateValues.contains("review_required"));
    }

    @Test
    void annualUpgradeCannotCompleteWithOldEndOrRefundAnUncertainSwitch() {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(h.newVersionSnapshot("in_plus_zero_new"));
        h.ignoreNewEnd = true;
        assertFalse(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        assertTrue(h.updateValues.contains("review_required"));
        assertFalse(h.refunded.get());
        verify(h.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void paidAnnualUpgradeWithTechnicalInvoiceChangedButRealSourceUnchangedContinuesSwitch() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertTrue(switched);
        assertFalse(harness.refunded.get());
        assertTrue(harness.switched.get());
        verify(harness.billingQuotaGateway).grantUpgradeFromCheckout(
                eq("user_1"), eq("sub_annual"), eq("pro_yearly"), any(), any(), eq("RO_PRO_PAID"));
    }

    @Test
    void paidAnnualUpgradeWithChangedNetPaidIsRefundedWithoutSwitching() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        harness.charges.get("ch_plus_paid").setAmountRefunded(13159L);
        harness.charges.get("ch_plus_paid").setRefunded(true);

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertTrue(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("upgrade_source_credit_changed")));
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void paidLegacyZeroCreditAnnualUpgradeIsMarkedReviewWithoutRefundSwitchOrQuota() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext("""
                {
                  "current_interval":"year",
                  "target_interval":"year",
                  "remaining_annual_months_excluding_current":11,
                  "source_invoice_id":"null",
                  "current_net_paid_cents":0,
                  "old_period_start":"%s",
                  "old_period_end":"%s"
                }
                """.formatted(harness.periodStart, harness.periodEnd));

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("legacy_zero_credit_quote_review")));
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void paidAnnualUpgradeReadTimeoutDoesNotRefundSwitchOrGrantQuota() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        harness.throwOnPaidInvoiceRead = true;

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void paidAnnualUpgradeWithTechnicalZeroInvoicePeriodMismatchStillContinuesSwitch() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        harness.invoices.get("in_plus_zero_new").setPeriodStart(harness.startEpoch);
        harness.invoices.get("in_plus_zero_new").setPeriodEnd(harness.startEpoch);

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertTrue(switched);
        assertFalse(harness.refunded.get());
        assertTrue(harness.switched.get());
    }

    @Test
    void paidLegacyZeroCreditAnnualUpgradeWithNonEmptySourceInvoiceIsReviewRequired() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext("""
                {
                  "source_invoice_id":"in_plus_zero_new",
                  "current_net_paid_cents":0,
                  "remaining_annual_months_excluding_current":11,
                  "old_period_start":"%s",
                  "old_period_end":"%s"
                }
                """.formatted(harness.periodStart, harness.periodEnd));

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("legacy_zero_credit_quote_review")));
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void monthToYearManualUpgradeWithNonAnnualSnapshotContinuesSwitch() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.current.setPlanCode("plus_monthly");
        harness.plusPlan.setPlanCode("plus_monthly");
        harness.plusPlan.setBillingInterval("month");
        harness.plusPlan.setStripePriceId("price_plus_monthly");
        harness.subscription.getItems().getData().get(0).getPrice().setId("price_plus_monthly");
        harness.order.setPlanCode("plus_monthly");
        harness.order.setUpgradeChargeType("annual_full");
        harness.order.setPriceCents(226800);
        harness.order.setQuotedAmountCents(226800);
        harness.order.setBizContext("""
                {
                  "snapshot_version":2,
                  "source_type":"not_applicable",
                  "source_invoice_id":"null",
                  "source_order_no":null,
                  "source_payment_intent_id":null,
                  "subscription_latest_invoice_id":"in_plus_zero_new",
                  "current_net_paid_cents":0,
                  "remaining_annual_months_excluding_current":0,
                  "credit_cents":0,
                  "switch_strategy":"annual_full",
                  "current_interval":"month",
                  "target_interval":"year",
                  "old_period_start":"%s",
                  "old_period_end":"%s"
                }
                """.formatted(harness.periodStart, harness.periodEnd));

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertTrue(switched);
        assertFalse(harness.refunded.get());
        assertTrue(harness.switched.get());
    }

    @Test
    void paidAnnualUpgradeWithFailedChargeDoesNotSwitchRefundOrGrantQuota() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        com.stripe.model.Charge charge = harness.charges.get("ch_plus_paid");
        charge.setPaid(false);
        charge.setStatus("failed");
        charge.setAmountCaptured(0L);

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("upgrade_source_unavailable")));
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    @Test
    void paidAnnualUpgradeWithInvoiceAmountConflictDoesNotSwitchRefundOrGrantQuota() {
        for (long conflictingAmount : new long[]{90000L, 50000L}) {
            AnnualSwitchHarness harness = new AnnualSwitchHarness();
            harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
            harness.invoices.get("in_plus_paid").setAmountPaid(conflictingAmount);

            boolean switched = harness.service.attemptManualUpgradeSwitch(
                    harness.order, "user_1", "cs_pro", "pi_pro");

            assertFalse(switched, "amount=" + conflictingAmount);
            assertFalse(harness.refunded.get(), "amount=" + conflictingAmount);
            assertFalse(harness.switched.get(), "amount=" + conflictingAmount);
            assertTrue(harness.updateValues.stream().anyMatch(
                    value -> value instanceof String text && text.contains("upgrade_source_unavailable")));
            verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
        }
    }

    @Test
    void paidAnnualUpgradeWithConsistentlyChangedNetPaidIsStillRefunded() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        harness.invoices.get("in_plus_paid").setAmountPaid(50000L);
        harness.invoices.get("in_plus_paid").setSubtotal(63159L);
        harness.invoices.get("in_plus_paid").setSubtotalExcludingTax(63159L);
        harness.paymentIntents.get("pi_plus").setAmountReceived(50000L);
        harness.charges.get("ch_plus_paid").setAmountCaptured(50000L);

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertTrue(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("upgrade_source_credit_changed")));
    }

    @Test
    void monthToYearCallbackPeriodMatchesInUtcAndAppZone() {
        for (java.time.ZoneId zone : List.of(ZoneOffset.UTC,
                com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)) {
            AnnualSwitchHarness harness = new AnnualSwitchHarness();
            harness.current.setPlanCode("plus_monthly");
            harness.plusPlan.setPlanCode("plus_monthly");
            harness.plusPlan.setBillingInterval("month");
            harness.plusPlan.setStripePriceId("price_plus_monthly");
            harness.subscription.getItems().getData().get(0).getPrice().setId("price_plus_monthly");
            harness.order.setPlanCode("plus_monthly");
            harness.order.setUpgradeChargeType("annual_full");
            harness.order.setPriceCents(226800);
            harness.order.setQuotedAmountCents(226800);
            LocalDateTime monthEnd = harness.periodStart.plusMonths(1);
            long startEpoch = harness.periodStart.toEpochSecond(ZoneOffset.UTC);
            long endEpoch = monthEnd.toEpochSecond(ZoneOffset.UTC);
            harness.subscription.setCurrentPeriodStart(startEpoch);
            harness.subscription.setCurrentPeriodEnd(endEpoch);
            harness.current.setCurrentPeriodTimeZone(zone.getId());
            harness.current.setCurrentPeriodStart(
                    Instant.ofEpochSecond(startEpoch).atZone(zone).toLocalDateTime());
            harness.current.setCurrentPeriodEnd(
                    Instant.ofEpochSecond(endEpoch).atZone(zone).toLocalDateTime());
            harness.order.setBizContext("""
                    {
                      "snapshot_version":2,
                      "source_type":"not_applicable",
                      "source_invoice_id":"null",
                      "source_order_no":null,
                      "source_payment_intent_id":null,
                      "subscription_latest_invoice_id":"in_plus_zero_new",
                      "current_net_paid_cents":0,
                      "remaining_annual_months_excluding_current":0,
                      "credit_cents":0,
                      "switch_strategy":"annual_full",
                      "current_interval":"month",
                      "target_interval":"year",
                      "old_period_start":"%s",
                      "old_period_end":"%s"
                    }
                    """.formatted(harness.current.getCurrentPeriodStart(), harness.current.getCurrentPeriodEnd()));

            boolean switched = harness.service.attemptManualUpgradeSwitch(
                    harness.order, "user_1", "cs_pro", "pi_pro");

            assertTrue(switched, zone.getId());
            assertFalse(harness.refunded.get(), zone.getId());
            assertTrue(harness.switched.get(), zone.getId());
        }
    }

    @Test
    void annualCallbackSnapshotMatchesWhenUserRowTimezoneChangesButInstantSame() {
        for (java.time.ZoneId zone : List.of(ZoneOffset.UTC,
                com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)) {
            AnnualSwitchHarness harness = new AnnualSwitchHarness();
            harness.current.setCurrentPeriodTimeZone(zone.getId());
            harness.current.setCurrentPeriodStart(
                    Instant.ofEpochSecond(harness.startEpoch).atZone(zone).toLocalDateTime());
            harness.current.setCurrentPeriodEnd(
                    Instant.ofEpochSecond(harness.endEpoch).atZone(zone).toLocalDateTime());
            harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));

            boolean switched = harness.service.attemptManualUpgradeSwitch(
                    harness.order, "user_1", "cs_pro", "pi_pro");

            assertTrue(switched, zone.getId());
            assertFalse(harness.refunded.get(), zone.getId());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "missingRemoteEnd", "invertedRemote", "localDrift", "invalidLocalZone",
            "missingLocalEnd", "invalidSnapshotZone", "malformedStart", "missingStart", "ambiguousZone", "legacyDefaultUtc"
    })
    void unverifiedPeriodNeverTriggersRefundOrSwitch(String scenario) {
        AnnualSwitchHarness h = new AnnualSwitchHarness();
        h.current.setCurrentPeriodTimeZone("UTC");
        var snapshot = com.stripe.net.ApiResource.GSON.fromJson(
                h.newVersionSnapshot("in_plus_zero_old"), com.google.gson.JsonObject.class);
        snapshot.addProperty("old_period_time_zone", "UTC");
        switch (scenario) {
            case "missingRemoteEnd" -> h.subscription.setCurrentPeriodEnd(null);
            case "invertedRemote" -> h.subscription.setCurrentPeriodEnd(h.startEpoch);
            case "localDrift" -> h.current.setCurrentPeriodStart(h.periodStart.plusMinutes(1));
            case "invalidLocalZone" -> h.current.setCurrentPeriodTimeZone("Invalid/Zone");
            case "missingLocalEnd" -> h.current.setCurrentPeriodEnd(null);
            case "invalidSnapshotZone" -> snapshot.addProperty("old_period_time_zone", "Invalid/Zone");
            case "malformedStart" -> snapshot.addProperty("old_period_start", "bad-date");
            case "missingStart" -> snapshot.remove("old_period_start");
            case "legacyDefaultUtc" -> {
                h.current.setCurrentPeriodTimeZone(null);
                h.current.setCurrentPeriodStart(h.periodStart.plusHours(8));
                h.current.setCurrentPeriodEnd(h.periodEnd.plusHours(8));
                snapshot.addProperty("old_period_start", h.current.getCurrentPeriodStart().toString());
                snapshot.addProperty("old_period_end", h.current.getCurrentPeriodEnd().toString());
            }
            case "ambiguousZone" -> {
                snapshot.remove("old_period_time_zone");
                snapshot.addProperty("old_period_start", h.periodStart.minusHours(2).toString());
            }
            default -> throw new AssertionError(scenario);
        }
        h.order.setBizContext(snapshot.toString());
        assertFalse(h.service.attemptManualUpgradeSwitch(h.order, "user_1", "cs_pro", "pi_pro"));
        assertFalse(h.refunded.get());
        assertFalse(h.switched.get());
        assertTrue(h.updateValues.contains("switch_failed"));
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @Test
    void versionedSnapshotWithConfirmedPeriodChangeIsRefundedWithoutSwitching() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old")
                .replace("{", "{\"old_period_time_zone\":\"UTC\","));
        LocalDateTime newStart = harness.periodStart.plusDays(1);
        LocalDateTime newEnd = harness.periodEnd.plusDays(1);
        harness.current.setCurrentPeriodTimeZone("UTC");
        harness.current.setCurrentPeriodStart(newStart);
        harness.current.setCurrentPeriodEnd(newEnd);
        harness.subscription.setCurrentPeriodStart(newStart.toEpochSecond(ZoneOffset.UTC));
        harness.subscription.setCurrentPeriodEnd(newEnd.toEpochSecond(ZoneOffset.UTC));

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertTrue(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("upgrade_source_period_changed")));
    }

    @Test
    void legacySnapshotWithAmbiguousPeriodChangeIsBlockedWithoutRefund() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setBizContext("""
                {
                  "source_invoice_id":"in_plus_paid",
                  "current_net_paid_cents":63159,
                  "old_period_start":"2020-01-01T00:00",
                  "old_period_end":"2021-01-01T00:00"
                }
                """);

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        assertTrue(harness.updateValues.stream().anyMatch(
                value -> value instanceof String text && text.contains("upgrade_source_period_unverified")));
    }

    @Test
    void duplicateCompletedManualUpgradeEventDoesNotRefundSwitchOrGrantQuota() {
        AnnualSwitchHarness harness = new AnnualSwitchHarness();
        harness.order.setStatus("completed");
        harness.order.setBizContext(harness.newVersionSnapshot("in_plus_zero_old"));
        harness.markSwitchingResult = 0;

        boolean switched = harness.service.attemptManualUpgradeSwitch(
                harness.order, "user_1", "cs_pro", "pi_pro");

        assertFalse(switched);
        assertFalse(harness.refunded.get());
        assertFalse(harness.switched.get());
        verify(harness.billingQuotaGateway, never()).grantUpgradeFromCheckout(any(), any(), any(), any(), any(), any());
    }

    private AnnualSwitchHarness annualTransferFixture(String scenario) {
        var h = new AnnualSwitchHarness();
        h.sourceOrder.setBizContext("""
                {"snapshot_version":2,"source_type":"renewal_invoice","source_invoice_id":"in_basic_paid",
                 "current_interval":"year","target_interval":"year","current_net_paid_cents":61900,
                 "remaining_annual_months_excluding_current":11,"credit_cents":56741,
                 "old_period_start":"%s","old_period_end":"%s","old_period_time_zone":"UTC"}
                """.formatted(h.periodStart,h.periodEnd));
        h.addInvoice("in_basic_paid",61900,61900,"hkd","sub_annual","ch_basic_paid");
        var charge = new com.stripe.model.Charge();
        charge.setId("ch_basic_paid"); charge.setPaid(true); charge.setStatus("succeeded");
        charge.setAmount(61900L); charge.setAmountCaptured(61900L); charge.setCurrency("hkd");
        charge.setAmountRefunded("refund".equals(scenario) ? 1000L : 0L);
        charge.setDisputed("dispute".equals(scenario));
        h.charges.put("ch_basic_paid",charge);
        var ctx = com.google.gson.JsonParser.parseString(h.newVersionSnapshot("in_plus_zero_new")).getAsJsonObject();
        ctx.addProperty("snapshot_version",3);
        ctx.addProperty("target_price_cents",226800);
        ctx.addProperty("carried_credit_cents","changed_transfer".equals(scenario) ? 56740 : 56741);
        ctx.addProperty("credit_cents",109908);
        if ("wrong_months".equals(scenario)) ctx.addProperty("remaining_annual_months_excluding_current",10);
        h.order.setBizContext(ctx.toString());
        h.order.setPriceCents(116892);
        h.order.setQuotedAmountCents("changed_quote".equals(scenario) ? 116893 : 116892);
        return h;
    }

    private final class AnnualSwitchHarness {
        private final LocalDateTime periodStart = LocalDateTime.now().minusDays(19).withNano(0);
        private final LocalDateTime periodEnd = periodStart.plusYears(1);
        private final long startEpoch = periodStart.toEpochSecond(ZoneOffset.UTC);
        private final long endEpoch = periodEnd.toEpochSecond(ZoneOffset.UTC);
        private final UserSubscriptionEntity current = new UserSubscriptionEntity();
        private final SubscriptionPlanEntity plusPlan = new SubscriptionPlanEntity();
        private final SubscriptionPlanEntity proPlan = new SubscriptionPlanEntity();
        private final Subscription subscription = new Subscription();
        private final Subscription switchedSubscription = new Subscription();
        private final RechargeOrderEntity order = new RechargeOrderEntity();
        private final RechargeOrderEntity sourceOrder = new RechargeOrderEntity();
        private final Map<String, Invoice> invoices = new java.util.LinkedHashMap<>();
        private final Map<String, com.stripe.model.Charge> charges = new java.util.LinkedHashMap<>();
        private final Map<String, Session> sessions = new java.util.LinkedHashMap<>();
        private final Map<String, com.stripe.model.PaymentIntent> paymentIntents = new java.util.LinkedHashMap<>();
        private final AtomicBoolean refunded = new AtomicBoolean(false);
        private final AtomicBoolean switched = new AtomicBoolean(false);
        private final List<Object> updateValues = new ArrayList<>();
        private final BillingQuotaGateway billingQuotaGateway = org.mockito.Mockito.mock(BillingQuotaGateway.class);
        private boolean throwOnPaidInvoiceRead;
        private boolean ignoreNewEnd;
        private boolean failSwitch;
        private SubscriptionUpdateParams sentParams;
        private int markSwitchingResult = 1;
        private final StripeBillingWebhookService service;

        private AnnualSwitchHarness() {
            current.setId(60L);
            current.setClerkUserId("user_1");
            current.setPlanCode("plus_yearly");
            current.setTier("plus");
            current.setStatus("active");
            current.setStripeCustomerId("cus_123");
            current.setStripeSubscriptionId("sub_annual");
            current.setCurrentPeriodStart(periodStart);
            current.setCurrentPeriodEnd(periodEnd);
            current.setCurrency("hkd");

            plusPlan.setPlanCode("plus_yearly");
            plusPlan.setTier("plus");
            plusPlan.setBillingInterval("year");
            plusPlan.setPriceCents(119900);
            plusPlan.setCurrency("hkd");
            plusPlan.setStripePriceId("price_plus_yearly");
            plusPlan.setIsActive(true);
            proPlan.setPlanCode("pro_yearly");
            proPlan.setTier("pro");
            proPlan.setBillingInterval("year");
            proPlan.setPriceCents(226800);
            proPlan.setCurrency("hkd");
            proPlan.setStripePriceId("price_pro_yearly");
            proPlan.setIsActive(true);

            order.setId(61L);
            order.setOrderNo("RO_PRO_PAID");
            order.setOrderType("subscription_upgrade_manual");
            order.setClerkUserId("user_1");
            order.setPlanCode("plus_yearly");
            order.setTargetPlanCode("pro_yearly");
            order.setStripeSubscriptionId("sub_annual");
            order.setStripeSessionId("cs_pro");
            order.setStripePaymentIntentId("pi_pro");
            order.setCurrency("hkd");
            order.setPriceCents(168905);
            order.setQuotedAmountCents(168905);
            order.setUpgradeChargeType("annual_diff");
            order.setStatus("paid");

            sourceOrder.setId(62L);
            sourceOrder.setOrderNo("RO_PLUS_PAID");
            sourceOrder.setOrderType("subscription_upgrade_manual");
            sourceOrder.setClerkUserId("user_1");
            sourceOrder.setPlanCode("basic_yearly");
            sourceOrder.setTargetPlanCode("plus_yearly");
            sourceOrder.setStripeSubscriptionId("sub_annual");
            sourceOrder.setStripeSessionId("cs_plus");
            sourceOrder.setStripePaymentIntentId(null);
            sourceOrder.setStripeInvoiceId(null);
            sourceOrder.setCurrency("hkd");
            sourceOrder.setPriceCents(63159);
            sourceOrder.setQuotedAmountCents(63159);
            sourceOrder.setUpgradeChargeType("annual_diff");
            sourceOrder.setStatus("completed");
            sourceOrder.setUpgradeEffectiveAt(periodStart);
            sourceOrder.setPaidAt(periodStart);

            subscription.setId("sub_annual");
            subscription.setCurrency("hkd");
            subscription.setCustomer("cus_123");
            subscription.setStatus("active");
            subscription.setCurrentPeriodStart(startEpoch);
            subscription.setCurrentPeriodEnd(endEpoch);
            subscription.setLatestInvoice("in_plus_zero_new");
            SubscriptionItem item = new SubscriptionItem();
            item.setId("si_annual");
            item.setQuantity(1L);
            Price price = new Price();
            price.setId("price_plus_yearly");
            item.setPrice(price);
            subscription.setItems(new com.stripe.model.SubscriptionItemCollection());
            subscription.getItems().setData(List.of(item));

            switchedSubscription.setId("sub_annual");
            switchedSubscription.setCurrency("hkd");
            switchedSubscription.setCustomer("cus_123");
            switchedSubscription.setStatus("active");
            switchedSubscription.setCurrentPeriodStart(startEpoch);
            switchedSubscription.setCurrentPeriodEnd(endEpoch);
            switchedSubscription.setMetadata(Map.of("clerk_user_id", "user_1"));
            SubscriptionItem switchedItem = new SubscriptionItem();
            switchedItem.setId("si_annual");
            switchedItem.setQuantity(1L);
            Price switchedPrice = new Price();
            switchedPrice.setId("price_pro_yearly");
            switchedItem.setPrice(switchedPrice);
            switchedSubscription.setItems(new com.stripe.model.SubscriptionItemCollection());
            switchedSubscription.getItems().setData(List.of(switchedItem));

            addInvoice("in_plus_paid", 63159L, 63159L, "hkd", null, "ch_plus_paid");
            addInvoice("in_plus_zero_new", 0L, 0L, "hkd", "sub_annual", null);
            addInvoice("in_plus_zero_old", 0L, 0L, "hkd", "sub_annual", null);
            com.stripe.model.Charge charge = new com.stripe.model.Charge();
            charge.setId("ch_plus_paid");
            charge.setAmountRefunded(0L);
            charge.setDisputed(false);
            charge.setPaid(true);
            charge.setStatus("succeeded");
            charge.setAmount(63159L);
            charge.setAmountCaptured(63159L);
            charge.setCurrency("hkd");
            charges.put("ch_plus_paid", charge);

            Session plusSession = new Session();
            plusSession.setId("cs_plus");
            plusSession.setPaymentStatus("paid");
            plusSession.setStatus("complete");
            plusSession.setCustomer("cus_123");
            plusSession.setCurrency("hkd");
            plusSession.setPaymentIntent("pi_plus");
            plusSession.setInvoice("in_plus_paid");
            plusSession.setAmountTotal(63159L);
            plusSession.setMetadata(Map.of(
                    "purchase_type", "subscription_upgrade_manual",
                    "upgrade_order_no", "RO_PLUS_PAID",
                    "clerk_user_id", "user_1",
                    "current_subscription_id", "sub_annual",
                    "target_plan_code", "plus_yearly"));
            sessions.put("cs_plus", plusSession);

            com.stripe.model.PaymentIntent pi = new com.stripe.model.PaymentIntent();
            pi.setId("pi_plus");
            pi.setStatus("succeeded");
            pi.setCurrency("hkd");
            pi.setCustomer("cus_123");
            pi.setAmount(63159L);
            pi.setAmountReceived(63159L);
            pi.setInvoice("in_plus_paid");
            paymentIntents.put("pi_plus", pi);
            var upgradePayment = new com.stripe.model.PaymentIntent();
            upgradePayment.setId("pi_pro");
            upgradePayment.setStatus("succeeded");
            upgradePayment.setCurrency("hkd");
            upgradePayment.setAmountReceived(168905L);
            upgradePayment.setLatestCharge("ch_pro");
            paymentIntents.put("pi_pro", upgradePayment);
            var upgradeCharge = new com.stripe.model.Charge();
            upgradeCharge.setId("ch_pro");
            upgradeCharge.setPaymentIntent("pi_pro");
            upgradeCharge.setCurrency("hkd");
            upgradeCharge.setAmountCaptured(168905L);
            upgradeCharge.setPaid(true);
            upgradeCharge.setCaptured(true);
            upgradeCharge.setAmountRefunded(0L);
            upgradeCharge.setRefunded(false);
            upgradeCharge.setDisputed(false);
            charges.put("ch_pro",upgradeCharge);

            org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
            org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenAnswer(invocation -> {
                Object w = invocation.getArgument(0);
                String condition = "";
                if (w instanceof LambdaQueryWrapper<?> q) {
                    q.getSqlSegment();
                    condition = String.valueOf(q.getParamNameValuePairs().values());
                }
                return condition.contains("pro_yearly") || condition.contains("price_pro_yearly")
                        ? proPlan : plusPlan;
            });
            org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(sourceOrder));
            org.mockito.Mockito.lenient().when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
                Object wrapperObject = invocation.getArgument(1);
                if (wrapperObject instanceof LambdaUpdateWrapper<?> wrapper) {
                    updateValues.addAll(wrapper.getParamNameValuePairs().values());
                }
                return markSwitchingResult;
            });
            org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

            service = new StripeBillingWebhookService(
                    webhookEventMapper,
                    userSubscriptionMapper,
                    subscriptionPlanMapper,
                    addonPackageDefMapper,
                    rechargeOrderMapper,
                    analyticsService,
                    quotaGatewayProvider,
                    billingRobotNotifyGatewayProvider,
                    billingDomainServiceProvider,
                    transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(
                            org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class),
                            new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()),
                    zonePricing) {
                @Override
                Subscription retrieveStripeSubscription(String subscriptionId) {
                    return subscription;
                }

                @Override
                Invoice retrieveStripeInvoice(String invoiceId) throws com.stripe.exception.StripeException {
                    if (throwOnPaidInvoiceRead && "in_plus_paid".equals(invoiceId)) {
                        throw new com.stripe.exception.ApiConnectionException("timeout");
                    }
                    return invoices.get(invoiceId);
                }

                @Override
                com.stripe.model.Charge retrieveStripeCharge(String chargeId) {
                    return charges.get(chargeId);
                }

                @Override
                Session retrieveStripeCheckoutSession(String sessionId) {
                    return sessions.get(sessionId);
                }

                @Override
                com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String paymentIntentId) {
                    return paymentIntents.get(paymentIntentId);
                }

                @Override
                String manualUpgradeRefundReview(RechargeOrderEntity order, String paymentIntentId, String sessionId) {
                    refunded.set(true);
                    return null;
                }

                @Override
                Subscription updateStripeSubscription(
                        Subscription source,
                        SubscriptionUpdateParams params,
                        com.stripe.net.RequestOptions options) {
                    switched.set(true);
                    sentParams = params;
                    if (failSwitch) throw new IllegalStateException("lost switch response");
                    if (!ignoreNewEnd && params.getTrialEnd() instanceof Long end) {
                        switchedSubscription.setTrialEnd(end);
                        switchedSubscription.setCurrentPeriodEnd(end);
                        switchedSubscription.setStatus("trialing");
                        switchedSubscription.setMetadata((Map<String, String>) params.getMetadata());
                    }
                    return switchedSubscription;
                }
            };
        }

        private void addInvoice(String id, long amountPaid, long subtotal, String currency,
                                String subscriptionId, String chargeId) {
            Invoice invoice = new Invoice();
            invoice.setId(id);
            invoice.setCurrency(currency);
            invoice.setAmountPaid(amountPaid);
            invoice.setSubtotal(subtotal);
            invoice.setSubtotalExcludingTax(subtotal);
            invoice.setPaid(true);
            invoice.setStatus("paid");
            invoice.setCustomer("cus_123");
            invoice.setSubscription(subscriptionId);
            invoice.setCharge(chargeId);
            invoice.setPeriodStart(startEpoch);
            invoice.setPeriodEnd(endEpoch);
            invoices.put(id, invoice);
        }

        private String newVersionSnapshot(String latestInvoiceId) {
            return """
                    {
                      "snapshot_version":2,
                      "source_type":"manual_upgrade",
                      "source_order_no":"RO_PLUS_PAID",
                      "source_invoice_id":"in_plus_paid",
                      "source_payment_intent_id":"pi_plus",
                      "subscription_latest_invoice_id":"%s",
                      "current_net_paid_cents":63159,
                      "remaining_annual_months_excluding_current":11,
                      "credit_cents":57895,
                      "switch_strategy":"annual_diff",
                      "current_interval":"year",
                      "target_interval":"year",
                      "old_period_start":"%s",
                      "old_period_end":"%s"
                    }
                    """.formatted(latestInvoiceId, periodStart, periodEnd);
        }
    }

    @Test
    void resolveMirroredScheduleIdPreservesStripeScheduleUntilPendingPlanActivates() {
        var current = activeSubscription();
        current.setStripeScheduleId("sub_sched_123");
        var remote = new Subscription();
        remote.setId(current.getStripeSubscriptionId());
        remote.setSchedule("sub_sched_123");
        assertEquals("sub_sched_123", StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, false, false));
        assertNull(StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, true, false));
        assertNull(StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, false, true));

        current.setSubscriptionPhase("intro");
        assertEquals("sub_sched_123", StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, false, true));
        remote.setId("sub_other");
        assertNull(StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, false, true));
        remote.setId(current.getStripeSubscriptionId());
        remote.setSchedule(null);
        assertNull(StripeBillingWebhookService.resolveMirroredScheduleId(current, remote, false, true));
    }

    @Test
    void pendingPlanActivationIsNotTreatedAsUpgradeWithoutUpgradeSignals() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setPlanCode("plus_yearly");
        existing.setPendingPlanCode("basic_yearly");

        Invoice invoice = new Invoice();
        invoice.setBillingReason("subscription_cycle");

        assertFalse(StripeBillingWebhookService.isPendingPlanActivationUpgrade(
                existing,
                "basic_yearly",
                "basic",
                invoice,
                null));
    }

    @Test
    void pendingPlanActivationDowngradeIsNotTreatedAsUpgradeEvenWithSubscriptionUpdateInvoice() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setTier("plus");
        existing.setPlanCode("plus_monthly");
        existing.setPendingPlanCode("basic_yearly");

        Invoice invoice = new Invoice();
        invoice.setBillingReason("subscription_update");

        assertFalse(StripeBillingWebhookService.isPendingPlanActivationUpgrade(
                existing,
                "basic_yearly",
                "basic",
                invoice,
                null));
    }

    @Test
    void pendingPlanActivationHigherTierIsTreatedAsUpgradeWhenInvoiceSignalsSubscriptionUpdate() {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setTier("basic");
        existing.setPlanCode("basic_monthly");
        existing.setPendingPlanCode("plus_yearly");

        Invoice invoice = new Invoice();
        invoice.setBillingReason("subscription_update");

        assertTrue(StripeBillingWebhookService.isPendingPlanActivationUpgrade(
                existing,
                "plus_yearly",
                "plus",
                invoice,
                null));
    }

    @Test
    void manualUpgradeInvoiceDoesNotGrantUpgradeQuotaAgainAfterCheckoutGrantSucceeded() {
        RechargeOrderEntity manualUpgradeOrder = new RechargeOrderEntity();
        manualUpgradeOrder.setOrderType("subscription_upgrade_manual");
        manualUpgradeOrder.setStatus("completed");

        assertFalse(StripeBillingWebhookService.shouldApplyQuotaGrantForInvoice(true, manualUpgradeOrder));
    }

    @Test
    void manualUpgradeInvoiceStillGrantsQuotaWhenCheckoutGrantPreviouslyFailed() {
        RechargeOrderEntity manualUpgradeOrder = new RechargeOrderEntity();
        manualUpgradeOrder.setOrderType("subscription_upgrade_manual");
        manualUpgradeOrder.setStatus("quota_failed");

        assertTrue(StripeBillingWebhookService.shouldApplyQuotaGrantForInvoice(true, manualUpgradeOrder));
    }

    @Test
    void nonUpgradeInvoiceStillAppliesResetGrantEvenWhenManualUpgradeOrderExists() {
        RechargeOrderEntity manualUpgradeOrder = new RechargeOrderEntity();
        manualUpgradeOrder.setOrderType("subscription_upgrade_manual");
        manualUpgradeOrder.setStatus("completed");

        assertTrue(StripeBillingWebhookService.shouldApplyQuotaGrantForInvoice(false, manualUpgradeOrder));
    }

    @Test
    void annualUpgradeUsesCalendarYearAndLeavesMonthlyAndTrialRulesAlone() {
        var h = new AnnualSwitchHarness();
        var now = LocalDateTime.parse("2028-02-29T23:59:59");
        for (String charge : List.of("annual_full", "annual_diff")) {
            h.order.setUpgradeChargeType(charge);
            var strategy = StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(h.order,h.plusPlan,h.proPlan,now);
            assertEquals(LocalDateTime.parse("2029-02-28T23:59:59").toEpochSecond(ZoneOffset.UTC), strategy.trialEndEpoch());
            assertEquals(now.toEpochSecond(ZoneOffset.UTC), strategy.annualStartEpoch());
        }
        h.order.setUpgradeChargeType("annual_full");
        h.plusPlan.setPlanCode("pro_trial_to_monthly");
        assertNull(StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(h.order,h.plusPlan,h.proPlan,now).annualStartEpoch());
        h.plusPlan.setPlanCode("plus_monthly");
        h.plusPlan.setBillingInterval("month");
        assertNull(StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(h.order,h.plusPlan,h.proPlan,now).annualStartEpoch());
    }

    @Test
    void annualDiffManualUpgradeStartsFullYear() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setUpgradeChargeType("annual_diff");

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("usd"); currentPlan.setPriceCents(299);
        currentPlan.setBillingInterval("year"); currentPlan.setTier("basic");
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("usd"); targetPlan.setPriceCents(7999);
        targetPlan.setBillingInterval("year"); targetPlan.setTier("pro");

        StripeBillingWebhookService.ManualUpgradeSwitchStrategy strategy =
                StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(
                        order,
                        currentPlan,
                        targetPlan,
                        java.time.LocalDateTime.parse("2026-06-24T12:00:00"));

        assertEquals(StripeBillingWebhookService.ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL, strategy.mode());
        assertEquals(LocalDateTime.parse("2027-06-24T12:00:00").toEpochSecond(ZoneOffset.UTC), strategy.trialEndEpoch());
    }

    @Test
    void annualDiffResetsEvenWhenCreditRoundsToZero() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setUpgradeChargeType("annual_diff");
        order.setQuotedAmountCents(226800);

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("hkd");
        currentPlan.setBillingInterval("year"); currentPlan.setTier("basic");
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("hkd");
        targetPlan.setBillingInterval("year"); targetPlan.setTier("pro");
        targetPlan.setPriceCents(226800);

        StripeBillingWebhookService.ManualUpgradeSwitchStrategy strategy =
                StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(
                        order, currentPlan, targetPlan,
                        LocalDateTime.parse("2026-12-19T10:00:00"));

        assertEquals(StripeBillingWebhookService.ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL, strategy.mode());
        assertEquals(LocalDateTime.parse("2027-12-19T10:00:00").toEpochSecond(ZoneOffset.UTC), strategy.trialEndEpoch());
    }

    @Test
    void historicalAnnualFullManualUpgradeWithoutChargeTypeStillResetsCycle() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setQuotedAmountCents(23988);

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("usd"); currentPlan.setPriceCents(299);
        currentPlan.setBillingInterval("year");
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("usd"); targetPlan.setPriceCents(7999);
        targetPlan.setBillingInterval("year");
        targetPlan.setPriceCents(23988);

        java.time.LocalDateTime now = java.time.LocalDateTime.parse("2026-06-24T12:00:00");
        StripeBillingWebhookService.ManualUpgradeSwitchStrategy strategy =
                StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(
                        order,
                        currentPlan,
                        targetPlan,
                        now);

        assertEquals(StripeBillingWebhookService.ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL, strategy.mode());
        assertEquals(now.plusYears(1).toEpochSecond(java.time.ZoneOffset.UTC), strategy.trialEndEpoch());
    }

    @Test
    void monthlyFullManualUpgradeResetsCycleWithOneMonthTrial() {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setUpgradeChargeType("monthly_full");

        SubscriptionPlanEntity currentPlan = new SubscriptionPlanEntity();
        currentPlan.setCurrency("usd"); currentPlan.setPriceCents(299);
        currentPlan.setBillingInterval("month");
        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("usd"); targetPlan.setPriceCents(7999);
        targetPlan.setBillingInterval("month");

        java.time.LocalDateTime now = java.time.LocalDateTime.parse("2026-06-24T12:00:00");
        StripeBillingWebhookService.ManualUpgradeSwitchStrategy strategy =
                StripeBillingWebhookService.resolveManualUpgradeSwitchStrategy(
                        order,
                        currentPlan,
                        targetPlan,
                        now);

        assertEquals(StripeBillingWebhookService.ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL, strategy.mode());
        assertEquals(now.plusMonths(1).toEpochSecond(java.time.ZoneOffset.UTC), strategy.trialEndEpoch());
    }

    @Test
    void annualResetFreezesTheVerifiedMonthlyReceiptAndPriceBeforeSwitching() {
        var harness = new AnnualSwitchHarness();
        var order = harness.order;
        order.setUpgradeChargeType("annual_full");
        order.setBizContext("""
                {"old_period_time_zone":"UTC","subscription_latest_invoice_id":null,"credit_cents":0}
                """);
        var item = harness.subscription.getItems().getData().get(0);
        item.getPrice().setId("price_month");
        harness.subscription.setLatestInvoice("in_month");
        var saved = com.google.gson.JsonParser.parseString(harness.service.annualResetEvidence(
                order,harness.subscription,item)).getAsJsonObject();
        assertEquals("in_month", saved.get("subscription_latest_invoice_id").getAsString());
        assertEquals("price_month", saved.get("old_price_id").getAsString());
        assertEquals(0, saved.get("credit_cents").getAsInt());
        order.setBizContext(saved.toString());
        harness.subscription.setLatestInvoice("in_different");
        assertNull(harness.service.annualResetEvidence(order,harness.subscription,item));
    }

    @Test
    void annualFullManualUpgradeBuildsTrialBasedUpdateWithoutImmediateChargeFlags() {
        SubscriptionItem item = new SubscriptionItem();
        item.setId("si_test");
        item.setQuantity(1L);

        SubscriptionPlanEntity targetPlan = new SubscriptionPlanEntity();
        targetPlan.setCurrency("usd"); targetPlan.setPriceCents(7999);
        targetPlan.setStripePriceId("price_plus_yearly");

        SubscriptionUpdateParams params = StripeBillingWebhookService.buildManualUpgradeUpdateParams(
                item,
                targetPlan,
                "user_123",
                "RO_test",
                new StripeBillingWebhookService.ManualUpgradeSwitchStrategy(
                        StripeBillingWebhookService.ManualUpgradeSwitchMode.RESET_CYCLE_WITH_TRIAL,
                        java.time.LocalDateTime.parse("2027-06-24T12:00:00")
                                .toEpochSecond(java.time.ZoneOffset.UTC)), false);

        assertEquals(SubscriptionUpdateParams.ProrationBehavior.NONE, params.getProrationBehavior());
        assertTrue(params.toMap().toString().contains("change_type=upgrade"));
        assertTrue(params.toMap().toString().contains("clerk_user_id=user_123"));
        assertEquals(java.time.LocalDateTime.parse("2027-06-24T12:00:00")
                .toEpochSecond(java.time.ZoneOffset.UTC), params.getTrialEnd());
        assertNull(params.getBillingCycleAnchor());
        assertNull(params.getPaymentBehavior());
    }

    @Test
    void originalPaidCheckoutCannotOverwriteLaterDowngradeDuringSettlement() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, true);
        f.current().setStatus("active");
        var session = new Session();
        session.setId("cs_initial");
        session.setSubscription("sub_due");
        session.setCustomer("cus_due");
        session.setPaymentStatus("paid");
        session.setMetadata(Map.of("purchase_type", "subscription", "clerk_user_id", "user_1",
                "plan_code", "pro_monthly"));
        try (var stripe = org.mockito.Mockito.mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve("sub_due")).thenReturn(f.subscription());
            invokeHandleCheckoutCompleted(f.handler(), session);
        }
        verify(userSubscriptionMapper).update(isNull(), any());
        assertEquals("pro_monthly", f.current().getPlanCode());
        assertEquals("basic_yearly", f.current().getPendingPlanCode());
        assertEquals("sub_sched_due", f.current().getStripeScheduleId());
        org.junit.jupiter.api.Assertions.assertNotNull(f.current().getPendingEffectiveAt());
    }

    @Test
    void paidTrialCheckoutAfterInvoiceStillFulfillsTrial() throws Exception {
        var current = activeSubscription();
        current.setId(88L);
        current.setTier("pro");
        current.setPlanCode(IntroTrialPlans.PRO_TRIAL_PLAN_CODE_MONTHLY);
        current.setCancelAtPeriodEnd(false);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var plan = new SubscriptionPlanEntity();
        plan.setTier("pro");
        plan.setPlanCode(current.getPlanCode());
        plan.setStripePriceId("price_trial");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        var billing = org.mockito.Mockito.mock(BillingDomainService.class);
        when(billingDomainServiceProvider.getIfAvailable()).thenReturn(billing);
        var remote = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_active","customer":"cus_trial","status":"active","currency":"sgd",
                 "metadata":{"clerk_user_id":"user_1"},"current_period_start":1803643200,
                 "current_period_end":1804248000,"items":{"data":[{"price":{"id":"price_trial",
                 "recurring":{"interval":"week"}}}]}}
                """, Subscription.class);
        remote.setCancelAtPeriodEnd(false);
        var session = new Session();
        session.setId("cs_trial");
        session.setSubscription("sub_active");
        session.setCustomer("cus_trial");
        session.setPaymentStatus("paid");
        session.setMetadata(Map.of("purchase_type", IntroTrialPlans.PURCHASE_TYPE_INTRO_TRIAL,
                "clerk_user_id", "user_1", "plan_code", current.getPlanCode()));
        try (var stripe = org.mockito.Mockito.mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve("sub_active")).thenReturn(remote);
            invokeHandleCheckoutCompleted(service(), session);
        }
        verify(billing).fulfillIntroTrialSubscription("user_1", "cus_trial", "sub_active");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "paid,sub_old,active", "unpaid,sub_old,active", "unpaid,sub_active,active",
            "unpaid,,active", "unpaid,sub_active,trialing", "paid,sub_old,past_due",
            "paid,sub_old,incomplete", "unpaid,sub_active,paused", "paid,sub_old,unpaid"
    })
    void staleCheckoutCannotMutateMembershipOrRunFulfillment(
            String payment, String subscription, String status) throws Exception {
        var current = activeSubscription();
        current.setId(88L);
        current.setStripeCustomerId("cus_same");
        current.setStatus(status);
        current.setPlanCode("plus_yearly");
        current.setStripeScheduleId("sched_current");
        current.setPendingPlanCode("basic_yearly");
        current.setPendingEffectiveAt(LocalDateTime.parse("2028-01-01T00:00:00"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var session = new Session();
        session.setId("cs_initial");
        session.setCustomer("cus_same");
        session.setSubscription(subscription);
        session.setPaymentStatus(payment);
        session.setMetadata(Map.of("purchase_type", "subscription", "clerk_user_id", "user_1",
                "plan_code", "plus_yearly"));
        try (var stripe = org.mockito.Mockito.mockStatic(Subscription.class)) {
            invokeHandleCheckoutCompleted(service(), session);
            stripe.verifyNoInteractions();
        }
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        verify(userSubscriptionMapper, never()).insert(any(UserSubscriptionEntity.class));
        org.mockito.Mockito.verifyNoInteractions(billingDomainServiceProvider, billingQuotaGateway);
        if (subscription == null) {
            verify(rechargeOrderMapper, never()).update(isNull(), any());
        } else {
            var link = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(rechargeOrderMapper).update(isNull(), link.capture());
            String where = link.getValue().getSqlSegment();
            assertTrue(where.contains("clerk_user_id") && where.contains("stripe_session_id"));
            assertTrue(where.contains("stripe_subscription_id IS NULL"));
            assertFalse(link.getValue().getSqlSet().contains("status"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "free,", "canceled,sub_old", "incomplete_expired,sub_old", "active,manual_sub_1",
            "incomplete,sub_new"
    })
    void paidCheckoutLocksUserBeforeLinkingSubscriptionAndOrder(String status, String previousId) throws Exception {
        var current = new UserSubscriptionEntity();
        current.setId(88L);
        current.setClerkUserId("user_1");
        current.setStatus(status);
        current.setStripeSubscriptionId(previousId);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var plan = new SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly");
        plan.setTier("pro");
        plan.setBillingInterval("month");
        plan.setStripePriceId("price_pro");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        var remote = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_new","customer":"cus_new","status":"active","currency":"sgd",
                 "metadata":{"clerk_user_id":"user_1"},"current_period_start":1803643200,
                 "current_period_end":1806062400,"items":{"data":[{"price":{"id":"price_pro"}}]}}
                """, Subscription.class);
        var session = new Session();
        session.setId("cs_initial");
        session.setSubscription("sub_new");
        session.setCustomer("cus_new");
        session.setPaymentStatus("paid");
        session.setMetadata(Map.of("purchase_type", "subscription", "clerk_user_id", "user_1",
                "plan_code", "pro_monthly"));
        try (var stripe = org.mockito.Mockito.mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve("sub_new")).thenReturn(remote);
            invokeHandleCheckoutCompleted(service(), session);
        }
        var writes = org.mockito.Mockito.inOrder(userSubscriptionMapper, rechargeOrderMapper);
        writes.verify(userSubscriptionMapper).selectByUserForUpdate("user_1");
        writes.verify(userSubscriptionMapper).update(isNull(), any());
        writes.verify(rechargeOrderMapper).update(isNull(), any());
        verify(userSubscriptionMapper, never()).insert(any(UserSubscriptionEntity.class));
        assertEquals("sub_new", current.getStripeSubscriptionId());
    }

    @Test
    void checkoutCompletedForUnpaidInitialSubscriptionDoesNotCreatePendingPlanForNewUser() throws Exception {
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(null);

        Session session = new Session();
        session.setId("cs_test_unpaid");
        session.setCustomer("cus_123");
        session.setSubscription(null);
        session.setPaymentStatus("unpaid");
        session.setMetadata(java.util.Map.of(
                "purchase_type", "subscription",
                "clerk_user_id", "user_1",
                "plan_code", "basic_monthly"));

        invokeHandleCheckoutCompleted(service(), session);

        ArgumentCaptor<UserSubscriptionEntity> entityCaptor = ArgumentCaptor.forClass(UserSubscriptionEntity.class);
        verify(userSubscriptionMapper).insert(entityCaptor.capture());
        UserSubscriptionEntity inserted = entityCaptor.getValue();
        assertEquals("user_1", inserted.getClerkUserId());
        assertEquals("free", inserted.getTier());
        assertEquals("incomplete", inserted.getStatus());
        assertNull(inserted.getPendingPlanCode());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
    }

    @Test
    void checkoutCompletedForAddonCapturesSuccessAnalytics() throws Exception {
        RechargeOrderEntity order = addonOrder("cs_test_addon_paid");
        order.setFeatureCode("assignment");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(activeSubscription());
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Session session = new Session();
        session.setObject("checkout.session");
        session.setId("cs_test_addon_paid");
        session.setPaymentIntent("pi_test_addon_paid");
        session.setPaymentStatus("paid");
        session.setAmountTotal(9900L);
        session.setCurrency("usd");
        session.setCreated(1781696510L);
        session.setMetadata(java.util.Map.of(
                "purchase_type", "addon",
                "clerk_user_id", "user_1",
                "addon_code", "addon_assignment_3"));

        var notification = org.mockito.Mockito.mock(BillingRobotNotifyGateway.class);
        when(billingRobotNotifyGatewayProvider.getIfAvailable()).thenReturn(notification);
        var event = com.stripe.net.ApiResource.GSON.fromJson(
                "{\"id\":\"evt_normal_paid\",\"object\":\"event\",\"api_version\":\"2023-10-16\",\"type\":\"checkout.session.completed\",\"data\":{\"object\":"
                        + session.toJson() + "}}", Event.class);
        var states = prepareRoutedInbox(event);
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(recovery.tryProcessEvent(event)).thenReturn(false);
        var handler = verifiedAddonHandler();
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertTrue(handler.supports(event));
        assertTrue(handler.process(event));
        verify(recovery).tryProcessEvent(event);
        assertTrue(states.contains("succeeded"));
        verify(billingQuotaGateway).grantAddonFromCheckout(eq("user_1"),any(AddonGrantSnapshot.class),eq(session.getId()),eq(session.getPaymentIntent()),any());
        var success = ArgumentCaptor.forClass(com.studyagent.service.domain.billing.BillingCheckoutNotifyRequest.class);
        verify(notification).notifyCheckoutSucceeded(success.capture());
        assertEquals("evt_normal_paid",success.getValue().getStripeEventId());
        assertEquals("addon",success.getValue().getPurchaseType());
        assertEquals(9900,success.getValue().getPriceCents());
        verify(notification,never()).notifyPaymentFailed(any());

        verify(analyticsService).capture(eq("user_1"), eq(AnalyticsEvents.PAYMENT_COMPLETED), any());
        verify(analyticsService).capture(eq("user_1"), eq(AnalyticsEvents.BILLING_PAYMENT_SUCCEEDED), any());
        verify(analyticsService, never()).capture(eq("user_1"), eq("recharge_success"), any());
    }

    @Test
    void checkoutCompletedForAddonUsesOrderSnapshotNotMutableCatalog() throws Exception {
        when(rechargeOrderMapper.selectOne(any())).thenReturn(addonOrder("cs_snapshot"));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(activeSubscription());
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Session session = new Session();
        session.setId("cs_snapshot");
        session.setPaymentIntent("pi_snapshot");
        session.setPaymentStatus("paid");
        session.setAmountTotal(9900L);
        session.setCurrency("usd");
        session.setCreated(1781696510L);
        session.setMetadata(Map.of(
                "purchase_type", "addon",
                "clerk_user_id", "user_1",
                "addon_code", "addon_assignment_3"));

        invokeHandleCheckoutCompleted(verifiedAddonHandler(), session);

        verify(billingQuotaGateway).grantAddonFromCheckout(
                eq("user_1"),
                eq(new AddonGrantSnapshot(42L, "addon_assignment_3", "task_create", 3L, 2)),
                eq("cs_snapshot"),
                eq("pi_snapshot"),
                any());
        verify(addonPackageDefMapper, never()).selectOne(any());
    }

    @Test
    void paidAddonCheckoutRefundsWhenSubscriptionBecameIneligibleBeforeFulfillment() throws Exception {
        when(rechargeOrderMapper.selectOne(any())).thenReturn(addonOrder("cs_refund"));
        UserSubscriptionEntity pastDue = activeSubscription();
        pastDue.setStatus("past_due");
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(pastDue);
        List<Object> orderUpdateValues = new ArrayList<>();
        when(rechargeOrderMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            orderUpdateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });
        int[] refundCalls = {0};
        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            com.stripe.model.Refund createCheckoutRefund(String paymentIntentId, String stripeSessionId, String prefix) {
                assertEquals("addon-refund",prefix);
                assertEquals("pi_refund", paymentIntentId);
                assertEquals("cs_refund", stripeSessionId);
                refundCalls[0]++;
                return confirmedRefund(paymentIntentId,9900L);
            }
        };

        Session session = new Session();
        session.setId("cs_refund");
        session.setPaymentIntent("pi_refund");
        session.setPaymentStatus("paid");
        session.setAmountTotal(9900L);
        session.setCurrency("usd");
        session.setMetadata(Map.of(
                "purchase_type", "addon",
                "clerk_user_id", "user_1",
                "addon_code", "addon_assignment_3"));

        invokeHandleCheckoutCompleted(service, session);

        assertEquals(1, refundCalls[0]);
        assertTrue(orderUpdateValues.contains("pi_refund"));
        assertTrue(orderUpdateValues.contains("subscription_ineligible_at_fulfillment"));
        verify(billingQuotaGateway, never()).grantAddonFromCheckout(
                any(), any(AddonGrantSnapshot.class), any(), any(), any());
        verify(rechargeOrderMapper).update(isNull(), any());
    }

    @Test
    void chargeRefundedForAutoRefundedAddonDoesNotAdjustMissingGrant() throws Exception {
        RechargeOrderEntity order = addonOrder("cs_auto_refunded");
        order.setStatus("refunded");
        order.setFailureReason("subscription_ineligible_at_fulfillment");
        order.setStripePaymentIntentId("pi_auto_refunded");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(order));

        String json = """
                {"id":"evt_auto_addon_refund","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"charge.refunded","data":{"object":{
                   "id":"ch_auto_addon_refund","object":"charge",
                   "payment_intent":"pi_auto_refunded","amount":9900,
                   "amount_refunded":9900,"refunded":true}}}
                """;

        invokeHandle(service(), com.stripe.net.ApiResource.GSON.fromJson(json, Event.class));

        verify(billingQuotaGateway, never()).adjustAddonForRefund(any(), any(), any(Long.class), any(Long.class));
        verify(rechargeOrderMapper, never()).update(isNull(), any());
    }

    @Test
    void checkoutExpiryUsesReadCommittedForMissingAttemptDeletes() {
        var expired = event("checkout.session.expired", "checkout.session", "subscription");
        prepareRoutedInbox(expired);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertTrue(service().process(expired));
        var tx = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactionManager).getTransaction(tx.capture());
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, tx.getValue().getIsolationLevel());
    }

    @Test
    void checkoutExpiredCapturesFailedAnalytics() throws Exception {
        Session session = new Session();
        session.setId("cs_test_expired");
        session.setPaymentIntent("pi_test_expired");
        session.setAmountTotal(19900L);
        session.setCurrency("usd");
        session.setMetadata(java.util.Map.of(
                "purchase_type", "subscription",
                "clerk_user_id", "user_1",
                "plan_code", "basic_monthly"));

        invokeHandleCheckoutExpired(service(), session);

        verify(analyticsService).capture(eq("user_1"), eq(AnalyticsEvents.BILLING_PAYMENT_FAILED), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"invoice.payment_failed", "invoice.payment_action_required"})
    void unboundTrialFailureCannotAttachToLatestMonthlyOrder(String eventType) throws Exception {
        var f = invoiceFixture("month", "month", "subscription_create", 0, false, false);
        f.current().setPlanCode("pro_trial_to_monthly");
        f.current().setPendingPlanCode("pro_monthly");
        f.subscription().setStatus("incomplete");
        f.subscription().setMetadata(Map.of("clerk_user_id", "user_1", "plan_code", "pro_trial_to_monthly",
                "purchase_type", "subscription_intro_trial"));
        when(userSubscriptionMapper.selectOne(any())).thenReturn(f.current());
        var monthly = checkoutOrder(3311L, "cs_unpaid", "pro_monthly");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue("subscription_initial") ? monthly : null;
        });
        invokeHandleInvoiceFailed(f.handler(), f.invoice(), eventType, "sub_due", 1803643201L, "evt_auth");
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        assertEquals("pro_monthly", f.current().getPendingPlanCode());
        verify(analyticsService).capture(eq("user_1"), eq(AnalyticsEvents.BILLING_PAYMENT_FAILED), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"invoice.paid", "invoice.payment_succeeded", "invoice_payment.paid"})
    void paidInitialBeforeActivationKeepsRetryableReceipt(String type) throws Exception {
        var f = invoiceFixture("month", "month", "subscription_create", 2299, false, false);
        f.subscription().setStatus("incomplete");
        f.current().setStatus("incomplete");
        var plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_monthly");
        plan.setTier("basic");
        plan.setBillingInterval("month");
        plan.setStripePriceId("price_basic");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        f.invoice().setPaymentIntent("pi_due");
        var event = "invoice_payment.paid".equals(type)
                ? reversalEvent("evt_receipt", type, "invoice_payment", "\"invoice\":\"in_due\"")
                : f.event();
        event.setType(type);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        var states = prepareRoutedInbox(event);
        try (var stripe = org.mockito.Mockito.mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve("in_due")).thenReturn(f.invoice());
            var error = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                    () -> f.handler().process(event));
            assertTrue(error.getMessage().contains("in_due"), error.getMessage());
        }
        verify(transactionManager).rollback(transactionStatus);
        assertTrue(states.contains("failed"));
        assertFalse(states.contains("succeeded"));
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"valid", "invoice", "owner", "product", "session", "currency",
            "subscription", "changed", "lookup_timeout", "not_ready", "unpaid", "missing_order", "subtotal"})
    void paidInitialRequiresMatchingCheckoutEvidence(String scenario) throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, true);
        var session = initialSessionFixture("cs_paid", "basic_monthly");
        f.subscription().setMetadata(session.getMetadata());
        var order = checkoutOrder(987L, "cs_paid", "basic_monthly");
        switch (scenario) {
            case "invoice" -> session.setInvoice("in_other");
            case "owner" -> order.setClerkUserId("another");
            case "product" -> order.setPlanCode("pro_monthly");
            case "session" -> order.setStripeSessionId("cs_other");
            case "currency" -> session.setCurrency("usd");
            case "subscription" -> session.setSubscription("sub_other");
            case "changed" -> f.subscription().setLatestInvoice("in_next");
            case "not_ready" -> session.setInvoice(null);
            case "subtotal" -> session.setAmountSubtotal(9999L);
            case "unpaid" -> session.setPaymentStatus("unpaid");
        }
        if ("lookup_timeout".equals(scenario)) {
            org.mockito.Mockito.doThrow(new InvalidRequestException("timeout", null, null, null, 500, null))
                    .when(f.handler()).initialSession("sub_due");
        } else {
            org.mockito.Mockito.lenient().doReturn(session).when(f.handler()).initialSession("sub_due");
        }
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return !"missing_order".equals(scenario) && q.getParamNameValuePairs().containsValue("cs_paid") ? order : null;
        });
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        if ("valid".equals(scenario)) {
            invokeHandle(f.handler(), f.event());
            var write = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
            verify(rechargeOrderMapper).update(isNull(), write.capture());
            write.getValue().getSqlSegment();
            assertTrue(write.getValue().getParamNameValuePairs().values()
                    .containsAll(List.of(987L, "completed", "in_due", "sub_due")));
            verify(billingQuotaGateway).resetFromPaidInvoice(eq("user_1"), eq("sub_due"), eq("basic_monthly"),
                    any(), any(), eq("in_due"), eq("subscription_initial"));
        } else {
            var ex = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> invokeHandle(f.handler(), f.event()));
            boolean retry = List.of("lookup_timeout", "not_ready", "unpaid").contains(scenario);
            assertEquals(retry ? "IllegalStateException" : "ReviewRequiredException", ex.getCause().getClass().getSimpleName());
            verify(rechargeOrderMapper, never()).update(isNull(), any());
            org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        }
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @Test
    void trialDeclineThenActivationCompletesOnlyTheFundingSession() throws Exception {
        var store = new CheckoutOrderTestStore();
        var db = store.db;
        db.update("""
                INSERT INTO recharge_orders
                  (id,clerk_user_id,order_type,plan_code,status,currency,price_cents,stripe_session_id,created_at)
                VALUES
                  (1,'user_1','subscription_intro_trial','pro_trial_to_monthly','pending','sgd',299,'cs_paid',TIMESTAMP '2026-12-10 10:00:00'),
                  (2,'user_1','subscription_initial','pro_monthly','pending','sgd',3499,'cs_other',TIMESTAMP '2026-12-10 10:05:00')
                """);
        var f = invoiceFixture("month", "month", "subscription_create", 299, true, false);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(), "rechargeOrderMapper", store.orders);
        var trial = new SubscriptionPlanEntity();
        trial.setTier("pro");
        trial.setPlanCode("pro_trial_to_monthly");
        trial.setBillingInterval("month");
        trial.setStripePriceId("price_basic");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(trial);
        when(userSubscriptionMapper.selectOne(any())).thenReturn(f.current());
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var session = initialSessionFixture("cs_paid", trial.getPlanCode());
        f.subscription().setMetadata(session.getMetadata());
        f.subscription().setStatus("incomplete");
        f.current().setStatus("incomplete");
        f.current().setPlanCode(trial.getPlanCode());
        f.current().setPendingPlanCode("pro_monthly");
        for (String type : List.of("invoice.payment_failed", "invoice.payment_action_required")) {
            invokeHandleInvoiceFailed(f.handler(), f.invoice(), type, "sub_due", 1803643201L, "evt_" + type);
            assertEquals(0, db.queryForObject("SELECT COUNT(stripe_invoice_id) FROM recharge_orders", Integer.class));
        }
        var waiting = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandle(f.handler(), f.event()));
        assertTrue(waiting.getCause().getMessage().contains("awaiting subscription activation"));
        f.subscription().setStatus("active");
        try (var stripe = org.mockito.Mockito.mockStatic(Session.class)) {
            var sessions = new com.stripe.model.checkout.SessionCollection();
            sessions.setData(List.of(session));
            sessions.setHasMore(false);
            stripe.when(() -> Session.list(Map.of("subscription", "sub_due", "limit", 2L))).thenReturn(sessions);
            invokeHandle(f.handler(), f.event());
            f.event().setType("invoice.payment_succeeded");
            invokeHandle(f.handler(), f.event());
            stripe.verify(() -> Session.list(Map.of("subscription", "sub_due", "limit", 2L)));
        }
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM recharge_orders WHERE id=1 AND status='completed' AND price_cents=299
                AND stripe_invoice_id='in_due' AND stripe_subscription_id='sub_due' AND stripe_session_id='cs_paid'
                """, Integer.class));
        assertEquals(1, db.queryForObject("""
                SELECT count(*) FROM recharge_orders WHERE id=2 AND status='pending' AND price_cents=3499
                AND stripe_invoice_id IS NULL AND stripe_subscription_id IS NULL AND stripe_session_id='cs_other'
                """, Integer.class));
        assertEquals(2, db.queryForObject("SELECT count(*) FROM recharge_orders", Integer.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"basic_monthly","pro_trial_to_monthly"})
    void completedInitialAfterRenewalOnlyBackfillsPayment(String oldPlan) throws Exception {
        var f = invoiceFixture("month","month","subscription_create",2299,false,true);
        var existing = checkoutOrder(10L,"cs_initial",oldPlan);
        var page = initialSessionFixture("cs_initial",oldPlan);
        page.setAmountSubtotal(3000L); // pre-discount price
        page.setAmountTotal(2299L);
        org.mockito.Mockito.lenient().doReturn(page).when(f.handler()).initialSession("sub_due");
        existing.setStatus("completed");
        existing.setStripeInvoiceId("in_due");
        existing.setStripeSubscriptionId("sub_due");
        f.invoice().setPaymentIntent("pi_initial");
        f.current().setPlanCode("basic_monthly");
        f.current().setTier("basic");
        f.current().setPendingPlanCode(null);
        f.subscription().setLatestInvoice("in_next");
        f.subscription().setCurrentPeriodStart(1806062400L);
        f.subscription().setCurrentPeriodEnd(1808740800L);
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        when(rechargeOrderMapper.selectOne(any())).thenReturn(existing);
        org.mockito.Mockito.lenient().when(userSubscriptionMapper.selectOne(any())).thenReturn(f.current());
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandleInvoicePaid(f.handler(), f.invoice(), "sub_due", 1807000000L);
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        verify(userSubscriptionMapper,never()).update(isNull(), any());
        verify(rechargeOrderMapper).update(isNull(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"session","sku","owner","amount","invoice","period"})
    void completedWrongOrderCannotReceiveLatePaymentReference(String mismatch) throws Exception {
        var f = invoiceFixture("month","month","subscription_create",2299,false,true);
        f.current().setPlanCode("basic_monthly");
        f.current().setTier("basic");
        f.current().setPendingPlanCode(null);
        var order = checkoutOrder(3311L,"cs_unpaid","basic_monthly");
        order.setStatus("completed");
        order.setStripeInvoiceId("in_due");
        order.setStripeSubscriptionId("sub_due");
        f.invoice().setPaymentIntent("pi_late");
        f.subscription().setLatestInvoice("in_next");
        var page = initialSessionFixture("cs_unpaid","basic_monthly");
        switch(mismatch) {
            case "session" -> page.setId("cs_actual");
            case "sku" -> page = initialSessionFixture("cs_unpaid","pro_trial_to_monthly");
            case "owner" -> page.setCustomer("cus_different");
            case "amount" -> page.setAmountTotal(599L);
            case "invoice" -> page.setInvoice("in_other");
            case "period" -> {
                f.subscription().setLatestInvoice("in_due");
                page.setId("cs_actual");
            }
        }
        org.mockito.Mockito.lenient().doReturn(page).when(f.handler()).initialSession("sub_due");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var failure = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(f.handler(), f.invoice(), "sub_due", 1807000000L));
        assertEquals("ReviewRequiredException",failure.getCause().getClass().getSimpleName());
        verify(rechargeOrderMapper,never()).update(isNull(),any());
        verify(userSubscriptionMapper,never()).update(isNull(),any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void annualIntroInitialUsesActualTrialEnd() throws Exception {
        var f=invoiceFixture("month","year","subscription_create",299,false,false);
        var trial=new SubscriptionPlanEntity();
        trial.setPlanCode("pro_trial_to_yearly");
        trial.setTier("pro");
        trial.setBillingInterval("year");
        trial.setStripePriceId("price_basic");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(trial);
        long end=1803643200L + 7*86400;
        f.invoice().getLines().getData().get(0).getPeriod().setEnd(end);
        f.subscription().setCurrentPeriodEnd(end);
        f.current().setPlanCode(trial.getPlanCode());
        f.current().setPendingPlanCode(null);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandleInvoicePaid(f.handler(),f.invoice(),"sub_due",1803646800L);
        verify(billingQuotaGateway).resetFromPaidInvoice(eq("user_1"),eq("sub_due"),eq(trial.getPlanCode()),
                any(),eq(java.time.Instant.ofEpochSecond(end)),eq("in_due"),any());
    }

    private Session initialSessionFixture(String id, String plan) {
        var session = new Session();
        session.setId(id);
        session.setSubscription("sub_due");
        session.setInvoice("in_due");
        session.setCustomer("cus_due");
        session.setMode("subscription");
        session.setStatus("complete");
        session.setPaymentStatus("paid");
        session.setCurrency("sgd");
        session.setMetadata(Map.of("clerk_user_id", "user_1", "plan_code", plan,
                "purchase_type", IntroTrialPlans.isIntroTrialPlanCode(plan) ? "subscription_intro_trial" : "subscription"));
        return session;
    }

    private RechargeOrderEntity checkoutOrder(long id, String session, String plan) {
        var order = new RechargeOrderEntity();
        order.setId(id);
        order.setClerkUserId("user_1");
        order.setOrderType(IntroTrialPlans.isIntroTrialPlanCode(plan)
                ? IntroTrialPlans.ORDER_TYPE_INTRO_TRIAL : "subscription_initial");
        order.setStatus("pending");
        order.setStripeSessionId(session);
        order.setPlanCode(plan);
        order.setCurrency("sgd");
        order.setPriceCents(2299);
        return order;
    }

    @Test
    void paidTrialCannotCompletePreviouslyMisboundMonthlyInvoice() throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, false);
        var wrong = checkoutOrder(3311L, "cs_unpaid", "pro_monthly");
        wrong.setStripeSubscriptionId("sub_due");
        wrong.setStripeInvoiceId("in_due");
        wrong.setStatus("failed");
        f.subscription().setMetadata(Map.of("clerk_user_id", "user_1", "plan_code", "pro_trial_to_monthly",
                "purchase_type", "subscription_intro_trial"));
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue("in_due") ? wrong : null;
        });
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var ex = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(f.handler(), f.invoice(), "sub_due", f.event().getCreated()));
        assertEquals("ReviewRequiredException", ex.getCause().getClass().getSimpleName());
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void renewalCannotConsumeAnUnrelatedOpenCheckoutForTheSamePlan() throws Exception {
        var f = downgradeFixture("month", "month", "subscription_cycle", 2299, false);
        f.current().setTier("basic");
        f.current().setPlanCode("basic_monthly");
        f.current().setPendingPlanCode(null);
        var unrelated = checkoutOrder(81L, "cs_unrelated", "basic_monthly");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue("subscription_initial") ? unrelated : null;
        });
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandleInvoicePaid(f.handler(), f.invoice(), "sub_due", f.event().getCreated());
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        var created = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(created.capture());
        assertEquals("subscription_renewal", created.getValue().getOrderType());
    }

    @Test
    void invoicePaymentFailedCapturesFailedAnalytics() throws Exception {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setId(88L);
        entity.setClerkUserId("user_1");
        entity.setPlanCode("basic_monthly");
        entity.setStripeSubscriptionId("sub_123");
        when(userSubscriptionMapper.selectOne(any())).thenReturn(entity);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(entity);

        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(101L);
        order.setClerkUserId("user_1");
        order.setPlanCode("basic_monthly");
        order.setPriceCents(19900);
        order.setCurrency("usd");
        order.setStripeSessionId("cs_invoice_failed");
        order.setOrderType("subscription_initial");
        order.setStripeInvoiceId("in_failed");
        order.setStripeSubscriptionId("sub_123");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(order);

        Invoice invoice = new Invoice();
        invoice.setId("in_failed");
        invoice.setPaymentIntent("pi_failed");
        invoice.setCurrency("usd");
        invoice.setSubscription("sub_123");

        StripeBillingWebhookService service = new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()), zonePricing) {
            @Override
            Subscription retrieveStripeSubscription(String subscriptionId) {
                Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
                subscription.setId(subscriptionId);
                subscription.setStatus("past_due");
                return subscription;
            }
        };

        invokeHandleInvoiceFailed(
                service,
                invoice,
                "invoice.payment_failed",
                "sub_123",
                1781696510L,
                "evt_test_invoice_failed");

        verify(analyticsService).capture(eq("user_1"), eq(AnalyticsEvents.BILLING_PAYMENT_FAILED), any());
    }

    @Test
    void checkoutCompletedForUnpaidInitialSubscriptionDoesNotMarkExistingFreeAccountPending() throws Exception {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setId(88L);
        existing.setClerkUserId("user_1");
        existing.setTier("free");
        existing.setStatus("free");

        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(existing);

        Session session = new Session();
        session.setId("cs_test_unpaid_existing");
        session.setCustomer("cus_456");
        session.setSubscription(null);
        session.setPaymentStatus("unpaid");
        session.setMetadata(java.util.Map.of(
                "purchase_type", "subscription",
                "clerk_user_id", "user_1",
                "plan_code", "plus_monthly"));

        invokeHandleCheckoutCompleted(service(), session);

        ArgumentCaptor<LambdaUpdateWrapper<UserSubscriptionEntity>> updateCaptor = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(userSubscriptionMapper).update(isNull(), updateCaptor.capture());
        java.lang.reflect.Field field = updateCaptor.getValue().getClass().getSuperclass().getSuperclass()
                .getDeclaredField("paramNameValuePairs");
        field.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.Map<String, Object> paramValues = (java.util.Map<String, Object>) field.get(updateCaptor.getValue());
        assertFalse(paramValues.containsValue("plus_monthly"));
    }

    @Test
    void resolvePeriodEpochPrefersExplicitOverrideOverSubscriptionValue() {
        assertEquals(200L, StripeBillingWebhookService.resolvePeriodEpoch(200L, 100L));
        assertEquals(100L, StripeBillingWebhookService.resolvePeriodEpoch(null, 100L));
        assertNull(StripeBillingWebhookService.resolvePeriodEpoch(null, null));
    }

    @Test
    void applySubscriptionDeletedClearsResidualSubscriptionState() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setTier("plus");
        entity.setPlanCode("plus_yearly");
        entity.setStatus("active");
        entity.setStripeCustomerId("cus_123");
        entity.setStripeSubscriptionId("sub_123");
        entity.setStripeScheduleId("sub_sched_123");
        entity.setCurrentPeriodStart(java.time.LocalDateTime.parse("2026-06-23T14:58:10"));
        entity.setCurrentPeriodEnd(java.time.LocalDateTime.parse("2027-06-23T14:58:10"));
        entity.setQuotaPeriodStart(java.time.LocalDateTime.parse("2026-06-23T14:58:10"));
        entity.setQuotaPeriodEnd(java.time.LocalDateTime.parse("2026-07-23T14:58:10"));
        entity.setCancelAtPeriodEnd(true);
        entity.setPendingPlanCode("free");
        entity.setPendingEffectiveAt(java.time.LocalDateTime.parse("2027-06-23T14:58:10"));
        entity.setPendingUpgradeOrderNo("RO202606230001");
        entity.setPendingUpgradeExpiresAt(java.time.LocalDateTime.parse("2026-06-23T15:58:10"));
        entity.setGraceEndAt(java.time.LocalDateTime.parse("2026-06-24T14:58:10"));

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setCustomer("cus_123");
        subscription.setId("sub_123");
        subscription.setStatus("canceled");
        subscription.setCurrentPeriodStart(1782226690L);
        subscription.setCurrentPeriodEnd(1813762690L);

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");

        service().applySubscription(
                entity,
                subscription,
                plan,
                true,
                false,
                null,
                null,
                java.time.LocalDateTime.parse("2026-06-23T15:11:00"));

        assertEquals("free", entity.getTier());
        assertNull(entity.getPlanCode());
        assertEquals("canceled", entity.getStatus());
        assertNull(entity.getStripeSubscriptionId());
        assertNull(entity.getStripeScheduleId());
        assertNull(entity.getCurrentPeriodStart());
        assertNull(entity.getCurrentPeriodEnd());
        assertNull(entity.getQuotaPeriodStart());
        assertNull(entity.getQuotaPeriodEnd());
        assertFalse(Boolean.TRUE.equals(entity.getCancelAtPeriodEnd()));
        assertNull(entity.getPendingPlanCode());
        assertNull(entity.getPendingEffectiveAt());
        assertNull(entity.getPendingUpgradeOrderNo());
        assertNull(entity.getPendingUpgradeExpiresAt());
        assertNull(entity.getGraceEndAt());
        assertEquals("cus_123", entity.getStripeCustomerId());
    }

    @Test
    void applyActiveSubscriptionClearsPreviousPaymentFailureGrace() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setGraceEndAt(LocalDateTime.parse("2026-07-18T10:00:00"));

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_monthly");
        plan.setTier("basic");
        plan.setBillingInterval("month");

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_123");
        subscription.setCustomer("cus_123");
        subscription.setStatus("active");
        subscription.setCurrentPeriodStart(1781696510L);
        subscription.setCurrentPeriodEnd(1784288510L);

        service().applySubscription(
                entity,
                subscription,
                plan,
                false,
                false,
                null,
                null,
                LocalDateTime.parse("2026-07-15T10:00:00"));

        assertNull(entity.getGraceEndAt());
    }

    @Test
    void applySubscriptionDeletedWithDeferredPlanDoesNotRequireResolvedPlan() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setTier("pro");
        entity.setPlanCode("pro_monthly");
        entity.setStatus("active");
        entity.setStripeCustomerId("cus_123");
        entity.setStripeSubscriptionId("sub_123");
        entity.setStripeScheduleId("sub_sched_123");
        entity.setPendingPlanCode("plus_yearly");
        entity.setPendingEffectiveAt(java.time.LocalDateTime.parse("2026-07-23T14:58:10"));

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setCustomer("cus_123");
        subscription.setId("sub_123");
        subscription.setStatus("canceled");

        service().applySubscription(
                entity,
                subscription,
                null,
                true,
                false,
                null,
                null,
                java.time.LocalDateTime.parse("2026-06-23T15:11:00"));

        assertEquals("free", entity.getTier());
        assertNull(entity.getPlanCode());
        assertEquals("canceled", entity.getStatus());
        assertNull(entity.getStripeSubscriptionId());
        assertNull(entity.getStripeScheduleId());
        assertNull(entity.getPendingPlanCode());
        assertNull(entity.getPendingEffectiveAt());
    }

    @Test
    void applySubscriptionClearsStaleDeferredPlanWhenStripeAlreadySwitchedToAnotherPlan() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setTier("basic");
        entity.setPlanCode("basic_monthly");
        entity.setStatus("active");
        entity.setStripeCustomerId("cus_123");
        entity.setStripeSubscriptionId("sub_123");
        entity.setStripeScheduleId("sub_sched_basic_yearly");
        entity.setPendingPlanCode("basic_yearly");
        entity.setPendingEffectiveAt(java.time.LocalDateTime.parse("2026-07-23T14:58:10"));

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setCustomer("cus_123");
        subscription.setId("sub_123");
        subscription.setStatus("active");
        subscription.setCurrentPeriodStart(1782226690L);
        subscription.setCurrentPeriodEnd(1813762690L);
        subscription.setSchedule(null);

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("plus_yearly");
        plan.setTier("plus");
        plan.setBillingInterval("year");

        service().applySubscription(
                entity,
                subscription,
                plan,
                false,
                false,
                null,
                null,
                java.time.LocalDateTime.parse("2026-06-23T15:11:00"));

        assertEquals("plus", entity.getTier());
        assertEquals("plus_yearly", entity.getPlanCode());
        assertNull(entity.getStripeScheduleId());
        assertNull(entity.getPendingPlanCode());
        assertNull(entity.getPendingEffectiveAt());
    }

    @Test
    void applyScheduleStateRefreshesPendingPlanFromActiveScheduleMetadata() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setTier("pro");
        entity.setPlanCode("pro_monthly");
        entity.setStatus("active");
        entity.setStripeCustomerId("cus_123");
        entity.setStripeSubscriptionId("sub_123");
        entity.setStripeScheduleId("sub_sched_basic_yearly");
        entity.setPendingPlanCode("plus_yearly");
        entity.setPendingEffectiveAt(java.time.LocalDateTime.parse("2026-07-23T14:58:10"));

        SubscriptionSchedule schedule = new SubscriptionSchedule();
        schedule.setId("sub_sched_basic_yearly");
        schedule.setStatus("active");
        schedule.setMetadata(java.util.Map.of("pending_plan_code", "basic_yearly"));

        service().applyScheduleState(
                entity,
                schedule,
                java.time.LocalDateTime.parse("2026-06-23T15:11:00"));

        assertEquals("sub_sched_basic_yearly", entity.getStripeScheduleId());
        assertEquals("basic_yearly", entity.getPendingPlanCode());
        assertEquals(java.time.LocalDateTime.parse("2026-07-23T14:58:10"), entity.getPendingEffectiveAt());
    }

    @Test
    void applySubscriptionDeletedPreservesExistingCustomerWhenDeletedPayloadHasNoCustomer() {
        UserSubscriptionEntity entity = new UserSubscriptionEntity();
        entity.setTier("basic");
        entity.setPlanCode("basic_yearly");
        entity.setStatus("active");
        entity.setStripeCustomerId("cus_existing");
        entity.setStripeSubscriptionId("sub_existing");

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setCustomer(null);
        subscription.setId("sub_existing");
        subscription.setStatus("canceled");

        SubscriptionPlanEntity plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_yearly");
        plan.setTier("basic");
        plan.setBillingInterval("year");

        service().applySubscription(
                entity,
                subscription,
                plan,
                true,
                false,
                null,
                null,
                java.time.LocalDateTime.parse("2026-06-23T15:11:00"));

        assertEquals("cus_existing", entity.getStripeCustomerId());
        assertNull(entity.getStripeSubscriptionId());
    }

    @Test
    void subscriptionDeletedPassesPreviousPlanCodeToClearPlanQuota() throws Exception {
        UserSubscriptionEntity existing = new UserSubscriptionEntity();
        existing.setId(88L);
        existing.setClerkUserId("user_1");
        existing.setTier("basic");
        existing.setPlanCode("basic_monthly");
        existing.setStatus("active");
        existing.setStripeCustomerId("cus_123");
        existing.setStripeSubscriptionId("sub_123");
        LocalDateTime quotaStart = LocalDateTime.parse("2026-11-22T11:41:14");
        LocalDateTime quotaEnd = quotaStart.plusMonths(1);
        existing.setQuotaPeriodStart(quotaStart);
        existing.setQuotaPeriodEnd(quotaEnd);

        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(existing);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);

        Subscription subscription = new Subscription();
        subscription.setCurrency("usd");
        subscription.setId("sub_123");
        subscription.setCustomer("cus_123");
        subscription.setStatus("canceled");
        subscription.setMetadata(java.util.Map.of("clerk_user_id", "user_1"));

        invokeSyncSubscription(service(), subscription, true, false);

        // The row is normalized to canceled/null before the clear runs; the period
        // captured beforehand must still reach the quota owner.
        assertNull(existing.getQuotaPeriodStart());
        verify(billingQuotaGateway).clearPlanQuota(
                eq("user_1"),
                eq("sub_123"),
                eq("basic_monthly"),
                eq("subscription:sub_123:deleted"),
                eq(quotaStart), eq(quotaEnd), eq("UTC"));
    }

    @Test
    void recoveryReadTimeoutMarksInboxFailedWithoutEnteringLegacyTransaction() {
        assertRecoveryRetryFailure("RECOVERY_ADMISSION_READ_TIMEOUT:in_old",1,"failed");
    }
    @Test
    void persistentUnknownScheduleReachesDeadLetterWithoutCreatingRecoveryLocks() {
        assertRecoveryRetryFailure("RECOVERY_ADMISSION_UNKNOWN_SCHEDULE:sub_old",8,"dead_letter");
    }
    @Test
    void recoveryStateEventsAndReplacementCheckoutAreSupported() {
        for(String type:List.of("invoice.finalized","invoice.voided","invoice.marked_uncollectible","customer.updated","customer.subscription.trial_will_end")) {
            var event=new Event();event.setType(type);assertTrue(service().supports(event),type);
        }
    }

    // Dispatcher contract only: recovery ownership/evidence classification is exercised in RecoveryServiceTest.
    static java.util.stream.Stream<String> recoveryRoutedEvents() {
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

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("recoveryRoutedEvents")
    void ownedRecoveryEventCompletesInboxWithoutRunningLegacyEffects(String type) {
        var event = recoveryRouteEvent(type);var states = prepareRoutedInbox(event);
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(recovery.tryProcessEvent(event)).thenReturn(true);
        var handler = service();org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        assertTrue(handler.supports(event),type);assertTrue(handler.process(event),type);
        verify(recovery).tryProcessEvent(event);assertTrue(states.contains("succeeded"));assertFalse(states.contains("failed"));
        org.mockito.Mockito.verifyNoInteractions(transactionManager,userSubscriptionMapper,subscriptionPlanMapper,addonPackageDefMapper,rechargeOrderMapper,
                analyticsService,billingQuotaGateway,quotaGatewayProvider,billingRobotNotifyGatewayProvider,billingDomainServiceProvider);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("recoveryRoutedEvents")
    void knownRecoveryWithMissingEvidenceFailsInboxInsteadOfFallingBackToLegacy(String type) {
        var event = recoveryRouteEvent(type);var states = prepareRoutedInbox(event);
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        String reason = "RECOVERY_ADMISSION_INCOMPLETE_EVIDENCE:obj_test";
        when(recovery.tryProcessEvent(event)).thenThrow(new IllegalStateException(reason));
        var handler = service();org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        assertTrue(handler.supports(event),type);
        assertEquals(reason,org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->handler.process(event)).getMessage());
        verify(recovery).tryProcessEvent(event);assertTrue(states.contains("failed"));assertTrue(states.contains(reason));assertFalse(states.contains("succeeded"));
        assertTrue(states.stream().anyMatch(LocalDateTime.class::isInstance));
        org.mockito.Mockito.verifyNoInteractions(transactionManager,userSubscriptionMapper,subscriptionPlanMapper,addonPackageDefMapper,rechargeOrderMapper,
                analyticsService,billingQuotaGateway,quotaGatewayProvider,billingRobotNotifyGatewayProvider,billingDomainServiceProvider);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void technicalTrialIsConsumedAndOrdinaryTrialRetainsExistingLegacySupport(boolean technical) {
        var event = recoveryRouteEvent("customer.subscription.trial_will_end");var states = prepareRoutedInbox(event);
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(recovery.tryProcessEvent(event)).thenReturn(technical);
        var handler = service();org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        if(!technical)when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertTrue(handler.supports(event));assertTrue(handler.process(event));assertTrue(states.contains("succeeded"));
        verify(recovery).tryProcessEvent(event);
        if(technical)org.mockito.Mockito.verifyNoInteractions(transactionManager);
        else verify(transactionManager).commit(transactionStatus);
        // Legacy currently ignores ordinary trial_will_end; no application reminder is invented by this test.
        org.mockito.Mockito.verifyNoInteractions(analyticsService,billingQuotaGateway,billingRobotNotifyGatewayProvider,rechargeOrderMapper,userSubscriptionMapper);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"addon","study_pass","pro_trial_once"})
    void unrelatedUnpaidProductsStillReachLegacyWithoutPrematureGrantOrSuccessNotification(String purchaseType) {
        var event=event("checkout.session.completed","checkout.session",purchaseType);var states=prepareRoutedInbox(event);
        var recovery=org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        when(recovery.tryProcessEvent(event)).thenReturn(false);
        var handler=service();org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertTrue(handler.supports(event));assertTrue(handler.process(event));assertTrue(states.contains("succeeded"));
        verify(recovery).tryProcessEvent(event);verify(transactionManager).commit(transactionStatus);
        org.mockito.Mockito.verifyNoInteractions(analyticsService,billingQuotaGateway,billingRobotNotifyGatewayProvider,billingDomainServiceProvider,rechargeOrderMapper,userSubscriptionMapper);
    }

    private Event recoveryRouteEvent(String type) {
        String object = type.startsWith("checkout.")?"checkout.session":type.startsWith("invoice_payment.")?"invoice_payment":
                type.startsWith("invoice.")?"invoice":type.startsWith("subscription_schedule.")?"subscription_schedule":
                type.startsWith("refund.")||"charge.refund.updated".equals(type)?"refund":
                type.startsWith("charge.dispute.")?"dispute":type.startsWith("charge.")?"charge":
                type.startsWith("credit_note.")?"credit_note":"customer.updated".equals(type)?"customer":"subscription";
        return event(type,object,type.startsWith("checkout.")?"subscription_replacement":null);
    }

    private List<Object> prepareRoutedInbox(Event event) {
        var received=webhookEvent(event,"received");var processing=webhookEvent(event,"processing");processing.setAttemptCount(1);
        when(webhookEventMapper.selectById(event.getId())).thenReturn(null,received,processing);
        List<Object> values=new ArrayList<>();
        when(webhookEventMapper.update(isNull(),any())).thenAnswer(call->{
            LambdaUpdateWrapper<?> wrapper=call.getArgument(1);values.addAll(wrapper.getParamNameValuePairs().values());return 1;
        });
        return values;
    }
    private void assertRecoveryRetryFailure(String error,int attempts,String state) {
        var event=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_recovery_read\",\"type\":\"customer.updated\",\"data\":{\"object\":{\"id\":\"cus_old\",\"object\":\"customer\"}}}",Event.class);
        var received=webhookEvent(event,"received");received.setAttemptCount(attempts-1);
        var processing=webhookEvent(event,"processing");processing.setAttemptCount(attempts);
        when(webhookEventMapper.selectById(event.getId())).thenReturn(null,received,processing);
        List<Object> values=new ArrayList<>();when(webhookEventMapper.update(isNull(),any())).thenAnswer(i->{LambdaUpdateWrapper<?> w=i.getArgument(1);values.addAll(w.getParamNameValuePairs().values());return 1;});
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        var recovery=org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);when(recovery.tryProcessEvent(event)).thenThrow(new IllegalStateException(error));
        var handler=service();org.springframework.test.util.ReflectionTestUtils.setField(handler,"paymentRecoveryService",recovery);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,()->handler.process(event));
        assertTrue(values.contains(state));assertFalse(values.contains("succeeded"));
        if("failed".equals(state))assertTrue(values.stream().anyMatch(v->v instanceof LocalDateTime));
        org.mockito.Mockito.verifyNoInteractions(transactionManager,userSubscriptionMapper,billingQuotaGateway);
    }

    private void assertReviewRequired(Event event) {
        assertReviewRequired(event, service());
    }

    private void assertReviewRequired(Event event, StripeBillingWebhookService handler) {
        StripeWebhookEventEntity received = webhookEvent(event, "received");
        StripeWebhookEventEntity processing = webhookEvent(event, "processing");
        processing.setAttemptCount(1);
        when(webhookEventMapper.selectById(event.getId()))
                .thenReturn(null, received, processing);
        if (event.getType().startsWith("charge.dispute.")) {
            var gateway = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
            var live = com.stripe.net.ApiResource.GSON.fromJson(event.getDataObjectDeserializer().getRawJson(), com.stripe.model.Dispute.class);
            org.mockito.Mockito.lenient().when(gateway.readDispute(live.getId())).thenReturn(live);
            org.springframework.test.util.ReflectionTestUtils.setField(handler, "refundGateway", gateway);
        }
        if (!"charge.refunded".equals(event.getType())) {
            org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        }
        List<Object> updateValues = new ArrayList<>();
        when(webhookEventMapper.update(isNull(), any())).thenAnswer(invocation -> {
            LambdaUpdateWrapper<?> wrapper = invocation.getArgument(1);
            updateValues.addAll(wrapper.getParamNameValuePairs().values());
            return 1;
        });

        assertDoesNotThrow(() -> handler.process(event));
        assertTrue(updateValues.contains("review_required"));
        assertFalse(updateValues.contains("failed"));
        assertFalse(updateValues.contains("dead_letter"));
    }

    private StripeWebhookEventEntity webhookEvent(Event event, String status) {
        StripeWebhookEventEntity entity = new StripeWebhookEventEntity();
        entity.setEventId(event.getId());
        entity.setEventType(event.getType());
        entity.setStatus(status);
        entity.setAttemptCount(0);
        entity.setPayloadJson(com.stripe.net.ApiResource.GSON.toJson(event));
        entity.setNextRetryAt(LocalDateTime.now().minusMinutes(1));
        return entity;
    }

    private Event reversalEvent(
            String eventId,
            String eventType,
            String objectType,
            String objectFields) {
        String json = """
                {"id":"%s","object":"event","created":1781696510,
                 "api_version":"2023-10-16","type":"%s","data":{"object":{
                   "id":"obj_external","object":"%s",%s}}}
                """.formatted(eventId, eventType, objectType, objectFields);
        return com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);
    }

    @Test
    void invoiceCannotBeAcknowledgedWhenConcurrentOrderWriteDidNotMatch() {
        var order = checkoutOrder(321L, "cs_due", "basic_monthly");
        var invoice = new Invoice();
        invoice.setId("in_lost");
        invoice.setAmountPaid(2299L);
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(0);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () ->
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        service(), "completeSubscriptionOrder", order, invoice, "sub_due"));
    }

    @Test
    void brlInvoiceCompletionKeepsActualDiscountedPaymentSnapshot() {
        var order = new RechargeOrderEntity(); order.setId(91L); order.setCurrency("brl"); order.setPriceCents(39999);
        order.setStatus("pending");
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        var invoice = new Invoice(); invoice.setId("in_brl"); invoice.setCurrency("brl"); invoice.setAmountPaid(35000L);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "completeSubscriptionOrder", order, invoice, "sub_brl");
        assertEquals("brl", order.getCurrency()); assertEquals(35000, order.getPriceCents());
        var update = org.mockito.ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(rechargeOrderMapper).update(isNull(), update.capture());
        assertTrue(update.getValue().getParamNameValuePairs().containsValue("brl"));
        assertTrue(update.getValue().getParamNameValuePairs().containsValue(35000));
    }

    @Test
    void mismatchedInvoiceCurrencyCannotOverwriteConfirmedOrder() {
        var order = new RechargeOrderEntity(); order.setId(92L); order.setCurrency("brl"); order.setPriceCents(39999);
        var invoice = new Invoice(); invoice.setId("in_wrong"); invoice.setCurrency("usd"); invoice.setAmountPaid(7999L);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
            () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(service(), "completeSubscriptionOrder", order, invoice, "sub_brl"));
        assertEquals("brl", order.getCurrency()); assertEquals(39999, order.getPriceCents());
        verify(rechargeOrderMapper, never()).update(any(), any());
    }

    private StripeBillingWebhookService service() {
        return new StripeBillingWebhookService(
                webhookEventMapper,
                userSubscriptionMapper,
                subscriptionPlanMapper,
                addonPackageDefMapper,
                rechargeOrderMapper,
                analyticsService,
                quotaGatewayProvider,
                billingRobotNotifyGatewayProvider,
                billingDomainServiceProvider,
                transactionManager,
                    new com.studyagent.infra.service.billing.BillingPricingService(org.mockito.Mockito.mock(com.studyagent.infra.service.billing.StripePriceGateway.class), new com.studyagent.infra.service.billing.BillingRegionalPricingProperties()),
                zonePricing);
    }

    // Local application tests do not run the inbox's Stripe preflight. The public
    // transaction, projection check and retry are exercised in the MySQL suite.
    private static final java.util.function.Consumer<Subscription> LOCAL_PROJECTION = subscription -> {};

    private void invokeHandleCheckoutCompleted(StripeBillingWebhookService service, Session session) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "handleCheckoutCompleted", String.class, String.class, Session.class, java.util.function.Consumer.class);
        method.setAccessible(true);
        method.invoke(service, "evt_test_checkout_completed", "checkout.session.completed", session, LOCAL_PROJECTION);
    }

    private void invokeHandle(StripeBillingWebhookService service, Event event) throws Exception {
        if ("charge.refunded".equals(event.getType())) {
            // These unit fixtures exercise the local application step. Receipt verification
            // runs through the public inbox in SubscriptionPaymentRecoveryMysqlIT.
            var charge = com.stripe.net.ApiResource.GSON.fromJson(
                    event.getDataObjectDeserializer().getRawJson(), Charge.class);
            var apply = StripeBillingWebhookService.class.getDeclaredMethod(
                    "handleChargeRefunded", String.class, Charge.class);
            apply.setAccessible(true);
            apply.invoke(service, event.getId(), charge);
            return;
        }
        var method = StripeBillingWebhookService.class.getDeclaredMethod("handle", Event.class, java.util.function.Consumer.class);
        method.setAccessible(true);
        method.invoke(service, event, LOCAL_PROJECTION);
    }

    private boolean invokeClaim(StripeBillingWebhookService service, StripeWebhookEventEntity row) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod("claim", StripeWebhookEventEntity.class);
        method.setAccessible(true);
        return (boolean) method.invoke(service, row);
    }

    private void invokeHandleCheckoutExpired(StripeBillingWebhookService service, Session session) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "handleCheckoutExpired", String.class, String.class, Session.class);
        method.setAccessible(true);
        method.invoke(service, "evt_test_checkout_expired", "checkout.session.expired", session);
    }

    private void invokeHandleInvoiceFailed(
            StripeBillingWebhookService service,
            Invoice invoice,
            String eventType,
            String eventSubscriptionId,
            Long eventCreated,
            String eventId) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "handleInvoiceFailed",
                String.class,
                Invoice.class,
                String.class,
                String.class,
                Long.class);
        method.setAccessible(true);
        method.invoke(service, eventId, invoice, eventType, eventSubscriptionId, eventCreated);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "basic,subscription_update,10999,10999",
            "plus,subscription_update,10999,10999",
            "basic,subscription_update,0,0",
            "plus,subscription_update,0,10999",
            "basic,subscription_cycle,0,10999"
    })
    void annualActivationResetsSameTierButAddsForHigherTier(String tier, String reason, long paid, long subtotal) throws Exception {
        UserSubscriptionEntity current = new UserSubscriptionEntity();
        current.setClerkUserId("user_1");
        current.setStripeSubscriptionId("sub_interval");
        current.setPlanCode("basic_monthly");
        current.setTier("basic");
        current.setPendingPlanCode(tier + "_yearly");
        current.setPendingEffectiveAt(LocalDateTime.of(2027, 2, 26, 12, 0));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        SubscriptionPlanEntity target = new SubscriptionPlanEntity();
        target.setTier(tier);
        target.setPlanCode(tier + "_yearly");
        target.setBillingInterval("year");
        target.setStripePriceId("price_year");
        SubscriptionPlanEntity source = new SubscriptionPlanEntity();
        source.setBillingInterval("month");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(target, "basic".equals(tier) ? source : target, target);
        Subscription sub = new Subscription();
        sub.setCurrency("sgd");
        sub.setId("sub_interval");
        sub.setCustomer("cus_interval");
        sub.setStatus("active");
        sub.setMetadata(Map.of("clerk_user_id", "user_1", "manual_upgrade_order_no", "RO_OLD"));
        sub.setLatestInvoice("in_interval");
        sub.setCurrentPeriodStart(1803643200L);
        sub.setCurrentPeriodEnd(1835179200L);
        SubscriptionItem item = new SubscriptionItem();
        Price price = new Price();
        price.setId("price_year");
        item.setPrice(price);
        sub.setItems(new com.stripe.model.SubscriptionItemCollection());
        sub.getItems().setData(List.of(item));
        StripeBillingWebhookService handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doReturn(sub).when(handler).retrieveStripeSubscription(sub.getId());
        Invoice invoice = new Invoice();
        invoice.setId("in_interval");
        if (paid > 0) {
            invoice.setPaymentIntent("pi_interval");
            invoice.setCustomer("cus_interval");
            item.setId("si_interval");
            item.setQuantity(1L);
            invoice.setLines(com.stripe.net.ApiResource.GSON.fromJson("""
                    {"data":[{"type":"subscription","subscription":"sub_interval","subscription_item":"si_interval",
                    "price":{"id":"price_year"},"proration":false,"quantity":1,"currency":"sgd","amount":10999,
                    "period":{"start":1803643200,"end":1835179200}}]}
                    """,com.stripe.model.InvoiceLineItemCollection.class));
        }
        invoice.setSubscription(sub.getId());
        invoice.setBillingReason(reason);
        invoice.setCurrency("sgd");
        invoice.setAmountPaid(paid);
        invoice.setSubtotal(subtotal);
        invoice.setTotal(paid);
        if (paid > 0) {
            var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
            org.springframework.test.util.ReflectionTestUtils.setField(handler,"refundGateway",refunds);
            var event = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_interval","object":"event","type":"invoice.paid","data":{"object":%s}}
                    """.formatted(invoice.toJson()), Event.class);
            Object checked = org.springframework.test.util.ReflectionTestUtils.invokeMethod(handler,"verifyUnissuedPayment",event);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(handler,"handleInvoicePaid",
                    invoice,sub.getId(),1803646800L,invoice.getRawJsonObject(),checked);
            verify(refunds).hasPaymentRefund("pi_interval");
        } else invokeHandleInvoicePaid(handler, invoice, sub.getId(), 1803646800L);
        Instant start = Instant.parse("2027-02-26T12:00:00Z");
        Instant end = Instant.parse("2027-03-26T12:00:00Z");
        var order = org.mockito.ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(order.capture());
        if ("basic".equals(tier)) {
            assertEquals("subscription_renewal", order.getValue().getOrderType());
            current.setPendingPlanCode(null);
            current.setPendingEffectiveAt(null);
            when(rechargeOrderMapper.selectOne(any())).thenReturn(null, order.getValue(), null);
            invokeHandleInvoicePaid(handler, invoice, sub.getId(), 1803646801L);
            verify(billingQuotaGateway, org.mockito.Mockito.times(2)).resetFromPaidInvoice(
                    "user_1", sub.getId(), target.getPlanCode(), start, end, invoice.getId(), "subscription_renewal");
            verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
        } else {
            assertEquals("subscription_upgrade", order.getValue().getOrderType());
            verify(billingQuotaGateway).addFullPlanForUpgrade(
                    "user_1", sub.getId(), target.getPlanCode(), start, end, invoice.getId());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "month,year,subscription_update,10999,clover",
            "month,year,subscription_update,0,discount",
            "month,month,subscription_update,2299,legacy",
            "year,year,subscription_update,10999,legacy",
            "month,month,subscription_cycle,2299,legacy",
            "month,year,subscription_update,10999,retry"
    })
    void scheduledDowngradeResetsOnlyNewPlanAndKeepsRenewalOnReplay(
            String from, String to, String reason, long paid, String scenario) throws Exception {
        var fixture = downgradeFixture(from, to, reason, paid, "clover".equals(scenario));
        var invoice = fixture.invoice();
        var sub = fixture.subscription();
        var current = fixture.current();
        if ("retry".equals(scenario)) {
            when(userSubscriptionMapper.selectOne(any())).thenReturn(current);
            var unrelated = new RechargeOrderEntity();
            unrelated.setOrderType("subscription_upgrade");
            unrelated.setStripeSubscriptionId("sub_other");
            when(rechargeOrderMapper.selectOne(any())).thenReturn(null, null, unrelated);
            sub.setStatus("past_due");
            invoice.setAmountPaid(0L);
            invokeHandleInvoiceFailed(fixture.handler(), invoice, "invoice.payment_failed",
                    sub.getId(), 1803643300L, "evt_decline");
            assertEquals("basic_yearly", current.getPendingPlanCode());
            assertEquals(LocalDateTime.of(2027, 2, 26, 12, 0), current.getPendingEffectiveAt());
            verify(rechargeOrderMapper, never()).update(isNull(), any());
            when(rechargeOrderMapper.selectOne(any())).thenReturn(null);
            sub.setStatus("active");
            invoice.setAmountPaid(paid);
        }
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(fixture.handler(), fixture.event());
        var order = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(order.capture());
        assertEquals("subscription_renewal", order.getValue().getOrderType());
        assertEquals(invoice.getId(), order.getValue().getStripeInvoiceId());
        assertEquals("basic_" + to + "ly", current.getPlanCode());
        assertNull(current.getPendingPlanCode());
        assertNull(current.getPendingEffectiveAt());

        // The second event finds the invoice order after activation removed the reservation.
        when(rechargeOrderMapper.selectOne(any())).thenReturn(null, order.getValue(), null);
        fixture.event().setType("invoice.payment_succeeded");
        invokeHandle(fixture.handler(), fixture.event());
        verify(rechargeOrderMapper).insert(any(RechargeOrderEntity.class));
        verify(billingQuotaGateway, org.mockito.Mockito.times(2)).resetFromPaidInvoice(
                "user_1", sub.getId(), current.getPlanCode(), Instant.ofEpochSecond(1803643200L),
                Instant.parse("2027-03-26T12:00:00Z"), invoice.getId(), "subscription_renewal");
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "price", "period", "proration", "quantity", "subscription", "missingLines", "pendingTime", "technical",
            "replacedSchedule", "otherTarget", "otherCustomer"
    })
    void ambiguousDowngradeCannotResetOrStackQuota(String conflict) throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, false);
        var invoice = f.invoice();
        var line = invoice.getLines().getData().get(0);
        switch (conflict) {
            case "price" -> line.getPrice().setId("price_pro");
            case "period" -> line.getPeriod().setStart(1803643100L);
            case "proration" -> line.setProration(true);
            case "quantity" -> line.setQuantity(2L);
            case "subscription" -> line.setSubscription("sub_unrelated");
            case "missingLines" -> invoice.setLines(null);
            case "pendingTime" -> f.current().setPendingEffectiveAt(null);
            case "replacedSchedule" -> f.subscription().setSchedule("sub_sched_other");
            case "otherTarget" -> f.current().setPendingPlanCode("plus_yearly");
            case "otherCustomer" -> f.current().setStripeCustomerId("cus_other");
            case "technical" -> {
                invoice.setAmountPaid(0L);
                invoice.setSubtotal(0L);
                invoice.setTotal(0L);
            }
        }
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(f.handler(), invoice, f.subscription().getId(), 1803646800L));
        assertEquals("ReviewRequiredException", error.getCause().getClass().getSimpleName());
        assertEquals("pro_monthly", f.current().getPlanCode());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void lateTechnicalUpdateDoesNotDisplaceScheduledDowngrade() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 0, false);
        var invoice = f.invoice();
        invoice.setId("in_old_technical");
        invoice.setSubtotal(0L);
        invoice.getLines().getData().get(0).getPeriod().setStart(1803643200L - 86400);
        invokeHandleInvoicePaid(f.handler(), invoice, f.subscription().getId(), 1803646800L);
        assertEquals("basic_yearly", f.current().getPendingPlanCode());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void priorUpgradeInvoiceWithConfirmedGrantNeverReissuesEvenWithReservation() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, false);
        var previous = new RechargeOrderEntity();
        previous.setOrderType("subscription_upgrade");
        previous.setClerkUserId("user_1");
        previous.setStripeSubscriptionId("sub_due");
        previous.setStripeInvoiceId("in_due");
        previous.setStatus("completed");
        when(rechargeOrderMapper.selectOne(any())).thenReturn(null, previous, null);
        when(rechargeOrderMapper.selectCurrentGrantInvoiceId("user_1", "sub_due")).thenReturn("in_due");
        invokeHandle(f.handler(), f.event());
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
        verify(billingQuotaGateway, never()).resetFromPaidInvoice(any(), any(), any(), any(), any(), any(), any());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    private record DowngradeFixture(StripeBillingWebhookService handler, UserSubscriptionEntity current,
                                    Subscription subscription, Invoice invoice, Event event) {}

    private DowngradeFixture downgradeFixture(String from, String to, String reason, long paid, boolean clover)
            throws Exception {
        return invoiceFixture(from, to, reason, paid, clover, true);
    }

    private DowngradeFixture invoiceFixture(String from, String to, String reason, long paid, boolean clover,
                                             boolean expectPlanLookup) throws Exception {
        var current = new UserSubscriptionEntity();
        current.setId(5L);
        current.setClerkUserId("user_1");
        current.setStripeSubscriptionId("sub_due");
        current.setStripeCustomerId("cus_due");
        current.setStripeScheduleId("sub_sched_due");
        current.setPlanCode("pro_" + from + "ly");
        current.setTier("pro");
        current.setPendingPlanCode("basic_" + to + "ly");
        current.setPendingEffectiveAt(LocalDateTime.of(2027, 2, 26, 12, 0));
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var target = new SubscriptionPlanEntity();
        target.setTier("basic");
        target.setPlanCode(current.getPendingPlanCode());
        target.setBillingInterval(to);
        target.setStripePriceId("price_basic");
        if (expectPlanLookup) when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        long end = "year".equals(to) ? 1835179200L : 1806062400L;
        var sub = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_due","customer":"cus_due","status":"active","currency":"sgd",
                 "schedule":"sub_sched_due","latest_invoice":"in_due","metadata":{"clerk_user_id":"user_1"},
                 "current_period_start":1803643200,"current_period_end":%d,
                 "items":{"data":[{"id":"si_due","quantity":1,"price":{"id":"price_basic","recurring":{"interval":"%s"}}}]}}
                """.formatted(end, to), Subscription.class);
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.lenient().doReturn(sub).when(handler).retrieveStripeSubscription(sub.getId());
        String details = clover ? """
                "parent":{"type":"subscription_item_details","subscription_item_details":{
                "subscription":"sub_due","subscription_item":"si_due","proration":false}},
                "pricing":{"type":"price_details","price_details":{"price":"price_basic"}}
                """ : """
                "type":"subscription","subscription":"sub_due","subscription_item":"si_due","proration":false,
                "price":{"id":"price_basic","recurring":{"interval":"%s"}}
                """.formatted(to);
        String rawInvoice = """
                {"id":"in_due","object":"invoice","customer":"cus_due","currency":"sgd",%s,
                 "billing_reason":"%s","amount_paid":%d,"total":%d,"subtotal":%d,
                 "lines":{"data":[{"id":"il_due","object":"line_item","quantity":1,
                 "period":{"start":1803643200,"end":%d},%s}]}}
                """.formatted(clover ? "\"parent\":{\"subscription_details\":{\"subscription\":\"sub_due\"}}"
                        : "\"subscription\":\"sub_due\"", reason, paid, paid, "year".equals(to) ? 10999 : 2299, end, details);
        var invoice = com.stripe.model.StripeObject.deserializeStripeObject(rawInvoice, Invoice.class, null);
        invoice.setStatus("paid");
        invoice.setPaid(true);
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_due","object":"event","type":"invoice.paid","created":1803646800,
                 "api_version":"%s","data":{"object":%s}}
                """.formatted(clover ? "2025-12-15.clover" : "2023-10-16", rawInvoice), Event.class);
        if (clover) {
            var receipt = new Invoice();
            receipt.setId("in_due");
            receipt.setSubscription("sub_due");
            receipt.setCustomer("cus_due");
            receipt.setAmountPaid(paid);
            receipt.setCurrency("sgd");
            receipt.setStatus("paid");
            org.mockito.Mockito.lenient().doReturn(receipt).when(handler).retrieveStripeInvoice("in_due");
        }
        var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        var nativeHeader = new Invoice();
        nativeHeader.setId("in_due"); nativeHeader.setSubscription("sub_due");
        nativeHeader.setPaymentIntent("pi_due");
        org.mockito.Mockito.lenient().when(refunds.readInvoiceHeader("in_due")).thenReturn(nativeHeader);
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"refundGateway",refunds);
        return new DowngradeFixture(handler, current, sub, invoice, event);
    }

    private void invokeHandleInvoicePaid(
            StripeBillingWebhookService service,
            Invoice invoice,
            String eventSubscriptionId,
            Long eventCreated) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "handleInvoicePaid",
                Invoice.class,
                String.class,
                Long.class);
        method.setAccessible(true);
        method.invoke(service, invoice, eventSubscriptionId, eventCreated);
    }

    private void invokeSyncSubscription(
            StripeBillingWebhookService service,
            Subscription subscription,
            boolean deleted,
            boolean activatePendingPlan) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "syncSubscription",
                Subscription.class,
                boolean.class,
                boolean.class);
        method.setAccessible(true);
        method.invoke(service, subscription, deleted, activatePendingPlan);
    }

    private void invokeSyncSubscriptionEvent(
            StripeBillingWebhookService service,
            Event event,
            boolean deleted,
            boolean activatePendingPlan) throws Exception {
        var method = StripeBillingWebhookService.class.getDeclaredMethod(
                "syncSubscription",
                Event.class, boolean.class, boolean.class, java.util.function.Consumer.class);
        method.setAccessible(true);
        method.invoke(service, event, deleted, activatePendingPlan, LOCAL_PROJECTION);
    }

    private Event event(String type, String object, String purchaseType) {
        String metadata = purchaseType == null
                ? "{}"
                : "{\"purchase_type\":\"" + purchaseType + "\"}";
        String json = """
                {
                  "id":"evt_test",
                  "object":"event",
                  "api_version":"2023-10-16",
                  "type":"%s",
                  "data":{"object":{"id":"obj_test","object":"%s","metadata":%s}}
                }
                """.formatted(type, object, metadata);
        return com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);
    }

    private Event checkoutEvent(String type, String sessionId, String paymentStatus) {
        String json = """
                {
                  "id":"evt_test_async",
                  "object":"event",
                  "created":1781696510,
                  "api_version":"2023-10-16",
                  "type":"%s",
                  "data":{"object":{
                    "id":"%s",
                    "object":"checkout.session",
                    "created":1781696510,
                    "payment_status":"%s",
                    "payment_intent":"pi_test_async_paid",
                    "amount_total":9900,
                    "currency":"usd",
                    "metadata":{
                      "purchase_type":"addon",
                      "clerk_user_id":"user_1",
                      "addon_code":"addon_assignment_3"
                    }
                  }}
                }
                """.formatted(type, sessionId, paymentStatus);
        return com.stripe.net.ApiResource.GSON.fromJson(json, Event.class);
    }

    private StripeBillingWebhookService verifiedAddonHandler() throws Exception {
        var handler = org.mockito.Mockito.spy(service());
        org.mockito.Mockito.doReturn(true).when(handler).unrefundedPayment(any(),eq("usd"),eq(9900L));
        return handler;
    }

    private static com.stripe.model.Refund confirmedRefund(String pi,long amount) {
        var refund = new com.stripe.model.Refund();
        refund.setId("re_test");
        refund.setPaymentIntent(pi);
        refund.setAmount(amount);
        refund.setCurrency("usd");
        refund.setStatus("succeeded");
        return refund;
    }

    private RechargeOrderEntity addonOrder(String stripeSessionId) {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId(42L);
        order.setOrderType("addon");
        order.setClerkUserId("user_1");
        order.setAddonCode("addon_assignment_3");
        order.setFeatureCode("task_create");
        order.setQuotaAmount(3L);
        order.setValidityMonthsSnapshot(2);
        order.setPriceCents(9900);
        order.setCurrency("usd");
        order.setStripeSessionId(stripeSessionId);
        order.setStatus("pending");
        return order;
    }

    private UserSubscriptionEntity activeSubscription() {
        UserSubscriptionEntity subscription = new UserSubscriptionEntity();
        subscription.setClerkUserId("user_1");
        subscription.setStripeSubscriptionId("sub_active");
        subscription.setStatus("active");
        return subscription;
    }

    private AnnualSwitchHarness activePaidAnnualSwitch() {
        var h = new AnnualSwitchHarness();
        h.order.setStatus("completed");
        h.subscription.setItems(h.switchedSubscription.getItems());
        h.subscription.setStatus("trialing");
        h.subscription.setTrialEnd(h.endEpoch);
        h.subscription.setLatestInvoice("in_pro_zero");
        h.subscription.setMetadata(Map.of("clerk_user_id", "user_1",
                "paid_annual_upgrade_start", String.valueOf(h.startEpoch), "manual_upgrade_order_no", h.order.getOrderNo()));
        h.service.applySubscription(h.current, h.subscription, h.proPlan, false, false, null, null, LocalDateTime.now());
        return h;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "subscription_create,subscription_initial",
            "subscription_cycle,subscription_renewal",
            "subscription_update,subscription_renewal",
            "subscription_update,subscription_upgrade"
    })
    void priorPaidInvoiceMustNotUndoAnnualSwitch(String reason, String orderType) throws Exception {
        var h = activePaidAnnualSwitch();
        var quotaStart = h.current.getQuotaPeriodStart().plusMonths(2);
        h.current.setQuotaPeriodStart(quotaStart);
        h.current.setQuotaPeriodEnd(quotaStart.plusMonths(1));
        h.current.setCancelAtPeriodEnd(true);
        h.subscription.setCancelAtPeriodEnd(true);
        var invoice = reviewedRenewal(h, "completed", 86400L, orderType);
        invoice.setBillingReason(reason);
        invoice.setTotal(invoice.getAmountPaid());
        invoice.setPeriodStart(h.startEpoch - 86400L);
        invoice.setPeriodEnd(h.endEpoch - 86400L);
        invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch - 86400L);
        assertEquals(h.periodStart, h.current.getCurrentPeriodStart());
        assertEquals(h.periodEnd, h.current.getCurrentPeriodEnd());
        assertEquals("Asia/Shanghai", h.current.getQuotaPeriodTimeZone());
        assertEquals(quotaStart, h.current.getQuotaPeriodStart());
        assertEquals(quotaStart.plusMonths(1), h.current.getQuotaPeriodEnd());
        assertTrue(h.current.getCancelAtPeriodEnd());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @Test
    void priorInvoiceCanOnlyBackfillMissingPaymentReference() throws Exception {
        var h = activePaidAnnualSwitch();
        var invoice = reviewedRenewal(h, "completed", 86400L, "subscription_initial", null);
        invoice.setBillingReason("subscription_create");
        invoice.setLines(null);
        invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch + 300L);
        assertTrue(h.updateValues.contains("pi_renewal"));
        assertFalse(h.updateValues.contains("completed"));
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @Test
    void unmatchedPriorInvoiceRequiresReviewBeforeGranting() throws Exception {
        var h = activePaidAnnualSwitch();
        var invoice = reviewedRenewal(h, "pending", 86400L, "subscription_initial");
        invoice.setBillingReason("subscription_create");
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch + 300L));
        assertEquals("ReviewRequiredException", error.getCause().getClass().getSimpleName());
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(h.billingQuotaGateway);
    }

    @Test
    void firstRealAnnualRenewalWinsEvenWhenOldInitialPaymentArrivesLast() throws Exception {
        var h = activePaidAnnualSwitch();
        var end = h.periodEnd.plusYears(1);
        h.subscription.setStatus("active");
        h.subscription.setCurrentPeriodStart(h.endEpoch);
        h.subscription.setCurrentPeriodEnd(end.toEpochSecond(ZoneOffset.UTC));
        h.subscription.setLatestInvoice("in_next_year");
        var old = reviewedRenewal(h, "completed", 86400L, "subscription_initial");
        old.setBillingReason("subscription_create");
        h.addInvoice("in_next_year", 226800L, 226800L, "hkd", "sub_annual", "ch_next");
        var next = h.invoices.get("in_next_year");
        next.setBillingReason("subscription_cycle");
        next.setPeriodStart(h.endEpoch);
        next.setPeriodEnd(h.subscription.getCurrentPeriodEnd());
        var line = new com.stripe.model.InvoiceLineItem();
        line.setPrice(h.subscription.getItems().getData().get(0).getPrice());
        var period = new com.stripe.model.InvoiceLineItem.Period();
        period.setStart(h.endEpoch);
        period.setEnd(next.getPeriodEnd());
        line.setPeriod(period);
        next.setLines(new com.stripe.model.InvoiceLineItemCollection());
        next.getLines().setData(List.of(line));

        invokeHandleInvoicePaid(h.service, next, "sub_annual", h.endEpoch);
        assertEquals(end, h.current.getCurrentPeriodEnd());
        invokeHandleInvoicePaid(h.service, old, "sub_annual", h.endEpoch + 5);
        assertEquals(h.periodEnd, h.current.getCurrentPeriodStart());
        assertEquals(end, h.current.getCurrentPeriodEnd());
        assertEquals("UTC", h.current.getQuotaPeriodTimeZone());
        verify(h.billingQuotaGateway).resetFromPaidInvoice("user_1", "sub_annual", "pro_yearly",
                Instant.ofEpochSecond(h.endEpoch), h.periodEnd.plusMonths(1).toInstant(ZoneOffset.UTC),
                "in_next_year", "subscription_renewal");
        verify(h.billingQuotaGateway, never()).resetFromPaidInvoice(any(), any(), any(), any(), any(), eq(old.getId()), any());
    }

    @Test
    void paidReplayMustNotClearPartialRefundReview() throws Exception {
        var h = new AnnualSwitchHarness();
        h.subscription.setMetadata(Map.of("clerk_user_id", "user_1"));
        h.subscription.setLatestInvoice("in_renewal");
        var invoice = reviewedRenewal(h, "review_required", 0L);
        invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch);
        assertFalse(h.updateValues.contains("completed"), "Late payment notification cleared the refund review");
    }

    private Invoice reviewedRenewal(AnnualSwitchHarness h, String status, long offset) {
        return reviewedRenewal(h, status, offset, "subscription_renewal");
    }

    private Invoice reviewedRenewal(AnnualSwitchHarness h, String status, long offset, String orderType) {
        return reviewedRenewal(h, status, offset, orderType, "pi_renewal");
    }

    private Invoice reviewedRenewal(AnnualSwitchHarness h, String status, long offset, String orderType, String knownIntent) {
        h.addInvoice("in_renewal", 119900L, 119900L, "hkd", "sub_annual", "ch_renewal");
        var invoice = h.invoices.get("in_renewal");
        invoice.setBillingReason("subscription_cycle");
        invoice.setPaymentIntent("pi_renewal");
        var lines = new com.stripe.model.InvoiceLineItemCollection();
        var line = new com.stripe.model.InvoiceLineItem();
        line.setPrice(new Price());
        line.getPrice().setId("price_plus_yearly");
        var period = new com.stripe.model.InvoiceLineItem.Period();
        period.setStart(h.startEpoch - offset);
        period.setEnd(h.endEpoch - offset);
        line.setPeriod(period);
        lines.setData(List.of(line));
        invoice.setLines(lines);
        var row = new RechargeOrderEntity();
        row.setId(90L);
        row.setOrderType(orderType);
        row.setPlanCode("plus_yearly");
        row.setClerkUserId("user_1");
        row.setStatus(status);
        if ("review_required".equals(status)) row.setFailureReason("subscription_refund:ch_renewal");
        row.setStripeInvoiceId(invoice.getId());
        row.setStripePaymentIntentId(knownIntent);
        row.setStripeSubscriptionId(invoice.getSubscription());
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(i -> {
            LambdaQueryWrapper<?> q = i.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue(invoice.getId()) ? row : null;
        });
        return invoice;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"ok", "subscription", "amount", "customer", "currency", "invoice", "status", "timeout", "remaining", "unpaid"})
    void cloverPaidReceiptOnlyAcceptsVerifiedPaymentReference(String scenario) throws Exception {
        var f = downgradeFixture("month", "month", "subscription_cycle", 2299, true);
        f.current().setPlanCode("basic_monthly");
        f.current().setTier("basic");
        f.current().setPendingPlanCode(null);
        Invoice remote = new Invoice();
        remote.setId("invoice".equals(scenario) ? "in_other" : "in_due");
        remote.setSubscription("subscription".equals(scenario) ? "sub_other" : "sub_due");
        remote.setCustomer("customer".equals(scenario) ? "cus_other" : "cus_due");
        remote.setCurrency("currency".equals(scenario) ? "usd" : "sgd");
        remote.setAmountPaid("amount".equals(scenario) ? 500L : 2299L);
        remote.setStatus("status".equals(scenario) ? "open" : "paid");
        if ("remaining".equals(scenario)) remote.setAmountRemaining(500L);
        if ("unpaid".equals(scenario)) remote.setPaid(false);
        remote.setPaymentIntent("pi_exact");
        if ("timeout".equals(scenario)) {
            org.mockito.Mockito.lenient().doThrow(new InvalidRequestException("timeout", null, null, null, 500, null))
                    .when(f.handler()).retrieveStripeInvoice("in_due");
        } else {
            org.mockito.Mockito.lenient().doReturn(remote).when(f.handler()).retrieveStripeInvoice("in_due");
        }
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        if ("ok".equals(scenario)) {
            var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
            when(refunds.readInvoiceHeader("in_due")).thenReturn(remote);
            org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
            when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
            var states = prepareRoutedInbox(f.event());
            f.handler().process(f.event());
            assertTrue(states.contains("succeeded"));
            verify(refunds).hasPaymentRefund("pi_exact");
            var order = ArgumentCaptor.forClass(RechargeOrderEntity.class);
            verify(rechargeOrderMapper).insert(order.capture());
            assertEquals("pi_exact", order.getValue().getStripePaymentIntentId());
        } else {
            var ex = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                    () -> invokeHandle(f.handler(), f.event()));
            assertEquals("timeout".equals(scenario) ? "IllegalStateException" : "ReviewRequiredException",
                    ex.getCause().getClass().getSimpleName());
            verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
            org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"charge.refunded", "charge.dispute.created", "charge.dispute.closed"})
    void failedLegacyRowAloneIsNeverTheTargetOfAReversal(String type) {
        var paid = checkoutOrder(3307L, "cs_paid", "pro_trial_to_monthly");
        paid.setClerkUserId("");
        paid.setStripePaymentIntentId("pi_same");
        var failed = legacyFailure(paid);
        var event = reversalEvent("evt_legacy", type, type.equals("charge.refunded") ? "charge" : "dispute",
                "\"payment_intent\":\"pi_same\",\"currency\":\"sgd\",\"amount\":2299,\"amount_refunded\":2299");
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectOne(any())).thenReturn(failed);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectList(any())).thenReturn(List.of(failed));
        assertReviewRequired(event);
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void laterCloverInvoiceMustNotEraseKnownPaymentIntent() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, true);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        // invoice_payment.paid was handled first via Invoice.retrieve on the SDK version.
        var order = new RechargeOrderEntity();
        order.setId(875L);
        order.setClerkUserId("user_1");
        order.setOrderType("subscription_renewal");
        order.setStatus("completed");
        order.setPlanCode("basic_yearly");
        order.setStripeSubscriptionId("sub_due");
        order.setStripeInvoiceId("in_due");
        order.setStripePaymentIntentId("pi_875");
        f.current().setTier("basic");
        f.current().setPlanCode("basic_yearly");
        f.current().setPendingPlanCode(null);
        f.current().setPendingEffectiveAt(null);
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            return q.getParamNameValuePairs().containsValue("in_due") ? order : null;
        });
        invokeHandle(f.handler(), f.event());
        var writes = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(rechargeOrderMapper, org.mockito.Mockito.atLeast(0)).update(isNull(), writes.capture());
        for (var write : writes.getAllValues()) {
            String sql = write.getSqlSet();
            assertTrue(!sql.contains("stripe_payment_intent_id") || write.getParamNameValuePairs().containsValue("pi_875"),
                    "Missing payment_intent from a later invoice snapshot must not replace pi_875: " + sql);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"invoice.finalized", "customer.subscription.trial_will_end"})
    void unrelatedCallbacksKeepDefaultIsolation(String type) {
        var event = recoveryRouteEvent(type);
        prepareRoutedInbox(event);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertTrue(service().process(event));
        var tx = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactionManager).getTransaction(tx.capture());
        assertEquals(TransactionDefinition.ISOLATION_DEFAULT,
                tx.getValue().getIsolationLevel());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "paid,canceled", "unpaid,canceled", "paid,incomplete_expired", "unpaid,incomplete_expired"
    })
    void endedCheckoutCannotRebindFreeAccountBeforeRepurchase(String payment, String status) throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, false);
        var current = f.current();
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(current);
        current.setStatus("canceled");
        f.subscription().setSchedule(null);
        var old = new Subscription();
        old.setId("sub_old");
        old.setCustomer("cus_due");
        old.setStatus(status);
        old.setItems(f.subscription().getItems());
        old.setCurrentPeriodStart(1800964800L);
        old.setCurrentPeriodEnd(1803643200L);
        old.setCurrency("sgd");
        old.setMetadata(Map.of("clerk_user_id", "user_1"));
        var session = new Session();
        session.setId("cs_old");
        session.setSubscription(old.getId());
        session.setCustomer(old.getCustomer());
        session.setPaymentStatus(payment);
        session.setMetadata(Map.of("purchase_type", "subscription", "clerk_user_id", "user_1",
                "plan_code", "basic_monthly"));
        try (var stripe = org.mockito.Mockito.mockStatic(Subscription.class)) {
            stripe.when(() -> Subscription.retrieve("sub_old")).thenReturn(old);
            invokeHandleCheckoutCompleted(f.handler(), session);
        }
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        verify(rechargeOrderMapper).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingDomainServiceProvider, billingQuotaGateway);

        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(f.handler(), f.event());
        assertEquals("sub_due", current.getStripeSubscriptionId());
        assertEquals("active", current.getStatus());
        verify(billingQuotaGateway).resetFromPaidInvoice(eq("user_1"), eq("sub_due"), eq("basic_monthly"),
                any(), any(), eq("in_due"), eq("subscription_initial"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "customer.subscription.created,incomplete_expired", "customer.subscription.updated,canceled",
            "customer.subscription.deleted,canceled", "invoice.paid,canceled", "invoice.paid,incomplete_expired"
    })
    void endedEventsCannotRebindOrMoveCancellationTimeAfterDetach(String type, String status) throws Exception {
        var current = activeSubscription();
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(current);
        current.setStatus("canceled");
        var plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_monthly");
        plan.setTier("basic");
        plan.setBillingInterval("month");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenReturn(plan);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var handler = org.mockito.Mockito.spy(service());
        var old = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_old","customer":"cus_old","status":"%s","currency":"sgd",
                 "metadata":{"clerk_user_id":"user_1"},"current_period_start":1800964800,
                 "current_period_end":1803643200,"items":{"data":[{"price":{"id":"price_old"}}]}}
                """.formatted(status), Subscription.class);
        org.mockito.Mockito.doReturn(old).when(handler).retrieveStripeSubscription("sub_old");
        if ("invoice.paid".equals(type)) {
            var invoice = new Invoice();
            invoice.setId("in_old");
            invoice.setAmountPaid(2299L);
            invokeHandleInvoicePaid(handler, invoice, "sub_old", 1803643200L);
        } else {
            var event = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_old","object":"event","type":"%s","api_version":"2023-10-16","created":1803643200,
                     "data":{"object":{"object":"subscription","id":"sub_old","metadata":{"clerk_user_id":"user_1"}}}}
                    """.formatted(type), Event.class);
            invokeHandle(handler, event);
        }
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void conflictingLivePaymentRequiresReviewEvenIfBindingChangedWhileWaiting(boolean initiallyBound)
            throws Exception {
        var current = activeSubscription();
        var remote = new Subscription();
        remote.setId("sub_other");
        remote.setMetadata(Map.of("clerk_user_id", "user_1"));
        remote.setStatus("active");
        var handler = org.mockito.Mockito.spy(service());
        stubInvoiceHeader(handler, "in_other", "sub_other");
        org.mockito.Mockito.doReturn(remote).when(handler).retrieveStripeSubscription("sub_other");
        var prior = activeSubscription();
        prior.setStripeSubscriptionId("sub_other");
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_other")).thenReturn(initiallyBound ? prior : null);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenReturn(current);
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_other","object":"event","type":"invoice.paid","api_version":"2023-10-16",
                 "data":{"object":{"object":"invoice","id":"in_other","subscription":"sub_other",
                 "billing_reason":"subscription_create","amount_paid":2299}}}
                """, Event.class);
        var states = prepareRoutedInbox(event);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        assertFalse(handler.process(event));
        assertTrue(states.contains("review_required"));
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "invoice.paid,true", "invoice.payment_succeeded,true", "invoice_payment.paid,true",
            "invoice.paid,false", "invoice.payment_succeeded,false", "invoice_payment.paid,false"
    })
    void invoicePaidWaitingForUserLockMustNotUndoCancellation(String type, boolean initiallyBound) throws Exception {
        var f = downgradeFixture("month", "year", initiallyBound ? "subscription_update" : "subscription_create",
                10999, true);
        var event = f.event();
        if ("invoice_payment.paid".equals(type)) {
            event = reversalEvent("evt_payment", type, "invoice_payment", "\"invoice\":\"in_due\"");
            f.invoice().setSubscription("sub_due");
            f.invoice().setPaymentIntent("pi_due");
        } else {
            event.setType(type);
        }
        var states = prepareRoutedInbox(event);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        var current = f.current();
        current.setStatus("active");
        current.setPlanCode("basic_yearly");
        current.setTier("basic");
        current.setPendingPlanCode(null);
        current.setPendingEffectiveAt(null);
        current.setStripeScheduleId(null);
        var locked = new AtomicBoolean();
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_due"))
                .thenReturn(initiallyBound ? current : null);
        when(userSubscriptionMapper.selectByUserForUpdate("user_1")).thenAnswer(call -> {
            if (locked.compareAndSet(false, true)) current.setCancelAtPeriodEnd(true);
            return current;
        });
        org.mockito.Mockito.doAnswer(call -> {
            // The cancellation releases the schedule first, then updates Stripe before committing.
            var remote = f.subscription();
            remote.setSchedule(null);
            remote.setCancelAtPeriodEnd(locked.get());
            return remote;
        }).when(f.handler()).retrieveStripeSubscription("sub_due");
        var row = new RechargeOrderEntity();
        row.setOrderType(initiallyBound ? "subscription_renewal" : "subscription_initial");
        row.setClerkUserId("user_1");
        row.setPlanCode("basic_yearly");
        row.setStripeSubscriptionId("sub_due");
        row.setStripeInvoiceId("in_due");
        row.setStatus("completed");
        row.setId(875L);
        row.setStripePaymentIntentId("pi_due");
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> query = call.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue("in_due") ? row : null;
        });
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        try (var stripe = org.mockito.Mockito.mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve("in_due")).thenReturn(f.invoice());
            assertTrue(f.handler().process(event),states.toString());
        }

        // Both the order and the idempotency ledger must be visible after the lock wait.
        var tx = ArgumentCaptor.forClass(TransactionDefinition.class);
        verify(transactionManager).getTransaction(tx.capture());
        assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED, tx.getValue().getIsolationLevel());
        verify(transactionManager).commit(transactionStatus);
        assertTrue(states.contains("succeeded"));
        assertTrue(locked.get());
        assertEquals(Boolean.TRUE, current.getCancelAtPeriodEnd());
        verify(billingQuotaGateway).resetFromPaidInvoice(any(), any(), any(), any(), any(),
                eq("in_due"), eq(row.getOrderType()));
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "active", "incomplete", "recovery", "renewal", "older_than_both", "wrong_customer",
            "not_latest", "wrong_price", "wrong_period", "no_order", "different_subscription"
    })
    void repurchaseDoesNotOverrideConflictingEvidence(String scenario) throws Exception {
        boolean reachesOrders = "no_order".equals(scenario) || "different_subscription".equals(scenario);
        var f = invoiceFixture("month", "month", "subscription_create", 2299, false, reachesOrders);
        var user = f.current();
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(user);
        user.setStatus("incomplete_expired");
        user.setStripeSubscriptionId("sub_old");
        f.subscription().setSchedule(null);
        if (reachesOrders) {
            org.mockito.Mockito.doReturn(initialSessionFixture("cs_other", "basic_monthly"))
                    .when(f.handler()).initialSession("sub_due");
        }
        switch (scenario) {
            case "active", "incomplete" -> user.setStatus(scenario);
            case "recovery" -> user.setPaymentRecoveryId(12L);
            case "renewal" -> f.invoice().setBillingReason("subscription_cycle");
            case "older_than_both" -> {
                user.setStatus("canceled");
                user.setStripeSubscriptionId(null);
                user.setLastSyncedAt(com.studyagent.common.datetime.DateTimeFormats.fromInstant(
                        Instant.ofEpochSecond(f.event().getCreated() + 1)));
            }
            case "wrong_customer" -> user.setStripeCustomerId("cus_other");
            case "not_latest" -> f.subscription().setLatestInvoice("in_newer");
            case "wrong_price" -> f.invoice().getLines().getData().get(0).getPrice().setId("price_other");
            case "wrong_period" -> f.invoice().getLines().getData().get(0).getPeriod().setEnd(1806062399L);
            case "different_subscription" -> {
                var other = new RechargeOrderEntity();
                other.setStripeSubscriptionId("sub_other");
                other.setStripeSessionId("cs_other");
                other.setCurrency("sgd");
                when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
                    LambdaQueryWrapper<?> query = call.getArgument(0);
                    query.getSqlSegment();
                    return query.getParamNameValuePairs().containsValue("cs_other") ? other : null;
                });
            }
        }
        var failure = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(f.handler(), f.invoice(), "sub_due", f.event().getCreated()));
        assertEquals("ReviewRequiredException", failure.getCause().getClass().getSimpleName());
        if ("active".equals(scenario)) {
            assertTrue(failure.getCause().getMessage().contains("current_subscription=sub_old"));
            assertTrue(failure.getCause().getMessage().contains("in_due"));
            assertTrue(failure.getCause().getMessage().contains("subscription=sub_due"));
        }
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        verify(rechargeOrderMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "canceled,false", "canceled,true", "incomplete_expired,false", "incomplete_expired,true"
    })
    void repurchaseSettlesBeforeCheckoutAcrossAllThreePaymentEvents(String previous, boolean clover)
            throws Exception {
        var f = downgradeFixture("month", "month", "subscription_create", 2299, clover);
        var user = f.current();
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(user);
        user.setStatus(previous);
        if ("incomplete_expired".equals(previous)) user.setStripeSubscriptionId("sub_expired");
        user.setLastSyncedAt(com.studyagent.common.datetime.DateTimeFormats.fromInstant(
                Instant.ofEpochSecond(f.event().getCreated() - 300)));
        f.subscription().setSchedule(null);
        var order = new RechargeOrderEntity();
        order.setId(987L);
        order.setOrderType("subscription_initial");
        order.setStatus("pending");
        order.setClerkUserId("user_1");
        order.setPlanCode("basic_monthly");
        order.setStripeSessionId("cs_new");
        when(rechargeOrderMapper.update(isNull(), any())).thenReturn(1);
        org.mockito.Mockito.doReturn(initialSessionFixture("cs_new", "basic_monthly"))
                .when(f.handler()).initialSession("sub_due");
        order.setCurrency("sgd");
        order.setPriceCents(2299);
        when(rechargeOrderMapper.selectOne(any())).thenAnswer(call -> {
            LambdaQueryWrapper<?> q = call.getArgument(0);
            q.getSqlSegment();
            var values = q.getParamNameValuePairs().values();
            if (values.contains("in_due") && "in_due".equals(order.getStripeInvoiceId())) return order;
            return values.contains("cs_new") && "pending".equals(order.getStatus()) ? order : null;
        });
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(f.handler(), f.event());
        assertEquals("sub_due", user.getStripeSubscriptionId());
        assertEquals("active", user.getStatus());
        var write = ArgumentCaptor.forClass(LambdaUpdateWrapper.class);
        verify(rechargeOrderMapper).update(isNull(), write.capture());
        write.getValue().getSqlSegment();
        assertTrue(write.getValue().getParamNameValuePairs().values()
                .containsAll(List.of(987L, "completed", "sub_due", "in_due")));
        verify(billingQuotaGateway).resetFromPaidInvoice(eq("user_1"), eq("sub_due"), eq("basic_monthly"),
                any(), any(), eq("in_due"), eq("subscription_initial"));

        // Project the confirmed write for subsequent events, even when the first succeeded.
        order.setStatus("completed");
        order.setStripeSubscriptionId("sub_due");
        order.setStripeInvoiceId("in_due");
        f.event().setType("invoice.payment_succeeded");
        f.event().setId("evt_second");
        invokeHandle(f.handler(), f.event());
        var paid = reversalEvent("evt_third", "invoice_payment.paid", "invoice_payment", "\"invoice\":\"in_due\"");
        f.invoice().setSubscription("sub_due");
        f.invoice().setPaymentIntent("pi_due");
        try (var stripe = org.mockito.Mockito.mockStatic(Invoice.class)) {
            stripe.when(() -> Invoice.retrieve("in_due")).thenReturn(f.invoice());
            invokeHandle(f.handler(), paid);
        }
        var checkout = new Session();
        checkout.setId("cs_new");
        checkout.setSubscription("sub_due");
        checkout.setCustomer("cus_due");
        checkout.setPaymentStatus("paid");
        checkout.setMetadata(Map.of("purchase_type", "subscription", "clerk_user_id", "user_1",
                "plan_code", "basic_monthly"));
        invokeHandleCheckoutCompleted(f.handler(), checkout);
        assertEquals("sub_due", user.getStripeSubscriptionId());
        assertEquals("basic_monthly", user.getPlanCode());
        assertNull(user.getPendingPlanCode());
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        verify(billingQuotaGateway, org.mockito.Mockito.times(3)).resetFromPaidInvoice(
                eq("user_1"), eq("sub_due"), eq("basic_monthly"), any(), any(), eq("in_due"), eq("subscription_initial"));
        verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any());
    }

    private void stubInvoiceHeader(StripeBillingWebhookService handler, String id, String subscription) {
        var gateway = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        var invoice = new Invoice();
        invoice.setId(id);
        invoice.setSubscription(subscription);
        when(gateway.readInvoiceHeader(id)).thenReturn(invoice);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "refundGateway", gateway);
    }

    @Test
    void firstPaymentCannotFallBackToPreLockSnapshotWhenRefreshFails() throws Exception {
        var event = reversalEvent("evt_initial", "invoice.paid", "invoice",
                "\"subscription\":\"sub_due\",\"billing_reason\":\"subscription_create\",\"amount_paid\":2299");
        var probe = new Subscription();
        probe.setId("sub_due");
        probe.setStatus("active");
        probe.setMetadata(Map.of("clerk_user_id", "user_1"));
        var handler = org.mockito.Mockito.spy(service());
        var states = prepareRoutedInbox(event);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        stubInvoiceHeader(handler, "obj_external", "sub_due");
        org.mockito.Mockito.doReturn(probe).doThrow(new IllegalStateException("Stripe timeout"))
                .when(handler).retrieveStripeSubscription("sub_due");
        var failure = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> handler.process(event));
        assertEquals("Stripe timeout", failure.getMessage());
        verify(transactionManager).rollback(transactionStatus);
        assertTrue(states.contains("failed"));
        verify(userSubscriptionMapper, never()).update(isNull(), any());
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
    }

    @Test
    void paidInvoiceQuotaConflictStillRollsBackAndRetries() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, true);
        // Use a consistent receipt so the failure under test is the quota write.
        var receipt = f.handler().retrieveStripeInvoice("in_due");
        receipt.setPaymentIntent("pi_due");
        var states = prepareRoutedInbox(f.event());
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        org.mockito.Mockito.doThrow(new IllegalStateException("Quota update conflict"))
                .when(billingQuotaGateway).resetFromPaidInvoice(any(), any(), any(), any(), any(), any(), any());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, () -> f.handler().process(f.event()));
        verify(transactionManager).rollback(transactionStatus);
        verify(rechargeOrderMapper, never()).insert(any(RechargeOrderEntity.class));
        assertTrue(states.contains("failed"));
        assertFalse(states.contains("succeeded"));
    }

    @Test
    void releaseDuringDowngradeDraftMustNotTurnPaidInvoiceIntoUpgrade() throws Exception {
        var f = downgradeFixture("month", "year", "subscription_update", 10999, true);
        var current = f.current();
        var remote = f.subscription();
        // The new price is in effect but its invoice has not settled yet. The user cancels future renewal.
        var released = new SubscriptionSchedule();
        released.setId("sub_sched_due");
        released.setReleasedSubscription("sub_due");
        released.setStatus("released");
        remote.setSchedule(null);
        remote.setCancelAtPeriodEnd(true);
        when(userSubscriptionMapper.selectByStripeSubscriptionId("sub_due")).thenReturn(current);
        f.handler().handleSubscriptionScheduleEvent(released);
        var target = new SubscriptionPlanEntity();
        target.setPlanCode("basic_yearly");
        target.setTier("basic");
        target.setBillingInterval("year");
        f.handler().applySubscription(current, remote, target, false, false, null, null, LocalDateTime.now());
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        invokeHandle(f.handler(), f.event());
        var order = ArgumentCaptor.forClass(RechargeOrderEntity.class);
        verify(rechargeOrderMapper).insert(order.capture());
        org.junit.jupiter.api.Assertions.assertAll(
                () -> assertEquals("subscription_renewal", order.getValue().getOrderType()),
                () -> verify(billingQuotaGateway, never()).addFullPlanForUpgrade(any(), any(), any(), any(), any(), any()));
    }


    @Test
    void conflictingInvoicePaymentCannotReplaceConfirmedIntent() throws Exception {
        var h = new AnnualSwitchHarness();
        h.subscription.setMetadata(Map.of("clerk_user_id", "user_1"));
        h.subscription.setLatestInvoice("in_renewal");
        var invoice = reviewedRenewal(h, "completed", 0L);
        invoice.setPaymentIntent("pi_other");
        var error = org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                () -> invokeHandleInvoicePaid(h.service, invoice, "sub_annual", h.startEpoch));
        assertEquals("ReviewRequiredException", error.getCause().getClass().getSimpleName());
        assertFalse(h.updateValues.contains("pi_other"));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"partial","refunded","disputed","missing_charge","wrong_pi",
            "wrong_currency","wrong_amount","unpaid","pending","capture","unknown","coupon"})
    void upgradeOnlySwitchesForUnreversedCapture(String state) {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(h.newVersionSnapshot("in_plus_zero_new"));
        var pi = h.paymentIntents.get("pi_pro");
        var charge = h.charges.get("ch_pro");
        switch (state) {
            case "partial" -> charge.setAmountRefunded(1L);
            case "refunded" -> charge.setRefunded(true);
            case "disputed" -> charge.setDisputed(true);
            case "missing_charge" -> pi.setLatestCharge(null);
            case "wrong_pi" -> charge.setPaymentIntent("pi_other");
            case "wrong_currency" -> charge.setCurrency("sgd");
            case "wrong_amount" -> charge.setAmountCaptured(1L);
            case "unpaid" -> charge.setPaid(false);
            case "pending" -> pi.setStatus("processing");
            case "capture" -> charge.setCaptured(false);
            case "unknown" -> charge.setAmountRefunded(null);
            case "coupon" -> { pi.setAmountReceived(120000L); charge.setAmountCaptured(120000L); }
        }
        boolean paid = "coupon".equals(state);
        assertEquals(paid,h.service.attemptManualUpgradeSwitch(h.order,"user_1","cs_pro","pi_pro"));
        assertEquals(paid,h.switched.get());
        assertFalse(h.refunded.get());
        if (!paid) {
            assertTrue(h.updateValues.contains("manual_upgrade_payment_unavailable"));
            verify(h.billingQuotaGateway,never()).grantUpgradeFromCheckout(any(),any(),any(),any(),any(),any());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"canceled,true","incomplete_expired,true","past_due,true","unpaid,true","paused,true",
            "canceled,false","incomplete_expired,false","past_due,false","unpaid,false","paused,false"})
    void paidUpgradeWaitsForLocalSubscriptionWhenRemoteIsNoLongerEligible(String remoteStatus,boolean versioned) {
        var h = new AnnualSwitchHarness();
        h.order.setBizContext(versioned ? h.newVersionSnapshot("in_plus_zero_new") : null);
        h.subscription.setStatus(remoteStatus);
        assertFalse(h.service.attemptManualUpgradeSwitch(h.order,"user_1","cs_pro","pi_pro"));
        assertFalse(h.switched.get());
        assertFalse(h.refunded.get());
        assertTrue(h.updateValues.contains("switch_failed"));
        verify(h.billingQuotaGateway,never()).grantUpgradeFromCheckout(any(),any(),any(),any(),any(),any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"user","checkout","payment","no_order"})
    void conflictingPaidUpgradeCannotOverwriteOriginalBinding(String mismatch) {
        var h = new AnnualSwitchHarness();
        var event = new Session();
        event.setId("checkout".equals(mismatch) ? "cs_other" : "cs_pro");
        event.setPaymentIntent("payment".equals(mismatch) ? "pi_other" : "pi_pro");
        event.setPaymentStatus("paid");
        event.setMetadata(Map.of("purchase_type","subscription_upgrade_manual","clerk_user_id",
                "user".equals(mismatch) ? "other" : "user_1","upgrade_order_no",h.order.getOrderNo()));
        when(rechargeOrderMapper.selectOne(any())).thenReturn(
                List.of("user","no_order").contains(mismatch) ? null : h.order);
        var failure = org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class,() -> org.springframework.test.util.ReflectionTestUtils
                .invokeMethod(h.service,"handleCheckoutCompleted","evt_mismatch","checkout.session.completed",event,LOCAL_PROJECTION));
        assertTrue(failure.getMessage().contains("does not match"));
        verify(rechargeOrderMapper, never()).update(isNull(),any());
        assertFalse(h.refunded.get());
        assertFalse(h.switched.get());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"free", "incomplete_expired", "canceled"})
    void paidRepurchaseRetriesOriginalInboxAndOrderAfterActivation(String previous) throws Exception {
        var store = new CheckoutOrderTestStore();
        store.db.execute("""
                CREATE TABLE quota_ledger(id bigint, clerk_user_id varchar, subscription_id varchar,
                    feature_code varchar, ledger_type varchar, source_type varchar, source_id varchar,
                    invoice_id varchar, biz_context varchar)
                """);
        store.db.update("""
                INSERT INTO recharge_orders
                  (id,clerk_user_id,order_type,plan_code,status,currency,price_cents,stripe_session_id)
                VALUES
                  (987,'user_1','subscription_initial','basic_monthly','pending','sgd',2299,'cs_paid'),
                  (988,'user_1','subscription_initial','basic_monthly','pending','sgd',2299,'cs_other')
                """);
        var f = downgradeFixture("month", "month", "subscription_create", 2299, false);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(), "rechargeOrderMapper", store.orders);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(), "transactionManager",
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(store.dataSource));
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(f.current());
        f.current().setStatus(previous);
        if ("incomplete_expired".equals(previous)) f.current().setStripeSubscriptionId("sub_old");
        f.current().setLastSyncedAt(com.studyagent.common.datetime.DateTimeFormats.fromInstant(
                Instant.ofEpochSecond(f.event().getCreated() - 300)));
        var page = initialSessionFixture("cs_paid", "basic_monthly");
        f.subscription().setMetadata(page.getMetadata());
        f.subscription().setSchedule(null);
        f.subscription().setStatus("incomplete");
        org.mockito.Mockito.doReturn(page).when(f.handler()).initialSession("sub_due");
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states = prepareRoutedInbox(f.event());
        var waiting = org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> f.handler().process(f.event()));
        assertTrue(waiting.getMessage().contains("awaiting subscription activation"), waiting.getMessage());
        assertTrue(states.contains("failed"));
        assertFalse(states.contains("succeeded"));
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        assertEquals(2, store.db.queryForObject("""
                SELECT COUNT(*) FROM recharge_orders WHERE status='pending' AND stripe_invoice_id IS NULL
                """, Integer.class));

        f.invoice().setPaymentIntent("pi_due");
        org.mockito.Mockito.doReturn(f.invoice()).when(f.handler()).retrieveStripeInvoice("in_due");
        var due = webhookEvent(f.event(), "failed");
        due.setAttemptCount(1);
        when(webhookEventMapper.selectList(any())).thenReturn(List.of(due));
        f.subscription().setStatus("active");
        assertEquals(1, f.handler().retryDueEvents(1), states.toString());
        assertTrue(states.contains("succeeded"));
        assertEquals("sub_due", f.current().getStripeSubscriptionId());
        assertEquals("active", f.current().getStatus());
        assertEquals(2, store.db.queryForObject("SELECT COUNT(*) FROM recharge_orders", Integer.class));
        assertEquals(1, store.db.queryForObject("""
                SELECT COUNT(*) FROM recharge_orders WHERE id=987 AND stripe_session_id='cs_paid'
                  AND status='completed' AND stripe_invoice_id='in_due' AND stripe_subscription_id='sub_due'
                  AND stripe_payment_intent_id='pi_due' AND paid_at IS NOT NULL
                """, Integer.class));
        assertEquals("pending", store.db.queryForObject("SELECT status FROM recharge_orders WHERE id=988", String.class));
        verify(billingQuotaGateway).resetFromPaidInvoice(eq("user_1"), eq("sub_due"), eq("basic_monthly"),
                any(), any(), eq("in_due"), eq("subscription_initial"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"free","incomplete_expired","active","canceled"})
    void independentReceiptBeforeActivationAfterExpiredPurchase(String oldState) throws Exception {
        var f = invoiceFixture("month","month","subscription_create",2299,false,false);
        var user=f.current();
        StripeBillingWebhookService.normalizeDeletedSubscriptionState(user);
        user.setStatus(oldState);
        if (!"free".equals(oldState) && !"canceled".equals(oldState)) user.setStripeSubscriptionId("sub_old");
        f.subscription().setSchedule(null);
        f.subscription().setStatus("incomplete");
        var page=initialSessionFixture("cs_paid","basic_monthly");
        user.setLastSyncedAt(com.studyagent.common.datetime.DateTimeFormats.fromInstant(
                Instant.ofEpochSecond(f.event().getCreated()-300)));
        var order=new RechargeOrderEntity();order.setId(987L);order.setOrderType("subscription_initial");
        order.setStatus("pending");order.setClerkUserId("user_1");order.setPlanCode("basic_monthly");
        order.setStripeSessionId("cs_paid");order.setCurrency("sgd");order.setPriceCents(2299);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectOne(any())).thenAnswer(call->{
            LambdaQueryWrapper<?> q=call.getArgument(0);q.getSqlSegment();
            return q.getParamNameValuePairs().values().contains("cs_paid")?order:null;
        });
        f.subscription().setMetadata(page.getMetadata());
        org.mockito.Mockito.lenient().doReturn(page).when(f.handler()).initialSession("sub_due");
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        var states=prepareRoutedInbox(f.event());
        try { f.handler().process(f.event()); } catch (IllegalStateException retry) {
            assertTrue(retry.getMessage().contains("in_due"),retry.getMessage());
        }
        verify(transactionManager).rollback(transactionStatus);
        org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        assertTrue(states.contains("active".equals(oldState)?"review_required":"failed"),
                oldState+" should preserve a retry for a new payment awaiting activation: "+states);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "invoice.paid,true,clean", "invoice.paid,false,clean",
            "invoice.payment_succeeded,true,refunded", "invoice.payment_succeeded,false,refunded",
            "invoice_payment.paid,true,refunded", "invoice_payment.paid,false,clean",
            "invoice.paid,true,changed", "invoice.paid,false,changed", "invoice.paid,false,still_missing",
            "invoice_payment.paid,false,still_missing", "invoice.paid,false,zero_to_paid"
    })
    void latePaymentNeedsTheExactVerifiedReceipt(String type, boolean clover, String scenario) throws Exception {
        var f = invoiceFixture("month","month","subscription_cycle",2299,clover,false);
        f.current().setPlanCode("basic_monthly");f.current().setTier("basic");
        f.current().setPendingPlanCode(null);f.current().setPendingEffectiveAt(null);
        f.current().setStripeScheduleId(null);f.subscription().setSchedule(null);
        var target = new SubscriptionPlanEntity();target.setTier("basic");target.setBillingInterval("month");
        target.setStripePriceId("price_basic");target.setPlanCode("basic_monthly");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        var header = new Invoice();header.setId("in_due");header.setSubscription("sub_due");
        if (scenario.equals("still_missing") && type.equals("invoice_payment.paid")) header.setSubscription((String)null);
        org.mockito.Mockito.lenient().when(refunds.readInvoiceHeader("in_due")).thenReturn(header);
        var paid = f.invoice();
        paid.setSubscription("sub_due");
        boolean hasPayment = !scenario.equals("still_missing") && !scenario.equals("zero_to_paid");
        if (hasPayment) {
            paid.setPaymentIntent("pi_late");
            when(refunds.hasPaymentRefund("pi_late")).thenReturn(scenario.equals("refunded"));
        }
        var changed = new Invoice();
        changed.setSubscription("sub_due");changed.setId("in_due");changed.setStatus("paid");
        changed.setAmountPaid(2299L);changed.setCustomer("cus_due");changed.setCurrency("sgd");
        changed.setPaymentIntent("pi_next");
        org.mockito.Mockito.doReturn(paid, scenario.equals("changed") ? changed : paid)
                .when(f.handler()).retrieveStripeInvoice("in_due");
        var event = f.event();
        if ("invoice_payment.paid".equals(type))
            event = reversalEvent("evt_paid",type,"invoice_payment","\"invoice\":\"in_due\"");
        else if (scenario.equals("zero_to_paid"))
            event = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_zero","object":"event","type":"invoice.paid","api_version":"2023-10-16",
                     "data":{"object":{"object":"invoice","id":"in_due","subscription":"sub_due",
                     "billing_reason":"subscription_cycle","status":"open","amount_paid":0,"total":0}}}
                    """, Event.class);
        else event.setType(type);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states = prepareRoutedInbox(event);
        f.handler().process(event);
        if (hasPayment) verify(refunds).hasPaymentRefund("pi_late");
        if (scenario.equals("clean")) {
            assertTrue(states.contains("succeeded"),states.toString());
            verify(billingQuotaGateway).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
            verify(rechargeOrderMapper).insert(org.mockito.ArgumentMatchers.<RechargeOrderEntity>argThat(
                    o -> "pi_late".equals(o.getStripePaymentIntentId())));
        } else {
            assertTrue(states.contains("review_required"),states.toString());
            verify(rechargeOrderMapper,never()).insert(any(RechargeOrderEntity.class));
            org.mockito.Mockito.verifyNoInteractions(billingQuotaGateway);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pi_final","missing","pi_prior","clean"})
    void independentRenewalMustCheckFinalPaymentForRefund(String first) throws Exception {
        var f=invoiceFixture("month","month","subscription_cycle",2299,true,false);
        assertEquals(f.current(),userSubscriptionMapper.selectByUserForUpdate("user_1")); // Fixture may short-circuit before locking.
        f.current().setPlanCode("basic_monthly");f.current().setTier("basic");
        f.current().setPendingPlanCode(null);f.current().setPendingEffectiveAt(null);
        f.current().setStripeScheduleId(null);f.subscription().setSchedule(null);
        var target=new SubscriptionPlanEntity();target.setTier("basic");target.setBillingInterval("month");
        target.setStripePriceId("price_basic");target.setPlanCode("basic_monthly");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        Invoice header=new Invoice();header.setId("in_due");header.setSubscription("sub_due");
        if(!"missing".equals(first)) header.setPaymentIntent("clean".equals(first)?"pi_final":first);
        when(refunds.readInvoiceHeader("in_due")).thenReturn(header);
        org.mockito.Mockito.lenient().when(refunds.hasPaymentRefund("pi_final")).thenReturn(!"clean".equals(first));
        Invoice remote=new Invoice();remote.setId("in_due");remote.setSubscription("sub_due");
        remote.setCustomer("cus_due");remote.setCurrency("sgd");remote.setAmountPaid(2299L);
        remote.setStatus("paid");remote.setPaymentIntent("pi_final");
        org.mockito.Mockito.lenient().doReturn(remote).when(f.handler()).retrieveStripeInvoice("in_due");
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states=prepareRoutedInbox(f.event());
        f.handler().process(f.event());
        if("clean".equals(first)){
            verify(billingQuotaGateway).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
            assertTrue(states.contains("succeeded"),states.toString());
        } else {
            verify(billingQuotaGateway,never()).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
            verify(rechargeOrderMapper,never()).insert(any(RechargeOrderEntity.class));
            assertTrue(states.contains("review_required"),states.toString());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "clean", "async", "legacy", "legacyWrongPrice", "legacyRefund", "remoteRefund", "localRefund", "localDispute",
            "asyncRefund", "pageAmount", "intentAmount", "chargeAmount", "capturedAmount", "failedCharge",
            "foreignCharge", "foreignOwner", "remoteDispute", "refundDuringGrant", "disputeDuringGrant"
    })
    void simulationChecksLiveReceiptAndRollsBackLateReversals(String scenario) throws Exception {
        boolean legacy = scenario.startsWith("legacy");
        boolean granted = List.of("clean", "async", "legacy").contains(scenario);
        var store = new CheckoutOrderTestStore();
        store.createAttemptsTable();
        if (!legacy) store.db.update("""
                INSERT INTO billing_checkout_attempts
                    (clerk_user_id, purchase_scope, customer_id, attempt_id, request_key, session_id)
                VALUES ('user_1', 'simulation_lab_pass', '', 'attempt_sim', 'request_sim', 'cs_sim')
                """);
        var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(store.dataSource);
        var handler = service();
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "transactionManager", manager);
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "refundGateway",
                new SubscriptionRecoveryStripeGateway());
        org.springframework.test.util.ReflectionTestUtils.setField(handler, "simulationPassService",
                simulationWithLocalPassTable(store, manager));

        String metadata = """
                {"clerk_user_id":"user_1","pass_code":"simulation_lab_7d","purchase_type":"simulation_lab_pass"%s}
                """.formatted(legacy ? "" : ",\"stripe_price_id\":\"price_sim\",\"checkout_attempt_id\":\"attempt_sim\"");
        String receipt = """
                {"id":"cs_sim","object":"checkout.session","mode":"payment","status":"complete",
                 "payment_status":"paid","payment_intent":"pi_sim","amount_total":999,"amount_subtotal":999,
                 "currency":"sgd","client_reference_id":"user_1","metadata":%s,
                 "line_items":{"has_more":false,"data":[{"price":{"id":"price_sim"},"quantity":1}]}}
                """.formatted(metadata);
        var json = com.stripe.net.ApiResource.GSON;
        var event = json.fromJson("""
                {"id":"evt_sim","object":"event","created":1803646800,"api_version":"2023-10-16",
                 "type":"checkout.session.%s","data":{"object":%s}}
                """.formatted(scenario.startsWith("async") ? "async_payment_succeeded" : "completed", receipt), Event.class);
        var page = json.fromJson(receipt, Session.class);
        var intent = json.fromJson("""
                {"id":"pi_sim","object":"payment_intent","status":"succeeded","currency":"sgd","amount_received":999,
                 "latest_charge":"ch_sim","metadata":%s}
                """.formatted(metadata), com.stripe.model.PaymentIntent.class);
        var charge = json.fromJson("""
                {"id":"ch_sim","object":"charge","payment_intent":"pi_sim","status":"succeeded","currency":"sgd","amount":999,
                 "amount_captured":999,"paid":true,"captured":true,"refunded":false,"amount_refunded":0,"disputed":false}
                """, Charge.class);
        var refunds = new com.stripe.model.RefundCollection();
        refunds.setData(List.of());
        refunds.setHasMore(false);
        switch (scenario) {
            case "legacyWrongPrice" -> page.getLineItems().getData().get(0).getPrice().setId("price_other");
            case "remoteRefund", "asyncRefund", "legacyRefund" -> refunds.setData(List.of(new com.stripe.model.Refund()));
            case "pageAmount" -> page.setAmountTotal(998L);
            case "intentAmount" -> intent.setAmountReceived(998L);
            case "chargeAmount" -> charge.setAmount(998L);
            case "capturedAmount" -> charge.setAmountCaptured(998L);
            case "failedCharge" -> charge.setStatus("failed");
            case "foreignCharge" -> charge.setPaymentIntent("pi_other");
            case "foreignOwner" -> intent.getMetadata().put("clerk_user_id", "other_user");
            case "remoteDispute" -> charge.setDisputed(true);
        }

        var states = prepareRoutedInbox(event);
        var sawUncommittedPass = new AtomicBoolean();
        java.util.function.BooleanSupplier duringGrant = () -> {
            if (store.db.queryForObject("SELECT COUNT(*) FROM simulation_lab_passes", Integer.class) == 0) return false;
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            assertEquals(TransactionDefinition.ISOLATION_READ_COMMITTED,
                    org.springframework.transaction.support.TransactionSynchronizationManager.getCurrentTransactionIsolationLevel());
            assertEquals(0, store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts", Integer.class));
            sawUncommittedPass.set(true);
            return true;
        };
        when(webhookEventMapper.hasInvoiceRefund(isNull(), eq("pi_sim"))).thenAnswer(call ->
                "localRefund".equals(scenario) || ("refundDuringGrant".equals(scenario) && duringGrant.getAsBoolean()));
        if ("localDispute".equals(scenario) || "disputeDuringGrant".equals(scenario)) {
            when(webhookEventMapper.hasPaymentDispute("pi_sim")).thenAnswer(call ->
                    "localDispute".equals(scenario) || duringGrant.getAsBoolean());
        }

        // Keep the production Stripe gateway, replacing only the four remote SDK calls.
        try (var checkoutApi = org.mockito.Mockito.mockStatic(Session.class);
             var paymentApi = org.mockito.Mockito.mockStatic(com.stripe.model.PaymentIntent.class);
             var chargeApi = org.mockito.Mockito.mockStatic(Charge.class);
             var refundApi = org.mockito.Mockito.mockStatic(com.stripe.model.Refund.class)) {
            checkoutApi.when(() -> Session.retrieve(eq("cs_sim"),
                    any(com.stripe.param.checkout.SessionRetrieveParams.class), isNull())).thenReturn(page);
            paymentApi.when(() -> com.stripe.model.PaymentIntent.retrieve("pi_sim")).thenReturn(intent);
            chargeApi.when(() -> Charge.retrieve("ch_sim")).thenReturn(charge);
            refundApi.when(() -> com.stripe.model.Refund.list(Map.of("payment_intent", "pi_sim", "limit", 1L)))
                    .thenReturn(refunds);
            assertEquals(granted, handler.process(event), states.toString());
            if (granted || "failedCharge".equals(scenario)) chargeApi.verify(() -> Charge.retrieve("ch_sim"));
        }
        assertTrue(states.contains(granted ? "succeeded" : "review_required"), states.toString());
        assertEquals(scenario.endsWith("DuringGrant"), sawUncommittedPass.get());
        assertEquals(granted ? 1 : 0, store.db.queryForObject("SELECT COUNT(*) FROM simulation_lab_passes", Integer.class));
        if (granted) assertEquals(1, store.db.queryForObject("""
                SELECT COUNT(*) FROM simulation_lab_passes WHERE clerk_user_id='user_1'
                  AND stripe_checkout_session_id='cs_sim' AND stripe_payment_intent_id='pi_sim'
                  AND amount_cents=999 AND currency='sgd' AND status='active'
                """, Integer.class));
        assertEquals(legacy || granted ? 0 : 1,
                store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts", Integer.class));
    }

    private com.studyagent.infra.service.simulation.SimulationPassService simulationWithLocalPassTable(
            CheckoutOrderTestStore store, PlatformTransactionManager manager) throws Exception {
        var migration = java.nio.file.Path.of("sql/095_simulation_lab_pass.sql");
        if (!java.nio.file.Files.isRegularFile(migration)) migration = java.nio.file.Path.of("..").resolve(migration);
        String ddl = java.nio.file.Files.readString(migration);
        store.db.execute(ddl.substring(ddl.indexOf("CREATE TABLE IF NOT EXISTS simulation_lab_passes")).split(" ENGINE=")[0]);
        var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        config.setEnvironment(new org.apache.ibatis.mapping.Environment("passes",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), store.dataSource));
        var mapper = com.studyagent.infra.mapper.SimulationPassMapper.class;
        config.addMapper(mapper);
        var factory = new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(config);
        var passes = new org.mybatis.spring.SqlSessionTemplate(factory).getMapper(mapper);
        var products = org.mockito.Mockito.mock(com.studyagent.infra.mapper.SimulationPassProductMapper.class);
        var product = new com.studyagent.infra.entity.SimulationPassProductEntity();
        product.setPassCode("simulation_lab_7d");
        product.setAccessDays(7);
        product.setStripePriceId("price_sim");
        org.mockito.Mockito.lenient().when(products.selectOne(any())).thenReturn(product);
        var service = new com.studyagent.infra.service.simulation.SimulationPassService(passes, products,
                org.mockito.Mockito.mock(com.studyagent.infra.mapper.UserMapper.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "checkoutGuard",
                new CheckoutCreationGuard(store.db, manager));
        return service;
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void independentSimulationMustCheckRefundBeforeFirstGrant(boolean reversed) throws Exception {
        var passes=org.mockito.Mockito.mock(com.studyagent.infra.mapper.SimulationPassMapper.class);
        var products=org.mockito.Mockito.mock(com.studyagent.infra.mapper.SimulationPassProductMapper.class);
        var product=new com.studyagent.infra.entity.SimulationPassProductEntity();
        product.setPassCode("simulation_lab_7d");product.setAccessDays(7);product.setAmountCents(999);
        product.setCurrency("sgd");product.setStripePriceId("price_sim");
        org.mockito.Mockito.lenient().when(products.selectOne(any())).thenReturn(product);
        var sim=new com.studyagent.infra.service.simulation.SimulationPassService(passes,products,
                org.mockito.Mockito.mock(com.studyagent.infra.mapper.UserMapper.class));
        var guard=org.mockito.Mockito.mock(CheckoutCreationGuard.class);
        org.springframework.test.util.ReflectionTestUtils.setField(sim,"checkoutGuard",guard);
        var handler=service();
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"simulationPassService",sim);
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(handler,"refundGateway",refunds);
        org.mockito.Mockito.lenient().when(refunds.hasPaymentRefund("pi_sim")).thenReturn(reversed);
        org.mockito.Mockito.lenient().when(webhookEventMapper.hasInvoiceRefund(any(),eq("pi_sim"))).thenReturn(reversed);
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_sim","object":"event","type":"checkout.session.completed","created":1803646800,
                "api_version":"2023-10-16","data":{"object":{"id":"cs_sim","object":"checkout.session",
                "mode":"payment","status":"complete","payment_status":"paid","payment_intent":"pi_sim",
                "amount_total":999,"amount_subtotal":999,"currency":"sgd","client_reference_id":"user_1",
                "metadata":{"purchase_type":"simulation_lab_pass","pass_code":"simulation_lab_7d",
                "stripe_price_id":"price_sim","clerk_user_id":"user_1","checkout_attempt_id":"attempt_sim"}}}}
                """,Event.class);
        var states=prepareRoutedInbox(event);
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        handler.process(event);
        verify(passes,org.mockito.Mockito.times(reversed?0:1)).insert(any(com.studyagent.infra.entity.SimulationPassEntity.class));
        assertTrue(states.contains(reversed?"review_required":"succeeded"),states.toString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"invoice.payment_failed", "invoice.payment_action_required"})
    void lateFailureDoesNotReopenVerifiedFailedFirstPurchase(String type) throws Exception {
        var store = new CheckoutOrderTestStore();
        store.db.update("""
                INSERT INTO recharge_orders
                    (id,clerk_user_id,order_type,plan_code,status,currency,price_cents,stripe_session_id,
                     stripe_invoice_id,stripe_subscription_id,failure_reason)
                VALUES (1,'user_1','subscription_initial','basic_monthly','checkout_expired','sgd',2299,
                    'cs_old','in_due','sub_due','initial_payment_verified_failed')
                """);
        var f = invoiceFixture("month", "month", "subscription_create", 0, false, false);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(), "rechargeOrderMapper", store.orders);
        f.subscription().setStatus("incomplete_expired");
        f.current().setStatus("incomplete_expired");
        when(userSubscriptionMapper.selectOne(any())).thenReturn(f.current());
        invokeHandleInvoiceFailed(f.handler(), f.invoice(), type, "sub_due", 1803643201L, "evt_failure");
        var after = store.orders.selectById(1L);
        assertEquals("checkout_expired", after.getStatus());
        assertEquals("initial_payment_verified_failed", after.getFailureReason());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void reviewAgainPartialBalanceStillRequiresProofOfCash(boolean mixed) throws Exception {
        var f=invoiceFixture("month","month","subscription_cycle",1299,false,false);
        f.current().setPlanCode("basic_monthly");f.current().setTier("basic");
        f.current().setPendingPlanCode(null);f.current().setPendingEffectiveAt(null);
        f.current().setStripeScheduleId(null);f.subscription().setSchedule(null);
        var target=new SubscriptionPlanEntity();target.setTier("basic");target.setBillingInterval("month");
        target.setStripePriceId("price_basic");target.setPlanCode("basic_monthly");
        when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        var paid=f.invoice();paid.setStartingBalance(mixed?-1000L:0L);paid.setTotal(mixed?2299L:1299L);
        paid.setPaymentIntent((String)null);paid.setAmountPaid(1299L);paid.setAmountRemaining(0L);
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
            {"id":"evt_credit","object":"event","type":"invoice.paid","created":1803646800,
             "api_version":"2023-10-16","data":{"object":%s}}
            """.formatted(paid.toJson()),Event.class);
        when(refunds.readInvoiceHeader("in_due")).thenReturn(paid);
        org.mockito.Mockito.doReturn(paid).when(f.handler()).retrieveStripeInvoice("in_due");
        // Only the PI (not yet on the invoice) identifies this refund evidence.
        org.mockito.Mockito.lenient().when(refunds.hasPaymentRefund("pi_late")).thenReturn(true);
        org.mockito.Mockito.lenient().when(webhookEventMapper.hasInvoiceRefund(any(),eq("pi_late"))).thenReturn(true);
        when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states=prepareRoutedInbox(event);
        f.handler().process(event);
        verify(billingQuotaGateway,never()).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
        assertFalse(states.contains("succeeded"),states.toString());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={true,false})
    void reviewAgainKnownRefundOnFirstPiBackfill(boolean completed) throws Exception {
        var f=invoiceFixture("month","month","subscription_cycle",1299,false,false);
        f.current().setPlanCode("basic_monthly");f.current().setTier("basic");
        f.current().setPendingPlanCode(null);f.current().setPendingEffectiveAt(null);
        f.current().setStripeScheduleId(null);f.subscription().setSchedule(null);
        var target=new SubscriptionPlanEntity();target.setTier("basic");target.setBillingInterval("month");
        target.setStripePriceId("price_basic");target.setPlanCode("basic_monthly");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        assertEquals(f.current(),userSubscriptionMapper.selectByUserForUpdate("user_1"));
        var sale=new RechargeOrderEntity();sale.setId(88L);sale.setPlanCode("basic_monthly");sale.setCurrency("sgd");
        sale.setOrderType("subscription_renewal");sale.setClerkUserId("user_1");sale.setPriceCents(1299);
        sale.setStripeInvoiceId("in_due");sale.setStripeSubscriptionId("sub_due");
        sale.setStatus(completed?"completed":"pending");
        when(rechargeOrderMapper.selectCount(any())).thenReturn(completed?1L:0L);
        org.mockito.Mockito.lenient().when(rechargeOrderMapper.selectOne(any())).thenAnswer(call->{
            LambdaQueryWrapper<?> q=call.getArgument(0);q.getSqlSegment();
            return q.getParamNameValuePairs().values().contains("in_due")?sale:null;
        });
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        var paid=f.invoice();paid.setStartingBalance(-1000L);paid.setTotal(2299L);paid.setAmountRemaining(0L);
        paid.setPaymentIntent("pi_late");
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
            {"id":"evt_credit_sibling","object":"event","type":"invoice.payment_succeeded","created":1803646801,
             "api_version":"2023-10-16","data":{"object":%s}}
            """.formatted(paid.toJson()),Event.class);
        // PI-only reversal arrived after the original invoice was recorded without a PI.
        org.mockito.Mockito.lenient().when(webhookEventMapper.hasInvoiceRefund(eq("in_due"),eq("pi_late"))).thenReturn(true);
        org.mockito.Mockito.lenient().when(refunds.hasPaymentRefund("pi_late")).thenReturn(true);
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states=prepareRoutedInbox(event);
        f.handler().process(event);
        assertTrue(states.contains("review_required"),"Known reversal must be reconciled when PI becomes identifiable: "+states);
        verify(billingQuotaGateway,never()).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
    }


    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"verified","mixed_without_pi","credit_only","missing_amount","zero_conflict","zero_conflict_known_pi","zero_conflict_refund","positive_conflict"})
    void focusedCashVsCredit(String mode) throws Exception {
        var f=invoiceFixture("month","month","subscription_cycle",1299,false,false);
        assertEquals(f.current(),userSubscriptionMapper.selectByUserForUpdate("user_1"));
        f.current().setPlanCode("basic_monthly");f.current().setTier("basic");
        f.current().setPendingPlanCode(null);f.current().setPendingEffectiveAt(null);
        f.current().setStripeScheduleId(null);f.subscription().setSchedule(null);
        var target=new SubscriptionPlanEntity();target.setTier("basic");target.setBillingInterval("month");
        target.setStripePriceId("price_basic");target.setPlanCode("basic_monthly");
        org.mockito.Mockito.lenient().when(subscriptionPlanMapper.selectOne(any())).thenReturn(target);
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        var paid=f.invoice();
        boolean credit=mode.equals("credit_only")||mode.startsWith("zero_conflict");
        paid.setStartingBalance(credit?-2299L:-1000L);paid.setTotal(2299L);paid.setAmountRemaining(0L);
        paid.setPaymentIntent((String)null);paid.setAmountPaid(credit?0L:1299L);
        if(mode.equals("missing_amount")) paid.setAmountPaid(null);
        if(mode.equals("positive_conflict")) { paid.setAmountPaid(2299L);paid.setStartingBalance(0L); }
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
            {"id":"evt_focused","object":"event","type":"invoice.paid","created":1803646800,
             "api_version":"2023-10-16","data":{"object":%s}}
            """.formatted(paid.toJson()),Event.class);
        var header=new Invoice();header.setId("in_due");header.setCustomer("cus_due");
        header.setCurrency("sgd");header.setSubscription("sub_due");header.setStatus("paid");
        header.setPaid(true);header.setAmountRemaining(0L);header.setTotal(2299L);
        header.setAmountPaid(mode.equals("credit_only")?0L:1299L);
        header.setStartingBalance(mode.equals("credit_only")?-2299L:-1000L);
        if(mode.equals("verified")||mode.equals("positive_conflict")||mode.equals("zero_conflict_known_pi")||mode.equals("zero_conflict_refund"))
            header.setPaymentIntent("pi_verified");
        if(mode.equals("zero_conflict_refund"))when(refunds.hasPaymentRefund("pi_verified")).thenReturn(true);
        when(refunds.readInvoiceHeader("in_due")).thenReturn(header);
        org.mockito.Mockito.lenient().doReturn(header).when(f.handler()).retrieveStripeInvoice("in_due");
        org.mockito.Mockito.lenient().when(transactionManager.getTransaction(any())).thenReturn(transactionStatus);
        org.mockito.Mockito.lenient().when(quotaGatewayProvider.getIfAvailable()).thenReturn(billingQuotaGateway);
        var states=prepareRoutedInbox(event);
        f.handler().process(event);
        var written=org.mockito.ArgumentCaptor.forClass(RechargeOrderEntity.class);
        org.mockito.Mockito.verify(rechargeOrderMapper,org.mockito.Mockito.atMostOnce()).insert(written.capture());
        if(mode.equals("verified")||mode.equals("credit_only")){
            assertTrue(states.contains("succeeded"),states.toString());
            assertEquals(header.getAmountPaid().intValue(),written.getValue().getPriceCents());
            verify(billingQuotaGateway).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
        }else if(mode.equals("zero_conflict_known_pi") && !written.getAllValues().isEmpty()
                && Integer.valueOf(1299).equals(written.getValue().getPriceCents())){
            // Also accept an independently verified correction using the settled receipt.
            assertEquals("pi_verified",written.getValue().getStripePaymentIntentId());
            verify(refunds,org.mockito.Mockito.atLeastOnce()).hasPaymentRefund("pi_verified");
            verify(billingQuotaGateway).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
        }else {
            var calls=org.mockito.Mockito.mockingDetails(billingQuotaGateway).getInvocations().stream().filter(i -> "resetFromPaidInvoice".equals(i.getMethod().getName())).count();
            assertTrue(written.getAllValues().isEmpty(),"reset calls="+calls+", header amount="+header.getAmountPaid()
                +", header PI="+header.getPaymentIntent()+", local orders="+written.getAllValues().stream()
                    .map(o->o.getStatus()+"/"+o.getPriceCents()+"/"+o.getStripePaymentIntentId()).toList()
                +", inbox="+states);
            verify(billingQuotaGateway,never()).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
        }
    }


    private void stopBeforeSettlement(javax.sql.DataSource ds, UserSubscriptionMapper users, RechargeOrderMapper orders,
            SubscriptionPlanMapper plans, Subscription remote, Invoice invoice) throws Exception {
        var domain = new BillingDomainServiceImpl(plans, null, null, null, users, orders,
                null, null, null, null, null, null, null, null) {
            @Override Subscription retrieveStripeSubscription(String id) {
                assertEquals(remote.getId(), id);
                return remote;
            }
            @Override Invoice retrieveStripeInvoice(String id) {
                assertEquals(invoice.getId(), id);
                return invoice;
            }
            @Override Subscription updateStripeSubscription(Subscription sub,
                    com.stripe.param.SubscriptionUpdateParams params) {
                assertEquals(Boolean.TRUE, params.getCancelAtPeriodEnd());
                sub.setCancelAtPeriodEnd(true);
                return sub;
            }
        };
        org.springframework.test.util.ReflectionTestUtils.setField(domain, "stripeSecretKey", "sk_test_fixture");
        org.springframework.test.util.ReflectionTestUtils.setField(domain, "transactionManager",
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        org.springframework.test.util.ReflectionTestUtils.setField(domain, "paymentRecoveryAccessService",
                org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class));
        assertTrue(domain.cancelAtPeriodEnd("user_1", "sub_due").getCancelAtPeriodEnd());
    }

    void verifyRenewalOrdering(String path,String type, javax.sql.DataSource ds, org.mybatis.spring.SqlSessionTemplate sql) throws Exception {
        boolean stop = path.startsWith("projection_stop_");
        boolean annual = path.startsWith("annual") || stop;
        String interval = annual ? "year" : "month";
        var f=invoiceFixture(interval,interval,"subscription_cycle",2299,!"invoice_payment.paid".equals(type),true);
        var member=f.current();member.setStatus("active");member.setPlanCode("basic_monthly");member.setTier("basic");
        if (annual) member.setPlanCode("basic_yearly");
        member.setPendingPlanCode(null);member.setPendingEffectiveAt(null);member.setStripeScheduleId(null);
        f.subscription().setSchedule(null);
        boolean old = path.endsWith("_old");
        long currentStart=old?1806062400L:1803643200L,currentEnd=old?1808740800L:1806062400L;
        if (annual) currentEnd = 1835179200L;
        f.subscription().setLatestInvoice(old?"in_new":"in_due");
        f.subscription().setCurrentPeriodStart(currentStart);f.subscription().setCurrentPeriodEnd(currentEnd);
        member.setCurrentPeriodStart(LocalDateTime.ofEpochSecond(currentStart,0,ZoneOffset.UTC));
        member.setCurrentPeriodEnd(LocalDateTime.ofEpochSecond(currentEnd,0,ZoneOffset.UTC));
        member.setQuotaPeriodStart(member.getCurrentPeriodStart());member.setQuotaPeriodEnd(member.getCurrentPeriodEnd());
        if (annual) {
            member.setQuotaPeriodStart(member.getCurrentPeriodStart().plusMonths(1));
            member.setQuotaPeriodEnd(member.getCurrentPeriodStart().plusMonths(2));
        }
        member.setLastStripeEventCreatedAt(currentStart);
        var db=new org.springframework.jdbc.core.JdbcTemplate(ds);
        var users=sql.getMapper(UserSubscriptionMapper.class);
        var inbox=sql.getMapper(StripeWebhookEventMapper.class);
        var orders=sql.getMapper(RechargeOrderMapper.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"webhookEventMapper",inbox);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"userSubscriptionMapper",users);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"rechargeOrderMapper",orders);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"transactionManager",
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        member.setCurrentPeriodTimeZone("UTC");member.setQuotaPeriodTimeZone("UTC");
        assertEquals(1,users.insert(member));
        if (List.of("same_old","zero_old","price_old").contains(path)) {
            currentStart=1803643200L;
            currentEnd=1806062400L;
            member.setCurrentPeriodStart(LocalDateTime.ofEpochSecond(currentStart,0,ZoneOffset.UTC));
            member.setCurrentPeriodEnd(LocalDateTime.ofEpochSecond(currentEnd,0,ZoneOffset.UTC));
            f.subscription().setCurrentPeriodStart(currentStart);
            f.subscription().setCurrentPeriodEnd(currentEnd);
            db.update("UPDATE user_subscriptions SET current_period_start=?,current_period_end=? WHERE clerk_user_id='user_1'",
                    member.getCurrentPeriodStart(),member.getCurrentPeriodEnd());
        }
        if ("legacy_old".equals(path)) db.update("UPDATE user_subscriptions SET current_period_time_zone=NULL WHERE clerk_user_id='user_1'");
        if ("annual_booked".equals(path)) db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_payment_intent_id,stripe_subscription_id,currency,price_cents,paid_at)
                VALUES(97,'user_1','subscription_renewal','completed','basic_yearly','in_due','pi_due','sub_due','sgd',2299,NOW())
                """);
        if ("booked_old".equals(path)) db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_payment_intent_id,stripe_subscription_id,currency,price_cents,paid_at)
                VALUES(97,'user_1','subscription_renewal','completed','basic_monthly','in_due','pi_due','sub_due','sgd',2299,NOW())
                """);
        if ("failed_old".equals(path)) {
            db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_subscription_id,currency,price_cents)
                VALUES(98,'user_1','subscription_renewal','failed','basic_monthly','in_due','sub_due','sgd',2299)
                """);
        }
        if (old) {
            db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_payment_intent_id,stripe_subscription_id,currency,price_cents,paid_at)
                VALUES(99,'user_1','subscription_renewal','completed','basic_monthly','in_new','pi_new','sub_due','sgd',2299,NOW())
                """);
            db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,invoice_id,subscription_id)
                VALUES('user_1','ai_detection','plan_reset',100,'in_new','sub_due'),('user_1','ai_detection','consume',-56,'in_new','sub_due')
                """);
        }
        db.update("""
            INSERT INTO user_ai_quotas(clerk_user_id,feature_code,plan_balance,plan_period_start,plan_period_end,version)
            VALUES('user_1','ai_detection',?,?,?,0)
            """,old || annual ? 44 : 0,member.getQuotaPeriodStart(),member.getQuotaPeriodEnd());
        if ("preconsumed".equals(path)) {
            db.update("UPDATE user_ai_quotas SET plan_balance=44 WHERE clerk_user_id='user_1'");
            db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id,source_type,source_id,biz_context)
                VALUES('user_1','ai_detection','plan_refresh',100,'sub_due','subscription','sub_due',
                       JSON_OBJECT('plan_code','basic_monthly','quota_period_start',?,'quota_period_end',?))
                """,member.getCurrentPeriodStart().toString(),member.getCurrentPeriodEnd().toString());
        }
        var refunds=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"refundGateway",refunds);
        var bill=f.invoice();bill.setSubscription("sub_due");bill.setPaymentIntent("pi_due");bill.setAmountRemaining(0L);
        // Pinned SDK invoice reads include legacy line fields even for a Clover delivery.
        var header = bill;
        if (bill.getLines().getData().get(0).getPrice() == null) {
            header = invoiceFixture("month","month","subscription_cycle",2299,false,false).invoice();
            header.setPaymentIntent("pi_due");header.setAmountRemaining(0L);
        }
        when(refunds.readInvoiceHeader("in_due")).thenReturn(header);
        org.mockito.Mockito.doReturn(bill).when(f.handler()).retrieveStripeInvoice("in_due");


        if ("overlap_old".equals(path)) bill.getLines().getData().get(0).getPeriod().setEnd(currentStart+600);
        if ("price_old".equals(path)) {
            f.subscription().setLatestInvoice("in_due");
            f.subscription().getItems().getData().get(0).getPrice().setId("price_new");
        }
        if ("zero_old".equals(path)) {
            bill.setPaymentIntent((String)null);
            bill.setAmountPaid(0L);
            bill.setTotal(0L);
        }
        if ("win_after_initial".equals(path)) {
            bill.setBillingReason("subscription_create");
            var page = initialSessionFixture("cs_initial","basic_monthly");
            f.subscription().setMetadata(page.getMetadata());
            org.mockito.Mockito.doReturn(page).when(f.handler()).initialSession("sub_due");
            db.update("UPDATE user_subscriptions SET pending_plan_code='basic_monthly' WHERE clerk_user_id='user_1'");
            db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_session_id,stripe_subscription_id,currency,price_cents)
                VALUES(98,'user_1','subscription_initial','pending','basic_monthly','cs_initial','sub_due','sgd',2299)
                """);
        }
        if ("inactive_old".equals(path)) f.subscription().setStatus("canceled");
        if ("reason_old".equals(path)) bill.setBillingReason(null);
        if ("cash_old".equals(path)) bill.setPaidOutOfBand(true);
        if ("projection_old".equals(path) || "pastdue_old".equals(path) || "annual_projection".equals(path)) {
            if (!annual) {
                if ("pastdue_old".equals(path)) f.subscription().setStatus("past_due");
                f.subscription().setCurrentPeriodStart(1803643200L);
                f.subscription().setCurrentPeriodEnd(1806062400L);
                f.subscription().setLatestInvoice("in_due");
            }
            var update = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_sync","object":"event","type":"customer.subscription.updated","created":1806062500,
                 "api_version":"2023-10-16","data":{"object":{"object":"subscription","id":"sub_due","metadata":{"clerk_user_id":"user_1"}}}}
                """,Event.class);
            assertEquals(annual, f.handler().process(update));
            f.subscription().setStatus("active");
            assertEquals(annual ? "succeeded" : "review_required",inbox.selectById("evt_sync").getStatus());
            assertEquals(currentStart,users.selectByUser("user_1").getCurrentPeriodStart().toEpochSecond(ZoneOffset.UTC));
        }
        if ("waiting_old".equals(path)) {
            var oldStart=LocalDateTime.ofEpochSecond(1803643200L,0,ZoneOffset.UTC);
            db.update("UPDATE user_subscriptions SET current_period_start=?,current_period_end=? WHERE clerk_user_id='user_1'",
                    oldStart,member.getCurrentPeriodStart());
        }
        if (List.of("stale_old","booked_old","legacy_old","waiting_old").contains(path)) {
            f.subscription().setCurrentPeriodStart(1803643200L);
            f.subscription().setCurrentPeriodEnd(1806062400L);
            f.subscription().setLatestInvoice("in_due");
        }
        String notice = """
                {"data":{"object":{"id":"dp_new","payment_intent":"pi_due","charge":"ch_due","status":"needs_response","currency":"sgd","amount":2299}}}
                """;
        String insert = "INSERT INTO stripe_webhook_events(event_id,event_type,status,payload_json) VALUES('evt_next','charge.dispute.created','received',?)";
        if ("other".equals(path)) db.update(insert,notice.replace("pi_due","pi_other"));
        if ("expanded".equals(path)) db.update(insert,notice.replace("\"pi_due\"","{\"id\":\"pi_due\"}"));
        var live = new com.stripe.model.Dispute();
        if (List.of("prior_dispute","lost","won","win_after","warning","partial","refund_win","foreign",
                "remote_only","lost_conflict","win_after_failed","win_after_initial","wrong_pi","pass_win").contains(path)) {
            var event=reversalEvent("evt_prior","charge.dispute.created","dispute",
                    """
                    "charge":"ch_due","payment_intent":"pi_due","status":"needs_response","amount":2299,"currency":"sgd"
                    """);
            live=com.stripe.net.ApiResource.GSON.fromJson(event.getDataObjectDeserializer().getRawJson(), com.stripe.model.Dispute.class);
            when(refunds.readDispute("obj_external")).thenReturn(live);
            Charge ch=new Charge();ch.setId("ch_due");ch.setPaymentIntent("pi_due");ch.setCustomer("cus_due");
            ch.setStatus("succeeded");ch.setPaid(true);ch.setCaptured(true);ch.setCurrency("sgd");
            ch.setAmount(2299L);ch.setAmountCaptured(2299L);ch.setAmountRefunded(0L);ch.setRefunded(false);ch.setDisputed(true);ch.setInvoice("in_due");
            when(refunds.readCharge("ch_due")).thenReturn(ch);
            if ("remote_only".equals(path)) {
                when(refunds.paymentDisputes("pi_due")).thenReturn(List.of(live));
            } else {
                assertFalse(f.handler().process(event));
                var prior=inbox.selectById("evt_prior");
                assertEquals("review_required",prior.getStatus());
                assertTrue(prior.getLastError().contains("Ambiguous disputed payment"));
                assertTrue(inbox.hasPaymentDispute("pi_due"));
            }
            if ("win_after_failed".equals(path)) db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_payment_intent_id,stripe_subscription_id,currency,price_cents)
                VALUES(98,'user_1','subscription_renewal','failed','basic_monthly','in_due','pi_due','sub_due','sgd',2299)
                """);
            if ("lost_conflict".equals(path)) {
                live.setStatus("won");
                db.update("UPDATE stripe_webhook_events SET payload_json=JSON_SET(payload_json,'$.data.object.status','lost') WHERE event_id='evt_prior'");
            }
            switch(path) {
                case "lost" -> live.setStatus("lost");
                case "won" -> live.setStatus("won");
                case "pass_win" -> {
                    live.setStatus("won");
                    f.subscription().setMetadata(Map.of("clerk_user_id","user_1","purchase_type","study_pass"));
                }
                case "foreign" -> { live.setStatus("won"); ch.setCustomer("cus_else"); }
                case "warning" -> live.setStatus("warning_needs_response");
                case "partial" -> live.setAmount(100L);
                case "refund_win" -> { live.setStatus("won"); ch.setAmountRefunded(1L); }
            }
        }
        var quotas=sql.getMapper(com.studyagent.infra.mapper.UserAiQuotaMapper.class);
        var ledger=sql.getMapper(com.studyagent.infra.mapper.QuotaLedgerMapper.class);
        var plans=org.mockito.Mockito.mock(SubscriptionPlanMapper.class);
        var plan=new SubscriptionPlanEntity();plan.setPlanCode("basic_monthly");plan.setDetectionQuota(100L);
        when(plans.selectOne(any())).thenReturn(plan);
        var quotaService=new com.studyagent.infra.service.PlanQuotaServiceImpl(plans,org.mockito.Mockito.mock(com.studyagent.infra.mapper.AiFeatureDefsMapper.class),quotas,ledger,users);
        var quotaGateway=org.mockito.Mockito.spy(new BillingQuotaGatewayImpl(quotaService,org.mockito.Mockito.mock(com.studyagent.service.domain.quota.AddonGrantService.class)));
        when(quotaGatewayProvider.getIfAvailable()).thenReturn(quotaGateway);
        var e=f.event();e.setType(type);
        if ("invoice_payment.paid".equals(type)) e=reversalEvent("evt_pay","invoice_payment.paid","invoice_payment",
                """
                "invoice":"in_due","amount_paid":2299,"payment":{"type":"payment_intent","payment_intent":"pi_due"}
                """);
        if ("during".equals(path)) {
            org.mockito.Mockito.doAnswer(call -> {
                call.callRealMethod();
                assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due'",Integer.class));
                java.util.concurrent.CompletableFuture.runAsync(() -> db.update(insert, notice))
                        .get(5,java.util.concurrent.TimeUnit.SECONDS);
                return null;
            }).when(quotaGateway).resetFromPaidInvoice(any(),any(),any(),any(),any(),any(),any());
        }
        if ("wrong_pi".equals(path)) e = reversalEvent("evt_foreign", type, "invoice_payment",
                "\"invoice\":\"in_due\",\"payment\":{\"payment_intent\":\"pi_foreign\"}");
        if ("zero_old".equals(path)) e = reversalEvent("evt_zero", type, "invoice_payment","\"invoice\":\"in_due\"");
        if ("expanded_payment".equals(path)) e = reversalEvent("evt_expanded",type,"invoice_payment",
                """
                "invoice":{"id":"in_due"},"amount_paid":2299,"payment":{"type":"payment_intent","payment_intent":{"id":"pi_due"}}
                """);
        if (path.startsWith("projection_") && !old) {
            boolean first = path.endsWith("initial");
            boolean settled = path.endsWith("zero") || path.endsWith("credit");
            var previous = member.getCurrentPeriodStart().minusMonths(stop ? 12 : 1);
            if (first) {
                db.update("UPDATE user_subscriptions SET status='incomplete',tier='free',plan_code=NULL,stripe_subscription_id=NULL,current_period_start=NULL,current_period_end=NULL,quota_period_start=NULL,quota_period_end=NULL WHERE clerk_user_id='user_1'");
                header.setBillingReason("subscription_create");
            } else {
                db.update("UPDATE user_subscriptions SET current_period_start=?,current_period_end=?,quota_period_start=?,quota_period_end=? WHERE clerk_user_id='user_1'",
                        previous, member.getCurrentPeriodStart(), member.getCurrentPeriodStart().minusMonths(1), member.getCurrentPeriodStart());
                db.update("UPDATE user_ai_quotas SET plan_balance=44,plan_period_start=?,plan_period_end=? WHERE clerk_user_id='user_1'",
                        previous, member.getCurrentPeriodStart());
            }
            boolean partial = path.endsWith("partial");
            if (!partial) header.setPaymentIntent((String)null);
            header.setStatus(settled ? "paid" : path.endsWith("draft") ? "draft" : "open");
            header.setPaid(settled);
            header.setAmountPaid(partial ? 1000L : 0L);
            header.setAmountRemaining(settled ? 0L : 2299L-header.getAmountPaid());
            if (path.endsWith("zero")) header.setTotal(0L);
            Event update = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_sync","object":"event","type":"customer.subscription.updated","created":1803643300,
                 "api_version":"2023-10-16","data":{"object":{"object":"subscription","id":"sub_due","metadata":{"clerk_user_id":"user_1"}}}}
                """, Event.class);
            update.setType(type);
            if (path.endsWith("missing")) {
                f.subscription().setLatestInvoice((String)null);
                assertFalse(f.handler().process(update));
                assertEquals("review_required",inbox.selectById("evt_sync").getStatus());
                assertEquals(previous,users.selectByUser("user_1").getCurrentPeriodStart());
                return;
            }
            assertTrue(f.handler().process(update), inbox.selectById("evt_sync").getLastError());
            var saved = users.selectByUser("user_1");
            assertEquals(first ? "free" : "basic", saved.getTier());
            assertEquals(first ? null : settled ? member.getCurrentPeriodStart() : previous, saved.getCurrentPeriodStart());
            assertEquals(first ? 0 : 44, db.queryForObject("SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1'", Integer.class));
            if (stop) {
                plan.setPlanCode("basic_yearly");
                header.setAttempted(true);
                header.setAttemptCount(1L);
                stopBeforeSettlement(ds, users, orders, plans, f.subscription(), header);
                var stopped = users.selectByUser("user_1");
                assertTrue(stopped.getCancelAtPeriodEnd());
                assertEquals(previous, stopped.getCurrentPeriodStart());
                assertEquals(member.getCurrentPeriodStart(), stopped.getCurrentPeriodEnd());
                assertEquals("UTC", stopped.getCurrentPeriodTimeZone());
                assertFalse(f.handler().process(update)); // Duplicate delivery cannot reclaim a succeeded row.
                assertEquals("succeeded", inbox.selectById("evt_sync").getStatus());
            }
            plan.setBillingInterval(interval);
            var clock = member.getCurrentPeriodStart().plusDays(1);
            new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds))
                    .executeWithoutResult(tx -> {
                        if (stop && partial) {
                            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                                    quotaService, "refreshAllPlanQuotasIfNeeded", "user_1", clock);
                        } else {
                            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                                    quotaService, "refreshPlanQuotaIfNeeded", "user_1", "task_create", clock);
                        }
                    });
            assertEquals(settled ? 1 : 0, db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_refresh'",Integer.class));
            if (!settled && !first) {
                header.setStatus("paid"); header.setPaid(true); header.setPaymentIntent("pi_due");
                header.setAmountPaid(2299L); header.setAmountRemaining(0L);
                e.setType("invoice.paid");
                assertTrue(f.handler().process(e), inbox.selectById(e.getId()).getLastError());
                assertEquals(100,db.queryForObject("SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1' AND feature_code='ai_detection'",Integer.class));
                if (stop) {
                    assertFalse(f.handler().process(e));
                    assertEquals("succeeded", inbox.selectById(e.getId()).getStatus());
                    var paid = users.selectByUser("user_1");
                    assertTrue(paid.getCancelAtPeriodEnd());
                    assertEquals(member.getCurrentPeriodEnd(), paid.getCurrentPeriodEnd());
                    assertEquals(1, db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due' AND feature_code='ai_detection' AND ledger_type='plan_reset'", Integer.class));
                }
            }
            return;
        }
        if (path.startsWith("b57_") || path.startsWith("b56_")) {
            boolean failedUpgrade = path.startsWith("b56_");
            boolean prior = path.contains("_prior_"), some = path.contains("_some_");
            boolean normal = failedUpgrade || path.contains("_normal_");
            boolean refund = path.endsWith("_refund"), auto = !prior;
            String pi = prior ? "pi_last" : "pi_due", invoice = prior ? "in_last" : "in_due";
            String balanceSql = "SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1' AND feature_code='ai_detection'";
            var canceled = new Subscription(); canceled.setId("sub_due"); canceled.setStatus("canceled");
            org.mockito.Mockito.doReturn(canceled).when(f.handler()).cancelStripeSubscription(any());
            if (prior) {
                db.update("""
                    INSERT INTO recharge_orders(clerk_user_id,order_type,status,plan_code,stripe_invoice_id,stripe_payment_intent_id,stripe_subscription_id,currency,price_cents,paid_at)
                    VALUES('user_1','subscription_renewal','completed','basic_monthly','in_last','pi_last','sub_due','sgd',2299,NOW())
                    """);
                db.update("""
                    INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id,source_type,source_id,invoice_id)
                    VALUES('user_1','ai_detection','plan_reset',100,'sub_due','invoice','in_last','in_last')
                    """);
            }
            if (!normal) {
                plan.setBillingInterval("month");
                db.update("UPDATE user_ai_quotas SET plan_period_start=NULL,plan_period_end=NULL WHERE clerk_user_id='user_1'");
                new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds))
                    .executeWithoutResult(tx -> {
                        if(some) quotaService.refreshPlanQuotaIfNeeded("user_1","ai_detection");
                        else quotaService.refreshAllPlanQuotasIfNeeded("user_1");
                    });
                assertEquals(100,db.queryForObject(balanceSql,Integer.class));
                db.update("UPDATE user_ai_quotas SET plan_balance=44 WHERE clerk_user_id='user_1' AND feature_code='ai_detection'");
            }
            if (path.contains("_cleared_")) {
                db.update("""
                    INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id)
                    SELECT clerk_user_id,feature_code,'plan_clear',0,subscription_id FROM quota_ledger
                    WHERE ledger_type='plan_refresh'
                    """);
                db.update("UPDATE user_ai_quotas SET plan_balance=0 WHERE clerk_user_id='user_1'");
                assertFalse(f.handler().process(e));
                assertEquals("review_required",inbox.selectById(e.getId()).getStatus());
                assertEquals(0,db.queryForObject(balanceSql,Integer.class));
                return;
            }
            assertTrue(f.handler().process(e), inbox.selectById(e.getId()).getLastError());
            assertEquals(normal?100:44,db.queryForObject(balanceSql,Integer.class));
            assertEquals(normal?0:some?1:5,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_refresh' AND invoice_id IS NULL",Integer.class));
            assertEquals(normal?5:some?4:0,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due' AND ledger_type='plan_reset'",Integer.class));
            assertEquals(some || normal ? "in_due" : prior ? "in_last" : null,
                    orders.selectCurrentGrantInvoiceId("user_1","sub_due"));
            assertEquals(normal ? 0 : 1, db.queryForObject("""
                    SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due'
                    AND JSON_LENGTH(biz_context->'$.refresh_grant.sources')=5
                    """, Integer.class));
            assertEquals("completed",db.queryForObject("SELECT status FROM recharge_orders WHERE stripe_invoice_id='in_due'",String.class));
            if (path.contains("_invalid_") || path.contains("_extended_") || path.contains("_later_")) {
                var original = orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getStripeInvoiceId,"in_due"));
                var saved = users.selectByUser("user_1");
                assertTrue(RefreshGrantReceipt.owns(orders, original, saved));
                if (path.contains("_extended_")) saved.setCurrentPeriodEnd(saved.getCurrentPeriodEnd().plusDays(1));
                if (path.contains("_invalid_")) original.setBizContext("{\"refresh_grant\":[]}");
                if (path.contains("_later_")) db.update("""
                        INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id)
                        VALUES ('user_1','ai_detection','plan_clear',-44,'sub_due')
                        """);
                assertFalse(RefreshGrantReceipt.owns(orders, original, saved));
                return;
            }
            if (path.contains("_duplicate_")) {
                assertFalse(RefreshGrantReceipt.bind(orders,"user_1","sub_due","in_other","pi_other","basic_monthly",
                        Instant.ofEpochSecond(currentStart), Instant.ofEpochSecond(currentEnd), Instant.ofEpochSecond(currentEnd)));
                assertTrue(orders.hasOverlappingGrant("user_1","sub_due","in_other",currentStart,currentEnd));
                return;
            }
            if (failedUpgrade) {
                String pointer = path.endsWith("new_order") ? "RO_new" : "RO_failed";
                db.update("UPDATE user_subscriptions SET pending_upgrade_order_no=?,pending_upgrade_expires_at=DATE_ADD(NOW(),INTERVAL 1 HOUR) WHERE clerk_user_id='user_1'",pointer);
                if (path.endsWith("new_contract"))
                    db.update("UPDATE user_subscriptions SET stripe_subscription_id='sub_new' WHERE clerk_user_id='user_1'");
                db.update("""
                    INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status,stripe_session_id,stripe_subscription_id,stripe_payment_intent_id)
                    VALUES('RO_failed','user_1','subscription_upgrade_manual','checkout_created','cs_async','sub_due','pi_async')
                    """);
                Event failure = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_async","type":"checkout.session.async_payment_failed","data":{"object":{
                     "id":"cs_async","object":"checkout.session","mode":"payment","status":"complete","payment_status":"unpaid",
                     "customer":"cus_due","client_reference_id":"user_1","payment_intent":"pi_async","metadata":{
                     "purchase_type":"subscription_upgrade_manual","clerk_user_id":"user_1","upgrade_order_no":"RO_failed",
                     "current_subscription_id":"sub_due","checkout_attempt_id":"attempt_one"}}}}
                    """,Event.class);
                var session = com.stripe.net.ApiResource.GSON.fromJson(failure.getDataObjectDeserializer().getRawJson(),Session.class);
                var intent = new com.stripe.model.PaymentIntent();
                intent.setId("pi_async"); intent.setStatus("canceled"); intent.setAmountReceived(0L);
                org.mockito.Mockito.doReturn(session).when(f.handler()).retrieveStripeCheckoutSession("cs_async");
                org.mockito.Mockito.doReturn(intent).when(f.handler()).retrieveStripePaymentIntent("pi_async");
                assertTrue(f.handler().process(failure));
                assertEquals("failed",db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='RO_failed'",String.class));
                var saved = users.selectByUser("user_1");
                if (path.contains("_new_")) {
                    assertEquals(pointer,saved.getPendingUpgradeOrderNo());
                    org.junit.jupiter.api.Assertions.assertNotNull(saved.getPendingUpgradeExpiresAt());
                    return;
                }
                assertNull(saved.getPendingUpgradeOrderNo());
                assertNull(saved.getPendingUpgradeExpiresAt());
                db.update("UPDATE user_subscriptions SET pending_upgrade_order_no='RO_later' WHERE clerk_user_id='user_1'");
                failure.setId("evt_async_late");
                assertTrue(f.handler().process(failure));
                assertEquals("RO_later", users.selectByUser("user_1").getPendingUpgradeOrderNo());
                db.update("UPDATE user_subscriptions SET pending_upgrade_order_no=NULL WHERE clerk_user_id='user_1'");
            }
            var chargeEvent = reversalEvent("evt_ref","charge.refunded","charge","""
                "payment_intent":"%s","invoice":"%s","customer":"cus_due","currency":"sgd","paid":true,"captured":true,
                "status":"succeeded","amount":2299,"amount_captured":2299,"amount_refunded":2299,"refunded":true
                """.formatted(pi,invoice));
            var charge = com.stripe.net.ApiResource.GSON.fromJson(chargeEvent.getDataObjectDeserializer().getRawJson(),Charge.class);
            Event reversal = chargeEvent;
            if (refund) {
                var r = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"object":"refund","id":"re_ext","charge":"obj_external","payment_intent":"%s","currency":"sgd","amount":2299,"status":"succeeded"}
                    """.formatted(pi),com.stripe.model.Refund.class);
                when(refunds.listChargeRefunds("obj_external")).thenReturn(List.of(r));
            } else {
                charge.setAmountRefunded(0L); charge.setRefunded(false); charge.setDisputed(true); charge.setId("ch_due");
                reversal=reversalEvent("evt_dsp","charge.dispute.created","dispute","""
                    "charge":"ch_due","payment_intent":"%s","status":"needs_response","amount":2299,"currency":"sgd"
                    """.formatted(pi));
                live=com.stripe.net.ApiResource.GSON.fromJson(reversal.getDataObjectDeserializer().getRawJson(), com.stripe.model.Dispute.class);
                when(refunds.readDispute("obj_external")).thenReturn(live);
            }
            when(refunds.readCharge(charge.getId())).thenReturn(charge);
            boolean ok = f.handler().process(reversal);
            var result = inbox.selectById(reversal.getId());
            assertEquals(auto || refund,ok,result.getLastError());
            assertEquals(auto || refund?"succeeded":"review_required",result.getStatus());
            if (!auto && !refund) assertTrue(result.getLastError().contains(prior?"no longer owns latest invoice":"not for current benefits"),result.getLastError());
            assertEquals(auto?(refund?"refunded":"disputed"):(refund?"review_required":"completed"),
                db.queryForObject("SELECT status FROM recharge_orders WHERE stripe_invoice_id=?",String.class,invoice));
            assertEquals(auto?(refund?"canceled":"unpaid"):"active",users.selectByUser("user_1").getStatus());
            assertEquals(auto && refund?0:normal?100:44,db.queryForObject(balanceSql,Integer.class));
            org.mockito.Mockito.verify(f.handler(),org.mockito.Mockito.times(auto && refund?1:0)).cancelStripeSubscription(any());
            if (auto && !refund) {
                live.setStatus("won");
                var win=reversalEvent("evt_win","charge.dispute.closed","dispute","""
                    "charge":"ch_due","payment_intent":"pi_due","status":"won","amount":2299,"currency":"sgd"
                    """);
                assertTrue(f.handler().process(win),inbox.selectById("evt_win").getLastError());
                assertEquals("active",users.selectByUser("user_1").getStatus());
                assertEquals(normal?100:44,db.queryForObject(balanceSql,Integer.class));
            }
            return;
        }
        boolean preconsumed = "preconsumed".equals(path);
        boolean control = preconsumed || List.of("control","other","won","expanded_payment").contains(path);
        boolean applied;
        if ("waiting_old".equals(path)) {
            // A newer period commits between ownership lookup and membership lock acquisition.
            try (var blocker=ds.getConnection()) {
                blocker.setAutoCommit(false);
                try (var change=blocker.prepareStatement("UPDATE user_subscriptions SET current_period_start=?,current_period_end=? WHERE clerk_user_id='user_1'")) {
                    change.setObject(1,member.getCurrentPeriodStart());change.setObject(2,member.getCurrentPeriodEnd());
                    assertEquals(1,change.executeUpdate());
                }
                var reached=new java.util.concurrent.CountDownLatch(1);
                var waiting=org.mockito.Mockito.mock(UserSubscriptionMapper.class,org.mockito.AdditionalAnswers.delegatesTo(users));
                org.mockito.Mockito.doAnswer(call->{reached.countDown();return users.selectByUserForUpdate("user_1");})
                        .when(waiting).selectByUserForUpdate("user_1");
                org.springframework.test.util.ReflectionTestUtils.setField(f.handler(),"userSubscriptionMapper",waiting);
                Event delayed=e;
                var worker=java.util.concurrent.CompletableFuture.supplyAsync(()->f.handler().process(delayed));
                assertTrue(reached.await(5,java.util.concurrent.TimeUnit.SECONDS));
                blocker.commit();
                applied=worker.get(8,java.util.concurrent.TimeUnit.SECONDS);
            }
        } else applied = f.handler().process(e);
        var stored = users.selectByUser("user_1");
        var balance = db.queryForObject("SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1' AND feature_code='ai_detection'",Long.class);
        var rows = db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset' AND invoice_id='in_due'",Integer.class);
        assertEquals(currentStart,stored.getCurrentPeriodStart().toEpochSecond(ZoneOffset.UTC));
        assertEquals(currentEnd,stored.getCurrentPeriodEnd().toEpochSecond(ZoneOffset.UTC));
        assertEquals(old || preconsumed || annual ? 44L : control ? 100L : 0L,balance);
        if (annual) {
            assertEquals(member.getQuotaPeriodStart(),stored.getQuotaPeriodStart());
            assertEquals(member.getQuotaPeriodEnd(),stored.getQuotaPeriodEnd());
            assertEquals(0,rows);
            assertEquals("annual_booked".equals(path),applied);
            if (!applied) assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due' AND status='review_required'",Integer.class));
            return;
        }
        assertEquals(preconsumed ? 4 : control ? 5 : 0,rows);
        if (preconsumed) {
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due' AND feature_code='ai_detection'",Integer.class));
            e.setId("evt_preconsumed_again");
            assertTrue(f.handler().process(e));
            assertEquals(44,db.queryForObject("SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1' AND feature_code='ai_detection'",Integer.class));
        }
        assertEquals(control,applied);
        assertEquals(control ? "succeeded" : "review_required",inbox.selectById(e.getId()).getStatus());
        assertEquals(control || "booked_old".equals(path) ? 1 : 0,db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE status='completed' AND stripe_invoice_id='in_due'",Integer.class));
        if ("wrong_pi".equals(path)) assertFalse(inbox.hasHeldInvoice("Invoice held for dispute: in_due/pi_due/obj_external"));
        if ("during".equals(path)) {
            assertTrue(inbox.hasPaymentDispute("pi_due"));
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due'",Integer.class));
        }
        if (path.startsWith("win_after")) {
            live.setStatus("won");
            var win=reversalEvent("evt_won","charge.dispute.closed","dispute",
                    """
                    "charge":"ch_due","payment_intent":"pi_due","status":"won","amount":2299,"currency":"sgd"
                    """);
            boolean restored=f.handler().process(win);
            assertTrue(restored,inbox.selectById("evt_won").getLastError());
            db.update("UPDATE user_ai_quotas SET plan_balance=44 WHERE clerk_user_id='user_1' AND feature_code='ai_detection'");
            f.handler().process(win);
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE failure_reason='dispute_won:obj_external'",Integer.class));
            e.setId("evt_repeat");
            f.handler().process(e);
            assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due' AND status='completed'",Integer.class));
            assertEquals(5,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due'",Integer.class));
            assertEquals(44,db.queryForObject("SELECT plan_balance FROM user_ai_quotas WHERE clerk_user_id='user_1' AND feature_code='ai_detection'",Integer.class));
        }
        if ("failed_old".equals(path)) assertEquals(98,db.queryForObject("SELECT id FROM recharge_orders WHERE stripe_invoice_id='in_due'",Integer.class));
        if ("failed_old".equals(path) || "missing_old".equals(path)) {
            e.setId("evt_late");
            assertFalse(f.handler().process(e));
            assertEquals("review_required",inbox.selectById("evt_late").getStatus());
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due'",Integer.class));
            assertEquals(1,db.queryForObject("""
                SELECT COUNT(*) FROM recharge_orders WHERE status='review_required' AND stripe_invoice_id='in_due'
                  AND stripe_payment_intent_id='pi_due' AND price_cents=2299 AND currency='sgd'
                  AND failure_reason='historical_renewal_unverified_grant'
                """,Integer.class));
        }
    }

    @Test
    void annualCreditRejectsAnAnchorFromTheFuture() {
        var h = new AnnualSwitchHarness();
        var now = LocalDateTime.of(2027, 1, 12, 8, 0);
        var failure = org.junit.jupiter.api.Assertions.assertThrows(
                com.studyagent.service.domain.billing.BillingDomainException.class, () ->
                        UpgradeChargeCalculator.quoteFromUtc(h.plusPlan, h.proPlan, now.plusHours(7),
                                now.plusMonths(10), now, 63159, "in_plus", 56741, ZoneOffset.UTC));
        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", failure.getCode());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"2028-02-29T00:00", "2026-01-31T18:00"})
    void annualCreditAndQuotaAgreeOnAllTwelveWindows(String initial) {
        var start = LocalDateTime.parse(initial);
        var end = start.plusYears(1);
        var cursor = start;
        for (int index = 0; index < 12; index++) {
            var window = AnnualQuotaWindow.at(cursor, end, cursor);
            assertEquals(11 - index, UpgradeChargeCalculator.calculateRemainingAnnualMonthsExcludingCurrent(cursor, end, cursor));
            assertEquals(cursor, window.start());
            cursor = window.end();
        }
        assertEquals(end, cursor);
        assertNull(AnnualQuotaWindow.at(start, end, end));
    }

    @Test void slightlyLatePaymentCannotMergeTheLastTwoMonths() {
        var start = LocalDateTime.parse("2027-01-15T08:00:01");
        var end = start.plusYears(1).minusSeconds(1);
        assertEquals(start.plusMonths(11), AnnualQuotaWindow.at(start, end, start.plusMonths(11)).start());
        assertEquals(end, AnnualQuotaWindow.at(start, end, start.plusMonths(11)).end());
    }

    @Test void cancellationMirrorDoesNotChangeTheRecoveryCalendar() {
        var member = new UserSubscriptionEntity();
        member.setCurrentPeriodStart(LocalDateTime.parse("2027-01-31T17:00"));
        member.setCurrentPeriodEnd(member.getCurrentPeriodStart().plusYears(1));
        member.setCurrentPeriodTimeZone("UTC");
        member.setQuotaPeriodStart(LocalDateTime.parse("2027-03-01T01:00"));
        member.setQuotaPeriodEnd(LocalDateTime.parse("2027-03-29T01:00"));
        member.setQuotaPeriodTimeZone("Asia/Shanghai");
        assertEquals(ZoneOffset.UTC, AnnualQuotaWindow.calendar(member, java.time.ZoneId.of("Asia/Shanghai")));
    }

    @Test void leapDayUpgradeCannotOpenAThirteenthAllowance() {
        var start = LocalDateTime.parse("2028-02-29T01:00");
        var end = LocalDateTime.parse("2029-03-01T01:00");
        var last = LocalDateTime.parse("2029-01-29T01:00");
        var window = AnnualQuotaWindow.at(last, end, end.minusHours(1), start, com.studyagent.common.datetime.DateTimeFormats.APP_ZONE);
        assertEquals(last, window.start());
        assertEquals(end, window.end());
    }
}
