package com.studyagent.infra.service.billing;

import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.UserSubscriptionEntity;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;

/** Half-open monthly allowance in the contract's billing calendar. */
public record AnnualQuotaWindow(LocalDateTime start, LocalDateTime end) {
    // Recovery and replacement store Shanghai wall times, but their first paid
    // allowance is computed by SubscriptionRecoveryPolicy in the UTC calendar.
    // A transfer with a separate Shanghai quota anchor keeps that calendar.
    public static ZoneId calendar(UserSubscriptionEntity member, ZoneId stored) {
        if (!DateTimeFormats.APP_ZONE.equals(stored)) return stored;
        LocalDateTime first = member.getCurrentPeriodStart();
        LocalDateTime cursor = member.getQuotaPeriodStart();
        if (first == null || cursor == null || member.getCurrentPeriodEnd() == null) return stored;
        if (member.getPaymentRecoveryId() != null) return ZoneOffset.UTC;
        ZoneId source = BillingPeriodTimes.zoneOrNull(member.getCurrentPeriodTimeZone());
        if (source == null) return stored;
        var utc = first.atZone(source).withZoneSameInstant(ZoneOffset.UTC);
        var local = utc.withZoneSameInstant(stored);
        // Cancellation can update just the contract mirror to UTC. Keep a
        // genuine upgrade's separate calendar when both interpretations fit.
        if (!source.equals(stored) && cursor.plusMonths(1).equals(member.getQuotaPeriodEnd())) {
            for (int i = 0; i < 12; i++, local = local.plusMonths(1))
                if (cursor.equals(local.toLocalDateTime())) return stored;
        }
        for (int i = 0; i < 12; i++) {
            var next = utc.plusMonths(1);
            if (cursor.equals(utc.withZoneSameInstant(stored).toLocalDateTime())
                    && next.withZoneSameInstant(stored).toLocalDateTime().equals(member.getQuotaPeriodEnd()))
                return ZoneOffset.UTC;
            utc = next;
        }
        return stored;
    }

    public static AnnualQuotaWindow at(LocalDateTime anchor, LocalDateTime paidEnd, LocalDateTime now) {
        return at(anchor, paidEnd, now, null, ZoneOffset.UTC);
    }

    public static AnnualQuotaWindow at(LocalDateTime anchor, LocalDateTime paidEnd, LocalDateTime now,
                                       LocalDateTime paidStart, ZoneId calendar) {
        if (anchor == null || now.isBefore(anchor) || paidEnd != null && !now.isBefore(paidEnd)) return null;
        // A paid replacement may start seconds after its contract. Do not merge
        // the last two months merely because the last month is a few seconds short.
        long elapsed = 0;
        if (paidStart != null && paidEnd != null) {
            // Stripe may keep an earlier start after an upgrade. Its annual
            // end was computed in UTC, including across Feb 29.
            var earliest = paidEnd.atZone(calendar).withZoneSameInstant(ZoneOffset.UTC)
                    .minusYears(1).withZoneSameInstant(calendar).toLocalDateTime();
            var origin = paidStart.isBefore(earliest) ? earliest : paidStart;
            elapsed = Math.max(0, ChronoUnit.MONTHS.between(YearMonth.from(origin), YearMonth.from(anchor)));
            if (elapsed >= 12) return null;
        }
        LocalDateTime start = anchor;
        while (true) {
            LocalDateTime next = start.plusMonths(1);
            if (paidEnd != null && (elapsed >= 11 || !next.isBefore(paidEnd)
                    || paidStart == null && YearMonth.from(next).equals(YearMonth.from(paidEnd))))
                return new AnnualQuotaWindow(start, paidEnd);
            if (now.isBefore(next)) return new AnnualQuotaWindow(start, next);
            start = next;
            elapsed++;
        }
    }
}
