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

    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS (
                SELECT 1 FROM stripe_webhook_events
                WHERE event_type LIKE 'charge.dispute.%'
                  AND BINARY JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.payment_intent')) = BINARY #{payment}
            )
            """)
    boolean hasPaymentDispute(@org.apache.ibatis.annotations.Param("payment") String payment);

    // Read both pending and processed deliveries. A second SELECT in a grant transaction
    // must see independently committed events even when no MyBatis write intervened.
    @org.apache.ibatis.annotations.Options(useCache=false,
            flushCache=org.apache.ibatis.annotations.Options.FlushCachePolicy.TRUE)
    @org.apache.ibatis.annotations.Select("""
            SELECT event_id, object_id, event_type, payload_json
            FROM stripe_webhook_events
            WHERE event_type LIKE 'charge.dispute.%'
              AND BINARY JSON_UNQUOTE(COALESCE(
                    JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.payment_intent.id'),
                    JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.payment_intent')
                  )) = BINARY #{payment}
            """)
    java.util.List<StripeWebhookEventEntity> invoiceDisputes(@org.apache.ibatis.annotations.Param("payment") String payment);

    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS (SELECT 1 FROM stripe_webhook_events
                WHERE status='review_required'
                  AND event_type IN ('invoice.paid','invoice.payment_succeeded','invoice_payment.paid')
                  AND BINARY last_error=BINARY #{reason})
            """)
    boolean hasHeldInvoice(@org.apache.ibatis.annotations.Param("reason") String reason);

    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS (SELECT 1 FROM stripe_webhook_events WHERE status='processing'
                AND ((event_type IN ('invoice.paid','invoice.payment_succeeded') AND BINARY COALESCE(NULLIF(object_id,''),
                        JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.id')))=BINARY #{invoice})
                  OR (event_type='invoice_payment.paid'
                      AND BINARY JSON_UNQUOTE(COALESCE(
                          JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.invoice.id'),
                          JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.invoice')))=BINARY #{invoice})))
            """)
    boolean processingInvoice(@org.apache.ibatis.annotations.Param("invoice") String invoice);

    // An acknowledged refund.created can still describe an unresolved refund.
    // Return the actual object ID even for older deliveries without an index.
    @org.apache.ibatis.annotations.Select("""
                SELECT event_id, event_type, status, COALESCE(NULLIF(object_id,''),
                    JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.id'))) AS object_id
                FROM stripe_webhook_events
                WHERE (event_type LIKE 'charge.dispute.%' OR event_type IN
                       ('charge.refunded','refund.created','refund.failed','refund.updated','charge.refund.updated'))
                  AND (BINARY JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.payment_intent')) = BINARY #{payment}
                    OR BINARY JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),
                                '$.data.object.invoice')) = BINARY #{invoice})
            """)
    java.util.List<StripeWebhookEventEntity> paymentReversals(
            @org.apache.ibatis.annotations.Param("invoice") String invoice,
            @org.apache.ibatis.annotations.Param("payment") String payment);

    // Include deliveries still awaiting processing. Match the actual object, not the customer.
    @org.apache.ibatis.annotations.Select("""
            SELECT EXISTS (
              SELECT 1 FROM stripe_webhook_events
              WHERE event_type IN ('invoice.paid','invoice.payment_succeeded','invoice_payment.paid',
                    'checkout.session.async_payment_succeeded','checkout.session.completed','payment_intent.succeeded',
                    'charge.succeeded','charge.refunded','refund.created','refund.failed','refund.updated',
                    'charge.refund.updated','charge.dispute.created','charge.dispute.updated','charge.dispute.closed',
                    'charge.dispute.funds_withdrawn','charge.dispute.funds_reinstated')
                AND (event_type != 'checkout.session.completed'
                     OR JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.payment_status')) = 'paid')
                AND (object_id IN (#{session},#{invoice},#{payment})
                  OR JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.id')) IN (#{session},#{invoice},#{payment})
                  OR JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.invoice')) = #{invoice}
                  OR JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.payment_intent')) = #{payment}
                  OR JSON_UNQUOTE(JSON_EXTRACT(IF(JSON_VALID(payload_json),payload_json,NULL),'$.data.object.payment.payment_intent')) = #{payment})
            )
            """)
    boolean hasInitialPaymentEvidence(@org.apache.ibatis.annotations.Param("session") String session,
            @org.apache.ibatis.annotations.Param("invoice") String invoice,
            @org.apache.ibatis.annotations.Param("payment") String payment);
}
