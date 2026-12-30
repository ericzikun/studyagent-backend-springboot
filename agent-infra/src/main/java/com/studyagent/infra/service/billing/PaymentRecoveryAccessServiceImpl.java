package com.studyagent.infra.service.billing;

import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity;
import com.studyagent.infra.mapper.*;
import com.studyagent.service.domain.billing.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

/** Read-only, local facts only. Never depends on quota, billing coordination or Stripe. */
@Service
public class PaymentRecoveryAccessServiceImpl implements PaymentRecoveryAccessService {
    private static final Set<String> CLOSED = Set.of("EXPIRED", "CANCELED", "SWITCHED");
    private final UserSubscriptionMapper users;
    private final SubscriptionPaymentRecoveryMapper recoveries;
    private final SubscriptionRecoveryActionMapper actions;
    private final SubscriptionRecoveryReplacementMapper replacements;
    private final Clock clock;
    private final PaymentRecoveryProperties config;
    @Autowired(required=false) private RecoveryTestClockSupport testClockSupport;

    @Autowired
    public PaymentRecoveryAccessServiceImpl(UserSubscriptionMapper users, SubscriptionPaymentRecoveryMapper recoveries,
            SubscriptionRecoveryActionMapper actions, SubscriptionRecoveryReplacementMapper replacements, PaymentRecoveryProperties config) {
        this(users,recoveries,actions,replacements,Clock.systemUTC(),config);
    }
    public PaymentRecoveryAccessServiceImpl(UserSubscriptionMapper users, SubscriptionPaymentRecoveryMapper recoveries,
            SubscriptionRecoveryActionMapper actions, SubscriptionRecoveryReplacementMapper replacements) {
        this(users,recoveries,actions,replacements,Clock.systemUTC(),new PaymentRecoveryProperties());
    }
    PaymentRecoveryAccessServiceImpl(UserSubscriptionMapper users, SubscriptionPaymentRecoveryMapper recoveries,
            SubscriptionRecoveryActionMapper actions, SubscriptionRecoveryReplacementMapper replacements, Clock clock) {
        this(users,recoveries,actions,replacements,clock,new PaymentRecoveryProperties());
    }
    PaymentRecoveryAccessServiceImpl(UserSubscriptionMapper users, SubscriptionPaymentRecoveryMapper recoveries,
            SubscriptionRecoveryActionMapper actions, SubscriptionRecoveryReplacementMapper replacements, Clock clock, PaymentRecoveryProperties config) {
        this.users=users;this.recoveries=recoveries;this.actions=actions;this.replacements=replacements;this.clock=clock;this.config=config;
    }
    @Override public PaymentRecoveryAccess resolve(String userId, String subscriptionId) {
        return resolveInternal(userId, subscriptionId, false);
    }
    @Override public PaymentRecoveryAccess resolveForUpdate(String userId, String subscriptionId) {
        return resolveInternal(userId, subscriptionId, true);
    }
    private PaymentRecoveryAccess resolveInternal(String userId, String subscriptionId, boolean currentRead) {
        var user = currentRead ? users.selectByUserForUpdate(userId) : users.selectByUser(userId);
        if (user == null || user.getPaymentRecoveryId() == null || !Objects.equals(user.getStripeSubscriptionId(), subscriptionId))
            return PaymentRecoveryAccess.none();
        var recovery = currentRead ? recoveries.selectForUpdate(user.getPaymentRecoveryId()) : recoveries.selectById(user.getPaymentRecoveryId());
        if (recovery == null || recovery.getOwnerRecoveryId() != null || !userId.equals(recovery.getClerkUserId()))
            return PaymentRecoveryAccess.none();
        boolean sameSubscription = subscriptionId != null && subscriptionId.equals(recovery.getStripeSubscriptionId());
        boolean closed = CLOSED.contains(Objects.toString(recovery.getStatus(), "")) && recovery.getAccountClosedAt() != null;
        // Free may retain a terminal pointer for its result summary; an active different subscription never inherits it.
        if (!sameSubscription && !(subscriptionId == null && closed && "free".equals(user.getTier())))
            return PaymentRecoveryAccess.none();
        Instant start = instant(recovery.getEntitlementStartAt()), end = instant(recovery.getEntitlementEndAt());
        Instant now=clock.instant();
        boolean registeredClock=recovery.getContractSnapshot()!=null&&recovery.getContractSnapshot().contains("registered_test_clock_controlled_operation");
        Instant testNow=null;
        try{if(testClockSupport!=null)testNow=testClockSupport.localTime(userId,recovery.getStripeSubscriptionId(),user.getStripeCustomerId());}
        catch(IllegalStateException unavailable){if(!registeredClock)throw unavailable;}
        boolean timeUnavailable=registeredClock&&testNow==null;
        if(testNow!=null)now=testNow;
        var selected = selectedInvoice(recoveries, recovery, currentRead);
        boolean financialHold = "OPEN".equals(selected.getDisputeState()) || "LOST".equals(selected.getDisputeState()) || "FULL".equals(selected.getRefundState());
        boolean paid = !timeUnavailable && !financialHold && sameSubscription && "PAID".equals(recovery.getStatus()) && "GRANTED".equals(recovery.getGrantState())
                && start != null && end != null && !now.isBefore(start) && now.isBefore(end);
        boolean locked = sameSubscription && !closed && !paid && !"PAID".equals(recovery.getStatus());
        // Confirmed paid facts awaiting a grant are held, not eligible for another payment.
        if (sameSubscription && "PAID".equals(recovery.getStatus()) && (!"GRANTED".equals(recovery.getGrantState()) || financialHold)) locked = true;
        // Unknown TEST time holds consumption without changing paid facts or guessing expiry from wall time.
        if(timeUnavailable&&sameSubscription&&!closed)locked=true;
        var replacement = replacements.selectActive(recovery.getStripeSubscriptionId());
        var summary = new PaymentRecoverySummary(String.valueOf(recovery.getId()), recovery.getStatus(), locked,
                recovery.getDisplayTier(), recovery.getPlanCode(), selected.getAmountDueMinor(), selected.getAmountPaidMinor(),
                selected.getAmountRemainingMinor(), selected.getCurrency(), recovery.getFirstFailedAt(), recovery.getDeadlineAt(),
                timeUnavailable?null:nextRetry(recovery, replacement != null), timeUnavailable?List.of():allowedActions(recovery,locked,replacement!=null,now), recovery.getAnchorSyncState(), recovery.getReviewState(),
                replacement == null ? null : new PaymentRecoverySummary.Replacement(replacement.getOrderNo(), replacement.getState(), replacement.getExpiresAt()),
                selected.getStripeInvoiceStatus(), cancellationPending(recovery, user.getCancelAtPeriodEnd()));
        return new PaymentRecoveryAccess(locked, paid, paid||timeUnavailable ? start : null, paid||timeUnavailable ? end : null, summary);
    }
    private boolean cancellationPending(SubscriptionPaymentRecoveryEntity root, Boolean canceled) {
        boolean paid = "PAID".equals(root.getStatus());
        if (!paid && !Set.of("OPEN_MANUAL", "OPEN_AUTO", "REVIEW").contains(Objects.toString(root.getStatus(), ""))) return false;
        if (!paid && Boolean.TRUE.equals(canceled) && !"ACTIVE".equals(root.getProtectionState())) return true;
        if (root.getContractSnapshot() == null || !root.getContractSnapshot().contains("cancellation_intent")) return false;
        var intent = com.google.gson.JsonParser.parseString(root.getContractSnapshot()).getAsJsonObject()
                .getAsJsonObject("cancellation_intent");
        if (intent == null || !intent.has("requested") || !intent.get("requested").getAsBoolean()) return false;
        if (intent.has("read_conflict")) return true;
        var action = SubscriptionPaymentRecoveryService.verifiedCancellationAction(actions, root, intent);
        return action == null || !"SUCCEEDED".equals(action.getStatus()) || !Boolean.TRUE.equals(canceled);
    }

    static SubscriptionPaymentRecoveryEntity selectedInvoice(SubscriptionPaymentRecoveryMapper recoveries,
            SubscriptionPaymentRecoveryEntity root, boolean currentRead) {
        if (root.getEntitlementInvoiceId() == null || root.getEntitlementInvoiceId().equals(root.getStripeInvoiceId())) return root;
        var selected = currentRead ? recoveries.selectByInvoiceForUpdate(root.getEntitlementInvoiceId()) : recoveries.selectByInvoice(root.getEntitlementInvoiceId());
        if (selected == null || !root.getId().equals(selected.getOwnerRecoveryId())
                || !Objects.equals(root.getClerkUserId(), selected.getClerkUserId())
                || !Objects.equals(root.getStripeSubscriptionId(), selected.getStripeSubscriptionId()))
            throw new IllegalStateException("RECOVERY_ENTITLEMENT_SOURCE_MISMATCH:" + root.getId());
        return selected;
    }
    private List<String> allowedActions(SubscriptionPaymentRecoveryEntity r,boolean locked,boolean replacement,Instant now) {
        if(!locked || !Set.of("OPEN_AUTO","OPEN_MANUAL","CLOSING","REVIEW").contains(Objects.toString(r.getStatus(),"")))return List.of();
        List<String> result=new ArrayList<>();
        boolean protectedWindow="ACTIVE".equals(r.getProtectionState());
        boolean unknownPayment=actions.selectByRecovery(r.getId()).stream().anyMatch(a->Set.of("RETRY_PAY","CREATE_CHECKOUT").contains(a.getActionType()) && Set.of("DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus()));
        boolean open=Set.of("OPEN_AUTO","OPEN_MANUAL").contains(r.getStatus()) && r.getDeadlineAt()!=null && now.isBefore(instant(r.getDeadlineAt()));
        boolean cleanReview=r.getReviewState()==null||Set.of("NONE","RESOLVED").contains(r.getReviewState());
        if(protectedWindow && open && cleanReview && !replacement && !unknownPayment && r.getAmountPaidMinor()!=null && r.getAmountPaidMinor()==0 && r.getAmountRemainingMinor()!=null && r.getAmountRemainingMinor()>0){
            if("open".equals(r.getStripeInvoiceStatus()))result.add("pay_open_invoice");
            result.add("buy_replacement");
        }
        if(protectedWindow && config.getPortalMethodOnlyConfigurationId()!=null && !config.getPortalMethodOnlyConfigurationId().isBlank())result.add("update_payment_method");
        return result;
    }
    private LocalDateTime nextRetry(SubscriptionPaymentRecoveryEntity recovery, boolean paused) {
        if (!config.isAutomaticPayEnabled() || paused || !"OPEN_AUTO".equals(recovery.getStatus()) || !"ACTIVE".equals(recovery.getProtectionState())) return null;
        var history=actions.selectByRecovery(recovery.getId());
        if(history.stream().anyMatch(a -> "RETRY_PAY".equals(a.getActionType()) && Set.of("DISPATCHING","UNKNOWN","REVIEW").contains(a.getStatus())
                || "UPDATE_METHOD".equals(a.getActionType()) && Set.of("READY","DISPATCHING","UNKNOWN","REVIEW","FAILED").contains(a.getStatus())))return null;
        return history.stream()
                .filter(a -> "RETRY_PAY".equals(a.getActionType()) && "READY".equals(a.getStatus()))
                .map(a -> a.getScheduledAt()).filter(Objects::nonNull)
                .filter(time -> instant(time).isAfter(clock.instant()))
                .filter(time -> recovery.getDeadlineAt() != null && time.isBefore(recovery.getDeadlineAt()))
                .min(LocalDateTime::compareTo).orElse(null);
    }
    private static Instant instant(LocalDateTime value) {
        return value == null ? null : value.atZone(DateTimeFormats.APP_ZONE).toInstant();
    }
}
