package com.studyagent.infra.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.studyagent.infra.entity.StripeWebhookEventEntity;

public interface StripeWebhookEventMapper extends BaseMapper<StripeWebhookEventEntity> {
    // Earlier deliveries can predate the order and can lack an object_id. Never
    // correlate a reversal using the customer or subscription alone.
    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS (
                SELECT 1 FROM stripe_webhook_events
                WHERE event_type IN ('charge.refunded','refund.created','refund.failed',
                                      'refund.updated','charge.refund.updated')
                  AND (BINARY JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.payment_intent')) = BINARY #{payment}
                    OR BINARY JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.invoice')) = BINARY #{invoice})
            )
            """)
    boolean hasInvoiceRefund(@org.apache.ibatis.annotations.Param("invoice") String invoice,
                             @org.apache.ibatis.annotations.Param("payment") String payment);
}
