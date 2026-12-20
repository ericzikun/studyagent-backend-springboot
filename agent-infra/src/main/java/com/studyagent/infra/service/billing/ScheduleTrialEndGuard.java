package com.studyagent.infra.service.billing;

import java.util.Locale;

/**
 * Pure rules for carrying a paid trial-end guarantee across subscription-schedule rewrites.
 *
 * <p>Stripe represents a paid period extended beyond the regular cycle with {@code trial_end}.
 * Rebuilding a schedule without that timestamp makes Stripe end the technical trial at the
 * rewrite moment and bill the period early. The rules below only preserve a trial end that is
 * still in the future and lies inside the phase it belongs to; ended historical trials are never
 * revived and missing/unverifiable state is a conflict.</p>
 */
final class ScheduleTrialEndGuard {
    private ScheduleTrialEndGuard() {
    }

    record Resolution(Long preservedTrialEnd, String conflictReason) {
        boolean conflict() {
            return conflictReason != null;
        }

        static Resolution preserve(Long trialEnd) {
            return new Resolution(trialEnd, null);
        }

        static Resolution none() {
            return new Resolution(null, null);
        }

        static Resolution conflict(String reason) {
            return new Resolution(null, reason);
        }
    }

    static Resolution resolve(
            long nowEpoch,
            String subscriptionStatus,
            Long subscriptionTrialEnd,
            Long phaseStart,
            Long phaseEnd,
            Long phaseTrialEnd) {
        if (phaseStart == null || phaseEnd == null || phaseStart >= phaseEnd) {
            return Resolution.conflict("phase_bounds_invalid");
        }
        String status = subscriptionStatus == null ? "" : subscriptionStatus.trim().toLowerCase(Locale.ROOT);
        boolean trialing = "trialing".equals(status);

        if (phaseTrialEnd != null && subscriptionTrialEnd != null
                && !phaseTrialEnd.equals(subscriptionTrialEnd)) {
            return Resolution.conflict("phase_trial_end_mismatch");
        }

        if (subscriptionTrialEnd == null && phaseTrialEnd != null) {
            if (phaseTrialEnd <= nowEpoch) {
                // A historical trial already converted; Stripe no longer carries it on the subscription.
                return trialing ? Resolution.conflict("trialing_without_trial_end") : Resolution.none();
            }
            return Resolution.conflict("phase_trial_end_without_subscription_trial");
        }

        Long candidate = subscriptionTrialEnd != null ? subscriptionTrialEnd : phaseTrialEnd;
        if (candidate == null) {
            return trialing
                    ? Resolution.conflict("trialing_without_trial_end")
                    : Resolution.none();
        }
        if (candidate <= nowEpoch) {
            return trialing
                    ? Resolution.conflict("trialing_trial_end_expired")
                    : Resolution.none();
        }
        if (!(phaseStart < candidate && candidate <= phaseEnd)) {
            return Resolution.conflict("trial_end_outside_phase");
        }
        return Resolution.preserve(candidate);
    }

    static Resolution resolveExistingPhase(
            long nowEpoch,
            Long phaseStart,
            Long phaseEnd,
            Long phaseTrialEnd) {
        if (phaseTrialEnd == null) {
            return Resolution.none();
        }
        if (phaseStart == null || (phaseEnd != null && phaseStart >= phaseEnd)) {
            return Resolution.conflict("phase_bounds_invalid");
        }
        if (phaseTrialEnd <= nowEpoch) {
            if (phaseStart > nowEpoch) {
                return Resolution.conflict("future_phase_trial_end_invalid");
            }
            return Resolution.none();
        }
        if (!(phaseStart < phaseTrialEnd && (phaseEnd == null || phaseTrialEnd <= phaseEnd))) {
            return Resolution.conflict("phase_trial_end_outside_phase");
        }
        return Resolution.preserve(phaseTrialEnd);
    }

    static Resolution truncate(Long preservedTrialEnd, Long truncatedEnd) {
        if (preservedTrialEnd != null && truncatedEnd != null && preservedTrialEnd > truncatedEnd) {
            return Resolution.conflict("trial_end_truncated");
        }
        return Resolution.preserve(preservedTrialEnd);
    }
}
