package com.studyagent.infra.service.billing;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.infra.entity.QuotaLedgerEntity;
import com.studyagent.infra.entity.RechargeOrderEntity;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.RechargeOrderMapper;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Set;

/** A receipt links an actual payment to existing allowance rows. It never issues quota. */
final class RefreshGrantReceipt {
    private static final Set<String> FEATURES = Set.of("task_create", "ai_detection", "humanizer",
            "note_infographic", "exam_prep_infographic");

    private RefreshGrantReceipt() {}

    static boolean bind(RechargeOrderMapper orders, String user, String subscription, String invoice,
                     String payment, String plan, Instant start, Instant end, Instant serviceEnd) {
        var rows = orders.latestPlanSources(user, subscription, Long.MAX_VALUE);
        // Older integrations without quota rows do not acquire new reversal evidence.
        if (rows.isEmpty()) return true;
        if (orders.hasOverlappingGrant(user, subscription, invoice, start.getEpochSecond(), serviceEnd.getEpochSecond()))
            return false;
        if (rows.stream().noneMatch(row -> "plan_refresh".equals(row.getLedgerType())))
            return rows.size() == FEATURES.size() && rows.stream().allMatch(row ->
                    "plan_reset".equals(row.getLedgerType()) && invoice.equals(row.getInvoiceId())
                            && "invoice".equals(row.getSourceType()) && invoice.equals(row.getSourceId()))
                    && FEATURES.equals(rows.stream().map(QuotaLedgerEntity::getFeatureCode)
                            .collect(java.util.stream.Collectors.toSet()));
        var proof = proof(rows, user, subscription, invoice, payment, plan, start, end, serviceEnd);
        return proof != null && orders.bindRefreshGrant(user, subscription, invoice, payment, proof.toString()) == 1;
    }

    static boolean owns(RechargeOrderMapper orders, RechargeOrderEntity order, UserSubscriptionEntity member) {
        try {
            var value = JsonParser.parseString(order.getBizContext()).getAsJsonObject().get("refresh_grant");
            if (value == null || !value.isJsonObject()) return false;
            var saved = value.getAsJsonObject();
            var serviceEnd = Instant.ofEpochSecond(saved.get("serviceEnd").getAsLong());
            var start = Instant.ofEpochSecond(saved.get("start").getAsLong());
            var end = Instant.ofEpochSecond(saved.get("end").getAsLong());
            var zone = BillingPeriodTimes.zoneOrNull(member.getCurrentPeriodTimeZone());
            if (zone == null || !start.equals(member.getCurrentPeriodStart().atZone(zone).toInstant())
                    || !serviceEnd.equals(member.getCurrentPeriodEnd().atZone(zone).toInstant())) return false;
            if (orders.hasOverlappingGrant(order.getClerkUserId(), order.getStripeSubscriptionId(),
                    order.getStripeInvoiceId(), start.getEpochSecond(), serviceEnd.getEpochSecond())) return false;
            // A later allowance month of this same annual contract is legitimate.
            // Clears, upgrades and new invoice grants always invalidate the proof.
            var rows = orders.latestPlanSources(order.getClerkUserId(), order.getStripeSubscriptionId(),
                    saved.get("through").getAsLong());
            return saved.equals(proof(rows, order.getClerkUserId(), order.getStripeSubscriptionId(),
                    order.getStripeInvoiceId(), order.getStripePaymentIntentId(), order.getPlanCode(), start, end, serviceEnd));
        } catch (IllegalArgumentException | IllegalStateException | NullPointerException | com.google.gson.JsonParseException
                 | java.time.DateTimeException | UnsupportedOperationException invalid) {
            return false;
        }
    }

    private static JsonObject proof(List<QuotaLedgerEntity> rows, String user, String subscription,
            String invoice, String payment, String plan, Instant start, Instant end, Instant serviceEnd) {
        if (rows.size() != FEATURES.size() || !start.isBefore(end) || end.isAfter(serviceEnd)) return null;
        var sources = new JsonObject();
        for (var row : rows) {
            String feature = row.getFeatureCode();
            if (row.getId() == null || feature == null || !FEATURES.contains(feature) || sources.has(feature)
                    || !user.equals(row.getClerkUserId()) || !subscription.equals(row.getSubscriptionId())
                    || row.getBizContext() == null) return null;
            boolean refresh = "plan_refresh".equals(row.getLedgerType())
                    && "subscription".equals(row.getSourceType()) && subscription.equals(row.getSourceId())
                    && row.getInvoiceId() == null;
            boolean issued = "plan_reset".equals(row.getLedgerType()) && "invoice".equals(row.getSourceType())
                    && invoice.equals(row.getInvoiceId()) && invoice.equals(row.getSourceId());
            if (!refresh && !issued) return null;
            var context = JsonParser.parseString(row.getBizContext()).getAsJsonObject();
            if (!plan.equals(field(context, "plan_code"))
                    || !(matches(context, start, end, ZoneOffset.UTC)
                    || matches(context, start, end, DateTimeFormats.APP_ZONE))) return null;
            sources.addProperty(feature, row.getId());
        }
        var result = new JsonObject();
        result.addProperty("serviceEnd", serviceEnd.getEpochSecond());
        result.addProperty("through", rows.get(0).getId());
        result.addProperty("invoice", invoice);
        result.addProperty("payment", payment);
        result.addProperty("start", start.getEpochSecond());
        result.addProperty("end", end.getEpochSecond());
        result.add("sources", sources);
        return result;
    }

    private static String field(JsonObject context, String key) {
        var value = context.get(key);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    }

    private static boolean matches(JsonObject context, Instant start, Instant end, ZoneId zone) {
        return LocalDateTime.ofInstant(start, zone).toString().equals(field(context, "quota_period_start"))
                && LocalDateTime.ofInstant(end, zone).toString().equals(field(context, "quota_period_end"));
    }
}
