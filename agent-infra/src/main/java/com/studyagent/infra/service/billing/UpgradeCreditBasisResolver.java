package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.google.gson.JsonObject;
import com.stripe.exception.StripeException;
import com.stripe.model.Charge;
import com.stripe.model.Invoice;
import com.stripe.model.PaymentIntent;
import com.stripe.model.Price;
import com.stripe.model.Subscription;
import com.stripe.model.SubscriptionItem;
import com.stripe.model.checkout.Session;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.entity.SubscriptionPlanEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.SubscriptionPaymentRecoveryMapper;
import com.studyagent.service.domain.billing.BillingDomainException;
import com.studyagent.service.domain.billing.IntroTrialPlans;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Resolves the unique settled payment source backing the current annual entitlement.
 *
 * <p>Preview, checkout creation and post-payment switch validation all call this resolver so a
 * technical zero-amount invoice (for example the zero invoice Stripe creates after a manual
 * upgrade extends the cycle with {@code trial_end}) can never erase the real paid amount, and a
 * missing/ambiguous source fails closed instead of falling back to full price.</p>
 */
final class UpgradeCreditBasisResolver {
    interface Gateway {
        Subscription retrieveSubscription(String subscriptionId) throws StripeException;

        Invoice retrieveInvoice(String invoiceId) throws StripeException;

        Charge retrieveCharge(String chargeId) throws StripeException;

        Session retrieveCheckoutSession(String sessionId) throws StripeException;

        PaymentIntent retrievePaymentIntent(String paymentIntentId) throws StripeException;

        List<Invoice> listCustomerInvoices(String customerId) throws StripeException;
    }

    record Basis(
            int netPaidCents,
            String sourceInvoiceId,
            String sourceType,
            String sourceOrderNo,
            String sourcePaymentIntentId,
            String subscriptionLatestInvoiceId,
            String currency,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            int carriedCreditCents) {
        Basis(int net, String invoice, String type, String order, String intent, String latest,
              String currency, LocalDateTime start, LocalDateTime end) {
            this(net, invoice, type, order, intent, latest, currency, start, end, 0);
        }
        static Basis zero(String sourceType, String sourceInvoiceId, String currency,
                          LocalDateTime periodStart, LocalDateTime periodEnd) {
            return new Basis(0, sourceInvoiceId, sourceType, null, null, sourceInvoiceId,
                    currency, periodStart, periodEnd);
        }
    }

    static String nonCreditSourceType(
            UserSubscriptionEntity current,
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan) {
        if (current != null && IntroTrialPlans.isIntroTrialPlanCode(current.getPlanCode())) {
            return "trial_excluded";
        }
        if (currentPlan == null || targetPlan == null
                || !"year".equals(currentPlan.getBillingInterval())
                || !"year".equals(targetPlan.getBillingInterval())) {
            return "not_applicable";
        }
        return null;
    }

    private final RechargeOrderMapper rechargeOrderMapper;
    private final SubscriptionPaymentRecoveryMapper recoveryMapper;
    private final Gateway gateway;
    private final boolean transferPolicy;

    UpgradeCreditBasisResolver(
            RechargeOrderMapper rechargeOrderMapper,
            SubscriptionPaymentRecoveryMapper recoveryMapper,
            Gateway gateway) {
        this(rechargeOrderMapper, recoveryMapper, gateway, UpgradeChargeCalculator.TRANSFER_VERSION);
    }

    UpgradeCreditBasisResolver(RechargeOrderMapper rechargeOrderMapper,
            SubscriptionPaymentRecoveryMapper recoveryMapper, Gateway gateway, int snapshotVersion) {
        this.transferPolicy = snapshotVersion >= UpgradeChargeCalculator.TRANSFER_VERSION;
        this.rechargeOrderMapper = rechargeOrderMapper;
        this.recoveryMapper = recoveryMapper;
        this.gateway = gateway;
    }

    Basis resolve(
            String userId,
            UserSubscriptionEntity current,
            SubscriptionPlanEntity currentPlan,
            String excludeOrderNo) throws StripeException {
        if (current == null || currentPlan == null) {
            throw unavailable("Current subscription plan is unavailable");
        }
        if (hasText(userId) && hasText(current.getClerkUserId())
                && !userId.equals(current.getClerkUserId())) {
            throw unavailable("Current subscription owner mismatch");
        }
        if (!hasText(current.getStripeSubscriptionId())) {
            throw unavailable("Current subscription reference is missing");
        }
        if (!"year".equals(currentPlan.getBillingInterval())) {
            throw unavailable("Annual credit source only applies to annual subscriptions");
        }
        String planCurrency = normalize(currentPlan.getCurrency());
        if (!hasText(planCurrency)) {
            throw unavailable("Current plan currency is unavailable");
        }
        if (hasText(current.getCurrency()) && !planCurrency.equals(normalize(current.getCurrency()))) {
            throw unavailable("Current subscription currency mismatch");
        }

        Subscription subscription = gateway.retrieveSubscription(current.getStripeSubscriptionId());
        if (subscription == null || !Objects.equals(subscription.getId(), current.getStripeSubscriptionId())) {
            throw unavailable("Current subscription cannot be verified");
        }
        if (hasText(subscription.getCustomer()) && hasText(current.getStripeCustomerId())
                && !subscription.getCustomer().equals(current.getStripeCustomerId())) {
            throw unavailable("Current subscription customer mismatch");
        }
        String customerId = firstNonBlank(current.getStripeCustomerId(), subscription.getCustomer());
        if (!hasText(customerId)) {
            throw unavailable("Current subscription customer is unavailable");
        }
        String subscriptionCurrency = normalize(subscription.getCurrency());
        if (!planCurrency.equals(subscriptionCurrency)) {
            throw unavailable("Upgrade credit must use the subscription currency");
        }
        String status = subscription.getStatus() == null ? "" : subscription.getStatus().trim().toLowerCase(Locale.ROOT);
        if (!"active".equals(status) && !"trialing".equals(status)) {
            throw unavailable("Current subscription is not active");
        }
        Long periodStartEpoch = subscription.getCurrentPeriodStart();
        Long periodEndEpoch = subscription.getCurrentPeriodEnd();
        if (periodStartEpoch == null || periodEndEpoch == null || periodStartEpoch >= periodEndEpoch) {
            throw unavailable("Current subscription period is unavailable");
        }
        LocalDateTime periodStart = fromEpoch(periodStartEpoch);
        LocalDateTime periodEnd = fromEpoch(periodEndEpoch);
        if (!BillingPeriodTimes.matchesUserPeriod(current, periodStartEpoch, periodEndEpoch)) {
            throw unavailable("Current subscription period mismatch");
        }
        SubscriptionItem item = singleItem(subscription);
        Price price = item.getPrice();
        if (price == null || !hasText(price.getId())) {
            throw unavailable("Current subscription price is unavailable");
        }
        if (hasText(currentPlan.getStripePriceId())
                && !currentPlan.getStripePriceId().equals(price.getId())) {
            throw unavailable("Current subscription price version mismatch");
        }
        if (item.getQuantity() != null && item.getQuantity() != 1L) {
            throw unavailable("Current subscription quantity is unsupported");
        }

        String latestInvoiceId = latestInvoiceId(subscription);
        List<Basis> candidates = new ArrayList<>();
        Basis recovery = resolveRecoverySource(
                userId, current, currentPlan, subscription, customerId, planCurrency,
                periodStart, periodEnd, periodStartEpoch, periodEndEpoch, latestInvoiceId);
        if (recovery != null) {
            candidates.add(recovery);
        }
        ManualSource manual = resolveManualUpgradeSource(
                userId, current, currentPlan, subscription, customerId, planCurrency,
                periodStart, periodEnd, latestInvoiceId, excludeOrderNo);
        if (manual != null) {
            candidates.add(manual.basis());
        }
        Basis renewal = resolveRenewalInvoiceSource(
                manual, currentPlan, subscription, customerId, planCurrency,
                periodStart, periodEnd, periodStartEpoch, periodEndEpoch, latestInvoiceId);
        if (renewal != null) {
            candidates.add(renewal);
        }

        Map<String, Basis> uniqueByInvoice = new LinkedHashMap<>();
        for (Basis candidate : candidates) {
            String key = candidate.sourceInvoiceId();
            if (key == null) {
                key = "zero:" + candidate.sourceType();
            }
            Basis existing = uniqueByInvoice.get(key);
            if (existing != null && existing.netPaidCents() != candidate.netPaidCents()) {
                throw unavailable("Upgrade credit source amount conflict");
            }
            uniqueByInvoice.putIfAbsent(key, candidate);
        }
        if (uniqueByInvoice.size() > 1) {
            throw unavailable("Multiple upgrade credit sources are available");
        }
        if (uniqueByInvoice.isEmpty()) {
            if (currentPlan.getPriceCents() != null && currentPlan.getPriceCents() == 0) {
                return new Basis(0, latestInvoiceId, "zero_price_plan", null, null,
                        latestInvoiceId, planCurrency, periodStart, periodEnd);
            }
            throw unavailable("The settled source payment is unavailable");
        }
        Basis basis = uniqueByInvoice.values().iterator().next();
        if (!transferPolicy) return basis;
        if (hasText(basis.sourceInvoiceId()) && rechargeOrderMapper.countOtherTransfers(userId,
                current.getStripeSubscriptionId(), excludeOrderNo == null ? "" : excludeOrderNo,
                basis.sourceInvoiceId()) != 0) {
            throw unavailable("The source payment has already been credited");
        }
        if (manual == null || basis != manual.basis()) return basis;
        int carried = verifiedTransfer(manual.order(), basis, current, customerId, new java.util.HashSet<>());
        return new Basis(basis.netPaidCents(), basis.sourceInvoiceId(), basis.sourceType(), basis.sourceOrderNo(),
                basis.sourcePaymentIntentId(), latestInvoiceId, planCurrency, periodStart, periodEnd, carried);
    }

    // Only the credit actually applied to this checkout is added. Ancestors prove that
    // transfer and must never be summed again. V2 credited cash only, even on a longer chain.
    private int verifiedTransfer(RechargeOrderEntity order, Basis paid, UserSubscriptionEntity current,
                                 String customer, java.util.Set<String> seen) throws StripeException {
        if (!seen.add(paid.sourceInvoiceId())) throw unavailable("Invalid upgrade chain");
        JsonObject ctx = parseObject(order.getBizContext());
        if (ctx == null || !ctx.has("credit_cents")) {
            if (hasText(order.getBizContext()) && ctx == null
                    || "annual_diff".equals(order.getUpgradeChargeType()) && hasText(order.getPlanCode())
                    && order.getPlanCode().endsWith("_yearly")) throw unavailable("Missing annual transfer evidence");
            return 0;
        }
        int credit = cents(ctx, "credit_cents");
        if (credit == 0) return 0;
        int version = cents(ctx, "snapshot_version");
        int months = cents(ctx, "remaining_annual_months_excluding_current");
        int cash = cents(ctx, "current_net_paid_cents");
        int previous = version == 2 ? 0 : cents(ctx, "carried_credit_cents");
        Integer quoted = order.getQuotedAmountCents();
        String source = readString(ctx, "source_invoice_id");
        String type = readString(ctx, "source_type");
        if ((version != 2 && version != UpgradeChargeCalculator.TRANSFER_VERSION)
                || !"annual_diff".equals(order.getUpgradeChargeType())
                || !"year".equals(readString(ctx, "current_interval")) || !"year".equals(readString(ctx, "target_interval"))
                || !hasText(source) || "null".equals(source) || seen.contains(source)
                || quoted == null || quoted < paid.netPaidCents() || (long) quoted + credit > Integer.MAX_VALUE
                || version >= 3 && cents(ctx, "target_price_cents") != quoted + credit
                || credit != UpgradeChargeCalculator.annualCredit(cash, previous, months, quoted + credit)
                || rechargeOrderMapper.countOtherTransfers(order.getClerkUserId(), order.getStripeSubscriptionId(),
                        order.getOrderNo(), source) != 0) {
            throw unavailable("Invalid or duplicate annual transfer");
        }
        var zone = BillingPeriodTimes.zoneOrNull(readString(ctx, "old_period_time_zone"));
        var start = parseTime(readString(ctx, "old_period_start"));
        var end = parseTime(readString(ctx, "old_period_end"));
        if (zone == null || start == null || end == null || !start.isBefore(end))
            throw unavailable("Missing previous contract period");
        long from = BillingPeriodTimes.epoch(start, zone);
        long until = BillingPeriodTimes.epoch(end, zone);
        String intent = readString(ctx, "source_payment_intent_id");
        if ("manual_upgrade".equals(type)) {
            String number = readString(ctx, "source_order_no");
            if (!hasText(number) || !hasText(intent) || intent.equals(paid.sourcePaymentIntentId()))
                throw unavailable("Missing previous upgrade reference");
            var prior = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getOrderNo, number)
                    .eq(RechargeOrderEntity::getClerkUserId, order.getClerkUserId())
                    .eq(RechargeOrderEntity::getStripeSubscriptionId, order.getStripeSubscriptionId()));
            if (prior == null || !"completed".equals(prior.getStatus())
                    || !"subscription_upgrade_manual".equals(prior.getOrderType()) || !number.equals(prior.getOrderNo())
                    || !order.getClerkUserId().equals(prior.getClerkUserId())
                    || !order.getStripeSubscriptionId().equals(prior.getStripeSubscriptionId())
                    || !hasText(order.getPlanCode()) || !order.getPlanCode().equals(prior.getTargetPlanCode())
                    || !matchesCurrentEntitlementPeriod(prior, fromEpoch(from), fromEpoch(until))
                    || !paid.currency().equals(normalize(prior.getCurrency()))) throw unavailable("Invalid previous upgrade");
            var priorPaid = resolveManualUpgradePayment(prior, order.getClerkUserId(), current,
                    customer, paid.currency(), fromEpoch(from), fromEpoch(until), null);
            if (!source.equals(priorPaid.sourceInvoiceId()) || !intent.equals(priorPaid.sourcePaymentIntentId())
                    || cash != priorPaid.netPaidCents()
                    || version >= 3 && previous != verifiedTransfer(prior, priorPaid, current, customer, seen)) {
                throw unavailable("Previous upgrade value changed");
            }
        } else {
            if (previous != 0 || !("renewal_invoice".equals(type) || "recovery_invoice".equals(type)))
                throw unavailable("Invalid annual credit origin");
            Invoice invoice = gateway.retrieveInvoice(source);
            validateInvoiceBasics(invoice, paid.currency(), customer);
            if (!source.equals(invoice.getId()) || !customer.equals(invoice.getCustomer())
                    || !order.getStripeSubscriptionId().equals(invoice.getSubscription())
                    || !paid.currency().equals(normalize(invoice.getCurrency())) || invoice.getAmountPaid() == null
                    || invoice.getAmountPaid() <= 0
                    || hasText(intent) && !intent.equals(invoice.getPaymentIntent())) throw unavailable("Wrong source invoice");
            if ("renewal_invoice".equals(type)) {
                var original = new SubscriptionPlanEntity();
                original.setStripePriceId(readString(ctx, "old_price_id"));
                validateRenewalInvoiceCycle(invoice, original, paid.currency(), from, until);
            } else {
                var recovery = recoveryMapper == null ? null : recoveryMapper.selectByInvoice(source);
                if (recovery == null || !source.equals(recovery.getEntitlementInvoiceId())
                        || !order.getClerkUserId().equals(recovery.getClerkUserId())
                        || !order.getStripeSubscriptionId().equals(recovery.getStripeSubscriptionId())
                        || !"GRANTED".equals(recovery.getGrantState()) || !"PAID".equals(recovery.getStatus())
                        || !DateTimeFormats.fromInstant(Instant.ofEpochSecond(from)).equals(recovery.getEntitlementStartAt())
                        || !DateTimeFormats.fromInstant(Instant.ofEpochSecond(until)).equals(recovery.getEntitlementEndAt()))
                    throw unavailable("Missing recovery entitlement evidence");
            }
            PaymentIntent pi = null;
            if (hasText(invoice.getPaymentIntent())) {
                pi = gateway.retrievePaymentIntent(invoice.getPaymentIntent());
                validatePaymentIntent(pi, invoice.getPaymentIntent(), paid.currency(), customer);
                validatePaymentIntentAmount(pi, invoice.getAmountPaid());
            }
            if (netPaidCents(invoice, resolveCharge(invoice, pi, customer)) != cash)
                throw unavailable("Transferred invoice value changed");
        }
        return credit;
    }

    private static int cents(JsonObject ctx, String key) {
        try {
            var value = ctx.get(key);
            if (value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isNumber()) {
                int n = value.getAsBigDecimal().intValueExact();
                if (n >= 0) return n;
            }
        } catch (ArithmeticException | NumberFormatException invalid) {
            throw unavailable("Invalid transfer value: " + key);
        }
        throw unavailable("Missing or negative transfer value: " + key);
    }

    private Basis resolveRecoverySource(
            String userId,
            UserSubscriptionEntity current,
            SubscriptionPlanEntity currentPlan,
            Subscription subscription,
            String customerId,
            String currency,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            long periodStartEpoch,
            long periodEndEpoch,
            String latestInvoiceId) throws StripeException {
        if (current.getPaymentRecoveryId() == null || recoveryMapper == null) {
            return null;
        }
        SubscriptionPaymentRecoveryEntity root = recoveryMapper.selectById(current.getPaymentRecoveryId());
        if (root == null) {
            throw unavailable("Payment recovery source is unavailable");
        }
        if (!Objects.equals(root.getClerkUserId(), current.getClerkUserId())
                || !Objects.equals(root.getStripeSubscriptionId(), current.getStripeSubscriptionId())
                || root.getOwnerRecoveryId() != null) {
            throw unavailable("Payment recovery source does not belong to the current subscription");
        }
        String recoveryState = root.getStatus() == null ? "" : root.getStatus();
        if (List.of("EXPIRED", "CANCELED", "SWITCHED").contains(recoveryState)) {
            return null;
        }
        if (!"PAID".equals(recoveryState) || !"GRANTED".equals(root.getGrantState())) {
            throw unavailable("Payment recovery source is not settled");
        }
        if (hasText(root.getPlanCode()) && !root.getPlanCode().equals(currentPlan.getPlanCode())) {
            return null;
        }
        if (!hasText(root.getEntitlementInvoiceId())) {
            throw unavailable("Payment recovery entitlement invoice is missing");
        }
        if (root.getEntitlementStartAt() == null || root.getEntitlementEndAt() == null) {
            throw unavailable("Payment recovery entitlement period is missing");
        }
        long entitlementStartEpoch = root.getEntitlementStartAt()
                .atZone(DateTimeFormats.APP_ZONE).toEpochSecond();
        long entitlementEndEpoch = root.getEntitlementEndAt()
                .atZone(DateTimeFormats.APP_ZONE).toEpochSecond();
        if (entitlementStartEpoch != periodStartEpoch || entitlementEndEpoch != periodEndEpoch) {
            throw unavailable("Payment recovery entitlement period mismatch");
        }
        String invoiceId = root.getEntitlementInvoiceId();
        Invoice invoice = gateway.retrieveInvoice(invoiceId);
        validateInvoiceBasics(invoice, currency, customerId);
        if (hasText(invoice.getSubscription())
                && !invoice.getSubscription().equals(subscription.getId())) {
            throw unavailable("Recovery invoice subscription mismatch");
        }
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        if (amountPaid <= 0) {
            throw unavailable("Recovery invoice is not a settled payment");
        }
        String paymentIntentId = invoice.getPaymentIntent();
        PaymentIntent paymentIntent = null;
        if (hasText(paymentIntentId)) {
            paymentIntent = gateway.retrievePaymentIntent(paymentIntentId);
            validatePaymentIntent(paymentIntent, paymentIntentId, currency, customerId);
            validatePaymentIntentAmount(paymentIntent, amountPaid);
        }
        Charge charge = resolveCharge(invoice, paymentIntent, customerId);
        int net = netPaidCents(invoice, charge);
        return new Basis(net, invoiceId, "recovery_invoice", null, paymentIntentId,
                latestInvoiceId, currency, periodStart, periodEnd);
    }

    private record ManualSource(Basis basis, RechargeOrderEntity order) {}

    private ManualSource resolveManualUpgradeSource(
            String userId,
            UserSubscriptionEntity current,
            SubscriptionPlanEntity currentPlan,
            Subscription subscription,
            String customerId,
            String currency,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            String latestInvoiceId,
            String excludeOrderNo) throws StripeException {
        if (rechargeOrderMapper == null || !hasText(currentPlan.getPlanCode())) {
            return null;
        }
        List<RechargeOrderEntity> rows = rechargeOrderMapper.selectList(
                new LambdaQueryWrapper<RechargeOrderEntity>()
                        .eq(RechargeOrderEntity::getClerkUserId, current.getClerkUserId())
                        .eq(RechargeOrderEntity::getOrderType, "subscription_upgrade_manual")
                        .eq(RechargeOrderEntity::getStatus, "completed")
                        .eq(RechargeOrderEntity::getTargetPlanCode, currentPlan.getPlanCode()));
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        List<RechargeOrderEntity> matching = new ArrayList<>();
        for (RechargeOrderEntity order : rows) {
            if (order == null
                    || !"subscription_upgrade_manual".equals(order.getOrderType())
                    || !"completed".equals(order.getStatus())
                    || !Objects.equals(order.getClerkUserId(), current.getClerkUserId())
                    || !Objects.equals(order.getTargetPlanCode(), currentPlan.getPlanCode())
                    || !Objects.equals(order.getStripeSubscriptionId(), current.getStripeSubscriptionId())
                    || (hasText(excludeOrderNo) && excludeOrderNo.equals(order.getOrderNo()))) {
                continue;
            }
            if (hasText(order.getCurrency()) && !currency.equals(normalize(order.getCurrency()))) {
                throw unavailable("Manual upgrade order currency mismatch");
            }
            if (matchesCurrentEntitlementPeriod(order, periodStart, periodEnd)) {
                matching.add(order);
            }
        }
        if (matching.isEmpty()) {
            return null;
        }
        if (matching.size() > 1) {
            throw unavailable("Multiple manual upgrade orders match the current entitlement");
        }
        RechargeOrderEntity order = matching.get(0);
        Basis paid = resolveManualUpgradePayment(order, userId, current, customerId,
                currency, periodStart, periodEnd, latestInvoiceId);
        return new ManualSource(paid, order);
    }

    // A payment-mode Checkout pays a separate invoice. The subscription can still point
    // at a much earlier receipt. Walk only completed, linked upgrades, never a SKU guess.
    private boolean provenPriorInvoice(ManualSource manual, Invoice invoice, String currency,
            String customerId, long start, long end) throws StripeException {
        var order = manual.order();
        var line = invoice.getLines().getData().get(0);
        var seen = new java.util.HashSet<String>();
        while (order != null && seen.add(order.getOrderNo())) {
            var context = parseObject(order.getBizContext());
            String latest = readString(context, "subscription_latest_invoice_id");
            if (!hasText(latest) || "null".equals(latest)) {
                throw unavailable("upgrade_source_legacy_snapshot: missing subscription invoice");
            }
            if (!invoice.getId().equals(latest)) return false;
            if ("annual_full".equals(order.getUpgradeChargeType())
                    || ("annual_diff".equals(order.getUpgradeChargeType()) && context.has("paid_annual_upgrade_start"))) {
                // The switch reset the anchor. The old invoice must match the pre-switch
                // price and period, not the newly purchased year.
                var zone = BillingPeriodTimes.zoneOrNull(readString(context, "old_period_time_zone"));
                var from = parseTime(readString(context, "old_period_start"));
                var to = parseTime(readString(context, "old_period_end"));
                if (zone == null || from == null || to == null || !from.isBefore(to)
                        || !hasText(readString(context, "old_price_id"))) {
                    throw unavailable("upgrade_source_legacy_snapshot: missing pre-switch contract");
                }
                return line.getPrice().getId().equals(readString(context, "old_price_id"))
                        && Objects.equals(line.getPeriod().getStart(), BillingPeriodTimes.epoch(from, zone))
                        && Objects.equals(line.getPeriod().getEnd(), BillingPeriodTimes.epoch(to, zone))
                        && BillingPeriodTimes.epoch(from, zone) <= start && BillingPeriodTimes.epoch(to, zone) >= start;
            }
            if (!"annual_diff".equals(order.getUpgradeChargeType())) return false;
            String source = readString(context, "source_invoice_id");
            if (latest.equals(source)) {
                return Objects.equals(line.getPeriod().getStart(), start)
                        && Objects.equals(line.getPeriod().getEnd(), end);
            }
            String number = readString(context, "source_order_no");
            String intent = readString(context, "source_payment_intent_id");
            if (!"manual_upgrade".equals(readString(context, "source_type"))
                    || !hasText(number) || !hasText(source) || !hasText(intent) || seen.contains(number)) return false;
            var previous = rechargeOrderMapper.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getOrderNo, number)
                    .eq(RechargeOrderEntity::getClerkUserId, order.getClerkUserId())
                    .eq(RechargeOrderEntity::getStripeSubscriptionId, order.getStripeSubscriptionId()));
            if (previous == null || !number.equals(previous.getOrderNo())
                    || !order.getClerkUserId().equals(previous.getClerkUserId())
                    || !order.getStripeSubscriptionId().equals(previous.getStripeSubscriptionId())
                    || !"completed".equals(previous.getStatus())
                    || !"subscription_upgrade_manual".equals(previous.getOrderType())
                    || !hasText(order.getPlanCode()) || !order.getPlanCode().equals(previous.getTargetPlanCode())
                    || !currency.equals(normalize(previous.getCurrency()))
                    || !intent.equals(previous.getStripePaymentIntentId())
                    || !matchesCurrentEntitlementPeriod(previous, fromEpoch(start), fromEpoch(end))) return false;
            var payment = gateway.retrievePaymentIntent(intent);
            validatePaymentIntent(payment, intent, currency, customerId);
            if (!intent.equals(payment.getId()) || !source.equals(payment.getInvoice())
                    || !customerId.equals(payment.getCustomer()) || !currency.equals(normalize(payment.getCurrency()))
                    || !"succeeded".equals(payment.getStatus())) return false;
            order = previous;
        }
        return false;
    }

    private boolean matchesCurrentEntitlementPeriod(
            RechargeOrderEntity order, LocalDateTime periodStart, LocalDateTime periodEnd) {
        if (order.getUpgradeEffectiveAt() != null) {
            return order.getUpgradeEffectiveAt().equals(periodStart);
        }
        JsonObject context = parseObject(order.getBizContext());
        if (context == null) {
            return false;
        }
        LocalDateTime oldStart = parseTime(readString(context, "old_period_start"));
        LocalDateTime oldEnd = parseTime(readString(context, "old_period_end"));
        return periodStart.equals(oldStart) && periodEnd.equals(oldEnd);
    }

    private Basis resolveManualUpgradePayment(
            RechargeOrderEntity order,
            String userId,
            UserSubscriptionEntity current,
            String customerId,
            String currency,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            String latestInvoiceId) throws StripeException {
        String orderNo = order.getOrderNo();
        if (!hasText(orderNo)) {
            throw unavailable("Manual upgrade order reference is missing");
        }
        Integer orderPrice = order.getQuotedAmountCents() != null
                ? order.getQuotedAmountCents()
                : order.getPriceCents();
        if (orderPrice == null) {
            throw unavailable("Manual upgrade order amount is missing");
        }
        Session session = null;
        if (hasText(order.getStripeSessionId())) {
            session = gateway.retrieveCheckoutSession(order.getStripeSessionId());
            if (session == null) {
                throw unavailable("Manual upgrade checkout session is unavailable");
            }
            validateManualUpgradeSession(session, order, userId, current, customerId, currency);
        }
        String paymentIntentId = firstNonBlank(
                order.getStripePaymentIntentId(),
                session == null ? null : session.getPaymentIntent());
        if (session != null && hasText(order.getStripePaymentIntentId())
                && hasText(session.getPaymentIntent())
                && !order.getStripePaymentIntentId().equals(session.getPaymentIntent())) {
            throw unavailable("Manual upgrade payment reference conflict");
        }
        PaymentIntent paymentIntent = null;
        if (hasText(paymentIntentId)) {
            paymentIntent = gateway.retrievePaymentIntent(paymentIntentId);
            validatePaymentIntent(paymentIntent, paymentIntentId, currency, customerId);
        }
        String invoiceId = firstNonBlank(
                order.getStripeInvoiceId(),
                session == null ? null : firstNonBlank(session.getInvoice(), session.getInvoiceObject() == null ? null : session.getInvoiceObject().getId()),
                paymentIntent == null ? null : firstNonBlank(paymentIntent.getInvoice(), paymentIntent.getInvoiceObject() == null ? null : paymentIntent.getInvoiceObject().getId()));
        if (!hasText(invoiceId)) {
            invoiceId = findManualUpgradeInvoiceId(customerId, orderNo, paymentIntentId);
        }
        if (!hasText(invoiceId)) {
            throw unavailable("Manual upgrade paid invoice is unavailable");
        }
        Invoice invoice = gateway.retrieveInvoice(invoiceId);
        validateInvoiceBasics(invoice, currency, customerId);
        if (!invoiceId.equals(invoice.getId()) || !customerId.equals(invoice.getCustomer())
                || !currency.equals(normalize(invoice.getCurrency()))) {
            throw unavailable("Manual upgrade invoice identity mismatch");
        }
        if (hasText(invoice.getSubscription())
                && !invoice.getSubscription().equals(current.getStripeSubscriptionId())) {
            throw unavailable("Manual upgrade invoice belongs to another subscription");
        }
        if (hasText(invoice.getPaymentIntent()) && hasText(paymentIntentId)
                && !invoice.getPaymentIntent().equals(paymentIntentId)) {
            throw unavailable("Manual upgrade invoice payment reference mismatch");
        }
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        if (amountPaid <= 0 && orderPrice > 0) {
            throw unavailable("Manual upgrade paid invoice has no settled amount");
        }
        if (amountPaid > 0 && orderPrice == 0) {
            throw unavailable("Manual upgrade zero-price order conflicts with settled invoice");
        }
        String resolvedPaymentIntentId = firstNonBlank(paymentIntentId, invoice.getPaymentIntent());
        if (amountPaid == 0) {
            return new Basis(0, invoiceId, "manual_upgrade", orderNo, resolvedPaymentIntentId,
                    latestInvoiceId, currency, periodStart, periodEnd);
        }
        if (paymentIntent == null && hasText(resolvedPaymentIntentId)) {
            paymentIntent = gateway.retrievePaymentIntent(resolvedPaymentIntentId);
            validatePaymentIntent(paymentIntent, resolvedPaymentIntentId, currency, customerId);
        }
        if (paymentIntent != null) {
            validatePaymentIntentAmount(paymentIntent, amountPaid);
        }
        Charge charge = resolveCharge(invoice, paymentIntent, customerId);
        long grossBase = netBeforeRefundCents(invoice);
        if (orderPrice > 0 && grossBase > orderPrice) {
            throw unavailable("Manual upgrade payment exceeds the confirmed order amount");
        }
        int net = netPaidCents(invoice, charge);
        return new Basis(net, invoiceId, "manual_upgrade", orderNo, resolvedPaymentIntentId,
                latestInvoiceId, currency, periodStart, periodEnd);
    }

    private void validateManualUpgradeSession(
            Session session,
            RechargeOrderEntity order,
            String userId,
            UserSubscriptionEntity current,
            String customerId,
            String currency) {
        if (!"paid".equalsIgnoreCase(session.getPaymentStatus())) {
            throw unavailable("Manual upgrade checkout session is not paid");
        }
        if (hasText(session.getStatus()) && !"complete".equalsIgnoreCase(session.getStatus())) {
            throw unavailable("Manual upgrade checkout session is not complete");
        }
        if (hasText(session.getCustomer()) && !session.getCustomer().equals(customerId)) {
            throw unavailable("Manual upgrade checkout customer mismatch");
        }
        if (hasText(session.getCurrency()) && !currency.equals(normalize(session.getCurrency()))) {
            throw unavailable("Manual upgrade checkout currency mismatch");
        }
        Map<String, String> metadata = session.getMetadata();
        if (metadata != null) {
            if (hasText(metadata.get("purchase_type"))
                    && !"subscription_upgrade_manual".equals(metadata.get("purchase_type"))) {
                throw unavailable("Manual upgrade checkout type mismatch");
            }
            if (hasText(metadata.get("upgrade_order_no"))
                    && !metadata.get("upgrade_order_no").equals(order.getOrderNo())) {
                throw unavailable("Manual upgrade checkout order mismatch");
            }
            if (hasText(metadata.get("clerk_user_id"))
                    && !metadata.get("clerk_user_id").equals(userId)) {
                throw unavailable("Manual upgrade checkout owner mismatch");
            }
            if (hasText(metadata.get("current_subscription_id"))
                    && !metadata.get("current_subscription_id").equals(current.getStripeSubscriptionId())) {
                throw unavailable("Manual upgrade checkout subscription mismatch");
            }
            if (hasText(metadata.get("target_plan_code"))
                    && !metadata.get("target_plan_code").equals(order.getTargetPlanCode())) {
                throw unavailable("Manual upgrade checkout target mismatch");
            }
        }
    }

    private String findManualUpgradeInvoiceId(String customerId, String orderNo, String paymentIntentId)
            throws StripeException {
        List<Invoice> invoices = gateway.listCustomerInvoices(customerId);
        if (invoices == null) {
            return null;
        }
        List<Invoice> matches = new ArrayList<>();
        for (Invoice invoice : invoices) {
            if (invoice == null || invoice.getId() == null) {
                continue;
            }
            Map<String, String> metadata = invoice.getMetadata();
            boolean orderMatch = metadata != null && orderNo.equals(metadata.get("upgrade_order_no"));
            boolean paymentMatch = hasText(paymentIntentId) && paymentIntentId.equals(invoice.getPaymentIntent());
            if (orderMatch || paymentMatch) {
                matches.add(invoice);
            }
        }
        if (matches.size() > 1) {
            throw unavailable("Multiple manual upgrade invoices match the order");
        }
        return matches.isEmpty() ? null : matches.get(0).getId();
    }

    private Basis resolveRenewalInvoiceSource(
            ManualSource manual,
            SubscriptionPlanEntity currentPlan,
            Subscription subscription,
            String customerId,
            String currency,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            long periodStartEpoch,
            long periodEndEpoch,
            String latestInvoiceId) throws StripeException {
        if (!hasText(latestInvoiceId)) {
            return null;
        }
        // The manual payment has already been independently verified, including ownership.
        if (manual != null && latestInvoiceId.equals(manual.basis().sourceInvoiceId())) return null;
        Invoice invoice = gateway.retrieveInvoice(latestInvoiceId);
        if (invoice == null) {
            throw unavailable("Subscription latest invoice is unavailable");
        }
        if (hasText(invoice.getCurrency()) && !currency.equals(normalize(invoice.getCurrency()))) {
            throw unavailable("Upgrade credit invoice currency mismatch");
        }
        if (hasText(invoice.getCustomer()) && !invoice.getCustomer().equals(customerId)) {
            throw unavailable("Upgrade credit invoice customer mismatch");
        }
        if (!hasText(invoice.getSubscription())
                || !invoice.getSubscription().equals(subscription.getId())) {
            throw unavailable("Subscription latest invoice belongs to another subscription");
        }
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        if (amountPaid <= 0) {
            if (currentPlan.getPriceCents() != null && currentPlan.getPriceCents() == 0
                    && isPaid(invoice)) {
                return new Basis(0, latestInvoiceId, "zero_price_plan", null, null,
                        latestInvoiceId, currency, periodStart, periodEnd);
            }
            if (!isPaid(invoice)) {
                throw unavailable("Subscription latest invoice is not settled");
            }
            // Technical zero-amount invoices are excluded only after ownership is verified.
            return null;
        }
        if (!isPaid(invoice)) {
            throw unavailable("Subscription latest invoice is not settled");
        }
        // A same-cycle upgrade is paid separately. Stripe can still point to the
        // original subscription invoice already credited by the completed upgrade.
        if (manual != null
                && latestInvoiceId.equals(invoice.getId()) && customerId.equals(invoice.getCustomer())
                && currency.equals(normalize(invoice.getCurrency()))
                && invoice.getLines() != null && !Boolean.TRUE.equals(invoice.getLines().getHasMore())
                && invoice.getLines().getData() != null && invoice.getLines().getData().size() == 1) {
            var line = invoice.getLines().getData().get(0);
            if (line != null && line.getPeriod() != null
                    && !Boolean.TRUE.equals(line.getProration())
                    && currency.equals(normalize(line.getCurrency()))
                    && line.getPrice() != null && hasText(line.getPrice().getId())
                    && hasText(currentPlan.getStripePriceId())
                    && !currentPlan.getStripePriceId().equals(line.getPrice().getId())
                    && provenPriorInvoice(manual, invoice, currency, customerId, periodStartEpoch, periodEndEpoch)) {
                return null;
            }
        }
        validateRenewalInvoiceCycle(
                invoice, currentPlan, currency, periodStartEpoch, periodEndEpoch);
        String paymentIntentId = invoice.getPaymentIntent();
        PaymentIntent paymentIntent = hasText(paymentIntentId)
                ? gateway.retrievePaymentIntent(paymentIntentId)
                : null;
        if (paymentIntent != null) {
            validatePaymentIntent(paymentIntent, paymentIntentId, currency, customerId);
            validatePaymentIntentAmount(paymentIntent, amountPaid);
        }
        Charge charge = resolveCharge(invoice, paymentIntent, customerId);
        int net = netPaidCents(invoice, charge);
        return new Basis(net, latestInvoiceId, "renewal_invoice", null, paymentIntentId,
                latestInvoiceId, currency, periodStart, periodEnd);
    }

    private void validateRenewalInvoiceCycle(
            Invoice invoice,
            SubscriptionPlanEntity currentPlan,
            String currency,
            long periodStartEpoch,
            long periodEndEpoch) {
        List<com.stripe.model.InvoiceLineItem> lines = invoice.getLines() == null
                ? null
                : invoice.getLines().getData();
        if (lines != null && !lines.isEmpty()) {
            for (com.stripe.model.InvoiceLineItem line : lines) {
                if (line == null || line.getPeriod() == null
                        || line.getPeriod().getStart() == null
                        || line.getPeriod().getEnd() == null) {
                    continue;
                }
                if (!Objects.equals(line.getPeriod().getStart(), periodStartEpoch)
                        || !Objects.equals(line.getPeriod().getEnd(), periodEndEpoch)) {
                    continue;
                }
                if (line.getPrice() != null && hasText(line.getPrice().getId())
                        && hasText(currentPlan.getStripePriceId())
                        && !currentPlan.getStripePriceId().equals(line.getPrice().getId())) {
                    continue;
                }
                if (hasText(line.getCurrency()) && !currency.equals(normalize(line.getCurrency()))) {
                    continue;
                }
                return;
            }
            throw unavailable("Subscription renewal invoice cycle or price mismatch");
        }
        if (invoice.getPeriodStart() == null || invoice.getPeriodEnd() == null
                || !Objects.equals(invoice.getPeriodStart(), periodStartEpoch)
                || !Objects.equals(invoice.getPeriodEnd(), periodEndEpoch)) {
            throw unavailable("Subscription latest invoice period mismatch");
        }
    }

    private void validateInvoiceBasics(Invoice invoice, String currency, String customerId) {
        if (invoice == null || !hasText(invoice.getId())) {
            throw unavailable("Settled source invoice is unavailable");
        }
        if (!isPaid(invoice)) {
            throw unavailable("Settled source invoice is not paid");
        }
        if (hasText(invoice.getCurrency()) && !currency.equals(normalize(invoice.getCurrency()))) {
            throw unavailable("Settled source invoice currency mismatch");
        }
        if (hasText(invoice.getCustomer()) && !invoice.getCustomer().equals(customerId)) {
            throw unavailable("Settled source invoice customer mismatch");
        }
    }

    private boolean isPaid(Invoice invoice) {
        return Boolean.TRUE.equals(invoice.getPaid()) || "paid".equalsIgnoreCase(invoice.getStatus());
    }

    private void validatePaymentIntent(
            PaymentIntent paymentIntent, String paymentIntentId, String currency, String customerId) {
        if (paymentIntent == null) {
            throw unavailable("Settled payment intent is unavailable");
        }
        if (!"succeeded".equalsIgnoreCase(paymentIntent.getStatus())) {
            throw unavailable("Settled payment intent is not successful");
        }
        if (hasText(paymentIntent.getCurrency()) && !currency.equals(normalize(paymentIntent.getCurrency()))) {
            throw unavailable("Settled payment intent currency mismatch");
        }
        if (hasText(paymentIntent.getCustomer()) && !paymentIntent.getCustomer().equals(customerId)) {
            throw unavailable("Settled payment intent customer mismatch");
        }
        if (hasText(paymentIntent.getId()) && hasText(paymentIntentId)
                && !paymentIntent.getId().equals(paymentIntentId)) {
            throw unavailable("Settled payment intent reference mismatch");
        }
    }

    private void validatePaymentIntentAmount(PaymentIntent paymentIntent, long invoiceAmountPaid) {
        if (paymentIntent == null) {
            return;
        }
        if (paymentIntent.getAmountReceived() == null) {
            throw unavailable("Settled payment intent amount is unavailable");
        }
        if (paymentIntent.getAmountReceived() != invoiceAmountPaid) {
            throw unavailable("Settled payment amount does not match invoice");
        }
    }

    private Charge resolveCharge(
            Invoice invoice, PaymentIntent paymentIntent, String customerId) throws StripeException {
        String chargeId = firstNonBlank(
                invoice.getCharge(),
                paymentIntent == null ? null : paymentIntent.getLatestCharge(),
                invoice.getChargeObject() == null ? null : invoice.getChargeObject().getId());
        if (!hasText(chargeId)) {
            throw unavailable("Settled payment charge evidence is missing");
        }
        Charge charge = gateway.retrieveCharge(chargeId);
        if (charge == null) {
            throw unavailable("Settled payment charge is unavailable");
        }
        if (Boolean.TRUE.equals(charge.getDisputed())) {
            throw unavailable("Settled payment is under dispute");
        }
        if (transferPolicy && (Boolean.TRUE.equals(charge.getRefunded()) || !Long.valueOf(0).equals(charge.getAmountRefunded()))) {
            throw unavailable("Refund status requires review before transferring credit");
        }
        if (!Boolean.TRUE.equals(charge.getPaid())
                || !"succeeded".equalsIgnoreCase(charge.getStatus())) {
            throw unavailable("Settled payment charge is not successful");
        }
        if (charge.getAmount() == null || charge.getAmountCaptured() == null) {
            throw unavailable("Settled payment charge amount is unavailable");
        }
        if (charge.getAmountCaptured() <= 0 || charge.getAmountCaptured() > charge.getAmount()) {
            throw unavailable("Settled payment charge is not captured");
        }
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        if (charge.getAmountCaptured() != amountPaid) {
            throw unavailable("Settled payment amount does not match invoice");
        }
        if (hasText(charge.getCurrency())
                && hasText(invoice.getCurrency())
                && !normalize(charge.getCurrency()).equals(normalize(invoice.getCurrency()))) {
            throw unavailable("Settled payment charge currency mismatch");
        }
        if (hasText(charge.getCustomer()) && !charge.getCustomer().equals(customerId)) {
            throw unavailable("Settled payment charge customer mismatch");
        }
        if (hasText(charge.getInvoice()) && !charge.getInvoice().equals(invoice.getId())) {
            throw unavailable("Settled payment charge invoice mismatch");
        }
        if (hasText(charge.getPaymentIntent())
                && hasText(invoice.getPaymentIntent())
                && !charge.getPaymentIntent().equals(invoice.getPaymentIntent())) {
            throw unavailable("Settled payment charge payment reference mismatch");
        }
        return charge;
    }

    private long netBeforeRefundCents(Invoice invoice) {
        long amountPaid = invoice.getAmountPaid() == null ? 0L : invoice.getAmountPaid();
        if (transferPolicy && invoice.getTotalExcludingTax() != null) {
            amountPaid = Math.min(amountPaid, Math.max(0L, invoice.getTotalExcludingTax()));
        }
        Long subtotal = invoice.getSubtotalExcludingTax() != null
                ? invoice.getSubtotalExcludingTax()
                : invoice.getSubtotal();
        return subtotal == null
                ? amountPaid
                : Math.min(amountPaid, Math.max(0L, subtotal));
    }

    private int netPaidCents(Invoice invoice, Charge charge) {
        long netBeforeRefund = netBeforeRefundCents(invoice);
        long refunded = charge == null || charge.getAmountRefunded() == null
                ? 0L
                : Math.max(0L, charge.getAmountRefunded());
        long net = Math.max(0L, netBeforeRefund - refunded);
        return (int) Math.min(Integer.MAX_VALUE, net);
    }

    private SubscriptionItem singleItem(Subscription subscription) {
        if (subscription.getItems() == null
                || subscription.getItems().getData() == null
                || subscription.getItems().getData().size() != 1) {
            throw unavailable("Current subscription items are unavailable");
        }
        return subscription.getItems().getData().get(0);
    }

    private String latestInvoiceId(Subscription subscription) {
        if (hasText(subscription.getLatestInvoice())) {
            return subscription.getLatestInvoice();
        }
        return subscription.getLatestInvoiceObject() == null
                ? null
                : subscription.getLatestInvoiceObject().getId();
    }

    private static LocalDateTime fromEpoch(long epochSecond) {
        return LocalDateTime.ofInstant(Instant.ofEpochSecond(epochSecond), ZoneOffset.UTC);
    }

    private static LocalDateTime parseTime(String value) {
        if (!hasText(value) || "null".equalsIgnoreCase(value)) {
            return null;
        }
        try {
            return LocalDateTime.parse(value);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject parseObject(String json) {
        if (!hasText(json)) {
            return null;
        }
        try {
            return com.stripe.net.ApiResource.GSON.fromJson(json, JsonObject.class);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String readString(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull()) {
            return null;
        }
        return object.get(key).getAsString();
    }

    private static String firstNonBlank(String first, String second) {
        return hasText(first) ? first : (hasText(second) ? second : null);
    }

    private static String firstNonBlank(String first, String second, String third) {
        return firstNonBlank(first, firstNonBlank(second, third));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private static String normalize(String currency) {
        return currency == null ? null : currency.trim().toLowerCase(Locale.ROOT);
    }

    private static BillingDomainException unavailable(String message) {
        return new BillingDomainException("UPGRADE_QUOTE_UNAVAILABLE", message);
    }
}
