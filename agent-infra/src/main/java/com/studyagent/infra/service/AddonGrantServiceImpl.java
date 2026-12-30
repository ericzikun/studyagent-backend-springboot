package com.studyagent.infra.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.google.gson.Gson;
import com.stripe.Stripe;
import com.stripe.exception.StripeException;
import com.stripe.model.Subscription;
import com.stripe.model.testhelpers.TestClock;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.AddonPackageDefEntity;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.entity.UserAddonGrantEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.AddonPackageDefMapper;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.UserAddonGrantMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.service.domain.quota.AddonGrantService;
import com.studyagent.service.domain.quota.AddonGrantSnapshot;
import com.studyagent.service.domain.billing.BillingEntitlementPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class AddonGrantServiceImpl implements AddonGrantService {
    private static final Gson GSON = new Gson();
    private static final String LEDGER_TYPE_ADDON_GRANT = "addon_grant";
    private static final String LEDGER_TYPE_ADDON_EXPIRED = "addon_expired";
    private static final String LEDGER_TYPE_ADDON_PAUSE = "addon_pause";
    private static final String LEDGER_TYPE_ADDON_RESUME = "addon_resume";
    private static final String LEDGER_TYPE_ADDON_REFUND = "addon_refund_adjustment";
    private static final String LEDGER_TYPE_ADDON_DISPUTE_FREEZE = "addon_dispute_freeze";
    private static final String LEDGER_TYPE_ADDON_DISPUTE_RESTORE = "addon_dispute_restore";

    private final AddonPackageDefMapper addonPackageDefMapper;
    private final UserAddonGrantMapper userAddonGrantMapper;
    private final QuotaLedgerMapper quotaLedgerMapper;
    private final UserSubscriptionMapper userSubscriptionMapper;

    @Autowired
    private RechargeOrderMapper rechargeOrderMapper;

    @Autowired
    private QuotaGrantAnalyticsPublisher quotaGrantAnalyticsPublisher;

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void grantFromPaidCheckout(
            String clerkUserId,
            String addonCode,
            String stripeSessionId,
            String paymentIntentId,
            Instant paidAt) {
        UserAddonGrantEntity existing = userAddonGrantMapper.selectOne(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getStripeSessionId, stripeSessionId)
                        .last("LIMIT 1"));
        if (existing != null) {
            return;
        }

        AddonPackageDefEntity addon = addonPackageDefMapper.selectOne(
                new LambdaQueryWrapper<AddonPackageDefEntity>()
                        .eq(AddonPackageDefEntity::getAddonCode, addonCode)
                        .eq(AddonPackageDefEntity::getIsActive, true)
                        .last("LIMIT 1"));
        if (addon == null) {
            throw new IllegalArgumentException("Unknown active addon code: " + addonCode);
        }

        insertGrantFromSnapshot(
                clerkUserId,
                new AddonGrantSnapshot(
                        null,
                        addonCode,
                        addon.getFeatureCode(),
                        defaultLong(addon.getQuotaAmount()),
                        Math.max(1, defaultInt(addon.getValidityMonths(), 2))),
                stripeSessionId,
                paymentIntentId,
                paidAt);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void grantFromPaidCheckout(
            String clerkUserId,
            AddonGrantSnapshot snapshot,
            String stripeSessionId,
            String paymentIntentId,
            Instant paidAt) {
        UserAddonGrantEntity existing = userAddonGrantMapper.selectOne(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getStripeSessionId, stripeSessionId)
                        .last("LIMIT 1"));
        if (existing != null) {
            return;
        }
        if (snapshot == null
                || snapshot.addonCode() == null
                || snapshot.featureCode() == null
                || snapshot.quotaAmount() <= 0
                || snapshot.validityMonths() <= 0) {
            throw new IllegalArgumentException("Invalid add-on order snapshot");
        }

        insertGrantFromSnapshot(clerkUserId, snapshot, stripeSessionId, paymentIntentId, paidAt);
    }

    private void insertGrantFromSnapshot(
            String clerkUserId,
            AddonGrantSnapshot snapshot,
            String stripeSessionId,
            String paymentIntentId,
            Instant paidAt) {

        LocalDateTime purchaseTime = DateTimeFormats.fromInstant(paidAt);
        UserAddonGrantEntity grant = new UserAddonGrantEntity();
        grant.setClerkUserId(clerkUserId);
        grant.setFeatureCode(snapshot.featureCode());
        grant.setGrantType("addon");
        grant.setAddonCode(snapshot.addonCode());
        grant.setStatus("active");
        grant.setInitialAmount(snapshot.quotaAmount());
        grant.setRemainingAmount(snapshot.quotaAmount());
        grant.setStripeSessionId(stripeSessionId);
        grant.setStripePaymentIntentId(paymentIntentId);
        grant.setSourceOrderId(snapshot.sourceOrderId());
        grant.setPurchasedAt(purchaseTime);
        grant.setExpiresAt(purchaseTime.plusMonths(snapshot.validityMonths()));
        grant.setVersion(0);
        grant.setCreatedAt(DateTimeFormats.now());
        grant.setUpdatedAt(DateTimeFormats.now());
        userAddonGrantMapper.insert(grant);

        QuotaLedgerEntity ledger = new QuotaLedgerEntity();
        ledger.setLedgerNo(generateLedgerNo());
        ledger.setClerkUserId(clerkUserId);
        ledger.setFeatureCode(snapshot.featureCode());
        ledger.setLedgerType(LEDGER_TYPE_ADDON_GRANT);
        ledger.setAmount(snapshot.quotaAmount());
        ledger.setSourceType("checkout");
        ledger.setSourceId(stripeSessionId);
        ledger.setIdempotencyKey("checkout:" + stripeSessionId + ":addon");
        ledger.setAddonBalanceAfter(sumActiveAddonBalance(clerkUserId, snapshot.featureCode(), DateTimeFormats.now()));
        ledger.setBizContext(GSON.toJson(Map.of(
                "addon_code", snapshot.addonCode(),
                "stripe_session_id", stripeSessionId,
                "stripe_payment_intent_id", paymentIntentId == null ? "" : paymentIntentId
        )));
        ledger.setCreatedAt(DateTimeFormats.now());
        quotaLedgerMapper.insert(ledger);
        long grantAmount = snapshot.quotaAmount();
        if (quotaGrantAnalyticsPublisher != null && grantAmount > 0) {
            quotaGrantAnalyticsPublisher.publishAfterCommit(new QuotaGrantAnalyticsEvent(
                    clerkUserId,
                    "addon",
                    snapshot.featureCode(),
                    grantAmount,
                    null,
                    snapshot.addonCode(),
                    "checkout",
                    stripeSessionId,
                    "checkout:" + stripeSessionId + ":addon",
                    purchaseTime,
                    grant.getExpiresAt()));
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void expireEligible(String clerkUserId, String featureCode, String trigger) {
        if (clerkUserId == null || clerkUserId.isBlank()
                || featureCode == null || featureCode.isBlank()) {
            return;
        }
        LocalDateTime now = resolveNow(clerkUserId, DateTimeFormats.now());
        List<UserAddonGrantEntity> grants = userAddonGrantMapper.selectList(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getClerkUserId, clerkUserId)
                        .eq(UserAddonGrantEntity::getFeatureCode, featureCode)
                        .eq(UserAddonGrantEntity::getGrantType, "addon")
                        // A paused grant is unusable even after its date passes.
                        // Only its owning resume operation may clear that hold.
                        .eq(UserAddonGrantEntity::getStatus, "active")
                        .le(UserAddonGrantEntity::getExpiresAt, now)
                        .gt(UserAddonGrantEntity::getRemainingAmount, 0)
                        .orderByAsc(UserAddonGrantEntity::getExpiresAt)
                        .orderByAsc(UserAddonGrantEntity::getId));
        for (UserAddonGrantEntity grant : grants) {
            expireGrantIfNeeded(grant, now, trigger);
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void pauseAll(String clerkUserId, String subscriptionId, String idempotencyKey) {
        if (hasLedger(LEDGER_TYPE_ADDON_PAUSE, idempotencyKey)) {
            return;
        }
        pauseAllAt(clerkUserId, subscriptionId, idempotencyKey,
                resolveNow(clerkUserId, DateTimeFormats.now()).atZone(DateTimeFormats.APP_ZONE).toInstant());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void pauseAllAt(String clerkUserId, String subscriptionId, String idempotencyKey, Instant businessNow) {
        if (businessNow == null) throw new IllegalStateException("RECOVERY_BUSINESS_TIME_MISSING");
        LocalDateTime now = DateTimeFormats.fromInstant(businessNow);
        if (hasLedger(LEDGER_TYPE_ADDON_PAUSE, idempotencyKey)) {
            return;
        }
        boolean disputed = idempotencyKey.startsWith("dispute:") || idempotencyKey.startsWith("recovery:dispute:");
        // A separate grant dispute can otherwise hide an active grant from the
        // membership pause, then leave it silently frozen after the two wins.
        boolean overlap = disputed && userAddonGrantMapper.selectCount(new LambdaQueryWrapper<UserAddonGrantEntity>()
                .eq(UserAddonGrantEntity::getClerkUserId, clerkUserId)
                .eq(UserAddonGrantEntity::getGrantType, "addon")
                .eq(UserAddonGrantEntity::getStatus, "disputed")) > 0;
        var paused = new java.util.LinkedHashMap<String,Integer>();
        List<UserAddonGrantEntity> grants = userAddonGrantMapper.selectList(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getClerkUserId, clerkUserId)
                        .eq(UserAddonGrantEntity::getGrantType, "addon")
                        .eq(UserAddonGrantEntity::getStatus, "active")
                        .gt(UserAddonGrantEntity::getRemainingAmount, 0));
        for (UserAddonGrantEntity grant : grants) {
            if (grant.getExpiresAt() != null && !grant.getExpiresAt().isAfter(now)) {
                expireGrantIfNeeded(grant, now, "subscription_pause");
            } else {
                grant.setStatus("paused");
                grant.setPausedAt(now);
                grant.setUpdatedAt(now);
                updateGrantOrThrow(grant, "pause add-on grants");
                if (disputed) paused.put(grant.getId().toString(), grant.getVersion());
            }
        }
        insertLifecycleLedger(clerkUserId, subscriptionId, idempotencyKey, LEDGER_TYPE_ADDON_PAUSE, now,
                disputed ? GSON.toJson(Map.of("paused_grants",paused,"overlap",overlap)) : null);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void resumeEligible(String clerkUserId, String subscriptionId, String idempotencyKey) {
        if (hasLedger(LEDGER_TYPE_ADDON_RESUME, idempotencyKey)) {
            return;
        }
        resumeEligibleAt(clerkUserId, subscriptionId, idempotencyKey,
                resolveNow(clerkUserId, DateTimeFormats.now()).atZone(DateTimeFormats.APP_ZONE).toInstant());
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void resumeEligibleAt(String clerkUserId, String subscriptionId, String idempotencyKey, Instant businessNow) {
        if (businessNow == null) throw new IllegalStateException("RECOVERY_BUSINESS_TIME_MISSING");
        LocalDateTime now = DateTimeFormats.fromInstant(businessNow);
        if (hasLedger(LEDGER_TYPE_ADDON_RESUME, idempotencyKey)) {
            return;
        }
        var paused = disputePause(clerkUserId, subscriptionId, idempotencyKey);
        int matched = 0;
        List<UserAddonGrantEntity> grants = userAddonGrantMapper.selectList(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getClerkUserId, clerkUserId)
                        .eq(UserAddonGrantEntity::getGrantType, "addon")
                        .eq(UserAddonGrantEntity::getStatus, "paused")
                        .and(q -> q.gt(UserAddonGrantEntity::getRemainingAmount, 0)
                                .or().le(UserAddonGrantEntity::getExpiresAt, now)));
        for (UserAddonGrantEntity grant : grants) {
            if (paused != null) {
                String id = grant.getId().toString();
                if (!paused.has(id)) continue;
                matched++;
                if (!new com.google.gson.JsonPrimitive(grant.getVersion()).equals(paused.get(id)))
                    throw new DisputeReviewRequiredException();
            }
            if (grant.getExpiresAt() != null && !grant.getExpiresAt().isAfter(now)) {
                expireGrantIfNeeded(grant, now, "subscription_resume");
            } else {
                grant.setStatus("active");
                grant.setPausedAt(null);
                grant.setUpdatedAt(now);
                resumeGrantOrThrow(grant, now);
            }
        }
        // A missing grant may be frozen independently or its balance may have
        // changed. Roll back the entire restoration until ownership is reviewed.
        if (paused != null && matched != paused.size()) throw new DisputeReviewRequiredException();
        insertLifecycleLedger(clerkUserId, subscriptionId, idempotencyKey, LEDGER_TYPE_ADDON_RESUME, now, null);
    }

    // A dispute win is not a new membership purchase. Resume only the exact grant
    // versions paused by this dispute, not a different hold on the same account.
    private com.google.gson.JsonObject disputePause(String user, String subscription, String key) {
        String pause;
        if (key.startsWith("dispute:") && key.endsWith(":resume-addons")) {
            pause = key.substring(0,key.length()-":resume-addons".length()) + ":pause-addons";
        } else if (key.startsWith("recovery:dispute-won:")) {
            pause = "recovery:dispute:" + key.substring("recovery:dispute-won:".length());
        } else return null;
        var entries = quotaLedgerMapper.selectList(new LambdaQueryWrapper<QuotaLedgerEntity>()
                .eq(QuotaLedgerEntity::getIdempotencyKey,pause).last("LIMIT 2 FOR UPDATE"));
        if (entries.size()!=1) throw new DisputeReviewRequiredException();
        var entry=entries.get(0);
        if (!user.equals(entry.getClerkUserId()) || !subscription.equals(entry.getSubscriptionId())
                || !pause.equals(entry.getIdempotencyKey()) || !LEDGER_TYPE_ADDON_PAUSE.equals(entry.getLedgerType())
                || entry.getBizContext()==null) throw new DisputeReviewRequiredException();
        try {
            var context = com.google.gson.JsonParser.parseString(entry.getBizContext()).getAsJsonObject();
            if (new com.google.gson.JsonPrimitive(false).equals(context.get("overlap"))
                    && context.has("paused_grants") && context.get("paused_grants").isJsonObject())
                return context.getAsJsonObject("paused_grants");
        } catch (com.google.gson.JsonParseException | IllegalStateException malformed) {
            throw new DisputeReviewRequiredException();
        }
        throw new DisputeReviewRequiredException();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void adjustForRefund(
            String paymentIntentId,
            String adjustmentId,
            long cumulativeRefundCents,
            long originalPaymentCents) {
        String idempotencyKey = "addon-refund:" + adjustmentId;
        if (hasLedger(LEDGER_TYPE_ADDON_REFUND, idempotencyKey)) {
            return;
        }
        if (paymentIntentId == null || paymentIntentId.isBlank()
                || originalPaymentCents <= 0 || cumulativeRefundCents <= 0) {
            throw new IllegalArgumentException("Invalid add-on refund adjustment");
        }
        UserAddonGrantEntity grant = userAddonGrantMapper.selectOne(
                new LambdaQueryWrapper<UserAddonGrantEntity>()
                        .eq(UserAddonGrantEntity::getStripePaymentIntentId, paymentIntentId)
                        .last("LIMIT 1 FOR UPDATE"));
        if (grant == null) {
            throw new IllegalStateException("Add-on grant not found for refund: " + paymentIntentId);
        }

        long initial = defaultLong(grant.getInitialAmount());
        long cappedRefund = Math.min(cumulativeRefundCents, originalPaymentCents);
        long targetReversed = cappedRefund == originalPaymentCents
                ? initial
                : (initial * cappedRefund) / originalPaymentCents;
        long alreadyReversed = defaultLong(grant.getReversedAmount());
        long delta = Math.max(0L, targetReversed - alreadyReversed);
        if (delta == 0L) {
            return;
        }
        long remaining = defaultLong(grant.getRemainingAmount());
        long withdrawn = Math.min(remaining, delta);
        long debt = defaultLong(grant.getQuotaDebtAmount()) + delta - withdrawn;
        grant.setRemainingAmount(remaining - withdrawn);
        // Returned units still belong to this purchase. Never collect a reversal
        // from a later pack, the membership, or another order for the same SKU.
        if (DeferredAddonReturns.traceable(grant)) {
            for (var child : linkedReturns(grant)) {
                long available = defaultLong(child.getRemainingAmount());
                boolean pending = DeferredAddonReturns.HELD.equals(child.getStatus());
                long offset = Math.min(debt, pending ? defaultLong(child.getInitialAmount()) : available);
                if (cappedRefund == originalPaymentCents) {
                    child.setStatus("refunded");
                    child.setRemainingAmount(0L);
                } else if (pending || offset == 0) {
                    // The eventual release consumes the remaining source debt.
                    continue;
                } else {
                    child.setRemainingAmount(available - offset);
                    if (available == offset) child.setStatus("revoked");
                }
                child.setUpdatedAt(DateTimeFormats.now());
                updateGrantOrThrow(child, "reverse original task compensation");
                debt -= offset;
            }
        }
        grant.setReversedAmount(alreadyReversed + delta);
        grant.setQuotaDebtAmount(debt);
        if (cappedRefund == originalPaymentCents) {
            grant.setStatus("refunded");
        }
        LocalDateTime now = DateTimeFormats.now();
        grant.setUpdatedAt(now);
        updateGrantOrThrow(grant, "apply add-on refund");

        QuotaLedgerEntity ledger = new QuotaLedgerEntity();
        ledger.setLedgerNo(generateLedgerNo());
        ledger.setClerkUserId(grant.getClerkUserId());
        ledger.setFeatureCode(grant.getFeatureCode());
        ledger.setLedgerType(LEDGER_TYPE_ADDON_REFUND);
        ledger.setAmount(-delta);
        ledger.setSourceType("refund");
        ledger.setSourceId(adjustmentId);
        ledger.setIdempotencyKey(idempotencyKey);
        ledger.setAddonBalanceAfter(sumActiveAddonBalance(
                grant.getClerkUserId(), grant.getFeatureCode(), now));
        ledger.setBizContext(GSON.toJson(Map.of(
                "grant_id", grant.getId(),
                "payment_intent_id", paymentIntentId,
                "cumulative_refund_cents", cappedRefund,
                "original_payment_cents", originalPaymentCents,
                "withdrawn_amount", withdrawn,
                "quota_debt_amount", debt)));
        ledger.setCreatedAt(now);
        quotaLedgerMapper.insert(ledger);
    }

    private List<UserAddonGrantEntity> linkedReturns(UserAddonGrantEntity source) {
        return userAddonGrantMapper.selectList(new LambdaQueryWrapper<UserAddonGrantEntity>()
                .eq(UserAddonGrantEntity::getClerkUserId, source.getClerkUserId())
                .eq(UserAddonGrantEntity::getFeatureCode, source.getFeatureCode())
                .isNull(source.getSourceOrderId() == null, UserAddonGrantEntity::getSourceOrderId)
                .eq(source.getSourceOrderId() != null, UserAddonGrantEntity::getSourceOrderId, source.getSourceOrderId())
                .eq(UserAddonGrantEntity::getGrantType, "compensation")
                .likeRight(UserAddonGrantEntity::getMigrationKey, DeferredAddonReturns.PREFIX + source.getId() + ":")
                .orderByAsc(UserAddonGrantEntity::getId).last("FOR UPDATE")).stream()
                // SQL collation can ignore case. Require exact identifiers before touching a child.
                .filter(child -> DeferredAddonReturns.linked(child)
                        && child.getMigrationKey().startsWith(DeferredAddonReturns.PREFIX + source.getId() + ":")
                        && source.getClerkUserId().equals(child.getClerkUserId())
                        && source.getFeatureCode().equals(child.getFeatureCode())
                        && java.util.Objects.equals(source.getSourceOrderId(), child.getSourceOrderId()))
                .toList();
    }

    public static final class DisputeReviewRequiredException extends RuntimeException {
        private DisputeReviewRequiredException() {
            super("Add-on dispute order, grant or freeze evidence is unverified");
        }
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void freezeForDispute(String paymentIntentId, String disputeId) {
        applyDispute(paymentIntentId, disputeId, false);
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void restoreAfterDispute(String paymentIntentId, String disputeId) {
        applyDispute(paymentIntentId, disputeId, true);
    }

    private void applyDispute(String payment, String dispute, boolean restore) {
        if (payment == null || payment.isBlank() || dispute == null || dispute.isBlank()) {
            throw new DisputeReviewRequiredException();
        }
        // Discover the owner without a lock, then follow the webhook's member -> order -> grant order.
        var candidate = disputeOrder(payment, false);
        var member = userSubscriptionMapper.selectByUserForUpdate(candidate.getClerkUserId());
        var order = disputeOrder(payment, true);
        if (!order.getId().equals(candidate.getId()) || !order.getClerkUserId().equals(candidate.getClerkUserId())
                || member == null || !order.getClerkUserId().equals(member.getClerkUserId())) {
            throw new DisputeReviewRequiredException();
        }
        var grants = userAddonGrantMapper.selectList(new LambdaQueryWrapper<UserAddonGrantEntity>()
                .eq(UserAddonGrantEntity::getStripePaymentIntentId, payment).last("LIMIT 2 FOR UPDATE"));
        if (grants.size() != 1) throw new DisputeReviewRequiredException();
        var grant = grants.get(0);
        if (grant.getId() == null || !"addon".equals(grant.getGrantType())
                || !payment.equals(grant.getStripePaymentIntentId())
                || !order.getId().equals(grant.getSourceOrderId())
                || !order.getClerkUserId().equals(grant.getClerkUserId())
                || !order.getStripeSessionId().equals(grant.getStripeSessionId())
                || !order.getFeatureCode().equals(grant.getFeatureCode())
                || !order.getAddonCode().equals(grant.getAddonCode())
                || !order.getQuotaAmount().equals(grant.getInitialAmount())
                || grant.getRemainingAmount() == null || grant.getRemainingAmount() < 0
                || grant.getRemainingAmount() > grant.getInitialAmount()
                || defaultLong(grant.getReversedAmount()) != 0 || defaultLong(grant.getQuotaDebtAmount()) != 0
                || "refunded".equals(grant.getStatus())) throw new DisputeReviewRequiredException();

        String freezeKey = "addon-dispute-freeze:" + dispute;
        String restoreKey = "addon-dispute-restore:" + dispute;
        var binding = Map.of("grant_id", grant.getId(), "order_no", order.getOrderNo(),
                "source_order_id", order.getId(), "payment_intent_id", payment, "session_id", grant.getStripeSessionId());
        var evidence = GSON.toJsonTree(binding);
        boolean frozen = false, restored = false;
        for (var row : quotaLedgerMapper.selectList(new LambdaQueryWrapper<QuotaLedgerEntity>()
                .in(QuotaLedgerEntity::getIdempotencyKey, freezeKey, restoreKey).last("LIMIT 3 FOR UPDATE"))) {
            if (!grant.getClerkUserId().equals(row.getClerkUserId()) || !grant.getFeatureCode().equals(row.getFeatureCode())
                    || !"dispute".equals(row.getSourceType()) || !dispute.equals(row.getSourceId())
                    || !Long.valueOf(0L).equals(row.getAmount()) || row.getBizContext() == null) {
                throw new DisputeReviewRequiredException();
            }
            try {
                if (!evidence.equals(com.google.gson.JsonParser.parseString(row.getBizContext()))) {
                    throw new DisputeReviewRequiredException();
                }
            } catch (com.google.gson.JsonParseException malformed) {
                throw new DisputeReviewRequiredException();
            }
            if (!frozen && freezeKey.equals(row.getIdempotencyKey()) && LEDGER_TYPE_ADDON_DISPUTE_FREEZE.equals(row.getLedgerType())) {
                frozen = true;
            } else if (!restored && restoreKey.equals(row.getIdempotencyKey()) && LEDGER_TYPE_ADDON_DISPUTE_RESTORE.equals(row.getLedgerType())) {
                restored = true;
            } else throw new DisputeReviewRequiredException();
        }
        boolean sameDispute = "disputed".equals(order.getStatus()) && List.of(
                "charge.dispute.created:" + dispute, "charge.dispute.funds_withdrawn:" + dispute,
                "charge.dispute.closed:" + dispute).contains(java.util.Objects.toString(order.getFailureReason(), ""));
        boolean completed = "completed".equals(order.getStatus());
        boolean held = "disputed".equals(grant.getStatus());
        if (restored) {
            if (frozen && !held && (sameDispute || (completed && ("dispute_won:" + dispute).equals(order.getFailureReason())))) return;
            throw new DisputeReviewRequiredException();
        }
        LocalDateTime now = DateTimeFormats.now();
        if (restore) {
            if (!sameDispute || !frozen || !held || !validPreDisputeStatus(grant.getPreDisputeStatus())) {
                throw new DisputeReviewRequiredException();
            }
            String previous = grant.getPreDisputeStatus();
            if ("expired".equals(previous) || (grant.getExpiresAt() != null && !grant.getExpiresAt().isAfter(now))) {
                grant.setStatus("paused".equals(previous) ? "paused" : "expired");
            } else if (grant.getRemainingAmount() == 0) {
                grant.setStatus("depleted");
            } else {
                boolean eligible = BillingEntitlementPolicy.allowsPaidEntitlementConsumption(
                        member.getStatus(), member.getGraceEndAt(), now);
                // A task failure may have returned units to a previously depleted grant during the hold.
                grant.setStatus(eligible && !"paused".equals(previous) ? "active" : "paused");
            }
            grant.setPreDisputeStatus(null);
            grant.setUpdatedAt(now);
            // updateById ignores nulls. Clear the freeze marker in the same versioned write.
            if (userAddonGrantMapper.update(grant, new UpdateWrapper<UserAddonGrantEntity>()
                    .eq("id", grant.getId()).set("pre_dispute_status", null)) != 1) {
                throw new IllegalStateException("Add-on dispute restoration lost the grant lock");
            }
        } else {
            if (frozen && held && (sameDispute || completed)) return;
            if (frozen || !completed || !validPreDisputeStatus(grant.getStatus())
                    || ("dispute_won:" + dispute).equals(order.getFailureReason())) throw new DisputeReviewRequiredException();
            grant.setPreDisputeStatus(grant.getStatus());
            grant.setStatus("disputed");
            grant.setUpdatedAt(now);
            updateGrantOrThrow(grant, "freeze disputed add-on");
        }
        for (var child : linkedReturns(grant)) {
            // A later dispute must hold the unspent compensation too. A win
            // never starts a second thirty-day term.
            if (!restore && "active".equals(child.getStatus())) {
                child.setStatus("disputed");
            } else if (restore && "disputed".equals(child.getStatus())) {
                child.setStatus(child.getExpiresAt() != null && child.getExpiresAt().isAfter(now)
                        ? "active" : "expired");
            } else continue;
            child.setUpdatedAt(now);
            updateGrantOrThrow(child, "apply dispute to task compensation");
        }
        insertDisputeLedger(grant, dispute, restore ? restoreKey : freezeKey,
                restore ? LEDGER_TYPE_ADDON_DISPUTE_RESTORE : LEDGER_TYPE_ADDON_DISPUTE_FREEZE, now, evidence.toString());
    }

    private static boolean validPreDisputeStatus(String status) {
        return status != null && List.of("active", "paused", "expired", "depleted").contains(status);
    }

    private RechargeOrderEntity disputeOrder(String payment, boolean lock) {
        var rows = rechargeOrderMapper.selectList(new LambdaQueryWrapper<RechargeOrderEntity>()
                .eq(RechargeOrderEntity::getStripePaymentIntentId, payment)
                .last(lock ? "LIMIT 2 FOR UPDATE" : "LIMIT 2"));
        if (rows.size() != 1) throw new DisputeReviewRequiredException();
        var order = rows.get(0);
        if (!"addon".equals(order.getOrderType()) || !payment.equals(order.getStripePaymentIntentId())
                || order.getId() == null || order.getPaidAt() == null || defaultLong(order.getQuotaAmount()) <= 0
                || order.getOrderNo() == null || order.getOrderNo().isBlank()
                || order.getStripeSessionId() == null || order.getStripeSessionId().isBlank()
                || order.getClerkUserId() == null || order.getClerkUserId().isBlank()
                || order.getFeatureCode() == null || order.getFeatureCode().isBlank()
                || order.getAddonCode() == null || order.getAddonCode().isBlank()
                || !order.getAddonCode().equals(order.getPackageCode())) throw new DisputeReviewRequiredException();
        return order;
    }

    private void insertDisputeLedger(
            UserAddonGrantEntity grant,
            String disputeId,
            String idempotencyKey,
            String ledgerType,
            LocalDateTime now, String evidence) {
        QuotaLedgerEntity ledger = new QuotaLedgerEntity();
        ledger.setLedgerNo(generateLedgerNo());
        ledger.setClerkUserId(grant.getClerkUserId());
        ledger.setFeatureCode(grant.getFeatureCode());
        ledger.setLedgerType(ledgerType);
        ledger.setAmount(0L);
        ledger.setSourceType("dispute");
        ledger.setSourceId(disputeId);
        ledger.setIdempotencyKey(idempotencyKey);
        ledger.setAddonBalanceAfter(sumActiveAddonBalance(
                grant.getClerkUserId(), grant.getFeatureCode(), now));
        ledger.setCreatedAt(now);
        ledger.setBizContext(evidence);
        if (quotaLedgerMapper.insert(ledger) != 1) throw new IllegalStateException("Missing add-on dispute ledger");
    }

    private boolean hasLedger(String ledgerType, String idempotencyKey) {
        return quotaLedgerMapper.selectOne(
                new LambdaQueryWrapper<QuotaLedgerEntity>()
                        .eq(QuotaLedgerEntity::getLedgerType, ledgerType)
                        .eq(QuotaLedgerEntity::getIdempotencyKey, idempotencyKey)
                        .last("LIMIT 1")) != null;
    }

    private void insertLifecycleLedger(
            String clerkUserId,
            String subscriptionId,
            String idempotencyKey,
            String ledgerType,
            LocalDateTime now, String evidence) {
        QuotaLedgerEntity ledger = new QuotaLedgerEntity();
        ledger.setBizContext(evidence);
        ledger.setLedgerNo(generateLedgerNo());
        ledger.setClerkUserId(clerkUserId);
        ledger.setFeatureCode("addon");
        ledger.setLedgerType(ledgerType);
        ledger.setAmount(0L);
        ledger.setSourceType("subscription");
        ledger.setSourceId(subscriptionId);
        ledger.setIdempotencyKey(idempotencyKey);
        ledger.setSubscriptionId(subscriptionId);
        ledger.setCreatedAt(now);
        quotaLedgerMapper.insert(ledger);
    }

    private void expireGrantIfNeeded(UserAddonGrantEntity grant, LocalDateTime now, String trigger) {
        if (grant == null) {
            return;
        }
        String previousStatus = grant.getStatus();
        grant.setStatus("expired");
        grant.setPausedAt(null);
        grant.setUpdatedAt(now);
        // The entity's default NOT_NULL strategy cannot persist paused_at=NULL.
        UpdateWrapper<UserAddonGrantEntity> clearPause = new UpdateWrapper<UserAddonGrantEntity>()
                .eq("id", grant.getId()).set("paused_at", null);
        if (userAddonGrantMapper.update(grant, clearPause) != 1) {
            throw new IllegalStateException("Addon grant update conflict during expire: grantId=" + grant.getId());
        }

        long expiredAmount = defaultLong(grant.getRemainingAmount());
        if (expiredAmount <= 0 || hasLedger(LEDGER_TYPE_ADDON_EXPIRED, expireIdempotencyKey(grant))) {
            return;
        }

        QuotaLedgerEntity ledger = new QuotaLedgerEntity();
        ledger.setLedgerNo(generateLedgerNo());
        ledger.setClerkUserId(grant.getClerkUserId());
        ledger.setFeatureCode(grant.getFeatureCode());
        ledger.setLedgerType(LEDGER_TYPE_ADDON_EXPIRED);
        ledger.setAmount(-expiredAmount);
        ledger.setSourceType("system");
        ledger.setSourceId(String.valueOf(grant.getId()));
        ledger.setIdempotencyKey(expireIdempotencyKey(grant));
        ledger.setAddonBalanceAfter(sumActiveAddonBalance(grant.getClerkUserId(), grant.getFeatureCode(), now));
        ledger.setBizContext(GSON.toJson(Map.of(
                "grant_id", grant.getId(),
                "addon_code", grant.getAddonCode() == null ? "" : grant.getAddonCode(),
                "grant_type", grant.getGrantType() == null ? "" : grant.getGrantType(),
                "expired_amount", expiredAmount,
                "expires_at", grant.getExpiresAt() == null ? "" : grant.getExpiresAt().format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
                "previous_status", previousStatus == null ? "" : previousStatus,
                "trigger", trigger == null ? "" : trigger
        )));
        ledger.setCreatedAt(now);
        quotaLedgerMapper.insert(ledger);
    }

    private String expireIdempotencyKey(UserAddonGrantEntity grant) {
        return "addon-expire:" + grant.getId();
    }

    LocalDateTime resolveNow(String clerkUserId, LocalDateTime fallbackNow) {
        if (userSubscriptionMapper == null || clerkUserId == null || clerkUserId.isBlank()) {
            return fallbackNow;
        }
        UserSubscriptionEntity subscription = userSubscriptionMapper.selectByUser(clerkUserId);
        if (!shouldUseStripeSimulationTime(subscription)) {
            return fallbackNow;
        }
        try {
            Subscription stripeSubscription = retrieveStripeSubscription(subscription.getStripeSubscriptionId());
            if (stripeSubscription == null) {
                return fallbackNow;
            }
            String testClockId = stripeSubscription.getTestClock();
            if (testClockId == null || testClockId.isBlank()) {
                return fallbackNow;
            }
            Long frozenTime = retrieveTestClockFrozenTime(testClockId);
            if (frozenTime == null) {
                return fallbackNow;
            }
            LocalDateTime simulatedNow = DateTimeFormats.fromInstant(Instant.ofEpochSecond(frozenTime));
            return simulatedNow.isAfter(fallbackNow) ? simulatedNow : fallbackNow;
        } catch (StripeException e) {
            return fallbackNow;
        }
    }

    Subscription retrieveStripeSubscription(String subscriptionId) throws StripeException {
        return Subscription.retrieve(subscriptionId);
    }

    Long retrieveTestClockFrozenTime(String testClockId) throws StripeException {
        return TestClock.retrieve(testClockId).getFrozenTime();
    }

    private boolean shouldUseStripeSimulationTime(UserSubscriptionEntity subscription) {
        if (subscription == null || subscription.getStripeSubscriptionId() == null || subscription.getStripeSubscriptionId().isBlank()) {
            return false;
        }
        String apiKey = Stripe.apiKey;
        return apiKey != null && apiKey.startsWith("sk_test_");
    }

    private void updateGrantOrThrow(UserAddonGrantEntity grant, String action) {
        int updated = userAddonGrantMapper.updateById(grant);
        if (updated != 1) {
            throw new IllegalStateException("Addon grant update conflict during " + action + ": grantId=" + grant.getId());
        }
    }

    private void resumeGrantOrThrow(UserAddonGrantEntity grant, LocalDateTime now) {
        Integer currentVersion = grant.getVersion();
        UpdateWrapper<UserAddonGrantEntity> updateWrapper = new UpdateWrapper<UserAddonGrantEntity>()
                .eq("id", grant.getId())
                .set("status", grant.getStatus())
                .set("paused_at", null)
                .set("updated_at", now)
                .setSql("version = version + 1");
        if (currentVersion != null) {
            updateWrapper.eq("version", currentVersion);
        }
        int updated = userAddonGrantMapper.update(null, updateWrapper);
        if (updated != 1) {
            throw new IllegalStateException("Addon grant update conflict during resume: grantId=" + grant.getId());
        }
    }

    private long sumActiveAddonBalance(String clerkUserId, String featureCode, LocalDateTime now) {
        return userAddonGrantMapper.selectList(
                        new LambdaQueryWrapper<UserAddonGrantEntity>()
                                .eq(UserAddonGrantEntity::getClerkUserId, clerkUserId)
                                .eq(UserAddonGrantEntity::getFeatureCode, featureCode)
                                .eq(UserAddonGrantEntity::getStatus, "active")
                                .and(wrapper -> wrapper
                                        .gt(UserAddonGrantEntity::getExpiresAt, now)
                                        .or()
                                        .isNull(UserAddonGrantEntity::getExpiresAt))
                                .gt(UserAddonGrantEntity::getRemainingAmount, 0))
                .stream()
                .map(UserAddonGrantEntity::getRemainingAmount)
                .filter(value -> value != null && value > 0)
                .mapToLong(Long::longValue)
                .sum();
    }

    private long defaultLong(Long value) {
        return value != null ? value : 0L;
    }

    private int defaultInt(Integer value, int fallback) {
        return value != null ? value : fallback;
    }

    private String generateLedgerNo() {
        return "QL" + DateTimeFormats.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) +
                UUID.randomUUID().toString().replace("-", "").substring(0, 6).toUpperCase();
    }
}
