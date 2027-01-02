package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.datetime.DateTimeFormats;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.*;
import java.util.*;
import static com.studyagent.service.application.billing.review.CaseWorkflow.*;

/** Read-only projections. No quota getters, raw provider payloads in evidence, or billing row locks. */
final class LocalReviewSources {
    enum Source {
        CANCEL("renewal_cancellation_tasks","invoice_id","invoice_id,created_at,attempts,next_run_at",
                "attempts>=10 AND next_run_at IS NULL"),
        ALERT("renewal_cancellation_alerts","id","id,invoice_id,task_created_at,stage,failures,urgent_sent,last_error","next_check IS NOT NULL OR stage<4"),
        RECOVERY("subscription_payment_recoveries","id",
                "id,owner_recovery_id,stripe_invoice_id,stripe_livemode,review_state,status,review_reason,review_due_at,review_next_followup_at,amount_paid_minor,amount_due_minor,currency,entitlement_invoice_id,clerk_user_id,refund_state,dispute_state",
                "review_state IN ('OPEN','IN_PROGRESS')"),
        REPLACEMENT("subscription_payment_recovery_replacements","id",
                "id,recovery_id,order_no,state,active_subscription_key,clerk_user_id,created_at,expires_at,closed_at,checkout_session_id,new_subscription_id",
                "state='UNKNOWN' OR active_subscription_key IS NOT NULL"),
        ACTION("subscription_payment_recovery_actions","id",
                "id,recovery_id,action_type,status,target_id,created_at,updated_at,action_key,payment_intent_id,charge_id",
                "status IN ('FAILED','REVIEW','UNKNOWN','DISPATCHING')"),
        ORDER("recharge_orders","id",
                "id,order_no,order_type,clerk_user_id,status,stripe_session_id,stripe_invoice_id,paid_at,failure_reason,biz_context,created_at,feature_code,addon_code,quota_amount,stripe_payment_intent_id,stripe_subscription_id",
                "1=1"),
        WEBHOOK("stripe_webhook_events","event_id","event_id,event_type,object_id,status,received_at,payload_json",
                "status IN ('review_required','dead_letter','failed')"),
        ATTEMPT("billing_checkout_attempts","attempt_id","attempt_id,purchase_scope,session_id,created_at","1=1"),
        ADDON("user_addon_grants","id","id,clerk_user_id,status,migration_key,source_order_id,created_at,expires_at,grant_type,addon_code,feature_code,initial_amount,stripe_session_id,stripe_payment_intent_id",
                "migration_key LIKE 'task-return:%' AND status IN ('return_held','return_review')");

        final String table,key,fields,filter;
        Source(String table,String key,String fields,String filter) {
            this.table=table; this.key=key; this.fields=fields; this.filter=filter;
        }
        String select() { return "SELECT "+fields+" FROM "+table+" WHERE "+key; }
        Object value(String keyValue) {return key.equals("id") ? Long.parseLong(keyValue.isEmpty()?"0":keyValue) : keyValue;}
    }

    record Ref(String kind,String id) {}
    record Finding(String queue,String category,String risk,Ref primary,List<Ref> refs,String note,Long due) {}
    private final JdbcTemplate db;
    private final boolean live;
    private final long now;
    private static final ObjectMapper JSON=new ObjectMapper();
    static final int LIMIT=32;

    LocalReviewSources(JdbcTemplate db,String env,long now) {
        this.db=db; this.live="LIVE".equals(env); this.now=now;
    }

    List<Map<String,Object>> page(Source s,String after) {
        return db.queryForList(s.select()+">? AND ("+s.filter+") ORDER BY "+s.key+" LIMIT "+LIMIT,s.value(after));
    }

    List<Map<String,Object>> newestOrders() {
        return db.queryForList("SELECT "+Source.ORDER.fields+" FROM recharge_orders ORDER BY id DESC LIMIT "+LIMIT);
    }

    static String str(Map<String,Object> row,String key) {return Objects.toString(row.get(key),"");}
    static Long time(Map<String,Object> row,String field) {
        Object value=row.get(field);
        if(value==null) return null;
        return DateTimeFormats.toEpochSecond(value instanceof LocalDateTime local ? local :
                ((java.sql.Timestamp)value).toLocalDateTime());
    }

    private static String json(String body,String path) {
        if(body.isBlank()) return "";
        try {return JSON.readTree(body).at(path).asText("");}
        catch(java.io.IOException ignored) {return "";}
    }

    Map<String,Object> read(Source s,String key) {
        return db.queryForList(s.select()+"=?",s.value(key)).stream()
                .filter(r->key.equals(str(r,s.key))).findFirst().orElse(Map.of());
    }

    // Use field names in a stable order. Never store the input data in the workbench.
    static String fingerprint(Map<String,Object> row) {
        var values=new TreeMap<String,String>();
        row.forEach((k,v)->values.put(k.toLowerCase(Locale.ROOT),Objects.toString(v,null)));
        values.remove("updated_at");
        if(values.containsKey("biz_context")) values.put("biz_context",json(str(row,"biz_context"),"/initial_payment_review"));
        return BillingReviewCases.digest(values);
    }

    static String material(Map<String,Object> row) {
        if(!row.containsKey("event_id")) return fingerprint(row);
        var state=new ArrayList<String>();
        state.add(str(row,"event_type")); state.add(str(row,"status")); state.add(str(row,"object_id"));
        for(String field:List.of("id","status","amount","currency","payment_intent","failure_reason","amount_refunded","evidence_details/due_by"))
            state.add(json(str(row,"payload_json"),"/data/object/"+field));
        return BillingReviewCases.digest(state);
    }

    private boolean matchesMode(Map<String,Object> row) {
        String mode=str(row,"stripe_livemode");
        return !mode.isEmpty() && live==(mode.equals("1") || Boolean.parseBoolean(mode));
    }

    private boolean old(Map<String,Object> row,String field,long delay) {
        Long t=time(row,field); return t!=null && t+delay<=now;
    }

    private static Finding finance(String category,Ref key,String note,Ref... refs) {
        return new Finding("FINANCE",category,"P1",key,List.of(refs),note,null);
    }

    private static Finding tech(String category,Ref key,String note,Ref... refs) {
        return new Finding("TECHNICAL",category,category.equals("DELIVERY")?"P3":"P2",key,List.of(refs),note,null);
    }

    private Finding recovery(Map<String,Object> row,String message,Ref... more) {
        if(!matchesMode(row)) return null;
        String id=str(row,"id"), root=str(row,"owner_recovery_id");
        var refs=new ArrayList<>(List.of(more));
        refs.add(new Ref("INVOICE",str(row,"stripe_invoice_id")));
        if(!root.isEmpty() && !root.equals(id)) {
            var parent=read(Source.RECOVERY,root);
            if(matchesMode(parent) && str(parent,"clerk_user_id").equals(str(row,"clerk_user_id"))) {
                refs.add(new Ref("RECOVERY",id)); id=root;
            }
        }
        String entitlement=str(row,"entitlement_invoice_id");
        if(present(entitlement)) refs.add(new Ref("INVOICE",entitlement));
        Long due=time(row,"review_due_at"), follow=time(row,"review_next_followup_at");
        if(follow!=null && (due==null || follow<due)) due=follow;
        String amount=str(row,"currency")+" 应付 "+str(row,"amount_due_minor")+"，已付 "+str(row,"amount_paid_minor");
        return new Finding("FINANCE","RENEWAL","P1",new Ref("RECOVERY",id),refs,
                message+" · 原票 "+mask(str(row,"stripe_invoice_id"))+" · "+amount+"（本地票据最小单位，待核）",due);
    }

    private Finding replacement(Map<String,Object> row,Ref order) {
        var original=read(Source.RECOVERY,str(row,"recovery_id"));
        Ref replacement=new Ref("REPLACEMENT",str(row,"id"));
        if(original.isEmpty() || !str(row,"clerk_user_id").equals(str(original,"clerk_user_id")))
            return finance("PAYMENT",replacement,"换购归属不明，请核实原票与新付款页。");
        return recovery(original,"换购结果或占位待核，勿直接释放或再次扣款。",order,replacement);
    }

    private <T> Map<String,Object> exact(Source s,String column,T value) {
        var rows=db.queryForList("SELECT "+s.fields+" FROM "+s.table+" WHERE "+column+"=? LIMIT 2",value);
        return rows.size()==1 && value.equals(str(rows.get(0),column)) ? rows.get(0) : Map.of();
    }

    private Finding order(Map<String,Object> row) {
        String status=str(row,"status"), type=str(row,"order_type");
        Ref order=new Ref("ORDER",str(row,"id"));
        boolean initial=!json(str(row,"biz_context"),"/initial_payment_review").isEmpty();
        boolean unpaid=Set.of("pending","pending_checkout","checkout_created").contains(status)
                && !present(str(row,"stripe_session_id")) && row.get("paid_at")==null && old(row,"created_at",86400);
        if(!initial && !unpaid && !Set.of("review_required","quota_failed","disputed").contains(status)) return null;
        if(type.equals("subscription_replacement")) {
            var link=exact(Source.REPLACEMENT,"order_no",str(row,"order_no"));
            if(!link.isEmpty() && str(link,"clerk_user_id").equals(str(row,"clerk_user_id"))) return replacement(link,order);
        }
        if(unpaid && !initial) return tech("BLOCKED",order,"历史未付订单缺少付款页，核实原商品与实际占位。");
        String reason=str(row,"failure_reason");
        if(reason.matches("charge[.]dispute[.][a-z_]+:dp_[a-zA-Z0-9_]{1,125}"))
            return finance("DISPUTE",new Ref("DISPUTE",reason.substring(reason.indexOf(':')+1)),
                    "原订单存在争议，核实冻结范围和响应时限。",order);
        if(type.equals("addon") && reason.matches("checkout_refund_returned:re_[a-zA-Z0-9_-]{1,125}")) {
            return finance("REFUND",new Ref("REFUND",reason.substring(reason.indexOf(':')+1)),
                    "加油包退款退回，核对原退款、原包和实际权益。",order);
        }
        reason=reason.toLowerCase(Locale.ROOT);
        String category=status.equals("disputed") || reason.contains("dispute")?"DISPUTE":
                reason.contains("refund")?"REFUND":status.equals("quota_failed")?"BENEFIT":"PAYMENT";
        String label=switch(type) {
            case "study_pass" -> "Study Pass";
            case "addon","addon_package" -> "加油包";
            default -> "订单";
        };
        return finance(category,order,label+(initial?"首购凭证待核。":"需核实原款、权益与实际履约。"),
                new Ref("ORDER_NO",str(row,"order_no")),new Ref("INVOICE",str(row,"stripe_invoice_id")));
    }

    private Finding event(Map<String,Object> row) {
        String status=str(row,"status"), type=str(row,"event_type"), id=str(row,"object_id");
        if(status.equals("failed") && !old(row,"received_at",86400)) return null;
        if(!present(id)) id=json(str(row,"payload_json"),"/data/object/id");
        Ref event=new Ref("EVENT",str(row,"event_id"));
        boolean invoice=type.startsWith("invoice.") && id.startsWith("in_");
        Ref target=invoice?new Ref("INVOICE",id):event;
        if(!status.equals("review_required")) {
            boolean covered=false;
            Ref dependency=event;
            if(invoice && type.equals("invoice.payment_failed")) {
                var r=exact(Source.RECOVERY,"stripe_invoice_id",id);
                if(matchesMode(r)) dependency=new Ref("RECOVERY",str(r,"id"));
                covered=matchesMode(r) && Set.of("OPEN_MANUAL","OPEN_AUTO").contains(str(r,"status"));
            }
            return tech("WEBHOOK",target,covered?"补款已接管原票，核对后续结果，勿重放。":"死信或长期失败，先核实其他成功路径。",event,dependency);
        }
        if(type.startsWith("charge.dispute.") && id.startsWith("dp_"))
            return finance("DISPUTE",new Ref("DISPUTE",id),"复核争议及举证时限。",event);
        if((type.startsWith("refund.") || type.equals("charge.refund.updated")) && id.startsWith("re_"))
            return finance("REFUND",new Ref("REFUND",id),"按同一退款核对退回及终态。",event);
        if(invoice) {
            var order=exact(Source.ORDER,"stripe_invoice_id",id);
            if(!order.isEmpty()) target=new Ref("ORDER",str(order,"id"));
            return finance("PAYMENT",target,"原票收件待核，不据当前会员状态推断历史权益。",event,new Ref("INVOICE",id));
        }
        return finance("PAYMENT",target,"回调需人工核实，未据时间或金额归并。",event);
    }

    private boolean rejected(Map<String,Object> action,Map<String,Object> original) {
        String key=str(action,"action_key");
        if(!"CREATE_CHECKOUT".equals(str(action,"action_type")) || !"FAILED".equals(str(action,"status"))
                || !key.matches("recovery-replacement:[A-Za-z0-9_-]+:create")
                || action.get("payment_intent_id")!=null || action.get("charge_id")!=null) return false;
        String no=key.split(":")[1];
        var link=exact(Source.REPLACEMENT,"order_no",no);
        var order=exact(Source.ORDER,"order_no",no);
        return !original.isEmpty() && str(original,"id").equals(str(link,"recovery_id"))
                && str(original,"clerk_user_id").equals(str(link,"clerk_user_id"))
                && str(original,"clerk_user_id").equals(str(order,"clerk_user_id"))
                && "CANCELED".equals(str(link,"state")) && link.get("closed_at")!=null
                && link.get("active_subscription_key")==null && link.get("checkout_session_id")==null
                && link.get("new_subscription_id")==null && "subscription_replacement".equals(str(order,"order_type"))
                && "failed".equals(str(order,"status")) && "replacement_checkout_rejected".equals(str(order,"failure_reason"))
                && List.of("stripe_session_id","stripe_subscription_id","stripe_invoice_id","stripe_payment_intent_id","paid_at")
                    .stream().allMatch(field->order.get(field)==null);
    }

    Finding classify(Source s,Map<String,Object> row) {
        String id=str(row,s.key);
        return switch(s) {
            case CANCEL -> finance("RENEWAL",new Ref("CANCEL",BillingReviewCases.digest(List.of(id,time(row,"created_at")))),
                    "取消补偿重试耗尽，核实最新续费意愿与后续扣款。",new Ref("INVOICE",id));
            case RECOVERY -> recovery(row,"补款审核 "+str(row,"review_state")+"，核实原票与权益来源。");
            case REPLACEMENT -> {
                if(!str(row,"state").equals("UNKNOWN") && !old(row,"expires_at",0) && !old(row,"created_at",86400)) yield null;
                var order=exact(Source.ORDER,"order_no",str(row,"order_no"));
                Ref key=!order.isEmpty() && str(order,"clerk_user_id").equals(str(row,"clerk_user_id"))
                        && str(order,"order_type").equals("subscription_replacement") ?
                        new Ref("ORDER",str(order,"id")) : new Ref("REPLACEMENT",id);
                yield replacement(row,key);
            }
            case ACTION -> {
                String type=str(row,"action_type"),status=str(row,"status");
                if(Set.of("UNKNOWN","DISPATCHING").contains(status) && !old(row,"updated_at",7200)) yield null;
                var original=read(Source.RECOVERY,str(row,"recovery_id"));
                if(!original.isEmpty() && !matchesMode(original)) yield null;
                if(rejected(row,original)) yield null;
                if(type.equals("NOTIFY_REVIEW") && str(row,"action_key").endsWith(":delivery-review")) type="SEND_EMAIL";
                if(Set.of("CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE","SEND_EMAIL").contains(type)) {
                    String hour=String.valueOf(time(row,"created_at")/3600);
                    yield tech("DELIVERY",new Ref("CHANNEL",type+"."+hour),"通道 "+type+" 存在未确认任务。",new Ref("ACTION",id));
                }
                String note=type.equals("NOTIFY_REVIEW")?"原资金提醒未确认，请查接手人。":"补款动作 "+type+" 待核实。";
                if(original.isEmpty()) yield finance("RENEWAL",new Ref("ACTION",id),"动作缺少补款原票，核实归属。");
                yield recovery(original,note,new Ref("ACTION",id));
            }
            case ORDER -> order(row);
            case WEBHOOK -> event(row);
            case ATTEMPT -> {
                boolean simulation=str(row,"purchase_scope").equals("simulation_lab_pass");
                if(!old(row,"created_at",simulation?90000:7200)) yield null;
                yield tech("BLOCKED",new Ref("ATTEMPT",id),simulation?"模拟通行证建页超时待核，不读取普通订单主键。":
                        "建页占位长期未决，请核实原请求，勿按时长释放。",new Ref("CHECKOUT",str(row,"session_id")));
            }
            case ADDON -> {
                String[] parts=str(row,"migration_key").split(":");
                if(parts.length!=4 || !parts[0].equals("task-return") || !parts[1].matches("[1-9][0-9]{0,17}")) yield null;
                var grant=read(Source.ADDON,parts[1]);
                boolean verified=!grant.isEmpty() && str(row,"clerk_user_id").equals(str(grant,"clerk_user_id"));
                boolean held=str(row,"status").equals("return_held");
                if(held && verified && !old(row,"created_at",86400)) yield null;
                String order=verified?str(grant,"source_order_id"):"";
                var original=present(order)?read(Source.ORDER,order):Map.<String,Object>of();
                boolean linked=verified && "addon".equals(str(original,"order_type"))
                        && "addon".equals(str(grant,"grant_type")) && "compensation".equals(str(row,"grant_type"))
                        && order.equals(str(row,"source_order_id"))
                        && str(grant,"feature_code").equals(str(row,"feature_code"))
                        && str(grant,"initial_amount").equals(str(original,"quota_amount"))
                        && List.of("clerk_user_id","feature_code","addon_code","stripe_session_id","stripe_payment_intent_id")
                            .stream().allMatch(k->present(str(grant,k)) && str(grant,k).equals(str(original,k)));
                Ref key=linked?new Ref("ORDER",order):new Ref("GRANT",verified?parts[1]:id);
                yield finance("BENEFIT",key,held?"原包待返，核实原包冻结、资格和原款，禁止直接发放。":"原包返额转人工核查。",new Ref("GRANT",id),new Ref("GRANT",verified?parts[1]:id));
            }
            case ALERT -> null;
        };
    }
}
