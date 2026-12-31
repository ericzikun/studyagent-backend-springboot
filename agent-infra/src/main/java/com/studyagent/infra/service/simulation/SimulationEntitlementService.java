package com.studyagent.infra.service.simulation;

import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.service.domain.billing.BillingDomainService;
import com.studyagent.service.domain.billing.BillingPlan;
import com.studyagent.service.domain.billing.SubscriptionResult;
import com.studyagent.service.domain.billing.PaymentRecoveryAccess;
import com.studyagent.service.domain.billing.PaymentRecoveryAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneId;
import com.studyagent.infra.service.billing.AnnualQuotaWindow;
import com.studyagent.infra.service.billing.RecoveryTestClockSupport;

/**
 * Resolves whether a user may create a Simulation Lab and how many labs the
 * current membership period still allows.
 *
 * <p>Order matters: admin/membership/pass take precedence over the one-time
 * free trial. Membership uses the plan's assignment quota as its per-period
 * count; usage is counted from successful SIMULATION sessions, so failed runs
 * do not consume a slot. The free trial itself is tracked by
 * {@link SimulationTrialGrantService} so historical labs do not consume the
 * post-launch regrant.
 */
@Service
@RequiredArgsConstructor
public class SimulationEntitlementService {

    public static final String ENTITLEMENT_ADMIN = "admin";
    public static final String ENTITLEMENT_PASS = "pass";
    public static final String ENTITLEMENT_MEMBERSHIP = "membership";
    public static final String ENTITLEMENT_FREE_TRIAL = "free_trial";
    public static final String ENTITLEMENT_FREE_TRIAL_USED = "free_trial_used";

    private final BillingDomainService billingDomainService;
    private final SimulationPassService simulationPassService;
    private final SimulationTrialGrantService simulationTrialGrantService;
    public static final String ENTITLEMENT_PAYMENT_RECOVERY = "payment_recovery";

    private final PaymentRecoveryAccessService paymentRecoveryAccessService;
    private final JdbcTemplate jdbcTemplate;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RecoveryTestClockSupport testClock;

    public record Entitlement(
            boolean canCreate,
            boolean previewLocked,
            String entitlement,
            boolean unlimited,
            Long limit,
            long used,
            Long remaining,
            LocalDateTime periodStart,
            LocalDateTime periodEnd,
            boolean freeTrialAvailable,
            boolean freeTrialUsed,
            boolean membershipIncluded,
            boolean admin,
            boolean passActive,
            LocalDateTime passExpiresAt,
            boolean purchasable) {
    }

    public Entitlement resolve(String clerkUserId) {
        var subscription = billingDomainService.getCurrentSubscription(clerkUserId);
        boolean member = subscription != null && subscription.getPlanCode() != null
                && (billingDomainService.isPaidMember(clerkUserId)
                    || Boolean.TRUE.equals(subscription.getCanConsumePaidEntitlements()));
        simulationTrialGrantService.ensureGrant(clerkUserId);
        SimulationPassService.Access passAccess =
                simulationPassService.access(clerkUserId, member);
        boolean passActive = simulationPassService.hasActivePass(clerkUserId);

        if (passAccess.admin()) {
            return new Entitlement(true, false, ENTITLEMENT_ADMIN, true,
                    null, 0, null, null, null,
                    false, true, false, true, false, null, passAccess.purchasable());
        }
        // Payment recovery outranks membership and pass: paid access stays locked
        // until the outstanding invoice is settled, and no new pass may be sold.
        PaymentRecoveryAccess recovery = paymentRecoveryAccessService == null ? null
                : paymentRecoveryAccessService.resolve(clerkUserId, subscription == null ? null : subscription.getStripeSubscriptionId());
        if (recovery != null && recovery.locked()) {
            return new Entitlement(false, true, ENTITLEMENT_PAYMENT_RECOVERY, false,
                    0L, 0L, 0L, null, null,
                    false, false, false, false, passActive, passAccess.expiresAt(), false);
        }
        // Membership supersedes a legacy pass: a pass-exhausted user who buys a
        // membership must unlock immediately, without waiting for the pass to expire.
        if (member) {
            BillingPlan plan = billingDomainService.getEffectivePlanOrFree(clerkUserId);
            long limit = plan == null || plan.getAssignmentQuota() == null
                    ? 0L : Math.max(0L, plan.getAssignmentQuota());
            var window = membershipWindow(clerkUserId, subscription, plan, recovery);
            if (window != null) {
                // VerlaTurnOrchestrator writes session.created_at with LocalDateTime.now().
                long used = countSucceeded(clerkUserId, inCalendar(window.start(), ZoneId.systemDefault()),
                        inCalendar(window.end(), ZoneId.systemDefault()));
                long remaining = Math.max(0L, limit - used);
                return new Entitlement(remaining > 0, false, ENTITLEMENT_MEMBERSHIP, false,
                        limit, used, remaining, window.start(), window.end(),
                        false, false, true, false, false, null, false);
            }
            // A stale active row cannot reopen either an expired allowance or a free trial.
            if (!passActive) return new Entitlement(false, true, ENTITLEMENT_MEMBERSHIP, false,
                    0L, 0L, 0L, null, null, false, false, false, false, false, null, false);
        }
        if (passActive) {
            LocalDateTime passEnd = passAccess.expiresAt();
            LocalDateTime passStart = simulationPassService.activePassStartedAt(clerkUserId);
            if (passStart == null) {
                passStart = passEnd.minusDays(7);
            }
            long limit = SimulationPassService.PASS_MAX_GENERATIONS;
            long used = countSucceeded(clerkUserId, passStart, passEnd);
            long remaining = Math.max(0L, limit - used);
            return new Entitlement(remaining > 0, false, ENTITLEMENT_PASS, false,
                    limit, used, remaining, passStart, passEnd,
                    false, false, false, false, true, passEnd,
                    passAccess.purchasable());
        }

        boolean everGenerated = simulationTrialGrantService.isUsed(clerkUserId);
        if (everGenerated) {
            return new Entitlement(false, true, ENTITLEMENT_FREE_TRIAL_USED, false,
                    1L, 1L, 0L, null, null,
                    false, true, false, false, false, null, passAccess.purchasable());
        }
        return new Entitlement(true, false, ENTITLEMENT_FREE_TRIAL, false,
                1L, 0L, 1L, null, null,
                true, false, false, false, false, null, passAccess.purchasable());
    }

    private record MembershipWindow(LocalDateTime start, LocalDateTime end) {}

    private MembershipWindow membershipWindow(String user, SubscriptionResult subscription,
                                               BillingPlan plan, PaymentRecoveryAccess recovery) {
        var observed = testClock == null ? null : testClock.localTime(user, subscription.getStripeSubscriptionId(),
                subscription.getStripeCustomerId());
        var now = observed == null ? DateTimeFormats.now() : DateTimeFormats.fromInstant(observed);
        boolean recovered = recovery != null && recovery.paidCycleValid();
        var paidStart = recovered ? DateTimeFormats.fromInstant(recovery.paidPeriodStart()) : subscription.getCurrentPeriodStart();
        var paidEnd = recovered ? DateTimeFormats.fromInstant(recovery.paidPeriodEnd()) : subscription.getCurrentPeriodEnd();
        if (paidStart != null && now.isBefore(paidStart) || paidEnd != null && !now.isBefore(paidEnd)) return null;
        var start = recovered ? paidStart : firstNonNull(subscription.getQuotaPeriodStart(), paidStart);
        var end = recovered ? paidEnd : firstNonNull(subscription.getQuotaPeriodEnd(), paidEnd);
        if (start == null) {
            if (subscription.getStripeSubscriptionId() != null) return null;
            start = now.toLocalDate().withDayOfMonth(1).atStartOfDay();
        }
        if (end == null) end = start.plusMonths(1);
        if (paidEnd != null && plan != null && "year".equals(plan.getBillingInterval())) {
            // Simulation may be the first use of a paid month. Do not require
            // a task balance refresh before counting that month's successful labs.
            try {
                var calendar = recovered ? java.time.ZoneOffset.UTC : subscription.getQuotaCalendarZone();
                if (calendar == null) calendar = DateTimeFormats.APP_ZONE;
                var window = AnnualQuotaWindow.at(inCalendar(start, calendar), inCalendar(paidEnd, calendar),
                        inCalendar(now, calendar), paidStart == null ? null : inCalendar(paidStart, calendar), calendar);
                if (window == null) return null;
                start = DateTimeFormats.fromInstant(window.start().atZone(calendar).toInstant());
                end = DateTimeFormats.fromInstant(window.end().atZone(calendar).toInstant());
            } catch (java.time.DateTimeException unknownCalendar) {
                return null;
            }
        }
        if (paidStart != null && start.isBefore(paidStart)) start = paidStart;
        if (paidEnd != null && end.isAfter(paidEnd)) end = paidEnd;
        return now.isBefore(start) || !now.isBefore(end) ? null : new MembershipWindow(start, end);
    }

    private static LocalDateTime inCalendar(LocalDateTime appTime, ZoneId calendar) {
        return appTime.atZone(DateTimeFormats.APP_ZONE).withZoneSameInstant(calendar).toLocalDateTime();
    }

    private long countSucceeded(String clerkUserId, LocalDateTime start, LocalDateTime end) {
        StringBuilder sql = new StringBuilder(
                "SELECT COUNT(*) FROM verla_sessions s "
                        + "INNER JOIN verla_conversations c ON c.id = s.conversation_id "
                        + "WHERE c.user_id = ? AND c.status <> 'deleted' "
                        + "AND s.kind = 'SIMULATION' AND s.status = 'SUCCEEDED'");
        if (start != null) {
            sql.append(" AND s.created_at >= ?");
        }
        if (end != null) {
            sql.append(" AND s.created_at < ?");
        }
        Long count;
        if (start != null && end != null) {
            count = jdbcTemplate.queryForObject(sql.toString(), Long.class, clerkUserId, start, end);
        } else if (start != null) {
            count = jdbcTemplate.queryForObject(sql.toString(), Long.class, clerkUserId, start);
        } else {
            count = jdbcTemplate.queryForObject(sql.toString(), Long.class, clerkUserId);
        }
        return count == null ? 0L : count;
    }

    private static LocalDateTime firstNonNull(LocalDateTime first, LocalDateTime second) {
        return first != null ? first : second;
    }
}
