package com.studyagent.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.studyagent.infra.entity.RechargeOrderEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 充值订单 Mapper
 */
public interface RechargeOrderMapper extends BaseMapper<RechargeOrderEntity> {
    // Bill-only projection. An expired checkout is not a terminal payment decision.
    @Select("""
            <script>
            SELECT o.id FROM recharge_orders o
            JOIN subscription_payment_recovery_replacements r
              ON r.order_no = BINARY o.order_no
             AND BINARY r.clerk_user_id = BINARY o.clerk_user_id
             AND BINARY r.checkout_session_id = BINARY o.stripe_session_id
             AND BINARY r.target_plan_code = BINARY o.target_plan_code
            WHERE o.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
              AND BINARY o.clerk_user_id = BINARY #{user}
              AND o.order_type='subscription_replacement' AND o.status='pending'
              AND LENGTH(TRIM(o.stripe_session_id)) > 0 AND LENGTH(TRIM(o.order_no)) > 0
              AND o.paid_at IS NULL AND o.stripe_payment_intent_id IS NULL
              AND o.stripe_invoice_id IS NULL AND o.stripe_subscription_id IS NULL
              AND o.failure_reason IS NULL
              AND r.state='EXPIRED' AND r.closed_at IS NOT NULL
              AND r.active_subscription_key IS NULL AND r.new_subscription_id IS NULL
              AND NOT EXISTS (
                  SELECT 1 FROM stripe_webhook_events e
                  WHERE e.object_id = BINARY o.stripe_session_id
                    AND e.event_type IN ('checkout.session.completed','checkout.session.async_payment_succeeded')
              )
            </script>
            """)
    java.util.Set<Long> expiredReplacementIds(@Param("user") String user, @Param("ids") java.util.List<Long> ids);

    @Select("""
            SELECT COUNT(*)
            FROM recharge_orders o
            JOIN user_addon_grants g ON g.source_order_id = o.id
              AND CAST(g.clerk_user_id AS BINARY) = CAST(o.clerk_user_id AS BINARY)
              AND CAST(g.addon_code AS BINARY) = CAST(o.addon_code AS BINARY)
              AND CAST(g.feature_code AS BINARY) = CAST(o.feature_code AS BINARY)
              AND CAST(g.stripe_session_id AS BINARY) = CAST(o.stripe_session_id AS BINARY)
              AND CAST(g.stripe_payment_intent_id AS BINARY) = CAST(o.stripe_payment_intent_id AS BINARY)
            JOIN quota_ledger q ON q.idempotency_key = #{ledgerKey} AND q.ledger_type = 'addon_refund_adjustment'
              AND CAST(q.clerk_user_id AS BINARY) = CAST(o.clerk_user_id AS BINARY)
              AND CAST(q.feature_code AS BINARY) = CAST(o.feature_code AS BINARY)
              AND q.source_type = 'refund' AND CAST(q.source_id AS BINARY) = CAST(#{adjustment} AS BINARY)
            WHERE o.id = #{orderId} AND g.grant_type = 'addon' AND g.status = 'refunded'
              AND g.remaining_amount = 0 AND g.reversed_amount = g.initial_amount AND g.initial_amount > 0
              AND g.initial_amount = o.quota_amount AND q.amount = -g.initial_amount
            """)
    int countReversedAddonReceipts(@Param("orderId") Long orderId, @Param("adjustment") String adjustment,
                                   @Param("ledgerKey") String ledgerKey);

    @Select("""
            SELECT COUNT(*) FROM recharge_orders
            WHERE clerk_user_id = #{userId} AND stripe_subscription_id = #{subscriptionId}
              AND order_type = 'subscription_upgrade_manual' AND order_no != #{orderNo}
              AND status IN ('completed','switched','quota_failed','review_required')
              AND JSON_UNQUOTE(JSON_EXTRACT(biz_context, '$.source_invoice_id')) = #{invoiceId}
              AND JSON_EXTRACT(biz_context, '$.credit_cents') > 0
            """)
    int countOtherTransfers(@Param("userId") String userId, @Param("subscriptionId") String subscriptionId,
                            @Param("orderNo") String orderNo, @Param("invoiceId") String invoiceId);

    // Read after locking the subscription. A subsequent invoice grant or clear supersedes
    // the checkout even if the plan code is unchanged. Ignore consumption and monthly refreshes.
    @Select("""
            SELECT CASE WHEN ledger_type = 'upgrade_grant' AND source_type = 'checkout_upgrade'
                        THEN source_id END
            FROM quota_ledger
            WHERE clerk_user_id = #{userId} AND subscription_id = #{subscriptionId}
              AND ledger_type IN ('upgrade_grant', 'plan_reset', 'plan_clear')
            ORDER BY id DESC LIMIT 1 FOR SHARE
            """)
    String selectCurrentUpgradeOrderNo(@Param("userId") String userId, @Param("subscriptionId") String subscriptionId);

    @Select("""
            SELECT CASE WHEN source_type = 'invoice' AND ledger_type IN ('plan_reset', 'upgrade_grant')
                        THEN source_id END
            FROM quota_ledger
            WHERE clerk_user_id = #{userId} AND subscription_id = #{subscriptionId}
              AND ledger_type IN ('upgrade_grant', 'plan_reset', 'plan_clear')
            ORDER BY id DESC LIMIT 1 FOR SHARE
            """)
    String selectCurrentGrantInvoiceId(@Param("userId") String userId, @Param("subscriptionId") String subscriptionId);

    // Called under the member lock. Consumption does not supersede grant evidence.
    @Select("""
            SELECT id, clerk_user_id, subscription_id, feature_code, ledger_type, source_type, source_id,
                   invoice_id, biz_context
              FROM quota_ledger
             WHERE clerk_user_id = #{user} AND subscription_id = #{subscription}
               AND ledger_type IN ('plan_refresh','plan_reset','plan_clear','upgrade_grant')
               AND feature_code <> 'simulation'
               AND (id <= #{through} OR ledger_type <> 'plan_refresh')
             ORDER BY id DESC LIMIT 5
            """)
    java.util.List<com.studyagent.infra.entity.QuotaLedgerEntity> latestPlanSources(
            @Param("user") String user, @Param("subscription") String subscription, @Param("through") long through);

    @Select("""
            SELECT EXISTS (
                SELECT 1 FROM recharge_orders
                 WHERE clerk_user_id = #{user} AND stripe_subscription_id = #{subscription}
                   AND BINARY stripe_invoice_id <> BINARY #{invoice}
                   AND JSON_EXTRACT(biz_context,'$.refresh_grant.start') < #{end}
                   AND JSON_EXTRACT(biz_context,'$.refresh_grant.serviceEnd') > #{start}
            )
            """)
    boolean hasOverlappingGrant(@Param("user") String user, @Param("subscription") String subscription,
            @Param("invoice") String invoice, @Param("start") long start, @Param("end") long end);

    @org.apache.ibatis.annotations.Update("""
            UPDATE recharge_orders
               SET biz_context = JSON_SET(COALESCE(biz_context,JSON_OBJECT()),
                    '$.refresh_grant', CAST(#{proof} AS JSON))
             WHERE BINARY clerk_user_id = BINARY #{user}
               AND BINARY stripe_subscription_id = BINARY #{subscription}
               AND BINARY stripe_invoice_id = BINARY #{invoice}
               AND BINARY stripe_payment_intent_id = BINARY #{payment}
               AND status = 'completed' AND order_type IN ('subscription_initial','subscription_renewal')
               AND (biz_context IS NULL OR JSON_TYPE(biz_context)='OBJECT')
               AND JSON_EXTRACT(biz_context,'$.refresh_grant') IS NULL
            """)
    int bindRefreshGrant(@Param("user") String user, @Param("subscription") String subscription,
            @Param("invoice") String invoice, @Param("payment") String payment, @Param("proof") String proof);

    // Keep the failure reason and status usable by late payments and subsequent rechecks.
    @org.apache.ibatis.annotations.Update("""
            UPDATE recharge_orders
               SET biz_context = JSON_SET(COALESCE(biz_context, JSON_OBJECT()), '$.initial_payment_review', #{reason}),
                   updated_at = NOW()
             WHERE id = #{id} AND BINARY clerk_user_id = BINARY #{user} AND BINARY stripe_session_id <=> BINARY #{session,jdbcType=VARCHAR}
               AND status = #{expectedStatus}
               AND order_type = 'subscription_initial' AND paid_at IS NULL
               AND status IN ('pending','pending_checkout','checkout_created','failed','payment_failed')
               AND (biz_context IS NULL OR JSON_TYPE(biz_context) = 'OBJECT')
               AND JSON_EXTRACT(biz_context, '$.initial_payment_review') IS NULL
            """)
    int flagInitialCheckoutReview(@Param("id") Long id, @Param("user") String user,
                                  @Param("session") String session, @Param("expectedStatus") String expectedStatus,
                                  @Param("reason") String reason);
}
