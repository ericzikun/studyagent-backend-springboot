package com.studyagent.infra.service.billing;

import com.studyagent.infra.entity.SubscriptionPlanEntity;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;

public final class UpgradeChargeCalculator {
    static final int TRANSFER_VERSION = 3;
    private UpgradeChargeCalculator() {
    }

    public static UpgradeChargeQuote quote(
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan,
            LocalDateTime quotaPeriodStart,
            LocalDateTime currentPeriodEnd,
            LocalDateTime now) {
        return quote(
                currentPlan,
                targetPlan,
                quotaPeriodStart,
                currentPeriodEnd,
                now,
                currentPlan.getPriceCents(),
                null);
    }

    public static UpgradeChargeQuote quote(
            SubscriptionPlanEntity currentPlan,
            SubscriptionPlanEntity targetPlan,
            LocalDateTime quotaPeriodStart,
            LocalDateTime currentPeriodEnd,
            LocalDateTime now,
            int currentNetPaidCents,
            String sourceInvoiceId) {
        return quote(currentPlan, targetPlan, quotaPeriodStart, currentPeriodEnd, now,
                currentNetPaidCents, sourceInvoiceId, 0);
    }

    // Calendar months must follow the stored quota window. The contract itself stays in UTC.
    static UpgradeChargeQuote quoteFromUtc(
            SubscriptionPlanEntity currentPlan, SubscriptionPlanEntity targetPlan,
            LocalDateTime quotaStartUtc, LocalDateTime endUtc, LocalDateTime nowUtc,
            int paid, String invoice, int carried, ZoneId quotaZone) {
        if (quotaStartUtc == null || quotaZone == null) {
            return quote(currentPlan, targetPlan, null, endUtc, nowUtc, paid, invoice, carried);
        }
        return quote(currentPlan, targetPlan,
                LocalDateTime.ofInstant(quotaStartUtc.toInstant(ZoneOffset.UTC), quotaZone),
                LocalDateTime.ofInstant(endUtc.toInstant(ZoneOffset.UTC), quotaZone),
                LocalDateTime.ofInstant(nowUtc.toInstant(ZoneOffset.UTC), quotaZone),
                paid, invoice, carried);
    }

    private static UpgradeChargeQuote quote(
            SubscriptionPlanEntity currentPlan, SubscriptionPlanEntity targetPlan,
            LocalDateTime quotaPeriodStart, LocalDateTime currentPeriodEnd, LocalDateTime now,
            int currentNetPaidCents, String sourceInvoiceId, int carriedCreditCents) {
        String currentInterval = currentPlan.getBillingInterval();
        String targetInterval = targetPlan.getBillingInterval();
        // Charge by the target interval: a monthly target is always a full monthly charge.
        // Keying this off the source interval instead sent yearly→monthly targets through the
        // annual credit branch, where they were priced as one month but labelled annual_full,
        // and the switch then reset the cycle for a full year.
        if ("month".equals(targetInterval)) {
            return UpgradeChargeQuote.builder()
                    .amountCents(targetPlan.getPriceCents())
                    .chargeType("monthly_full")
                    .remainingAnnualMonthsExcludingCurrent(0)
                    .pricingFormula("target_monthly_full")
                    .currentNetPaidCents(Math.max(0, currentNetPaidCents))
                    .sourceInvoiceId(sourceInvoiceId)
                    .snapshotVersion(2)
                    .sourceType(sourceInvoiceId == null ? "none" : "invoice")
                    .creditCents(0)
                    .switchStrategy("monthly_full")
                    .build();
        }
        if ("month".equals(currentInterval) && "year".equals(targetInterval)) {
            return UpgradeChargeQuote.builder()
                    .amountCents(targetPlan.getPriceCents())
                    .chargeType("annual_full")
                    .remainingAnnualMonthsExcludingCurrent(0)
                    .pricingFormula("target_annual_full")
                    .currentNetPaidCents(Math.max(0, currentNetPaidCents))
                    .sourceInvoiceId(sourceInvoiceId)
                    .snapshotVersion(2)
                    .sourceType(sourceInvoiceId == null ? "none" : "invoice")
                    .creditCents(0)
                    .switchStrategy("annual_full")
                    .build();
        }

        int remainingMonths = calculateRemainingAnnualMonthsExcludingCurrent(quotaPeriodStart, currentPeriodEnd, now);
        int credit = annualCredit(Math.max(0, currentNetPaidCents), carriedCreditCents, remainingMonths, targetPlan.getPriceCents());
        int amountCents = Math.max(targetPlan.getPriceCents() - credit, 0);
        boolean fullAnnualCharge = remainingMonths == 0 && amountCents == targetPlan.getPriceCents();
        return UpgradeChargeQuote.builder()
                .amountCents(amountCents)
                .chargeType(fullAnnualCharge ? "annual_full" : "annual_diff")
                .remainingAnnualMonthsExcludingCurrent(remainingMonths)
                .pricingFormula(fullAnnualCharge
                        ? "target_annual_full"
                        : "target_annual_full_minus_remaining_value")
                .currentNetPaidCents(Math.max(0, currentNetPaidCents))
                .carriedCreditCents(carriedCreditCents)
                .sourceInvoiceId(sourceInvoiceId)
                .snapshotVersion(TRANSFER_VERSION)
                .sourceType(sourceInvoiceId == null ? "none" : "invoice")
                .creditCents(Math.min(targetPlan.getPriceCents(), credit))
                .switchStrategy(fullAnnualCharge ? "annual_full" : "annual_diff")
                .build();
    }

    static int annualCredit(int paid, int carried, int months, int target) {
        if (paid < 0 || carried < 0 || months < 0 || months > 11 || target < 0) {
            throw new com.studyagent.service.domain.billing.BillingDomainException(
                    "UPGRADE_QUOTE_UNAVAILABLE", "Invalid annual credit or period");
        }
        return (int) Math.min(target, ((long) paid + carried) * months / 12);
    }

    static int calculateRemainingAnnualMonthsExcludingCurrent(
            LocalDateTime quotaPeriodStart,
            LocalDateTime currentPeriodEnd,
            LocalDateTime now) {
        if (quotaPeriodStart == null || currentPeriodEnd == null || !quotaPeriodStart.isBefore(currentPeriodEnd)) {
            return 0;
        }
        LocalDateTime currentWindowStart = quotaPeriodStart;
        while (!currentWindowStart.plusMonths(1).isAfter(now)) {
            currentWindowStart = currentWindowStart.plusMonths(1);
        }
        LocalDateTime nextWindowStart = currentWindowStart.plusMonths(1);
        if (!nextWindowStart.isBefore(currentPeriodEnd)) {
            return 0;
        }
        long remaining = ChronoUnit.MONTHS.between(nextWindowStart, currentPeriodEnd);
        return (int) Math.max(remaining, 0);
    }
}
