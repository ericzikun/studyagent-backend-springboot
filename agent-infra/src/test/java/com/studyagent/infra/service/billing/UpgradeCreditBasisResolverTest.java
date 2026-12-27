package com.studyagent.infra.service.billing;

import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Invoice;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.SubscriptionItemCollection;
import com.stripe.model.checkout.Session;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.service.domain.billing.BillingDomainException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class UpgradeCreditBasisResolverTest {
    private final RechargeOrderMapper orders = mock(RechargeOrderMapper.class);
    private final SubscriptionPaymentRecoveryMapper recoveries = mock(SubscriptionPaymentRecoveryMapper.class);
    private final Map<String, Subscription> subscriptions = new LinkedHashMap<>();
    private final Map<String, Invoice> invoices = new LinkedHashMap<>();
    private final Map<String, Charge> charges = new LinkedHashMap<>();
    private final Map<String, Session> sessions = new LinkedHashMap<>();
    private final Map<String, PaymentIntent> paymentIntents = new LinkedHashMap<>();

    private LocalDateTime periodStart;
    private LocalDateTime periodEnd;
    private long startEpoch;
    private long endEpoch;
    private UserSubscriptionEntity current;
    private SubscriptionPlanEntity plan;

    @BeforeEach
    void setUp() {
        periodStart = LocalDateTime.now().minusDays(19).withNano(0);
        periodEnd = periodStart.plusYears(1);
        startEpoch = periodStart.toEpochSecond(ZoneOffset.UTC);
        endEpoch = periodEnd.toEpochSecond(ZoneOffset.UTC);

        current = new UserSubscriptionEntity();
        current.setId(1L);
        current.setClerkUserId("user_1");
        current.setPlanCode("basic_yearly");
        current.setTier("basic");
        current.setStatus("active");
        current.setStripeCustomerId("cus_123");
        current.setStripeSubscriptionId("sub_annual");
        current.setCurrentPeriodStart(periodStart);
        current.setCurrentPeriodEnd(periodEnd);
        current.setCurrency("hkd");

        plan = new SubscriptionPlanEntity();
        plan.setPlanCode("basic_yearly");
        plan.setTier("basic");
        plan.setBillingInterval("year");
        plan.setPriceCents(61900);
        plan.setCurrency("hkd");
        plan.setStripePriceId("price_basic_yearly");
        plan.setIsActive(true);

        Subscription subscription = new Subscription();
        subscription.setId("sub_annual");
        subscription.setCurrency("hkd");
        subscription.setCustomer("cus_123");
        subscription.setStatus("active");
        subscription.setCurrentPeriodStart(startEpoch);
        subscription.setCurrentPeriodEnd(endEpoch);
        subscription.setLatestInvoice("in_technical_zero");
        SubscriptionItem item = new SubscriptionItem();
        item.setId("si_annual");
        item.setQuantity(1L);
        Price price = new Price();
        price.setId("price_basic_yearly");
        item.setPrice(price);
        subscription.setItems(new SubscriptionItemCollection());
        subscription.getItems().setData(List.of(item));
        subscriptions.put("sub_annual", subscription);
    }

    @Test
    void creditUsesWholeMonthsAndNeverExceedsTargetPrice() {
        assertEquals(109908, UpgradeChargeCalculator.annualCredit(63159, 56741, 11, 226800));
        assertEquals(49958, UpgradeChargeCalculator.annualCredit(78634, 41266, 5, 226800));
        assertEquals(0, UpgradeChargeCalculator.annualCredit(63159, 56741, 0, 226800));
        assertEquals(1000, UpgradeChargeCalculator.annualCredit(63159, 56741, 11, 1000));
        assertThrows(BillingDomainException.class, () -> UpgradeChargeCalculator.annualCredit(1, 1, 12, 1000));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"valid","refund","dispute","duplicate","reused_current",
            "foreign","cycle","wrong_period","wrong_amount","wrong_price","unknown","discount","wrong_owner"})
    void annualTransferRechecksOriginalCheckout(String scenario) throws Exception {
        addManualOrder("basic",61900,61900,"hkd","cs_basic","pi_basic","in_basic");
        var basic = manualOrder("basic",61900,61900,"hkd","cs_basic","pi_basic","in_basic");
        basic.setUpgradeChargeType("annual_full");
        addManualOrder("plus",63159,63159,"hkd","cs_plus","pi_plus","in_plus");
        var plus = manualOrder("plus",63159,63159,"hkd","cs_plus","pi_plus","in_plus");
        plus.setPlanCode("basic_yearly");
        plus.setTargetPlanCode("plus_yearly");
        sessions.get("cs_plus").setMetadata(Map.of("upgrade_order_no","plus","target_plan_code","plus_yearly"));
        current.setPlanCode("plus_yearly");
        plan.setPlanCode("plus_yearly");
        plan.setPriceCents(119900);
        addInvoice("in_technical_zero",0,0,"hkd","sub_annual","cus_123",null);
        when(orders.selectList(any())).thenReturn(List.of(plus));
        when(orders.selectOne(any())).thenReturn(basic);
        String snapshot = """
                {"snapshot_version":3,"source_type":"manual_upgrade","source_invoice_id":"in_basic",
                 "source_order_no":"basic","source_payment_intent_id":"pi_basic","current_interval":"year",
                 "target_interval":"year","current_net_paid_cents":61900,"target_price_cents":119900,
                 "carried_credit_cents":0,"remaining_annual_months_excluding_current":11,"credit_cents":56741,
                 "old_period_start":"%s","old_period_end":"%s","old_period_time_zone":"UTC"}
                """.formatted(periodStart, periodEnd);
        switch (scenario) {
            case "refund" -> charges.get("ch_in_basic").setAmountRefunded(1L);
            case "dispute" -> charges.get("ch_in_basic").setDisputed(true);
            case "duplicate" -> when(orders.countOtherTransfers("user_1","sub_annual","plus","in_basic")).thenReturn(1);
            case "reused_current" -> when(orders.countOtherTransfers("user_1","sub_annual","","in_plus")).thenReturn(1);
            case "foreign" -> basic.setStripeSubscriptionId("sub_other");
            case "wrong_owner" -> basic.setClerkUserId("other");
            case "cycle" -> snapshot = snapshot.replace("in_basic","in_plus");
            case "wrong_period" -> basic.setUpgradeEffectiveAt(periodStart.minusYears(1));
            case "wrong_amount" -> snapshot = snapshot.replace("56741","56742");
            case "wrong_price" -> snapshot = snapshot.replace("119900","119901");
            case "unknown" -> snapshot = null;
            case "discount" -> invoices.get("in_plus").setTotalExcludingTax(50000L);
        }
        plus.setBizContext(snapshot);
        if (!List.of("valid","discount").contains(scenario)) {
            assertThrows(BillingDomainException.class, () -> resolver().resolve("user_1",current,plan,null));
            return;
        }
        var basis = resolver().resolve("user_1",current,plan,null);
        assertEquals("discount".equals(scenario) ? 50000 : 63159, basis.netPaidCents());
        assertEquals(56741,basis.carriedCreditCents());
    }

    @Test
    void manualUpgradeSourceIgnoresTechnicalZeroLatestInvoice() throws Exception {
        addManualOrder("RO_BASIC", 61900, 61900, "hkd", "cs_basic", "pi_basic", "in_basic_paid");
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);
        when(orders.selectList(any())).thenReturn(List.of(manualOrder("RO_BASIC", 61900, 61900, "hkd",
                "cs_basic", "pi_basic", "in_basic_paid")));

        UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

        assertEquals(61900, basis.netPaidCents());
        assertEquals("manual_upgrade", basis.sourceType());
        assertEquals("in_basic_paid", basis.sourceInvoiceId());
        assertEquals("RO_BASIC", basis.sourceOrderNo());
        assertEquals("in_technical_zero", basis.subscriptionLatestInvoiceId());
    }

    @Test
    void recoverySourceUsesEntitlementInvoiceInsteadOfTechnicalLatestInvoice() throws Exception {
        current.setPaymentRecoveryId(91L);
        SubscriptionPaymentRecoveryEntity root = new SubscriptionPaymentRecoveryEntity();
        root.setId(91L);
        root.setClerkUserId("user_1");
        root.setStripeSubscriptionId("sub_annual");
        root.setPlanCode("basic_yearly");
        root.setStatus("PAID");
        root.setGrantState("GRANTED");
        root.setEntitlementInvoiceId("in_recovery_paid");
        root.setEntitlementStartAt(periodStart.atZone(java.time.ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
        root.setEntitlementEndAt(periodEnd.atZone(java.time.ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
        when(recoveries.selectById(91L)).thenReturn(root);
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_recovery_paid", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_recovery");
        addCharge("ch_recovery", 61900, 0, false, "hkd");
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);

        UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

        assertEquals(61900, basis.netPaidCents());
        assertEquals("recovery_invoice", basis.sourceType());
        assertEquals("in_recovery_paid", basis.sourceInvoiceId());
    }

    @Test
    void ordinaryRenewalUsesDiscountedPaidAmountMinusPartialRefund() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);
        addInvoice("in_renewal", 50000, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 50000, 10000, false, "hkd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        assertThrows(BillingDomainException.class, () -> resolver().resolve("user_1", current, plan, null));
        UpgradeCreditBasisResolver.Basis basis = resolver(2).resolve("user_1", current, plan, null);

        assertEquals(40000, basis.netPaidCents());
        assertEquals("renewal_invoice", basis.sourceType());
        assertEquals("in_renewal", basis.sourceInvoiceId());
    }

    @Test
    void fullRefundResolvesZeroFromRealSourceWithoutFallingBack() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 61900, false, "hkd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        assertThrows(BillingDomainException.class, () -> resolver().resolve("user_1", current, plan, null));
        UpgradeCreditBasisResolver.Basis basis = resolver(2).resolve("user_1", current, plan, null);

        assertEquals(0, basis.netPaidCents());
        assertEquals("renewal_invoice", basis.sourceType());
        assertEquals("in_renewal", basis.sourceInvoiceId());
    }

    @Test
    void disputedChargeFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, true, "hkd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void technicalZeroInvoiceWithoutRealSourceFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void legitimateZeroPricePlanNeedsExplicitZeroPriceBasis() throws Exception {
        plan.setPriceCents(0);
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);

        UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

        assertEquals(0, basis.netPaidCents());
        assertEquals("zero_price_plan", basis.sourceType());
        assertNull(basis.sourceOrderNo());
    }

    @Test
    void multipleMatchingManualUpgradeOrdersConflict() throws Exception {
        addManualOrder("RO_A", 61900, 61900, "hkd", "cs_a", "pi_a", "in_a");
        addManualOrder("RO_B", 61900, 61900, "hkd", "cs_b", "pi_b", "in_b");
        when(orders.selectList(any())).thenReturn(List.of(
                manualOrder("RO_A", 61900, 61900, "hkd", "cs_a", "pi_a", "in_a"),
                manualOrder("RO_B", 61900, 61900, "hkd", "cs_b", "pi_b", "in_b")));

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void missingManualUpgradeEvidenceFailsClosed() throws Exception {
        addManualOrder("RO_BASIC", 61900, 61900, "hkd", "cs_basic", "pi_basic", "in_basic_paid");
        sessions.get("cs_basic").setPaymentStatus("unpaid");
        when(orders.selectList(any())).thenReturn(List.of(manualOrder("RO_BASIC", 61900, 61900, "hkd",
                "cs_basic", "pi_basic", "in_basic_paid")));

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void failedChargeFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "hkd");
        charges.get("ch_renewal").setPaid(false);
        charges.get("ch_renewal").setStatus("failed");
        charges.get("ch_renewal").setAmountCaptured(0L);
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void invoiceAmountConflictWithPaymentIntentFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "hkd");
        addPaymentIntent("pi_renewal", "in_renewal", 61900, "hkd");
        invoices.get("in_renewal").setPaymentIntent("pi_renewal");
        invoices.get("in_renewal").setAmountPaid(90000L);
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void technicalZeroInvoiceWithHeaderPeriodMismatchIsExcluded() throws Exception {
        addManualOrder("RO_BASIC", 61900, 61900, "hkd", "cs_basic", "pi_basic", "in_basic_paid");
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);
        invoices.get("in_technical_zero").setPeriodStart(startEpoch);
        invoices.get("in_technical_zero").setPeriodEnd(startEpoch);
        when(orders.selectList(any())).thenReturn(List.of(manualOrder("RO_BASIC", 61900, 61900, "hkd",
                "cs_basic", "pi_basic", "in_basic_paid")));

        UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

        assertEquals(61900, basis.netPaidCents());
        assertEquals("in_basic_paid", basis.sourceInvoiceId());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"prior", "unrelated", "wrongPeriod", "samePrice", "foreign", "disputed"})
    void consecutiveAnnualUpgradeOnlyExcludesProvenPreviousInvoice(String scenario) throws Exception {
        addManualOrder("RO_UP", 12017, 12017, "hkd", "cs_up", "pi_up", "in_up");
        RechargeOrderEntity order = manualOrder("RO_UP", 12017, 12017, "hkd", "cs_up", "pi_up", "in_up");
        order.setBizContext("""
                {"snapshot_version":2,"source_invoice_id":"in_prior","subscription_latest_invoice_id":"in_prior"}
                """);
        when(orders.selectList(any())).thenReturn(List.of(order));
        String latest = scenario.equals("unrelated") ? "in_other" : "in_prior";
        subscriptions.get("sub_annual").setLatestInvoice(latest);
        addInvoice(latest, 10999, 10999, "hkd", "sub_annual", "cus_123", "ch_prior");
        addCharge("ch_prior", 10999, 0, false, "hkd");
        Invoice old = invoices.get(latest);
        var line = old.getLines().getData().get(0);
        if (!scenario.equals("samePrice")) line.getPrice().setId("price_previous");
        if (scenario.equals("wrongPeriod")) line.getPeriod().setEnd(endEpoch - 1);
        if (scenario.equals("foreign")) old.setCustomer("cus_other");
        if (scenario.equals("disputed")) charges.get("ch_in_up").setDisputed(true);
        if (!scenario.equals("prior")) {
            assertThrows(BillingDomainException.class, () -> resolver().resolve("user_1", current, plan, null));
            return;
        }
        var basis = resolver().resolve("user_1", current, plan, null);
        assertEquals("in_up", basis.sourceInvoiceId());
        assertEquals(12017, basis.netPaidCents());
        assertEquals(30973, 41988 - basis.netPaidCents() * 11 / 12);
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"chain","foreign","resetYear","resetMonth","resetCredit","wrongOldPeriod","self","legacy"})
    void verifiesHistoryBeforeIgnoringStaleSubscriptionInvoice(String scenario) throws Exception {
        addManualOrder("new",12017,12017,"hkd","cs_new","pi_new","in_new");
        var order=manualOrder("new",12017,12017,"hkd","cs_new","pi_new","in_new");
        when(orders.selectList(any())).thenReturn(List.of(order));
        subscriptions.get("sub_annual").setLatestInvoice("self".equals(scenario)?"in_new":"in_first");
        addInvoice("in_first",10999,10999,"hkd","sub_annual","cus_123","ch_first");
        var line=invoices.get("in_first").getLines().getData().get(0);
        line.getPrice().setId("price_first");
        if(scenario.startsWith("reset") || "wrongOldPeriod".equals(scenario)){
            order.setUpgradeChargeType("resetCredit".equals(scenario) ? "annual_diff" : "annual_full");
            var start="resetMonth".equals(scenario)?periodStart.minusDays(12):periodStart.minusMonths(11);
            var end=start.plusMonths("resetMonth".equals(scenario)?1:12);
            line.getPeriod().setStart(start.toEpochSecond(ZoneOffset.UTC));
            line.getPeriod().setEnd(end.toEpochSecond(ZoneOffset.UTC));
            order.setBizContext("""
                    {"subscription_latest_invoice_id":"in_first","old_price_id":"price_first",
                     "old_period_start":"%s","old_period_end":"%s","old_period_time_zone":"UTC"}
                    """.formatted(start,"wrongOldPeriod".equals(scenario)?end.plusDays(1):end));
            if ("resetCredit".equals(scenario)) {
                var context = com.google.gson.JsonParser.parseString(order.getBizContext()).getAsJsonObject();
                context.addProperty("paid_annual_upgrade_start", periodStart.toEpochSecond(ZoneOffset.UTC));
                order.setBizContext(context.toString());
            }
        }else if(!"legacy".equals(scenario)){
            order.setBizContext("""
                    {"source_type":"manual_upgrade","source_order_no":"prev","source_payment_intent_id":"pi_prev",
                     "source_invoice_id":"in_prev","subscription_latest_invoice_id":"in_first"}
                    """);
            addManualOrder("prev",1000,1000,"hkd","cs_prev","pi_prev","in_prev");
            var prior=manualOrder("prev",1000,1000,"hkd","cs_prev","pi_prev","in_prev");
            prior.setPlanCode("first_yearly");prior.setTargetPlanCode(order.getPlanCode());
            prior.setStripePaymentIntentId("pi_prev");
            prior.setBizContext("""
                    {"source_invoice_id":"in_first","subscription_latest_invoice_id":"in_first"}
                    """);
            if("foreign".equals(scenario))prior.setClerkUserId("other");
            when(orders.selectOne(any())).thenReturn(prior);
        }
        if(List.of("legacy","foreign","wrongOldPeriod").contains(scenario)){
            var ex=assertThrows(BillingDomainException.class,()->resolver().resolve("user_1",current,plan,null));
            if("legacy".equals(scenario))org.junit.jupiter.api.Assertions.assertTrue(ex.getMessage().contains("upgrade_source_legacy_snapshot"));
        }else{
            var basis=resolver().resolve("user_1",current,plan,null);
            assertEquals("in_new",basis.sourceInvoiceId());assertEquals(12017,basis.netPaidCents());
        }
    }

    @Test
    void renewalInvoiceWithOldPriceLineFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "hkd");
        invoices.get("in_renewal").getLines().getData().get(0).getPrice().setId("price_old_version");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void recoveryAllowsInvoicePeriodDifferentFromEntitlementPeriod() throws Exception {
        current.setPaymentRecoveryId(91L);
        SubscriptionPaymentRecoveryEntity root = new SubscriptionPaymentRecoveryEntity();
        root.setId(91L);
        root.setClerkUserId("user_1");
        root.setStripeSubscriptionId("sub_annual");
        root.setPlanCode("basic_yearly");
        root.setStatus("PAID");
        root.setGrantState("GRANTED");
        root.setEntitlementInvoiceId("in_recovery_paid");
        root.setEntitlementStartAt(periodStart.atZone(ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
        root.setEntitlementEndAt(periodEnd.atZone(ZoneOffset.UTC)
                .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
        when(recoveries.selectById(91L)).thenReturn(root);
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_recovery_paid", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_recovery");
        invoices.get("in_recovery_paid").setPeriodStart(startEpoch - 90L * 86400);
        invoices.get("in_recovery_paid").setPeriodEnd(startEpoch - 30L * 86400);
        addCharge("ch_recovery", 61900, 0, false, "hkd");
        addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);

        UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

        assertEquals(61900, basis.netPaidCents());
        assertEquals("recovery_invoice", basis.sourceType());
    }

    private void addPaymentIntent(String id, String invoiceId, long amount, String currency) {
        PaymentIntent paymentIntent = new PaymentIntent();
        paymentIntent.setId(id);
        paymentIntent.setStatus("succeeded");
        paymentIntent.setCurrency(currency);
        paymentIntent.setCustomer("cus_123");
        paymentIntent.setAmount(amount);
        paymentIntent.setAmountReceived(amount);
        paymentIntent.setInvoice(invoiceId);
        paymentIntents.put(id, paymentIntent);
    }

    @Test
    void recoveryAllowsUtcAndAppZoneUserRowsForSameInstant() throws Exception {
        for (java.time.ZoneId zone : List.of(ZoneOffset.UTC, com.studyagent.common.datetime.DateTimeFormats.APP_ZONE)) {
            setUp();
            current.setPaymentRecoveryId(91L);
            setUserRowPeriod(current, zone);
            SubscriptionPaymentRecoveryEntity root = new SubscriptionPaymentRecoveryEntity();
            root.setId(91L);
            root.setClerkUserId("user_1");
            root.setStripeSubscriptionId("sub_annual");
            root.setPlanCode("basic_yearly");
            root.setStatus("PAID");
            root.setGrantState("GRANTED");
            root.setEntitlementInvoiceId("in_recovery_paid");
            root.setEntitlementStartAt(periodStart.atZone(ZoneOffset.UTC)
                    .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
            root.setEntitlementEndAt(periodEnd.atZone(ZoneOffset.UTC)
                    .withZoneSameInstant(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toLocalDateTime());
            when(recoveries.selectById(91L)).thenReturn(root);
            when(orders.selectList(any())).thenReturn(List.of());
            addInvoice("in_recovery_paid", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_recovery");
            invoices.get("in_recovery_paid").setPeriodStart(startEpoch - 90L * 86400);
            invoices.get("in_recovery_paid").setPeriodEnd(startEpoch - 30L * 86400);
            addCharge("ch_recovery", 61900, 0, false, "hkd");
            addInvoice("in_technical_zero", 0, 0, "hkd", "sub_annual", "cus_123", null);

            UpgradeCreditBasisResolver.Basis basis = resolver().resolve("user_1", current, plan, null);

            assertEquals(61900, basis.netPaidCents(), zone.getId());
            assertEquals("recovery_invoice", basis.sourceType(), zone.getId());
        }
    }

    @Test
    void userRowTimezoneChangeWithSameInstantStillResolves() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "hkd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");
        setUserRowPeriod(current, ZoneOffset.UTC);
        UpgradeCreditBasisResolver.Basis utcBasis = resolver().resolve("user_1", current, plan, null);

        setUserRowPeriod(current, com.studyagent.common.datetime.DateTimeFormats.APP_ZONE);
        UpgradeCreditBasisResolver.Basis appBasis = resolver().resolve("user_1", current, plan, null);

        assertEquals(61900, utcBasis.netPaidCents());
        assertEquals(utcBasis.netPaidCents(), appBasis.netPaidCents());
        assertEquals("in_renewal", appBasis.sourceInvoiceId());
    }

    @Test
    void trulyChangedUserRowPeriodFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "hkd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "hkd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");
        current.setCurrentPeriodTimeZone("UTC");
        current.setCurrentPeriodStart(periodStart.plusHours(1));
        current.setCurrentPeriodEnd(periodEnd);

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    private void setUserRowPeriod(UserSubscriptionEntity row, java.time.ZoneId zone) {
        row.setCurrentPeriodTimeZone(zone.getId());
        row.setCurrentPeriodStart(java.time.Instant.ofEpochSecond(startEpoch).atZone(zone).toLocalDateTime());
        row.setCurrentPeriodEnd(java.time.Instant.ofEpochSecond(endEpoch).atZone(zone).toLocalDateTime());
    }

    @Test
    void currencyMismatchFailsClosed() throws Exception {
        when(orders.selectList(any())).thenReturn(List.of());
        addInvoice("in_renewal", 61900, 61900, "usd", "sub_annual", "cus_123", "ch_renewal");
        addCharge("ch_renewal", 61900, 0, false, "usd");
        subscriptions.get("sub_annual").setLatestInvoice("in_renewal");

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    @Test
    void priceVersionMismatchFailsClosed() throws Exception {
        subscriptions.get("sub_annual").getItems().getData().get(0).getPrice().setId("price_other_version");
        when(orders.selectList(any())).thenReturn(List.of());

        BillingDomainException error = assertThrows(BillingDomainException.class,
                () -> resolver().resolve("user_1", current, plan, null));

        assertEquals("UPGRADE_QUOTE_UNAVAILABLE", error.getCode());
    }

    private UpgradeCreditBasisResolver resolver() { return resolver(3); }

    private UpgradeCreditBasisResolver resolver(int version) {
        return new UpgradeCreditBasisResolver(orders, recoveries, new UpgradeCreditBasisResolver.Gateway() {
            @Override
            public Subscription retrieveSubscription(String subscriptionId) {
                return subscriptions.get(subscriptionId);
            }

            @Override
            public Invoice retrieveInvoice(String invoiceId) {
                return invoices.get(invoiceId);
            }

            @Override
            public Charge retrieveCharge(String chargeId) {
                return charges.get(chargeId);
            }

            @Override
            public Session retrieveCheckoutSession(String sessionId) {
                return sessions.get(sessionId);
            }

            @Override
            public PaymentIntent retrievePaymentIntent(String paymentIntentId) {
                return paymentIntents.get(paymentIntentId);
            }

            @Override
            public List<Invoice> listCustomerInvoices(String customerId) {
                return List.copyOf(invoices.values());
            }
        }, version);
    }

    private void addInvoice(String id, long amountPaid, long subtotal, String currency,
                            String subscriptionId, String customerId, String chargeId) {
        Invoice invoice = new Invoice();
        invoice.setId(id);
        invoice.setCurrency(currency);
        invoice.setAmountPaid(amountPaid);
        invoice.setSubtotal(subtotal);
        invoice.setSubtotalExcludingTax(subtotal);
        invoice.setPaid(true);
        invoice.setStatus("paid");
        invoice.setCustomer(customerId);
        invoice.setSubscription(subscriptionId);
        invoice.setCharge(chargeId);
        invoice.setPeriodStart(startEpoch);
        invoice.setPeriodEnd(endEpoch);
        com.stripe.model.InvoiceLineItem line = new com.stripe.model.InvoiceLineItem();
        line.setId(id + "_line");
        line.setCurrency(currency);
        Price linePrice = new Price();
        linePrice.setId(plan.getStripePriceId());
        line.setPrice(linePrice);
        com.stripe.model.InvoiceLineItem.Period linePeriod = new com.stripe.model.InvoiceLineItem.Period();
        linePeriod.setStart(startEpoch);
        linePeriod.setEnd(endEpoch);
        line.setPeriod(linePeriod);
        com.stripe.model.InvoiceLineItemCollection lines = new com.stripe.model.InvoiceLineItemCollection();
        lines.setData(List.of(line));
        invoice.setLines(lines);
        invoices.put(id, invoice);
    }

    private void addCharge(String id, long amount, long refunded, boolean disputed, String currency) {
        Charge charge = new Charge();
        charge.setId(id);
        charge.setAmount(amount);
        charge.setAmountCaptured(amount);
        charge.setAmountRefunded(refunded);
        charge.setDisputed(disputed);
        charge.setRefunded(refunded > 0);
        charge.setPaid(true);
        charge.setStatus("succeeded");
        charge.setCurrency(currency);
        charges.put(id, charge);
    }

    private RechargeOrderEntity manualOrder(String orderNo, int price, int quoted, String currency,
                                            String sessionId, String paymentIntentId, String invoiceId) {
        RechargeOrderEntity order = new RechargeOrderEntity();
        order.setId((long) orderNo.hashCode());
        order.setOrderNo(orderNo);
        order.setOrderType("subscription_upgrade_manual");
        order.setClerkUserId("user_1");
        order.setPlanCode("basic_monthly");
        order.setTargetPlanCode("basic_yearly");
        order.setStripeSubscriptionId("sub_annual");
        order.setStripeSessionId(sessionId);
        order.setStripePaymentIntentId(null);
        order.setStripeInvoiceId(null);
        order.setCurrency(currency);
        order.setPriceCents(price);
        order.setQuotedAmountCents(quoted);
        order.setUpgradeChargeType("annual_diff");
        order.setStatus("completed");
        order.setUpgradeEffectiveAt(periodStart);
        return order;
    }

    private void addManualOrder(String orderNo, int price, int quoted, String currency,
                                String sessionId, String paymentIntentId, String invoiceId) {
        Session session = new Session();
        session.setId(sessionId);
        session.setPaymentStatus("paid");
        session.setStatus("complete");
        session.setCustomer("cus_123");
        session.setCurrency(currency);
        session.setPaymentIntent(paymentIntentId);
        session.setInvoice(invoiceId);
        session.setMetadata(Map.of(
                "purchase_type", "subscription_upgrade_manual",
                "upgrade_order_no", orderNo,
                "clerk_user_id", "user_1",
                "current_subscription_id", "sub_annual",
                "target_plan_code", "basic_yearly"));
        sessions.put(sessionId, session);

        PaymentIntent paymentIntent = new PaymentIntent();
        paymentIntent.setId(paymentIntentId);
        paymentIntent.setStatus("succeeded");
        paymentIntent.setCurrency(currency);
        paymentIntent.setCustomer("cus_123");
        paymentIntent.setAmount((long) price);
        paymentIntent.setAmountReceived((long) price);
        paymentIntent.setInvoice(invoiceId);
        paymentIntents.put(paymentIntentId, paymentIntent);

        addInvoice(invoiceId, price, quoted, currency, null, "cus_123", "ch_" + invoiceId);
        addCharge("ch_" + invoiceId, price, 0, false, currency);
    }
}
