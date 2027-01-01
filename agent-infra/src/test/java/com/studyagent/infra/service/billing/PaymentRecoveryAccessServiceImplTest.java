package com.studyagent.infra.service.billing;

import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.*;
import com.studyagent.infra.mapper.*;
import org.junit.jupiter.api.Test;
import java.time.*;
import java.util.List;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PaymentRecoveryAccessServiceImplTest {
    private final UserSubscriptionMapper users = mock(UserSubscriptionMapper.class);
    private final SubscriptionPaymentRecoveryMapper recoveries = mock(SubscriptionPaymentRecoveryMapper.class);
    private final SubscriptionRecoveryActionMapper actions = mock(SubscriptionRecoveryActionMapper.class);
    private final SubscriptionRecoveryReplacementMapper replacements = mock(SubscriptionRecoveryReplacementMapper.class);
    private final Instant now = Instant.parse("2026-11-11T02:00:00Z");
    private final PaymentRecoveryAccessServiceImpl service = new PaymentRecoveryAccessServiceImpl(users, recoveries, actions, replacements, Clock.fixed(now, ZoneOffset.UTC));

    @Test void admissionUsesCurrentLockedRowsInsteadOfAnEarlierRepeatableReadSnapshot() {
        var recovery = fixture("OPEN_AUTO");
        var freshUser = users.selectByUser("user");
        when(users.selectByUserForUpdate("user")).thenReturn(freshUser);
        when(recoveries.selectForUpdate(1L)).thenReturn(recovery);
        clearInvocations(users, recoveries);
        assertTrue(service.resolveForUpdate("user", "sub_old").locked());
        verify(users).selectByUserForUpdate("user");
        verify(recoveries).selectForUpdate(1L);
        verify(users, never()).selectByUser(anyString());
        verify(recoveries, never()).selectById(anyLong());
    }
    @Test void nullLegacyPointerPreservesLegacyPath() {
        UserSubscriptionEntity u = new UserSubscriptionEntity(); u.setStripeSubscriptionId("sub_old");
        when(users.selectByUser("user")).thenReturn(u);
        assertNull(service.resolve("user", "sub_old").summary());
        verifyNoInteractions(recoveries, actions, replacements);
    }
    @Test void oldRecoveryCannotLockNewSubscription() {
        fixture("OPEN_AUTO");
        assertNull(service.resolve("user", "sub_new").summary());
    }
    @Test void unpaidIsLockedEvenWhenProtectionHasNotCompletedAndNoActionIsOffered() {
        var r = fixture("OPEN_AUTO"); r.setProtectionState("PENDING");
        var access = service.resolve("user", "sub_old");
        assertTrue(access.locked()); assertFalse(access.paidCycleValid());
        assertEquals(List.of(), access.summary().allowedActions());
        assertEquals("pro", access.summary().displayTier());
    }
    @Test void unconfirmedCancellationSurvivesPaymentAndRequiresItsOwnContractReceipt() {
        var r = fixture("OPEN_MANUAL");
        var user = users.selectByUser("user");
        user.setCancelAtPeriodEnd(true);
        r.setProtectionState("PENDING");
        assertTrue(service.resolve("user", "sub_old").summary().cancellationPending());
        r.setContractSnapshot("""
                {"cancellation_intent":{"action_key":"stop","requested":true}}
                """);
        r.setStatus("PAID");
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionKey("stop");
        action.setActionType("SET_CANCEL_PREFERENCE");
        action.setRecoveryId(1L);
        action.setTargetId("sub_old");
        action.setPayloadJson("""
                {"cancel_at_period_end":true}
                """);
        when(actions.selectByKey("stop")).thenReturn(action);
        action.setStatus("UNKNOWN");
        assertTrue(service.resolve("user", "sub_old").summary().cancellationPending());
        action.setStatus("SUCCEEDED");
        assertFalse(service.resolve("user", "sub_old").summary().cancellationPending());
        action.setTargetId("sub_other");
        assertTrue(service.resolve("user", "sub_old").summary().cancellationPending());
    }

    @Test void paidPeriodSurvivesRemoteCanceledAndAnchorReview() {
        var r = fixture("PAID"); r.setGrantState("GRANTED"); r.setAnchorSyncState("REVIEW");
        r.setEntitlementStartAt(DateTimeFormats.fromInstant(now.minusSeconds(60)));
        r.setEntitlementEndAt(DateTimeFormats.fromInstant(now.plusSeconds(3600)));
        var access = service.resolve("user", "sub_old");
        assertFalse(access.locked()); assertTrue(access.paidCycleValid());
        assertEquals(now.plusSeconds(3600), access.paidPeriodEnd());
        assertTrue(access.summary().allowedActions().isEmpty());
    }
    @Test void endedHistoryDoesNotLockFreeOrOfferRecoveryPayment() {
        var r = fixture("EXPIRED"); r.setAccountClosedAt(DateTimeFormats.fromInstant(now));
        var u = users.selectByUser("user"); u.setStripeSubscriptionId(null); u.setTier("free");
        var access = service.resolve("user", null);
        assertFalse(access.locked()); assertFalse(access.paidCycleValid());
        assertEquals("EXPIRED", access.summary().state());
        assertTrue(access.summary().allowedActions().isEmpty());
    }
    @Test void amountSummaryComesFromSelectedInvoiceAndNotExtraPayments() {
        var r = fixture("PAID"); r.setEntitlementInvoiceId("in_child");
        var child = new SubscriptionPaymentRecoveryEntity(); child.setOwnerRecoveryId(1L);
        child.setClerkUserId("user");child.setStripeSubscriptionId("sub_old");
        child.setAmountDueMinor(2000L); child.setAmountPaidMinor(2000L); child.setAmountRemainingMinor(0L);child.setCurrency("usd");
        when(recoveries.selectByInvoice("in_child")).thenReturn(child);
        var summary = service.resolve("user", "sub_old").summary();
        assertEquals(2000L, summary.amountPaidMinor()); assertEquals("1", summary.recoveryId());
    }
    @Test void unknownStateFailsClosedAndNeverOffersPayment() {
        fixture("FUTURE_STATE");
        var access = service.resolve("user", "sub_old");
        assertTrue(access.locked()); assertTrue(access.summary().allowedActions().isEmpty());
    }
    @Test void aHeldPaidSourceCannotOfferAnotherChargeOrPaidAccess() {
        var r=fixture("PAID");r.setGrantState("HELD");
        var access=service.resolve("user","sub_old");
        assertTrue(access.locked());assertFalse(access.paidCycleValid());assertTrue(access.summary().allowedActions().isEmpty());
    }
    @Test void paidPeriodEndIsExclusive() {
        var r=fixture("PAID");r.setGrantState("GRANTED");
        r.setEntitlementStartAt(DateTimeFormats.fromInstant(now.minusSeconds(3600)));
        r.setEntitlementEndAt(DateTimeFormats.fromInstant(now));
        assertFalse(service.resolve("user","sub_old").paidCycleValid());
    }
    @Test void foreignUserOrSupplementaryPointerCannotBecomeCurrentRecovery() {
        var r=fixture("OPEN_AUTO");r.setClerkUserId("other");
        assertNull(service.resolve("user","sub_old").summary());
        r.setClerkUserId("user");r.setOwnerRecoveryId(2L);
        assertNull(service.resolve("user","sub_old").summary());
    }
    @Test void selectedInvoiceCannotBelongToAnotherWindow() {
        var r=fixture("PAID");r.setEntitlementInvoiceId("in_foreign");
        var foreign=new SubscriptionPaymentRecoveryEntity();foreign.setOwnerRecoveryId(999L);
        when(recoveries.selectByInvoice("in_foreign")).thenReturn(foreign);
        assertThrows(IllegalStateException.class,()->service.resolve("user","sub_old"));
    }
    @Test void protectedOpenWindowOffersOnlyRecoveryActionsAndActiveCheckoutLeavesOnlySafeCardUpdate() {
        var props=new PaymentRecoveryProperties();props.setPortalMethodOnlyConfigurationId("bpc_restricted");
        var resolver=new PaymentRecoveryAccessServiceImpl(users,recoveries,actions,replacements,Clock.fixed(now,ZoneOffset.UTC),props);
        var r=fixture("OPEN_AUTO");r.setStripeInvoiceStatus("open");
        assertEquals(List.of("pay_open_invoice","buy_replacement","update_payment_method"),resolver.resolve("user","sub_old").summary().allowedActions());
        var replacement=new SubscriptionRecoveryReplacementEntity();replacement.setState("CREATING");when(replacements.selectActive("sub_old")).thenReturn(replacement);
        assertEquals(List.of("update_payment_method"),resolver.resolve("user","sub_old").summary().allowedActions());
    }
    @Test void independentFinancialHoldCannotBeOverriddenByGrantedPaidPeriod() {
        var r=fixture("PAID");r.setGrantState("GRANTED");r.setDisputeState("OPEN");r.setEntitlementStartAt(DateTimeFormats.fromInstant(now.minusSeconds(60)));r.setEntitlementEndAt(DateTimeFormats.fromInstant(now.plusSeconds(3600)));
        var result=service.resolve("user","sub_old");assertTrue(result.locked());assertFalse(result.paidCycleValid());
    }
    @Test void refundOfExtraPrimaryInvoiceCannotFreezeTheSelectedChildPaidCycle() {
        var r=fixture("PAID");r.setGrantState("GRANTED");r.setEntitlementInvoiceId("in_child");r.setRefundState("FULL");r.setEntitlementStartAt(DateTimeFormats.fromInstant(now.minusSeconds(60)));r.setEntitlementEndAt(DateTimeFormats.fromInstant(now.plusSeconds(3600)));
        var child=new SubscriptionPaymentRecoveryEntity();child.setOwnerRecoveryId(1L);child.setClerkUserId("user");child.setStripeSubscriptionId("sub_old");child.setRefundState("NONE");child.setDisputeState("NONE");
        when(recoveries.selectByInvoice("in_child")).thenReturn(child);
        var result=service.resolve("user","sub_old");assertFalse(result.locked());assertTrue(result.paidCycleValid());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"RETRY_PAY","UPDATE_METHOD"})
    void nextRetryDoesNotAdvertiseASlotBlockedByUnknownPaymentOrMethodReview(String blockedType) {
        var root=fixture("OPEN_AUTO");root.setDeadlineAt(DateTimeFormats.fromInstant(now.plusSeconds(4*86400)));var config=new PaymentRecoveryProperties();config.setAutomaticPayEnabled(true);org.springframework.test.util.ReflectionTestUtils.setField(service,"config",config);
        var future=new SubscriptionRecoveryActionEntity();future.setActionType("RETRY_PAY");future.setStatus("READY");future.setScheduledAt(DateTimeFormats.fromInstant(now.plusSeconds(86400)));var blocked=new SubscriptionRecoveryActionEntity();blocked.setActionType(blockedType);blocked.setStatus("REVIEW");when(actions.selectByRecovery(1L)).thenReturn(List.of(future,blocked));
        assertNull(service.resolve("user","sub_old").summary().nextRetryAt());
    }
    @Test void registeredFuturePaidCycleUsesLocallyObservedBusinessTime() {
        var r=fixture("PAID");r.setGrantState("GRANTED");r.setContractSnapshot("{\"source\":\"registered_test_clock_controlled_operation\"}");
        Instant simulated=now.plusSeconds(14*86400);r.setEntitlementStartAt(DateTimeFormats.fromInstant(simulated));r.setEntitlementEndAt(DateTimeFormats.fromInstant(simulated.plusSeconds(30*86400)));
        var support=mock(RecoveryTestClockSupport.class);when(support.localTime("user","sub_old",null)).thenReturn(simulated);
        org.springframework.test.util.ReflectionTestUtils.setField(service,"testClockSupport",support);
        assertTrue(service.resolve("user","sub_old").paidCycleValid());verify(support).localTime("user","sub_old",null);
    }
    @Test void registeredClockWithoutPersistedObservationFailsClosed() {
        var r=fixture("OPEN_AUTO");r.setContractSnapshot("registered_test_clock_controlled_operation");
        var result=assertDoesNotThrow(()->service.resolve("user","sub_old"));assertTrue(result.locked());assertFalse(result.paidCycleValid());assertNotNull(result.summary());assertTrue(result.summary().allowedActions().isEmpty());assertNull(result.summary().nextRetryAt());
    }
    @Test void closedFreeHistoryUsesTheOriginalSubscriptionClockBinding() {
        var r=fixture("EXPIRED");r.setContractSnapshot("registered_test_clock_controlled_operation");r.setAccountClosedAt(DateTimeFormats.fromInstant(now));
        var user=users.selectByUser("user");user.setStripeSubscriptionId(null);user.setTier("free");
        var support=mock(RecoveryTestClockSupport.class);when(support.localTime("user","sub_old",null)).thenReturn(now.plusSeconds(30*86400));org.springframework.test.util.ReflectionTestUtils.setField(service,"testClockSupport",support);
        assertFalse(service.resolve("user",null).locked());verify(support).localTime("user","sub_old",null);
    }
    @Test void deadlineUsesRegisteredBusinessTimeWithoutRemoteReads() {
        var r=fixture("OPEN_AUTO");r.setStripeInvoiceStatus("open");
        var support=mock(RecoveryTestClockSupport.class);when(support.localTime("user","sub_old",null)).thenReturn(now.plusSeconds(30*86400));org.springframework.test.util.ReflectionTestUtils.setField(service,"testClockSupport",support);
        assertTrue(service.resolve("user","sub_old").summary().allowedActions().isEmpty());verify(support,never()).locked(any());
    }
    @Test void missingClockKeepsPaidFactsReadableAndRecoversAfterEvidenceReturns() {
        var r=fixture("PAID");r.setGrantState("GRANTED");r.setContractSnapshot("registered_test_clock_controlled_operation");
        Instant simulated=now.plusSeconds(14*86400);var start=DateTimeFormats.fromInstant(simulated);var end=DateTimeFormats.fromInstant(simulated.plusSeconds(30*86400));r.setEntitlementStartAt(start);r.setEntitlementEndAt(end);
        var support=mock(RecoveryTestClockSupport.class);org.springframework.test.util.ReflectionTestUtils.setField(service,"testClockSupport",support);
        var user=users.selectByUser("user");when(users.selectByUserForUpdate("user")).thenReturn(user);when(recoveries.selectForUpdate(1L)).thenReturn(r);
        var unavailable=assertDoesNotThrow(()->service.resolveForUpdate("user","sub_old"));assertTrue(unavailable.locked());assertFalse(unavailable.paidCycleValid());assertEquals("PAID",unavailable.summary().state());assertEquals("pro",unavailable.summary().displayTier());assertTrue(unavailable.summary().allowedActions().isEmpty());
        assertEquals("GRANTED",r.getGrantState());assertEquals(start,r.getEntitlementStartAt());assertEquals(end,r.getEntitlementEndAt());
        when(support.localTime("user","sub_old",null)).thenReturn(simulated);assertTrue(service.resolve("user","sub_old").paidCycleValid());
        verify(users,never()).updateById(any(UserSubscriptionEntity.class));verify(recoveries,never()).updateById(any(SubscriptionPaymentRecoveryEntity.class));
    }
    @Test void brokenProofStorageStillAllowsReadOnlySummary() {
        var r=fixture("OPEN_AUTO");r.setContractSnapshot("registered_test_clock_controlled_operation");
        var support=mock(RecoveryTestClockSupport.class);when(support.localTime("user","sub_old",null)).thenThrow(new IllegalStateException("RECOVERY_TEST_CLOCK_PROOF_UNREADABLE"));org.springframework.test.util.ReflectionTestUtils.setField(service,"testClockSupport",support);
        var result=assertDoesNotThrow(()->service.resolve("user","sub_old"));assertTrue(result.locked());assertTrue(result.summary().allowedActions().isEmpty());
    }
    @Test void closedFreeHistoryRemainsReadableWithoutAnyClockFiles() {
        var r=fixture("EXPIRED");r.setContractSnapshot("registered_test_clock_controlled_operation");r.setAccountClosedAt(DateTimeFormats.fromInstant(now));var user=users.selectByUser("user");user.setStripeSubscriptionId(null);user.setTier("free");
        var result=assertDoesNotThrow(()->service.resolve("user",null));assertNotNull(result.summary());assertFalse(result.locked());assertTrue(result.summary().allowedActions().isEmpty());
    }
    private final Instant failure = Instant.parse("2027-01-30T13:32:24Z");
    private final Instant februaryEnd = Instant.parse("2027-02-28T13:32:24Z");

    private SubscriptionPaymentRecoveryEntity shortMonth(Instant end) {
        var root = fixture("OPEN_MANUAL");
        root.setFirstFailedAt(DateTimeFormats.fromInstant(failure));
        root.setDeadlineAt(DateTimeFormats.fromInstant(failure.plus(Duration.ofDays(30))));
        root.setStripeInvoiceStatus("open");
        root.setStripeCustomerId("cus");
        root.setContractSnapshot("""
                {"period_end":%d,"cancellation_intent":{"action_key":"stop","requested":true}}
                """.formatted(end.getEpochSecond()));
        var user = users.selectByUser("user");
        user.setStatus("past_due");
        user.setStripeCustomerId("cus");
        user.setCancelAtPeriodEnd(true);
        user.setCurrentPeriodTimeZone("UTC");
        user.setCurrentPeriodEnd(LocalDateTime.ofInstant(end, ZoneOffset.UTC));
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionKey("stop");
        action.setRecoveryId(1L);
        action.setTargetId("sub_old");
        action.setActionType("SET_CANCEL_PREFERENCE");
        action.setStatus("SUCCEEDED");
        action.setPayloadJson("{\"cancel_at_period_end\":true}");
        when(actions.selectByKey("stop")).thenReturn(action);
        return root;
    }

    private com.studyagent.service.domain.billing.PaymentRecoverySummary at(Instant time) {
        var access = new PaymentRecoveryAccessServiceImpl(users, recoveries, actions, replacements,
                Clock.fixed(time, ZoneOffset.UTC));
        return access.resolve("user","sub_old").summary();
    }

    @Test void cancellationCapsOnlyTheDisplayedPaymentDeadline() {
        var root = shortMonth(februaryEnd);
        var summary = at(failure);
        assertEquals(LocalDateTime.parse("2027-02-28T21:32:24"),summary.paymentDeadlineAt());
        assertEquals(LocalDateTime.parse("2027-03-01T21:32:24"),summary.deadlineAt());
        assertEquals(root.getDeadlineAt(),summary.deadlineAt());
        assertEquals(List.of("pay_open_invoice","buy_replacement"),summary.allowedActions());
        assertEquals(summary.paymentDeadlineAt(),at(februaryEnd.minusSeconds(1)).paymentDeadlineAt());
        assertNull(at(februaryEnd).paymentDeadlineAt());
        assertNull(at(februaryEnd.plusSeconds(1)).paymentDeadlineAt());
        verify(recoveries, never()).updateById(any(SubscriptionPaymentRecoveryEntity.class));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints={28,29,30,31,365})
    void confirmedPeriodEndNeverExtendsTheOriginalWindow(int days) {
        var end = failure.plus(Duration.ofDays(days));
        shortMonth(end);
        var user = users.selectByUser("user");
        user.setCurrentPeriodTimeZone("Asia/Shanghai");
        user.setCurrentPeriodEnd(DateTimeFormats.fromInstant(end));
        assertEquals(DateTimeFormats.fromInstant(failure.plus(Duration.ofDays(Math.min(30,days)))),
                at(failure).paymentDeadlineAt());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","conflict","clock","different_customer",
            "missing_zone","wrong_period","legacy","invalid","schedule","paid","closing","renewing","replaced"})
    void uncertainOrClosedDatesDoNotPromiseTheFullWindow(String kind) {
        var root = shortMonth(februaryEnd);
        var user = users.selectByUser("user");
        switch(kind) {
            case "pending" -> actions.selectByKey("stop").setStatus("DISPATCHING");
            case "conflict" -> root.setContractSnapshot(root.getContractSnapshot().replace("\"requested\":true",
                    "\"requested\":true,\"read_conflict\":true"));
            case "clock" -> root.setContractSnapshot(root.getContractSnapshot().replace("\"period_end\"",
                    "\"registered_test_clock_controlled_operation\":true,\"period_end\""));
            case "different_customer" -> user.setStripeCustomerId("other");
            case "missing_zone" -> user.setCurrentPeriodTimeZone(null);
            case "wrong_period" -> user.setCurrentPeriodEnd(user.getCurrentPeriodEnd().plusDays(1));
            case "legacy" -> root.setContractSnapshot(null);
            case "invalid" -> root.setContractSnapshot("{\"period_end\":\"not-a-date\"}");
            case "schedule" -> user.setStripeScheduleId("schedule");
            case "paid" -> root.setStatus("PAID");
            case "closing" -> root.setStatus("CLOSING");
            case "replaced" -> root.setStatus("SWITCHED");
            case "renewing" -> {
                user.setCancelAtPeriodEnd(false);
                root.setContractSnapshot("{}");
                assertEquals(root.getDeadlineAt(), at(failure).paymentDeadlineAt());
                return;
            }
        }
        assertNull(at(failure).paymentDeadlineAt());
    }

    @Test void verifiedReceiptCanPrecedeTheMembershipPeriodUpdate() {
        var root = shortMonth(februaryEnd);
        var user = users.selectByUser("user");
        user.setCurrentPeriodEnd(LocalDateTime.ofInstant(failure, ZoneOffset.UTC));
        var action = actions.selectByKey("stop");
        action.setResultJson("{\"payment_cancel_at\":\"1803821544\"}");
        assertEquals(DateTimeFormats.fromInstant(februaryEnd), at(failure).paymentDeadlineAt());
        assertEquals(LocalDateTime.ofInstant(failure, ZoneOffset.UTC), user.getCurrentPeriodEnd());
        action.setResultJson("{\"payment_cancel_at\":\"unconfirmed\"}");
        assertNull(at(failure).paymentDeadlineAt());
        action.setResultJson("{\"payment_cancel_at\":\"1803821545\"}");
        assertNull(at(failure).paymentDeadlineAt());
        action.setResultJson("[]");
        assertFalse(at(failure).cancellationPending());
        assertNull(at(failure).paymentDeadlineAt());
        root.setContractSnapshot("{\"cancellation_intent\":[]}");
        assertNull(at(failure).paymentDeadlineAt());
        assertTrue(at(failure).cancellationPending());
    }

    @Test void originalWindowAndActionPolicyAreIndependentOfTheDisplayedDate() {
        shortMonth(februaryEnd);
        var retry = new SubscriptionRecoveryActionEntity();
        retry.setActionType("RETRY_PAY");retry.setStatus("DISPATCHING");
        when(actions.selectByRecovery(1L)).thenReturn(List.of(retry));
        assertEquals(List.of(),at(failure).allowedActions());
        var page = new SubscriptionRecoveryReplacementEntity();
        page.setOrderNo("other");page.setState("OPEN");
        when(replacements.selectActive("sub_old")).thenReturn(page);
        var summary = at(failure);
        assertEquals("other",summary.replacement().orderNo());
        assertEquals(List.of(),summary.allowedActions());
        assertEquals(DateTimeFormats.fromInstant(februaryEnd),summary.paymentDeadlineAt());
    }

    private SubscriptionPaymentRecoveryEntity fixture(String state) {
        var u = new UserSubscriptionEntity();u.setClerkUserId("user"); u.setStripeSubscriptionId("sub_old");u.setPaymentRecoveryId(1L);u.setStatus("canceled");
        when(users.selectByUser("user")).thenReturn(u);
        var r = new SubscriptionPaymentRecoveryEntity();r.setId(1L);r.setClerkUserId("user");r.setStripeSubscriptionId("sub_old");
        r.setStripeInvoiceId("in_old");r.setStatus(state);r.setDisplayTier("pro");r.setPlanCode("pro_monthly");
        r.setFirstFailedAt(DateTimeFormats.fromInstant(now.minusSeconds(86400)));r.setDeadlineAt(DateTimeFormats.fromInstant(now.plusSeconds(29*86400)));
        r.setAmountDueMinor(2900L);r.setAmountPaidMinor(0L);r.setAmountRemainingMinor(2900L);r.setCurrency("usd");
        r.setProtectionState("ACTIVE");r.setGrantState("NONE");r.setAnchorSyncState("NONE");r.setReviewState("NONE");
        when(recoveries.selectById(1L)).thenReturn(r);
        return r;
    }
}
