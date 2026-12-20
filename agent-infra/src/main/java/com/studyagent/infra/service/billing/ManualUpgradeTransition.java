package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import com.stripe.model.Invoice;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.StripeWebhookEventEntity;
import com.studyagent.infra.mapper.StripeWebhookEventMapper;

import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;

/** Evidence for one paid switch. Multiple switches can share a Stripe period start and latest invoice. */
record ManualUpgradeTransition(String eventId, String latestInvoice, String priceId, long start, long end) {
    private static final Gson JSON = new Gson();
    private static final String TYPE = "customer.subscription.updated";

    // The archived webhook version places the billing period on each subscription item.
    private record Event(String id, String type, Boolean livemode, Request request, Data data) {}
    private record Request(String idempotency_key) {}
    private record Data(Subscription object, Previous previous_attributes) {}
    private record Previous(Items items) {}
    private record Subscription(String id, String customer, String currency, String latest_invoice, Items items) {}
    private record Items(Boolean has_more, List<Item> data) {}
    private record Price(String id) {}
    private record Item(String id, Price price, Long quantity, Long current_period_start, Long current_period_end) {}

    static ManualUpgradeTransition read(StripeWebhookEventMapper events, RechargeOrderEntity order,
                                        Invoice invoice, ManualUpgradeTransition previous, long quantity) {
        var unknown = new IllegalStateException("RECOVERY_TRIAL_SOURCE_UNKNOWN:" + invoice.getId());
        if (order.getPaidAt() == null || order.getUpgradeEffectiveAt() == null) throw unknown;
        String key = "manual-upgrade-switch:" + order.getOrderNo();
        // Restrict JSON matching to the indexed receipt window around the real payment,
        // not the simulated billing clock. Historical object_id can be null.
        var rows = events.selectList(new LambdaQueryWrapper<StripeWebhookEventEntity>()
                .eq(StripeWebhookEventEntity::getStatus, "succeeded")
                .between(StripeWebhookEventEntity::getReceivedAt, order.getPaidAt().minusDays(1), order.getPaidAt().plusDays(1))
                .eq(StripeWebhookEventEntity::getEventType, TYPE)
                .apply("JSON_UNQUOTE(JSON_EXTRACT(payload_json, '$.request.idempotency_key')) = {0}", key)
                .last("LIMIT 2"));
        if (rows.size() != 1) throw unknown;
        var row = rows.get(0);
        Event event;
        try {
            event = JSON.fromJson(row.getPayloadJson(), Event.class);
        } catch (JsonParseException e) {
            throw unknown;
        }
        if (event == null || event.id == null || !event.id.equals(row.getEventId()) || !TYPE.equals(event.type)
                || event.livemode == null || !event.livemode.equals(invoice.getLivemode())
                || event.request == null || !key.equals(event.request.idempotency_key)
                || event.data == null || event.data.object == null || event.data.previous_attributes == null) throw unknown;
        var sub = event.data.object;
        if (!invoice.getSubscription().equals(sub.id) || !invoice.getCustomer().equals(sub.customer)
                || !invoice.getCurrency().equals(sub.currency) || sub.latest_invoice == null
                || sub.items == null || !Boolean.FALSE.equals(sub.items.has_more)) throw unknown;
        var before = single(event.data.previous_attributes.items, quantity, unknown);
        var after = single(sub.items, quantity, unknown);
        if (!before.id.equals(after.id) || !previous.priceId.equals(before.price.id)
                || previous.start != before.current_period_start || previous.end != before.current_period_end
                || after.current_period_start < previous.start || after.current_period_start > previous.end
                || order.getUpgradeEffectiveAt().toEpochSecond(ZoneOffset.UTC) != after.current_period_start) throw unknown;
        return new ManualUpgradeTransition(event.id, sub.latest_invoice, after.price.id,
                after.current_period_start, after.current_period_end);
    }

    private static Item single(Items items, long quantity, IllegalStateException unknown) {
        if (items == null || Boolean.TRUE.equals(items.has_more) || items.data == null || items.data.size() != 1) throw unknown;
        var item = items.data.get(0);
        if (item == null || item.id == null || item.price == null || item.price.id == null
                || !Objects.equals(quantity, item.quantity) || item.current_period_start == null
                || item.current_period_end == null || item.current_period_start >= item.current_period_end) throw unknown;
        return item;
    }
}
