package com.studyagent.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.studyagent.infra.entity.RechargeOrderEntity;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * 充值订单 Mapper
 */
public interface RechargeOrderMapper extends BaseMapper<RechargeOrderEntity> {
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
}
