package com.studyagent.infra.service.billing;

import com.stripe.param.checkout.SessionCreateParams;
import com.studyagent.infra.entity.SubscriptionRecoveryActionEntity;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.time.Instant;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;

class SubscriptionRecoveryStripeGatewayTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"VOID_INVOICE","FINALIZE_INVOICE"})
    void settledInvoiceIsNotModifiedAtDispatch(String type) throws Exception {
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionType(type);
        action.setTargetId("in_paid");
        action.setStatus("DISPATCHING");
        action.setPayloadJson("{}");
        action.setProviderIdempotencyKey("close-once");
        var invoice = org.mockito.Mockito.mock(com.stripe.model.Invoice.class);
        org.mockito.Mockito.when(invoice.getId()).thenReturn("in_paid");
        org.mockito.Mockito.when(invoice.getStatus()).thenReturn("paid");
        org.mockito.Mockito.when(invoice.getAmountPaid()).thenReturn(2299L);
        org.mockito.Mockito.when(invoice.getAmountRemaining()).thenReturn(0L);
        try (var invoices = org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class)) {
            invoices.when(() -> com.stripe.model.Invoice.retrieve("in_paid")).thenReturn(invoice);
            assertEquals("SKIPPED", new SubscriptionRecoveryStripeGateway().execute(action).state());
            org.mockito.Mockito.verify(invoice,org.mockito.Mockito.never()).voidInvoice(org.mockito.Mockito.anyMap(),org.mockito.Mockito.any());
            org.mockito.Mockito.verify(invoice,org.mockito.Mockito.never()).finalizeInvoice(org.mockito.Mockito.anyMap(),org.mockito.Mockito.any());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"VOID_INVOICE,processing,READY","VOID_INVOICE,requires_capture,READY",
            "VOID_INVOICE,cash_ahead,READY","VOID_INVOICE,charge,READY","VOID_INVOICE,partial,READY",
            "VOID_INVOICE,void,SKIPPED","FINALIZE_INVOICE,open,SKIPPED","FINALIZE_INVOICE,void,SKIPPED",
            "FINALIZE_INVOICE,processing,READY","VOID_INVOICE,read_failure,READY"})
    void invoiceCloseChecksAgainImmediatelyBeforeWriting(String type, String change, String expected) {
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionType(type);
        action.setTargetId("in_race");
        action.setStatus("DISPATCHING");
        action.setPayloadJson("{}");
        action.setProviderIdempotencyKey("close-race");
        var invoice = org.mockito.Mockito.mock(com.stripe.model.Invoice.class);
        org.mockito.Mockito.when(invoice.getId()).thenReturn("in_race");
        org.mockito.Mockito.when(invoice.getStatus()).thenReturn(switch (change) {
            case "void", "open" -> change;
            default -> "VOID_INVOICE".equals(type) ? "open" : "draft";
        });
        org.mockito.Mockito.when(invoice.getAmountPaid()).thenReturn("partial".equals(change) ? 1L : 0L);
        org.mockito.Mockito.when(invoice.getPaymentIntent()).thenReturn("pi_close");
        var pi = new com.stripe.model.PaymentIntent();
        pi.setStatus("cash_ahead".equals(change) ? "succeeded" : change);
        pi.setAmountReceived("cash_ahead".equals(change) ? 2299L : 0L);
        pi.setLatestCharge("ch_close");
        var charge = new com.stripe.model.Charge();
        charge.setPaid("charge".equals(change));
        try (var invoices = org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class);
             var intents = org.mockito.Mockito.mockStatic(com.stripe.model.PaymentIntent.class);
             var charges = org.mockito.Mockito.mockStatic(com.stripe.model.Charge.class)) {
            invoices.when(() -> com.stripe.model.Invoice.retrieve("in_race")).thenReturn(invoice);
            if ("read_failure".equals(change))
                intents.when(() -> com.stripe.model.PaymentIntent.retrieve("pi_close")).thenThrow(new IllegalStateException("timeout"));
            else intents.when(() -> com.stripe.model.PaymentIntent.retrieve("pi_close")).thenReturn(pi);
            charges.when(() -> com.stripe.model.Charge.retrieve("ch_close")).thenReturn(charge);
            var result = new SubscriptionRecoveryStripeGateway().execute(action);
            assertEquals(expected, result.state());
            org.mockito.Mockito.verify(invoice, org.mockito.Mockito.never()).voidInvoice(org.mockito.Mockito.anyMap(),org.mockito.Mockito.any());
            org.mockito.Mockito.verify(invoice, org.mockito.Mockito.never()).finalizeInvoice(org.mockito.Mockito.anyMap(),org.mockito.Mockito.any());
        } catch (com.stripe.exception.StripeException e) {
            throw new AssertionError(e);
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"VOID_INVOICE","FINALIZE_INVOICE"})
    void closeAllowsAConfirmedFailedAttemptWithNoCash(String type) throws Exception {
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionType(type);
        action.setTargetId("in_failed");
        action.setStatus("DISPATCHING");
        action.setPayloadJson("VOID_INVOICE".equals(type) ? "{}" : "{\"auto_advance\":false}");
        action.setProviderIdempotencyKey("close-key");
        var invoice = org.mockito.Mockito.mock(com.stripe.model.Invoice.class);
        org.mockito.Mockito.when(invoice.getId()).thenReturn("in_failed");
        org.mockito.Mockito.when(invoice.getAmountPaid()).thenReturn(0L);
        org.mockito.Mockito.when(invoice.getPaymentIntent()).thenReturn("pi_failed");
        org.mockito.Mockito.when(invoice.getStatus()).thenReturn("VOID_INVOICE".equals(type) ? "open" : "draft");
        var pi = new com.stripe.model.PaymentIntent();
        pi.setStatus("requires_payment_method");
        pi.setAmountReceived(0L);
        pi.setLatestCharge("ch_failed");
        var charge = new com.stripe.model.Charge();
        charge.setStatus("failed");
        charge.setPaid(false);
        charge.setCaptured(true);
        charge.setAmountCaptured(2299L);
        var updated = new com.stripe.model.Invoice();
        try (var invoices = org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class);
             var intents = org.mockito.Mockito.mockStatic(com.stripe.model.PaymentIntent.class);
             var charges = org.mockito.Mockito.mockStatic(com.stripe.model.Charge.class)) {
            invoices.when(() -> com.stripe.model.Invoice.retrieve("in_failed")).thenReturn(invoice);
            intents.when(() -> com.stripe.model.PaymentIntent.retrieve("pi_failed")).thenReturn(pi);
            charges.when(() -> com.stripe.model.Charge.retrieve("ch_failed")).thenReturn(charge);
            if ("VOID_INVOICE".equals(type))
                org.mockito.Mockito.when(invoice.voidInvoice(org.mockito.Mockito.eq(Map.of()),org.mockito.Mockito.any())).thenReturn(updated);
            else org.mockito.Mockito.when(invoice.finalizeInvoice(org.mockito.Mockito.eq(Map.of("auto_advance",false)),org.mockito.Mockito.any())).thenReturn(updated);
            assertSame(updated,new SubscriptionRecoveryStripeGateway().execute(action).object());
        }
    }

    @Test void expiryUsesTheVerifiedOpenPageAndExistingIdempotencyKey() throws Exception {
        var action = new SubscriptionRecoveryActionEntity();
        action.setActionType("EXPIRE_CHECKOUT");
        action.setTargetId("cs_replace");
        action.setStatus("DISPATCHING");
        action.setPayloadJson("{}");
        action.setProviderIdempotencyKey("expiry-once");
        var page = org.mockito.Mockito.mock(com.stripe.model.checkout.Session.class);
        org.mockito.Mockito.when(page.getId()).thenReturn("cs_replace");
        org.mockito.Mockito.when(page.getPaymentStatus()).thenReturn("unpaid");
        org.mockito.Mockito.when(page.getStatus()).thenReturn("open");
        var expired = new com.stripe.model.checkout.Session();
        expired.setId("cs_replace");
        expired.setStatus("expired");
        org.mockito.Mockito.when(page.expire(org.mockito.Mockito.anyMap(),org.mockito.Mockito.any()))
                .thenReturn(expired);
        var gateway = new SubscriptionRecoveryStripeGateway();
        assertSame(expired,gateway.expireReplacement(action,page).object());
        action.setTargetId("cs_other");
        assertThrows(IllegalArgumentException.class,() -> gateway.expireReplacement(action,page));
        org.mockito.Mockito.verify(page).expire(org.mockito.Mockito.anyMap(),
                org.mockito.Mockito.argThat(options -> "expiry-once".equals(options.getIdempotencyKey())));
    }

    @Test void aMissingUpcomingInvoiceRetainsItsProviderErrorInsteadOfClaimingATimeout() {
        var provider=new com.stripe.exception.InvalidRequestException("No upcoming invoices","subscription","req_preview_none","invoice_upcoming_none",404,null);
        try(var invoices=org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class)){
            invoices.when(()->com.stripe.model.Invoice.upcoming(org.mockito.ArgumentMatchers.anyMap())).thenThrow(provider);
            var failure=assertThrows(IllegalStateException.class,()->new SubscriptionRecoveryStripeGateway().preview("sub_old"));
            assertEquals("RECOVERY_PROVIDER_READ_FAILED:sub_old",failure.getMessage());assertSame(provider,failure.getCause());
            var read=assertInstanceOf(com.studyagent.service.domain.billing.PaymentRecoveryReadException.class,failure);
            assertEquals(404,read.getProviderStatus());assertEquals("invoice_upcoming_none",read.getProviderCode());assertEquals("req_preview_none",read.getProviderRequestId());
        }
    }
    @Test void realCollectionOmitsTheTwoInvalidFalseFlags() {
        assertEquals(Map.of("off_session",true),SubscriptionRecoveryStripeGateway.retryParams());
    }
    @Test void cancellationAndDraftFinalizationAreExplicitlySilent() {
        assertEquals(Map.of("invoice_now",false,"prorate",false),SubscriptionRecoveryStripeGateway.cancelParams());
        assertEquals(Map.of("auto_advance",false),SubscriptionRecoveryStripeGateway.finalizeParams());
    }
    @Test void shiftUsesTheExactPaidEndAndOneAtomicRelease() {
        var params=SubscriptionRecoveryStripeGateway.shiftParams("in_paid",Instant.ofEpochSecond(1800000000));
        assertEquals(1800000000L,params.get("trial_end"));assertEquals("none",params.get("proration_behavior"));
        assertEquals("",params.get("pause_collection"));assertFalse(params.containsKey("billing_cycle_anchor"));
        assertEquals(Map.of("payment_recovery_invoice_id","in_paid"),params.get("metadata"));
    }
    @Test void freezingUsesSdkMapAndRestoresIntegerAndNestedBooleanSemantics() {
        var params=SessionCreateParams.builder().setMode(SessionCreateParams.Mode.SUBSCRIPTION).setExpiresAt(1800000000L)
                .putMetadata("order_no","order1").addLineItem(SessionCreateParams.LineItem.builder().setPrice("price_1").setQuantity(1L).build()).build();
        var thawed=SubscriptionRecoveryStripeGateway.thaw(SubscriptionRecoveryStripeGateway.freeze(params.toMap()));
        assertEquals(params.toMap(),thawed);assertInstanceOf(Long.class,thawed.get("expires_at"));
    }
    @Test void cashProofRemainsReadableWhenOnlyTheSubscriptionMetadataRequestFails() {
        var invoice=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"in_paid\",\"subscription\":\"sub_old\",\"customer\":\"cus_old\",\"status\":\"paid\",\"amount_paid\":100,\"payment_intent\":\"pi_paid\",\"lines\":{\"data\":[{\"id\":\"il_paid\"}],\"has_more\":false}}",com.stripe.model.Invoice.class);var pi=new com.stripe.model.PaymentIntent();pi.setId("pi_paid");pi.setLatestCharge("ch_paid");var charge=new com.stripe.model.Charge();charge.setId("ch_paid");
        try(var invoices=org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class);var subs=org.mockito.Mockito.mockStatic(com.stripe.model.Subscription.class);var intents=org.mockito.Mockito.mockStatic(com.stripe.model.PaymentIntent.class);var charges=org.mockito.Mockito.mockStatic(com.stripe.model.Charge.class)){
            invoices.when(()->com.stripe.model.Invoice.retrieve("in_paid")).thenReturn(invoice);subs.when(()->com.stripe.model.Subscription.retrieve("sub_old")).thenThrow(org.mockito.Mockito.mock(com.stripe.exception.ApiConnectionException.class));intents.when(()->com.stripe.model.PaymentIntent.retrieve("pi_paid")).thenReturn(pi);charges.when(()->com.stripe.model.Charge.retrieve("ch_paid")).thenReturn(charge);
            var snapshot=new SubscriptionRecoveryStripeGateway().readInvoice("in_paid");assertSame(pi,snapshot.paymentIntent());assertSame(charge,snapshot.charge());assertEquals(1,snapshot.lines().size());assertNull(snapshot.subscription());
        }
    }
    @Test void historicalEventsCanIdentifyAnEarlierAuthenticationFailureWithoutACharge() {
        Instant end=Instant.parse("2026-11-18T02:00:00Z"),first=end.minusSeconds(7*86400L);var gateway=new SubscriptionRecoveryStripeGateway(java.time.Clock.fixed(end,java.time.ZoneOffset.UTC));var invoice=new com.stripe.model.Invoice();invoice.setId("in_history");invoice.setCustomer("cus_own");invoice.setCreated(first.getEpochSecond());invoice.setPaymentIntent("pi_own");var sub=new com.stripe.model.Subscription();sub.setId("sub_own");var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(invoice,sub,null,java.util.List.of(),null,null,end);var current=historyEvent("evt_later","invoice.payment_failed",end.getEpochSecond(),"in_history");var authentication=historyEvent("evt_first","invoice.payment_action_required",first.getEpochSecond(),"in_history");var unrelated=historyEvent("evt_other","invoice.payment_failed",first.minusSeconds(1).getEpochSecond(),"in_other");var events=org.mockito.Mockito.mock(com.stripe.model.EventCollection.class);org.mockito.Mockito.when(events.autoPagingIterable()).thenReturn(java.util.List.of(current,unrelated,authentication));var charges=org.mockito.Mockito.mock(com.stripe.model.ChargeCollection.class);org.mockito.Mockito.when(charges.autoPagingIterable()).thenReturn(java.util.List.of());
        try(var eventApi=org.mockito.Mockito.mockStatic(com.stripe.model.Event.class);var chargeApi=org.mockito.Mockito.mockStatic(com.stripe.model.Charge.class)){
            eventApi.when(()->com.stripe.model.Event.list(org.mockito.ArgumentMatchers.anyMap())).thenReturn(events);chargeApi.when(()->com.stripe.model.Charge.list(org.mockito.ArgumentMatchers.anyMap())).thenReturn(charges);var proof=gateway.readFirstFailure(snapshot,current);assertEquals(first,proof.occurredAt());assertEquals("evt_first",proof.eventId());assertEquals(end,proof.businessObservedAt());
        }
    }
    @Test void chargeCreationDoesNotPredateTheActualFailureEventWhenProcessingWasDelayed() {
        Instant now=Instant.parse("2026-11-18T02:00:00Z"),created=now.minusSeconds(7*86400L),failed=created.plusSeconds(2*86400L);var gateway=new SubscriptionRecoveryStripeGateway(java.time.Clock.fixed(now,java.time.ZoneOffset.UTC));var invoice=new com.stripe.model.Invoice();invoice.setId("in_delayed");invoice.setCustomer("cus_own");invoice.setCreated(created.getEpochSecond());invoice.setPaymentIntent("pi_own");var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(invoice,null,null,java.util.List.of(),null,null,now);var charge=new com.stripe.model.Charge();charge.setId("ch_delayed");charge.setCustomer("cus_own");charge.setInvoice("in_delayed");charge.setPaymentIntent("pi_own");charge.setStatus("failed");charge.setCreated(created.getEpochSecond());var events=org.mockito.Mockito.mock(com.stripe.model.EventCollection.class);org.mockito.Mockito.when(events.autoPagingIterable()).thenReturn(java.util.List.of(historyEvent("evt_failure","invoice.payment_failed",failed.getEpochSecond(),"in_delayed")));var charges=org.mockito.Mockito.mock(com.stripe.model.ChargeCollection.class);org.mockito.Mockito.when(charges.autoPagingIterable()).thenReturn(java.util.List.of(charge));
        try(var eventApi=org.mockito.Mockito.mockStatic(com.stripe.model.Event.class);var chargeApi=org.mockito.Mockito.mockStatic(com.stripe.model.Charge.class)){
            eventApi.when(()->com.stripe.model.Event.list(org.mockito.ArgumentMatchers.anyMap())).thenReturn(events);chargeApi.when(()->com.stripe.model.Charge.list(org.mockito.ArgumentMatchers.anyMap())).thenReturn(charges);assertEquals(failed,gateway.readFirstFailure(snapshot,historyEvent("evt_late","invoice.payment_failed",now.getEpochSecond(),"in_delayed")).occurredAt());
        }
    }
    @Test void physicalChargeTimeIsNeverInventedAsATestClockBusinessFailureTime() {
        Instant now=Instant.parse("2026-11-18T02:00:00Z");var gateway=new SubscriptionRecoveryStripeGateway(java.time.Clock.fixed(now,java.time.ZoneOffset.UTC));var invoice=new com.stripe.model.Invoice();invoice.setId("in_clock");invoice.setCreated(now.plusSeconds(7*86400L).getEpochSecond());var sub=new com.stripe.model.Subscription();sub.setLivemode(false);sub.setTestClock("clock_own");var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(invoice,sub,null,java.util.List.of(),null,null,now.plusSeconds(7*86400L));var event=historyEvent("evt_clock","invoice.payment_failed",now.getEpochSecond(),"in_clock");var error=assertThrows(IllegalStateException.class,()->gateway.readFirstFailure(snapshot,event));assertTrue(error.getMessage().contains("BUSINESS_EVIDENCE_REQUIRED"));
    }
    @Test void eventRetentionExpiryCannotStartANewRecoveryWindow() {
        Instant now=Instant.parse("2026-11-18T02:00:00Z");var gateway=new SubscriptionRecoveryStripeGateway(java.time.Clock.fixed(now,java.time.ZoneOffset.UTC));var invoice=new com.stripe.model.Invoice();invoice.setId("in_old");invoice.setCreated(now.minusSeconds(31*86400L).getEpochSecond());var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(invoice,null,null,java.util.List.of(),null,null,now);var event=historyEvent("evt_late","invoice.payment_failed",now.getEpochSecond(),"in_old");assertThrows(IllegalStateException.class,()->gateway.readFirstFailure(snapshot,event));
    }
    private com.stripe.model.Event historyEvent(String id,String type,long created,String invoice){
        return com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\""+id+"\",\"type\":\""+type+"\",\"created\":"+created+",\"data\":{\"object\":{\"id\":\""+invoice+"\",\"object\":\"invoice\"}}}",com.stripe.model.Event.class);
    }
    @Test void aDeclinedDispatchRetainsProviderAttemptProofAndDisablesHiddenTransportRetries() throws Exception {
        var gateway=new SubscriptionRecoveryStripeGateway();var action=new SubscriptionRecoveryActionEntity();action.setStatus("DISPATCHING");action.setActionType("RETRY_PAY");action.setTargetId("in_old");action.setProviderIdempotencyKey("recovery:in_old:retry:1");action.setPayloadJson("{\"off_session\":true}");
        var invoice=org.mockito.Mockito.mock(com.stripe.model.Invoice.class);var intent=new com.stripe.model.PaymentIntent();intent.setId("pi_old");intent.setLatestCharge("ch_failed");var error=new com.stripe.model.StripeError();error.setPaymentIntent(intent);
        var decline=new com.stripe.exception.CardException("declined","req_declined","card_declined",null,"insufficient_funds","ch_failed",402,null);decline.setStripeError(error);
        org.mockito.Mockito.when(invoice.pay(org.mockito.ArgumentMatchers.anyMap(),org.mockito.ArgumentMatchers.any(com.stripe.net.RequestOptions.class))).thenThrow(decline);
        try(var invoices=org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class)){
            invoices.when(()->com.stripe.model.Invoice.retrieve("in_old")).thenReturn(invoice);
            var result=gateway.execute(action);assertEquals("DECLINED",result.state());assertSame(intent,result.object());
            var options=org.mockito.ArgumentCaptor.forClass(com.stripe.net.RequestOptions.class);org.mockito.Mockito.verify(invoice).pay(org.mockito.ArgumentMatchers.anyMap(),options.capture());
            assertEquals(0,options.getValue().getMaxNetworkRetries());assertEquals(action.getProviderIdempotencyKey(),options.getValue().getIdempotencyKey());
        }
    }
    @Test void frozenDecimalValuesDoNotLosePrecisionWhenTheyAreReadBack() {
        var value=new java.math.BigDecimal("12.34567890123456789");
        assertEquals(value,SubscriptionRecoveryStripeGateway.thaw(SubscriptionRecoveryStripeGateway.freeze(Map.of("application_fee_percent",value))).get("application_fee_percent"));
    }
    @Test void unclaimedWritesAndWritesInsideTransactionsAreRejectedBeforeNetwork() {
        var gateway=new SubscriptionRecoveryStripeGateway();
        var action=new SubscriptionRecoveryActionEntity();action.setStatus("READY");
        assertThrows(IllegalStateException.class,()->gateway.execute(action));
        action.setStatus("DISPATCHING");action.setProviderIdempotencyKey("saved-key");action.setPayloadJson("{}");
        TransactionSynchronizationManager.setActualTransactionActive(true);
        try{assertThrows(IllegalStateException.class,()->gateway.execute(action));}
        finally{TransactionSynchronizationManager.setActualTransactionActive(false);}
    }

    @Test void paymentDisputesScopesByIntentAndRejectsIncompleteHistory() throws Exception {
        var gateway = new SubscriptionRecoveryStripeGateway();
        var page = new com.stripe.model.DisputeCollection();
        var dispute = new com.stripe.model.Dispute();
        page.setData(java.util.List.of(dispute));
        page.setHasMore(false);
        try (var sdk = org.mockito.Mockito.mockStatic(com.stripe.model.Dispute.class)) {
            sdk.when(() -> com.stripe.model.Dispute.list(org.mockito.ArgumentMatchers.any(com.stripe.param.DisputeListParams.class)))
                    .thenAnswer(invocation -> {
                        com.stripe.param.DisputeListParams query = invocation.getArgument(0);
                        assertEquals("pi_due", query.getPaymentIntent());
                        assertEquals(2L, query.getLimit());
                        return page;
                    });
            assertEquals(java.util.List.of(dispute), gateway.paymentDisputes("pi_due"));
            page.setHasMore(true);
            assertThrows(IllegalStateException.class, () -> gateway.paymentDisputes("pi_due"));
            page.setHasMore(false);
            TransactionSynchronizationManager.setActualTransactionActive(true);
            try {
                assertThrows(IllegalStateException.class, () -> gateway.paymentDisputes("pi_due"));
            } finally {
                TransactionSynchronizationManager.setActualTransactionActive(false);
            }
        }
    }
}
