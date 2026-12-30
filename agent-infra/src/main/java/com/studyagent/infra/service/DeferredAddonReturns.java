package com.studyagent.infra.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.google.gson.Gson;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.UserAddonGrantEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.RechargeOrderMapper;
import com.studyagent.infra.mapper.UserAddonGrantMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.mapper.StripeWebhookEventMapper;
import com.studyagent.infra.service.billing.RecoveryTestClockSupport;
import com.studyagent.infra.service.billing.SubscriptionRecoveryStripeGateway;
import com.studyagent.service.domain.billing.BillingEntitlementPolicy;
import com.studyagent.service.domain.billing.PaymentRecoveryAccessService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** A failed task never releases a financial hold. The existing unique migration_key
 * links its non-spendable compensation to the original grant, debit and allocation. */
@Service
@Slf4j
@RequiredArgsConstructor
public class DeferredAddonReturns {
    static final String HELD = "return_held";
    static final String REVIEW = "return_review";
    static final String PREFIX = "task-return:";
    private final UserAddonGrantMapper grants;
    private final RechargeOrderMapper orders;
    private final UserSubscriptionMapper users;
    private final QuotaLedgerMapper ledgers;
    private final StripeWebhookEventMapper events;
    private final PaymentRecoveryAccessService recovery;
    private final SubscriptionRecoveryStripeGateway stripe;
    private final PlatformTransactionManager transactions;
    @Autowired(required = false) private RecoveryTestClockSupport clocks;
    private String cursor;

    // Older paid grants may lack an order FK. Their grant ID is still stable
    // and the unique task-return key tracks the exact debit, never a guessed order.
    static boolean traceable(UserAddonGrantEntity source) {
        return "addon".equals(source.getGrantType()) && source.getId() != null
                && (source.getSourceOrderId() != null
                    || (source.getStripePaymentIntentId() != null && !source.getStripePaymentIntentId().isBlank())
                    || (source.getStripeSessionId() != null && !source.getStripeSessionId().isBlank()));
    }

    static boolean linked(UserAddonGrantEntity row) {
        return "compensation".equals(row.getGrantType()) && row.getMigrationKey() != null
                && row.getMigrationKey().startsWith(PREFIX);
    }

    static long sourceId(UserAddonGrantEntity row) {
        return Long.parseLong(row.getMigrationKey().split(":")[1]);
    }

    static String key(long grant, long debit, Long allocation) {
        return PREFIX + grant + ":" + debit + ":" + (allocation == null ? 0 : allocation);
    }

    // The cursor is only for fairness. The transaction and unique ledger key
    // protect against duplicate execution on another instance or after restart.
    @Scheduled(fixedDelayString = "${billing.addon-return.delay-ms:120000}")
    public void settleDue() {
        var rows = grants.selectList(new LambdaQueryWrapper<UserAddonGrantEntity>()
                .likeRight(UserAddonGrantEntity::getMigrationKey, PREFIX)
                .gt(cursor != null, UserAddonGrantEntity::getMigrationKey, cursor)
                .eq(UserAddonGrantEntity::getStatus, HELD)
                .orderByAsc(UserAddonGrantEntity::getMigrationKey).last("LIMIT 32"));
        for (var row : rows) {
            cursor = row.getMigrationKey();
            try {
                settle(row);
            } catch (RuntimeException unavailable) {
                log.warn("Deferred add-on return pending: grant={}, error={}", row.getId(), unavailable.getClass().getSimpleName());
            }
        }
        if (rows.size() < 32) cursor = null;
    }

    private enum Result { RELEASE, WAIT, REVIEW, REFUNDED }

    private void settle(UserAddonGrantEntity candidate) {
        long sourceId = sourceId(candidate);
        var source = grants.selectById(sourceId);
        var order = candidate.getSourceOrderId() == null ? null : orders.selectById(candidate.getSourceOrderId());
        var confirmed = new java.util.HashSet<String>();
        Result result = inspect(candidate, source, order, confirmed);
        if (result == Result.WAIT) return;
        var transaction = new TransactionTemplate(transactions);
        transaction.setIsolationLevel(TransactionTemplate.ISOLATION_READ_COMMITTED);
        transaction.executeWithoutResult(tx -> {
            var member = users.selectByUserForUpdate(candidate.getClerkUserId());
            var now = businessTime(member);
            if (result == Result.RELEASE && !eligible(member, now)) return;
            var current = order == null ? null : orders.selectOne(new LambdaQueryWrapper<RechargeOrderEntity>()
                    .eq(RechargeOrderEntity::getId, order.getId()).last("FOR UPDATE"));
            var original = lock(sourceId);
            var held = lock(candidate.getId());
            if (held == null || !HELD.equals(held.getStatus()) || !held.equals(candidate)) return;
            if (!Objects.equals(order, current) || !Objects.equals(source, original)) return;
            if (result == Result.REVIEW) {
                held.setStatus(REVIEW);
                log.warn("Deferred add-on return requires review: grant={}, source={}", held.getId(), sourceId);
            } else if (result == Result.REFUNDED) {
                held.setStatus("refunded");
            } else {
                var reversals = events.paymentReversals(order.getStripeInvoiceId(), order.getStripePaymentIntentId());
                for (var receipt : reversals) {
                    if (!"succeeded".equals(receipt.getStatus()) || !confirmed.contains(receipt.getObjectId())
                            || "refund.failed".equals(receipt.getEventType())) return;
                }
                long debt = value(original.getQuotaDebtAmount());
                long offset = Math.min(debt, held.getInitialAmount());
                if (offset > 0) {
                    original.setQuotaDebtAmount(debt - offset);
                    save(original, now);
                }
                long amount = held.getInitialAmount() - offset;
                held.setStatus(amount == 0 ? "revoked" : "active");
                held.setRemainingAmount(amount);
                held.setPurchasedAt(now);
                held.setExpiresAt(now.plusDays(30));
                var entry = new QuotaLedgerEntity();
                entry.setLedgerNo(UUID.randomUUID().toString().replace("-", ""));
                entry.setClerkUserId(held.getClerkUserId());
                entry.setFeatureCode(held.getFeatureCode());
                entry.setLedgerType("compensation_grant");
                entry.setAmount(amount);
                entry.setSourceType("system");
                entry.setSourceId(held.getId().toString());
                entry.setIdempotencyKey(held.getMigrationKey());
                entry.setBizContext(new Gson().toJson(Map.of("grant_id", sourceId,
                        "return_grant_id", held.getId(), "debt_offset", offset)));
                entry.setCreatedAt(now);
                if (ledgers.insert(entry) != 1) throw new IllegalStateException("Missing return ledger");
            }
            save(held, now);
        });
    }

    private Result inspect(UserAddonGrantEntity pending, UserAddonGrantEntity source, RechargeOrderEntity order,
                           java.util.Set<String> confirmed) {
        if (source == null || order == null || !"compensation".equals(pending.getGrantType())
                || !"addon".equals(source.getGrantType()) || !"addon".equals(order.getOrderType())
                || pending.getInitialAmount() == null || pending.getInitialAmount() <= 0
                || !Long.valueOf(0).equals(pending.getRemainingAmount())
                || !pending.getClerkUserId().equals(source.getClerkUserId())
                || !pending.getFeatureCode().equals(source.getFeatureCode())
                || !source.getClerkUserId().equals(order.getClerkUserId())
                || !source.getFeatureCode().equals(order.getFeatureCode())
                || !order.getId().equals(source.getSourceOrderId())
                || !Objects.equals(source.getAddonCode(), order.getAddonCode())
                || source.getStripeSessionId() == null || !source.getStripeSessionId().equals(order.getStripeSessionId())
                || source.getStripePaymentIntentId() == null || !source.getStripePaymentIntentId().equals(order.getStripePaymentIntentId())
                || source.getInitialAmount() == null || !source.getInitialAmount().equals(order.getQuotaAmount())
                || pending.getInitialAmount() > source.getInitialAmount()) return Result.REVIEW;
        if ("refunded".equals(source.getStatus()) || "refunded".equals(order.getStatus())
                || value(source.getReversedAmount()) >= source.getInitialAmount()) return Result.REFUNDED;
        if ("review_required".equals(order.getStatus())) return Result.REVIEW;
        if ("disputed".equals(source.getStatus())) {
            String reason = order.getFailureReason();
            if (!"disputed".equals(order.getStatus()) || reason == null || !reason.startsWith("charge.dispute.")
                    || !reason.contains(":")) return Result.REVIEW;
            var live = stripe.readDispute(reason.substring(reason.indexOf(':') + 1));
            if (live == null || !order.getStripePaymentIntentId().equals(live.getPaymentIntent())
                    || "lost".equals(live.getStatus())) return Result.REVIEW;
            return Result.WAIT;
        }
        if ("paused".equals(source.getStatus())) return Result.WAIT;
        if (!"expired".equals(source.getStatus()) || source.getPreDisputeStatus() != null
                || source.getPausedAt() != null || order.getPaidAt() == null
                || !("completed".equals(order.getStatus()) || "partially_refunded".equals(order.getStatus())))
            return Result.REVIEW;
        // Read the original cash evidence without holding local locks. A missing
        // webhook must not make a refunded purchase look safe to compensate.
        var checkout = stripe.readCheckout(order.getStripeSessionId());
        if (checkout == null || !order.getStripeSessionId().equals(checkout.getId())
                || !"paid".equals(checkout.getPaymentStatus()) || !"complete".equals(checkout.getStatus())
                || !"payment".equals(checkout.getMode()) || checkout.getMetadata() == null
                || !"addon".equals(checkout.getMetadata().get("purchase_type"))
                || !order.getClerkUserId().equals(checkout.getMetadata().get("clerk_user_id"))
                || !order.getClerkUserId().equals(checkout.getClientReferenceId())
                || order.getAddonCode() == null || !order.getAddonCode().equals(checkout.getMetadata().get("addon_code"))
                || !order.getStripePaymentIntentId().equals(checkout.getPaymentIntent())
                || checkout.getCustomer() == null || checkout.getCustomer().isBlank()) return Result.REVIEW;
        var pi = stripe.readUpgradePayment(order.getStripePaymentIntentId());
        if (pi == null || !order.getStripePaymentIntentId().equals(pi.getId())
                || !"succeeded".equals(pi.getStatus()) || pi.getLatestCharge() == null
                || order.getPriceCents() == null || order.getPriceCents() <= 0
                || !checkout.getCustomer().equals(pi.getCustomer())
                || !Long.valueOf(order.getPriceCents()).equals(pi.getAmountReceived())
                || !pi.getAmountReceived().equals(checkout.getAmountTotal())
                || pi.getCurrency() == null || !pi.getCurrency().equalsIgnoreCase(checkout.getCurrency())
                || order.getCurrency() == null || !order.getCurrency().equalsIgnoreCase(pi.getCurrency()))
            return Result.REVIEW;
        var charge = stripe.readCharge(pi.getLatestCharge());
        if (charge == null || !pi.getLatestCharge().equals(charge.getId()) || !pi.getId().equals(charge.getPaymentIntent())
                || !"succeeded".equals(charge.getStatus()) || !Boolean.TRUE.equals(charge.getPaid())
                || !Boolean.TRUE.equals(charge.getCaptured()) || !pi.getAmountReceived().equals(charge.getAmountCaptured())
                || !checkout.getCustomer().equals(charge.getCustomer())
                || !pi.getAmountReceived().equals(charge.getAmount())
                || !order.getCurrency().equalsIgnoreCase(charge.getCurrency())) return Result.REVIEW;
        String reason = order.getFailureReason();
        if (!Boolean.FALSE.equals(charge.getDisputed()) || reason != null && reason.startsWith("dispute_won:")) {
            if (reason == null || !reason.startsWith("dispute_won:")) return Result.REVIEW;
            String id = reason.substring("dispute_won:".length());
            var dispute = stripe.readDispute(id);
            if (dispute == null || !id.equals(dispute.getId()) || !"won".equals(dispute.getStatus())
                    || !charge.getId().equals(dispute.getCharge()) || !pi.getId().equals(dispute.getPaymentIntent()))
                return Result.REVIEW;
            confirmed.add(id);
        }
        long refunded = 0;
        for (var refund : stripe.listChargeRefunds(charge.getId())) {
            if (!charge.getId().equals(refund.getCharge()) || !pi.getId().equals(refund.getPaymentIntent())
                    || !order.getCurrency().equalsIgnoreCase(refund.getCurrency())
                    || refund.getAmount() == null || refund.getAmount() <= 0) return Result.REVIEW;
            if ("pending".equals(refund.getStatus())) return Result.WAIT;
            if (!"succeeded".equals(refund.getStatus())) return Result.REVIEW;
            if (refund.getId() == null || !confirmed.add(refund.getId())) return Result.REVIEW;
            refunded = Math.addExact(refunded, refund.getAmount());
        }
        if (!Long.valueOf(refunded).equals(charge.getAmountRefunded()) || refunded > order.getPriceCents())
            return Result.REVIEW;
        if (refunded == order.getPriceCents()) return Result.REFUNDED;
        if (refunded > 0) confirmed.add(charge.getId());
        if (!Boolean.FALSE.equals(charge.getRefunded())) return Result.REVIEW;
        if (Math.multiplyExact(source.getInitialAmount(), refunded) / order.getPriceCents()
                != value(source.getReversedAmount())) return Result.REVIEW;
        return Result.RELEASE;
    }

    private boolean eligible(UserSubscriptionEntity member, LocalDateTime now) {
        if (member == null) return false;
        var access = recovery.resolveForUpdate(member.getClerkUserId(), member.getStripeSubscriptionId());
        if (access.locked()) return false;
        if (access.summary() != null && "PAID".equals(access.summary().state())) return access.paidCycleValid();
        return BillingEntitlementPolicy.allowsPaidEntitlementConsumption(member.getStatus(), member.getGraceEndAt(), now);
    }

    private LocalDateTime businessTime(UserSubscriptionEntity member) {
        if (member != null && clocks != null) {
            var observed = clocks.localTime(member.getClerkUserId(), member.getStripeSubscriptionId(), member.getStripeCustomerId());
            if (observed != null) return DateTimeFormats.fromInstant(observed);
        }
        return DateTimeFormats.now();
    }

    private UserAddonGrantEntity lock(long id) {
        return grants.selectOne(new LambdaQueryWrapper<UserAddonGrantEntity>()
                .eq(UserAddonGrantEntity::getId, id).last("FOR UPDATE"));
    }

    private static long value(Long n) { return n == null ? 0L : n; }

    private void save(UserAddonGrantEntity row, LocalDateTime now) {
        row.setUpdatedAt(now);
        if (grants.updateById(row) != 1) throw new IllegalStateException("Concurrent add-on return");
    }
}
