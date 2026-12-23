package com.studyagent.infra.service.billing;

import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.UserSubscriptionEntity;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;

/** Converts user-row, snapshot and Stripe epoch period values to comparable instants. */
final class BillingPeriodTimes {
    private BillingPeriodTimes() {
    }

    static ZoneId zoneOrNull(String timeZone) {
        if (timeZone == null || timeZone.isBlank()) {
            return null;
        }
        try {
            return ZoneId.of(timeZone.trim());
        } catch (RuntimeException e) {
            return null;
        }
    }

    static long epoch(LocalDateTime value, ZoneId zone) {
        return value.atZone(zone).toEpochSecond();
    }

    enum Comparison { MATCH, CHANGED, UNVERIFIED }

    static boolean matchesUserPeriod(UserSubscriptionEntity current, long start, long end) {
        return verifiedZone(current, start, end) != null;
    }

    static ZoneId verifiedZone(UserSubscriptionEntity current, Long start, Long end) {
        if (current == null || start == null || end == null || start >= end
                || current.getCurrentPeriodStart() == null || current.getCurrentPeriodEnd() == null) {
            return null;
        }
        LocalDateTime localStart = current.getCurrentPeriodStart();
        LocalDateTime localEnd = current.getCurrentPeriodEnd();
        String name = current.getCurrentPeriodTimeZone();
        if (name != null && !name.isBlank()) {
            ZoneId zone = zoneOrNull(name);
            return zone != null && matchesZone(localStart, localEnd, zone, start, end) ? zone : null;
        }
        if (matchesZone(localStart, localEnd, ZoneOffset.UTC, start, end)) {
            return ZoneOffset.UTC;
        }
        return matchesZone(localStart, localEnd, DateTimeFormats.APP_ZONE, start, end)
                ? DateTimeFormats.APP_ZONE : null;
    }

    static ZoneId quotaZone(UserSubscriptionEntity current, ZoneId periodZone) {
        String name = current.getQuotaPeriodTimeZone();
        return current.getQuotaPeriodStart() == null || name == null || name.isBlank()
                ? periodZone : zoneOrNull(name);
    }

    static LocalDateTime utcQuotaStart(UserSubscriptionEntity current, ZoneId periodZone) {
        LocalDateTime value = current.getQuotaPeriodStart() == null
                ? current.getCurrentPeriodStart() : current.getQuotaPeriodStart();
        ZoneId zone = quotaZone(current, periodZone);
        return zone == null || value == null ? null
                : LocalDateTime.ofInstant(value.atZone(zone).toInstant(), ZoneOffset.UTC);
    }

    static Comparison compareSnapshot(
            LocalDateTime start, LocalDateTime end, String snapshotZone,
            UserSubscriptionEntity current, Long remoteStart, Long remoteEnd) {
        ZoneId currentZone = verifiedZone(current, remoteStart, remoteEnd);
        if (currentZone == null || start == null || end == null || !start.isBefore(end)) {
            return Comparison.UNVERIFIED;
        }
        // A legacy wall time can prove equality, but not a change that would trigger a refund.
        if (snapshotZone == null || snapshotZone.isBlank()) {
            return matchesZone(start, end, currentZone, remoteStart, remoteEnd)
                    || matchesZone(start, end, ZoneOffset.UTC, remoteStart, remoteEnd)
                    || matchesZone(start, end, DateTimeFormats.APP_ZONE, remoteStart, remoteEnd)
                    ? Comparison.MATCH : Comparison.UNVERIFIED;
        }
        ZoneId zone = zoneOrNull(snapshotZone);
        if (zone == null || epoch(start, zone) >= epoch(end, zone)) {
            return Comparison.UNVERIFIED;
        }
        if (matchesZone(start, end, zone, remoteStart, remoteEnd)) {
            return Comparison.MATCH;
        }
        // Older writers defaulted an unlabelled row to UTC. A conflicting label on
        // identical wall times is not enough evidence to refund a captured payment.
        if (zoneOrNull(current.getCurrentPeriodTimeZone()) == null
                && start.equals(current.getCurrentPeriodStart()) && end.equals(current.getCurrentPeriodEnd())) {
            return Comparison.UNVERIFIED;
        }
        return Comparison.CHANGED;
    }

    private static boolean matchesZone(
            LocalDateTime start, LocalDateTime end, ZoneId zone,
            long expectedStartEpoch, long expectedEndEpoch) {
        return epoch(start, zone) == expectedStartEpoch && epoch(end, zone) == expectedEndEpoch;
    }
}
