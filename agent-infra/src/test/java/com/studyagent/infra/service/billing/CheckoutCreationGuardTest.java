package com.studyagent.infra.service.billing;

import com.stripe.exception.ApiConnectionException;
import com.stripe.exception.InvalidRequestException;
import com.stripe.model.checkout.Session;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.BillingRobotNotifyGateway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class CheckoutCreationGuardTest {
    private final CheckoutOrderTestStore store = new CheckoutOrderTestStore();
    private final DataSourceTransactionManager manager = new DataSourceTransactionManager(store.dataSource);
    private final TransactionTemplate tx = new TransactionTemplate(manager);
    private final AtomicInteger creates = new AtomicInteger();
    private Session remote;

    CheckoutCreationGuardTest() throws java.io.IOException {
        store.createAttemptsTable();
    }

    private Session purchase(String id, String scope, String scenario) {
        var guard = new CheckoutCreationGuard(store.db, manager);
        return tx.execute(status -> {
            try {
                Session result = guard.create("u", scope, "cus", id, "key:" + id, () -> {
                    creates.incrementAndGet();
                    if ("timeout".equals(scenario)) throw new ApiConnectionException("response lost");
                    if ("badCustomer".equals(scenario)) throw new InvalidRequestException(
                            "No such customer", "customer", "req", "resource_missing", 404, null);
                    return page(id, "open", "unpaid");
                }, (customer, attempt, session) -> remote);
                if ("rollback".equals(scenario)) status.setRollbackOnly();
                return result;
            } catch (com.stripe.exception.StripeException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    private Session page(String id, String state, String payment) {
        var s = new Session();
        s.setId("cs_" + id);
        s.setStatus(state);
        s.setPaymentStatus(payment);
        s.setMetadata(Map.of("checkout_attempt_id", id));
        s.setCustomer("cus");
        s.setExpiresAt(java.time.Instant.now().plusSeconds(1800).getEpochSecond());
        s.setClientReferenceId("u");
        s.setUrl("https://checkout.stripe.test/" + id);
        return s;
    }

    @ParameterizedTest
    @ValueSource(strings = {"absent", "open", "paid", "processing", "wrongAttempt", "wrongUser", "wrongCustomer"})
    void unknownCreationSurvivesRollbackAndBlocksSecondInstance(String state) {
        assertThrows(BillingDomainException.class, () -> purchase("first", "membership", "timeout"));
        remote = switch (state) {
            case "absent" -> null;
            case "open" -> page("first", "open", "unpaid");
            case "paid" -> page("first", "complete", "paid");
            case "processing" -> page("first", "complete", "unpaid");
            case "wrongAttempt" -> page("different", "expired", "unpaid");
            default -> page("first", "expired", "unpaid");
        };
        if ("wrongUser".equals(state)) remote.setClientReferenceId("other");
        if ("wrongCustomer".equals(state)) remote.setCustomer("other");
        assertThrows(BillingDomainException.class, () -> purchase("second", "membership", "ok"));
        assertEquals(1, creates.get());
        assertEquals("cs_extra", purchase("extra", "addon", "ok").getId());
    }

    @Test
    void expirationEventReleasesOnlyTheMatchingUnpaidAttemptEvenIfCreateResponseWasLost() {
        var guard = new CheckoutCreationGuard(store.db, manager);
        assertThrows(BillingDomainException.class, () -> purchase("lost","membership","timeout"));
        var expired = page("lost","expired","unpaid");
        expired.setMetadata(Map.of("checkout_attempt_id","lost","clerk_user_id","u","purchase_type","subscription"));
        var service = org.mockito.Mockito.mock(StripeBillingWebhookService.class, org.mockito.Mockito.CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"checkoutGuard",guard);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"rechargeOrderMapper",store.orders);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"userSubscriptionMapper",
                org.mockito.Mockito.mock(com.studyagent.infra.mapper.UserSubscriptionMapper.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"billingRobotNotifyGatewayProvider",
                org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"analyticsService",
                org.mockito.Mockito.mock(com.studyagent.common.analytics.AnalyticsService.class));
        Runnable event = () -> org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service,"handleCheckoutExpired","evt","checkout.session.expired",expired);
        expired.setCustomer("other");
        event.run();
        expired.setCustomer("cus");
        expired.setPaymentStatus("paid");
        assertEquals("ReviewRequiredException", assertThrows(RuntimeException.class, event::run).getClass().getSimpleName());
        assertEquals(1,store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts",Integer.class));
        expired.setPaymentStatus("unpaid");
        event.run();
        assertEquals(0,store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts",Integer.class));
    }

    @Test
    void rolledBackExpiryDoesNotPublishAndNotificationFailureCannotUndoRetry() {
        assertThrows(BillingDomainException.class, () -> purchase("lost","membership","timeout"));
        var expired = page("lost","expired","unpaid");
        expired.setMetadata(Map.of("checkout_attempt_id","lost","clerk_user_id","u","purchase_type","subscription"));
        var analytics = org.mockito.Mockito.mock(AnalyticsService.class);
        var robot = org.mockito.Mockito.mock(BillingRobotNotifyGateway.class);
        var provider = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(robot);
        org.mockito.Mockito.doThrow(new IllegalStateException("test dispatch failure"))
                .when(robot).notifyCheckoutExpired(org.mockito.ArgumentMatchers.any());
        var webhook = new StripeBillingWebhookService(null, org.mockito.Mockito.mock(UserSubscriptionMapper.class),
                null, null, store.orders, analytics, null, provider, null, manager, null, null);
        ReflectionTestUtils.setField(webhook, "checkoutGuard", new CheckoutCreationGuard(store.db, manager));
        Runnable event = () -> ReflectionTestUtils.invokeMethod(
                webhook, "handleCheckoutExpired", "evt", "checkout.session.expired", expired);
        tx.executeWithoutResult(t -> {
            event.run();
            t.setRollbackOnly();
        });
        org.mockito.Mockito.verifyNoInteractions(analytics, robot);
        assertEquals(1, store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts", Integer.class));
        tx.executeWithoutResult(t -> {
            event.run();
            org.mockito.Mockito.verifyNoInteractions(analytics, robot);
        });
        assertEquals(0, store.db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts", Integer.class));
        org.mockito.Mockito.verify(analytics).capture(org.mockito.ArgumentMatchers.eq("u"),
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verify(robot).notifyCheckoutExpired(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void simulationClickReusesUnpaidPageAndBlocksDelayedPayment() {
        purchase("one", "simulation_lab_pass", "ok");
        remote = page("one", "open", "unpaid");
        assertEquals("cs_one", purchase("two", "simulation_lab_pass", "ok").getId());
        remote.setStatus("complete");
        remote.setPaymentStatus("paid");
        assertThrows(BillingDomainException.class, () -> purchase("three", "simulation_lab_pass", "ok"));
        assertEquals(1, creates.get());
    }

    @Test
    void simulationRepurchaseRequiresTheMatchingFulfillmentCommit() {
        var guard = new CheckoutCreationGuard(store.db,manager);
        purchase("one","simulation_lab_pass","ok");
        remote = page("one","complete","paid");
        tx.executeWithoutResult(status -> guard.finishSimulation("other",remote));
        tx.executeWithoutResult(status -> {
            guard.finishSimulation("u",remote);
            status.setRollbackOnly();
        });
        assertThrows(BillingDomainException.class, () -> purchase("two","simulation_lab_pass","ok"));
        tx.executeWithoutResult(status -> guard.finishSimulation("u",remote));
        purchase("new","simulation_lab_pass","ok");
        tx.executeWithoutResult(status -> guard.finishSimulation("u",remote));
        assertEquals("new",store.db.queryForObject("SELECT attempt_id FROM billing_checkout_attempts",String.class));
    }

    @Test
    void commitFailureRequiresExactExpiredUnpaidEvidence() {
        purchase("first", "membership", "rollback");
        remote = page("first", "expired", "unpaid");
        remote.setId("cs_wrong");
        assertThrows(BillingDomainException.class, () -> purchase("second", "membership", "ok"));
        remote.setId("cs_first");
        purchase("third", "membership", "ok");
        assertEquals(2, creates.get());
        assertEquals(0, store.db.queryForObject("SELECT count(*) FROM billing_checkout_attempts", Integer.class));
    }

    @Test
    void recoveryCannotBypassUnknownMembershipAttempt() {
        var guard = new CheckoutCreationGuard(store.db,manager);
        store.db.execute("""
                CREATE TABLE subscription_payment_recovery_replacements(
                    clerk_user_id VARCHAR(128), recovery_id BIGINT, active_subscription_key VARCHAR(128))
                """);
        store.db.update("INSERT INTO subscription_payment_recovery_replacements VALUES ('u',9,'sub_old')");
        assertThrows(BillingDomainException.class, () -> guard.checkMembership("u", 10L));
        guard.checkMembership("u",9L);
        assertThrows(BillingDomainException.class, () -> purchase("lost", "membership", "timeout"));
        try (var stripe = org.mockito.Mockito.mockStatic(Session.class)) {
            var pages = org.mockito.Mockito.mock(com.stripe.model.checkout.SessionCollection.class);
            org.mockito.Mockito.when(pages.autoPagingIterable()).thenReturn(java.util.List.of());
            stripe.when(() -> Session.list(Map.of("customer","cus","limit",100L))).thenReturn(pages);
            assertThrows(BillingDomainException.class, () -> guard.checkMembership("u", 9L));
        }
    }

    @Test
    void definiteRejectionAllowsCustomerCorrectionAndSuccessCommitsRelease() {
        assertThrows(IllegalStateException.class, () -> purchase("bad", "membership", "badCustomer"));
        purchase("retry", "membership", "ok");
        purchase("later", "membership", "ok");
        assertEquals(3, creates.get());
    }
}
