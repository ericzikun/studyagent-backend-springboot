package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.studyagent.common.datetime.DateTimeFormats;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Instant;
import java.util.*;
import static com.studyagent.infra.service.billing.review.LocalReviewSources.*;
import static com.studyagent.service.application.billing.review.CaseWorkflow.*;

/** Only normalized receipts and exact object relationships cross into the case journal. */
record ReviewCash(JdbcTemplate db,String env,String shop,long now) {
    private static final long DAY=86400;
    private record Receipt(String id,String kind,String charge,String payment,String currency,long amount,
                           String status,Long deadline,long created) {}
    private static final String COLUMNS="object_ref,kind,charge_ref,payment_ref,currency,amount_minor,status,deadline_at,created_at";
    private static final String ORDER="SELECT id,clerk_user_id,order_type,status,stripe_payment_intent_id,stripe_invoice_id,stripe_session_id,currency,price_cents FROM recharge_orders ";
    private static void verify(boolean value) {if(!value) throw new IllegalStateException("Unverified receipt");}
    private static String id(JsonNode obj,String field,String prefix) {
        var node=obj.path(field);
        if(node.isObject()) node=node.path("id");
        String value=node.asText("");
        verify(value.length()<=128 && value.matches(prefix+"_[A-Za-z0-9_]+"));return value;
    }
    private static long number(JsonNode obj,String field) {
        JsonNode value=obj.path(field);
        verify(value.isIntegralNumber() && value.canConvertToLong() && value.longValue()>=0);
        return value.longValue();
    }

    private List<Receipt> rows(String where,String param) {
        return db.query("SELECT "+COLUMNS+" FROM billing_review_cash WHERE environment=? AND merchant=? AND "+where+"=? ORDER BY object_ref",
                (rs,n)->new Receipt(rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),
                        rs.getLong(6),rs.getString(7),rs.getObject(8,Long.class),rs.getLong(9)),env,shop,param);
    }

    private void enqueue(String kind,String key,long when) {
        BillingReviewReconciliation.enqueue(db,env,shop,kind,key,when);
    }

    private List<Map<String,Object>> orders(String column,String value) {
        if(!present(value)) return List.of();
        var rows=db.queryForList(ORDER+" WHERE "+column+"=? ORDER BY id LIMIT 11",value);
        verify(rows.size()<=10);
        return rows.stream().filter(r->value.equals(str(r,column))).toList();
    }

    String queueOrders(long start,long since,long end,String cursor) {
        var orders=db.queryForList(ORDER+"""
             WHERE id>? AND paid_at>=? AND paid_at<? AND (paid_at>=? OR updated_at>=? OR created_at>=?)
             ORDER BY id LIMIT 32
             """,cursor.isEmpty()?0L:Long.parseLong(cursor),DateTimeFormats.fromInstant(Instant.ofEpochSecond(start)),
                DateTimeFormats.fromInstant(Instant.ofEpochSecond(end)),DateTimeFormats.fromInstant(Instant.ofEpochSecond(since)),
                DateTimeFormats.fromInstant(Instant.ofEpochSecond(since)),DateTimeFormats.fromInstant(Instant.ofEpochSecond(since)));
        for(var order:orders) {
            String payment=str(order,"stripe_payment_intent_id"), invoice=str(order,"stripe_invoice_id"), session=str(order,"stripe_session_id");
            boolean hasPayment=payment.matches("pi_[A-Za-z0-9_]{1,125}");
            if(hasPayment) enqueue("PAYMENT",payment,now);
            if(invoice.matches("in_[A-Za-z0-9_]{1,125}")) enqueue("INVOICE",invoice,now);
            else if(hasPayment) continue;
            else if(session.matches("cs_[A-Za-z0-9_]{1,125}")) enqueue("SESSION",session,now);
            else unknown(order,"缺少可验证的付款编号，实收待核。");
        }
        return orders.size()==32?str(orders.get(31),"id"):"";
    }

    private void unknown(Map<String,Object> order,String note) {
        String key=str(order,"id");
        issue("order_"+key,"PAYMENT",new Ref("ORDER",key),List.of(),note,null);
    }

    void missing(String kind,String key) {
        String column=switch(kind) {
            case "PAYMENT" -> "stripe_payment_intent_id";
            case "INVOICE" -> "stripe_invoice_id";
            case "SESSION" -> "stripe_session_id";
            default -> null;
        };
        if(column==null) return;
        for(var order:kind.equals("PAYMENT")?linked(key):orders(column,key)) {
            String session=str(order,"stripe_session_id");
            if(kind.equals("INVOICE") && present(str(order,"stripe_payment_intent_id"))) continue;
            if(kind.equals("INVOICE") && session.matches("cs_[a-zA-Z0-9_]{1,125}")) enqueue("SESSION",session,now);
            else unknown(order,"本地已付，未取得对应成功实收，待核。");
        }
    }

    private List<Map<String,Object>> linked(String payment) {
        var out=new ArrayList<Map<String,Object>>(orders("stripe_payment_intent_id",payment));
        var links=db.queryForList("""
            SELECT order_id,invoice_ref,session_ref FROM billing_review_payment_links
            WHERE environment=? AND merchant=? AND payment_ref=? LIMIT 11
            """,env,shop,payment);
        verify(links.size()<=10);
        for(var l:links) {
            for(var order:orders("id",str(l,"order_id"))) {
                if(present(str(order,"stripe_payment_intent_id")) && !payment.equals(str(order,"stripe_payment_intent_id"))) continue;
                if(present(str(l,"invoice_ref")) && !str(l,"invoice_ref").equals(str(order,"stripe_invoice_id"))) continue;
                if(present(str(l,"session_ref")) && !str(l,"session_ref").equals(str(order,"stripe_session_id"))) continue;
                if(!out.contains(order)) out.add(order);
            }
        }
        out.sort(Comparator.comparing(o->str(o,"id")));
        return out;
    }

    private boolean link(String kind,String target,JsonNode obj) {
        boolean reverse=kind.equals("ALLOCATION");
        boolean invoice=reverse || kind.equals("INVOICE");
        String expectedPayment=reverse?target:null;
        if(reverse) target=id(obj,"invoice","in");
        verify((invoice?"invoice_payment":"checkout.session").equals(obj.path("object").asText()));
        String source=id(obj,"id",invoice?"inpay":"cs");
        if(invoice) verify(target.equals(id(obj,"invoice","in")) && "paid".equals(obj.path("status").asText()));
        else verify(source.equals(target));
        if(!invoice && !"paid".equals(obj.path("payment_status").asText())) return false;
        var branch=invoice?obj.path("payment"):obj;
        if(invoice && !"payment_intent".equals(branch.path("type").asText())) return false;
        String payment=id(branch,"payment_intent","pi");
        if(reverse) verify(payment.equals(expectedPayment));
        String currency=obj.path("currency").asText().toUpperCase(Locale.ROOT);
        long amount=number(obj,invoice?"amount_paid":"amount_total");
        verify(currency.matches("[A-Z]{3}") && amount>0);
        var local=orders(invoice?"stripe_invoice_id":"stripe_session_id",target);
        if(local.isEmpty() && reverse) return false;
        verify(local.size()==1);
        var row=local.get(0);
        if(!currency.equalsIgnoreCase(str(row,"currency")) || (present(str(row,"stripe_payment_intent_id"))
                && !payment.equals(str(row,"stripe_payment_intent_id")))) {
            unknown(row,"付款分配与订单归属或币种冲突，待核。");return false;
        }
        long orderId=Long.parseLong(str(row,"id"));
        var prior=db.queryForList("SELECT payment_ref,amount_minor,currency FROM billing_review_payment_links WHERE environment=? AND merchant=? AND source_ref=? AND order_id=?",
                env,shop,source,orderId);
        if(prior.isEmpty()) db.update("""
            INSERT INTO billing_review_payment_links(environment,merchant,source_ref,order_id,payment_ref,invoice_ref,session_ref,amount_minor,currency)
            VALUES(?,?,?,?,?,?,?,?,?)
            """,env,shop,source,orderId,payment,invoice?target:null,invoice?null:target,amount,currency);
        else verify(payment.equals(str(prior.get(0),"payment_ref")) && currency.equals(str(prior.get(0),"currency"))
                && Long.toString(amount).equals(str(prior.get(0),"amount_minor")));
        if(!reverse) {
            enqueue("PAYMENT",payment,now);
            finishAllocation(payment);
        }
        return true;
    }

    void finishAllocation(String payment) {
        for(var entry:rows("payment_ref",payment)) if(entry.kind.equals("charge")) assess(entry.id);
    }

    boolean observe(String feed,String ref,JsonNode obj) {
        String kind=obj.path("object").asText();
        if(!kind.equals("refund") || obj.has("livemode"))
            verify(obj.path("livemode").isBoolean() && obj.get("livemode").booleanValue()==env.equals("LIVE"));
        if(feed.equals("INVOICE") || feed.equals("SESSION") || feed.equals("ALLOCATION")) return link(feed,ref,obj);
        verify(switch(feed) {
            case "CHARGES","CHARGE","PAYMENT" -> kind.equals("charge");
            case "DISPUTES","DISPUTE" -> kind.equals("dispute");
            case "REFUNDS","REFUND" -> kind.equals("refund");
            default -> false;
        });
        String key=id(obj,"id",kind.equals("charge")?"ch":kind.equals("refund")?"re":"dp");
        String status=obj.path("status").asText();
        String currency=obj.path("currency").asText().toUpperCase(Locale.ROOT);
        String pi=obj.hasNonNull("payment_intent")?id(obj,"payment_intent","pi"):null;
        if(feed.equals("PAYMENT")) verify(ref.equals(pi));
        verify(currency.matches("[A-Z]{3}") && status.matches("[a-z_]{1,48}"));
        boolean charge=kind.equals("charge");
        if(charge && !(status.equals("succeeded") && obj.path("paid").asBoolean() && obj.path("captured").asBoolean())) return false;
        long amount=number(obj,charge?"amount_captured":"amount");
        if(amount==0) return false;
        String parent=charge?key:obj.hasNonNull("charge")?id(obj,"charge","ch"):null;
        var evidence=obj.path("evidence_details");
        Long deadline=kind.equals("dispute") && evidence.hasNonNull("due_by")?number(evidence,"due_by"):null;
        Receipt r=new Receipt(key,kind,parent,pi,currency,amount,status,deadline,number(obj,"created"));
        var old=rows("object_ref",key);
        if(old.isEmpty()) {
            db.update("INSERT INTO billing_review_cash(environment,merchant,"+COLUMNS+",observed_at) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                    env,shop,key,kind,parent,pi,currency,amount,status,deadline,r.created,now);
        } else {
            Receipt before=old.get(0);
            verify(Objects.equals(parent,before.charge)&&Objects.equals(pi,before.payment)&&currency.equals(before.currency)
                    && amount==before.amount && r.created==before.created);
            if(regresses(before,r)) return true;
            db.update("UPDATE billing_review_cash SET status=?,deadline_at=?,observed_at=? WHERE environment=? AND merchant=? AND object_ref=?",
                    status,deadline,now,env,shop,key);
        }
        if(charge && obj.hasNonNull("amount_refunded"))
            db.update("UPDATE billing_review_cash SET reported_refund=? WHERE environment=? AND merchant=? AND object_ref=?",
                    number(obj,"amount_refunded"),env,shop,key);
        if(!charge && !feed.equals(kind.toUpperCase(Locale.ROOT)) && pending(kind.toUpperCase(Locale.ROOT),key)) {
            String watch=kind.toUpperCase(Locale.ROOT);
            enqueue(watch,key,now+3600);
            db.update("""
                UPDATE billing_review_reads SET state='OK',checked_at=?,complete_at=?
                WHERE environment=? AND merchant=? AND kind=? AND target_ref=? AND state='NEW' AND next_at>?
                """,now,now,env,shop,watch,key,now);
        }
        if(parent==null || rows("object_ref",parent).isEmpty()) {
            if(parent!=null) enqueue("CHARGE",parent,now);
            if(pi!=null && parent==null) enqueue("PAYMENT",pi,now);
            if(parent==null || !r.status.equals("succeeded") || alreadyTracked(r))
                recordItem(r,List.of(),"原扣款待核",false);
        } else {
            if(charge) db.update("UPDATE billing_review_reads SET state='OK',complete_at=?,next_at=? WHERE environment=? AND merchant=? AND kind='CHARGE' AND target_ref=?",
                    now,Long.MAX_VALUE,env,shop,key);
            if(charge && pi!=null && linked(pi).isEmpty()) {
                if(db.queryForObject("SELECT COUNT(*) FROM billing_review_reads WHERE environment=? AND merchant=? AND kind='ALLOCATION' AND target_ref=?",
                        Integer.class,env,shop,pi)==0) enqueue("ALLOCATION",pi,now);
            }
            if(kind.equals("refund") && !old.contains(r) && reported(parent)!=null)
                enqueue("CHARGE",parent,now);
            assess(parent);
        }
        return true;
    }

    private boolean regresses(Receipt prior,Receipt next) {
        if(prior.status.equals(next.status)) return false;
        if(prior.kind.equals("refund")) {
            if(Set.of("failed","canceled").contains(prior.status)) return true;
            return prior.status.equals("succeeded") && !next.status.equals("failed");
        }
        return Set.of("won","lost","warning_closed","prevented").contains(prior.status);
    }

    boolean pending(String kind,String key) {
        if(!Set.of("REFUND","DISPUTE").contains(kind)) return false;
        var r=rows("object_ref",key).get(0);
        if(kind.equals("REFUND")) return !Set.of("failed","canceled").contains(r.status)
                && (!r.status.equals("succeeded") || now-r.created<7*DAY);
        return !Set.of("won","lost","warning_closed","prevented").contains(r.status);
    }

    private void issue(String source,String category,Ref key,List<Ref> refs,String note,Long deadline) {
        String risk=deadline!=null && deadline<=now+DAY?"P0":"P1";
        new ReviewIntake(db,env,shop,now).stripe(source,new Finding("FINANCE",category,risk,key,refs,note,deadline));
    }

    private void recordItem(Receipt r,List<Ref> refs,String totals,boolean matched) {
        boolean dispute=r.kind.equals("dispute");
        String type=dispute?"DISPUTE":"REFUND";
        boolean needsResponse=r.status.endsWith("needs_response");
        Long due=needsResponse?r.deadline:null;
        if(!dispute && r.status.equals("succeeded") && matched && !alreadyTracked(r)) return;
        if(dispute && r.status.equals("won") && !alreadyTracked(r)) return;
        String note=type+" "+r.status+" · "+r.currency+" "+r.amount+"（最小单位） · "+totals;
        if(needsResponse && due==null) note+=" · 举证期限待核";
        issue(r.id,type,new Ref(type,r.id),refs,note,due);
    }

    private boolean alreadyTracked(Receipt r) {
        return db.queryForObject("SELECT COUNT(*) FROM billing_review_cases WHERE environment=? AND merchant=? AND subject_kind=? AND subject_ref=?",
                Integer.class,env,shop,r.kind.toUpperCase(Locale.ROOT),r.id)>0;
    }

    private Long reported(String charge) {
        return db.queryForObject("SELECT reported_refund FROM billing_review_cash WHERE environment=? AND merchant=? AND object_ref=?",
                Long.class,env,shop,charge);
    }

    private void assess(String chargeId) {
        var entries=rows("charge_ref",chargeId);
        var paid=entries.stream().filter(r->r.kind.equals("charge")).findFirst().orElseThrow();
        var orders=paid.payment==null?List.<Map<String,Object>>of():linked(paid.payment);
        var refs=new ArrayList<Ref>();
        refs.add(new Ref("CHARGE",chargeId));
        if(paid.payment!=null) refs.add(new Ref("PAYMENT",paid.payment));
        boolean matched=orders.size()==1 && paid.currency.equalsIgnoreCase(str(orders.get(0),"currency"));
        if(matched) {
            var splits=db.queryForList("SELECT amount_minor,currency FROM billing_review_payment_links WHERE environment=? AND merchant=? AND payment_ref=?",
                    env,shop,paid.payment);
            matched=splits.stream().allMatch(l->Long.toString(paid.amount).equals(str(l,"amount_minor"))
                    && paid.currency.equals(str(l,"currency")));
        }
        if(matched) refs.add(new Ref("ORDER",str(orders.get(0),"id")));
        else refs.removeIf(ref->ref.kind().equals("PAYMENT"));
        long refunded=0,failed=0,pending=0;
        for(var r:entries) {
            if(!valid(r,paid) || !r.kind.equals("refund")) continue;
            switch(r.status) {
                case "succeeded" -> refunded=Math.addExact(refunded,r.amount);
                case "failed","canceled" -> failed=Math.addExact(failed,r.amount);
                default -> pending=Math.addExact(pending,r.amount);
            }
        }
        String totals=paid.currency+" 最小单位 · 实收 "+paid.amount+" · 已退 "+refunded+" · 退回或失败 "+failed+" · 在途 "+pending;
        Long reported=reported(chargeId);
        boolean gap=reported!=null && reported!=refunded;
        if(gap) totals+=" · 分笔与汇总不一致，累计待核";
        for(var r:entries) if(!r.kind.equals("charge")) {
            if(valid(r,paid)) recordItem(r,refs,totals,matched);
            else recordItem(r,List.of(),"币种或付款归属冲突，未计入合计",false);
        }
        if(orders.isEmpty() && paid.payment!=null) {
            var passes=db.queryForList("SELECT stripe_payment_intent_id,status,expires_at FROM simulation_lab_passes WHERE stripe_payment_intent_id=? LIMIT 2",paid.payment);
            if(passes.size()==1 && paid.payment.equals(str(passes.get(0),"stripe_payment_intent_id"))) {
                var pass=passes.get(0);
                boolean active=str(pass,"status").equals("active") && time(pass,"expires_at")>now;
                if(gap || (refunded>=paid.amount)==active)
                    issue(chargeId,"BENEFIT",new Ref("CHARGE",chargeId),refs,totals+" · 模拟通行证原款与资格待核。",null);
                return;
            }
        }
        if(!matched || gap || refunded>paid.amount) {
            issue(chargeId,"PAYMENT",new Ref("CHARGE",chargeId),List.of(),totals+" · 订单归属或金额待核。",null);
            return;
        }
        var order=orders.get(0);
        Ref key=new Ref("ORDER",str(order,"id"));
        int charges=db.queryForObject("""
            SELECT COUNT(DISTINCT object_ref) FROM billing_review_cash WHERE environment=? AND merchant=? AND kind='charge'
            AND (payment_ref=? OR payment_ref IN (SELECT payment_ref FROM billing_review_payment_links
                WHERE environment=? AND merchant=? AND order_id=?))
            """,Integer.class,env,shop,paid.payment,env,shop,Long.parseLong(key.id()));
        if(charges>1) issue(chargeId,"DOUBLE",key,refs,totals+" · 同一订单有多笔实收，请核对分次付款及重复收款。",null);
        if(tracked("PAYMENT",new Ref("CHARGE",chargeId),chargeId))
            issue(chargeId,"PAYMENT",new Ref("CHARGE",chargeId),refs,totals+" · 已找到关联订单，请重新核实原结论。",null);
        if(tracked("PAYMENT",key,"order_"+key.id()))
            issue("order_"+key.id(),"PAYMENT",key,refs,totals+" · 已取得付款依据，请重新核实。",null);
        String benefit=benefit(order);
        String reason=null;
        if(refunded==paid.amount && Set.of("ACTIVE","GRANTED","UNKNOWN").contains(benefit)) reason="全退后需核实原订单剩余权益，不能据历史发放判断当前可用。";
        else if(refunded<paid.amount) {
            if(!Set.of("completed","switched","partially_refunded").contains(str(order,"status")))
                reason="本地订单未确认履约或已受限，需核实是否误失权。";
            else if(benefit.equals("UNKNOWN")) reason="未找到直接发放凭证，履约待核，不能据此判定漏发。";
            else if(benefit.equals("HELD")) reason="原权益受限，核查退款、争议和可用性。";
        }
        if(reason==null && tracked("BENEFIT",key,chargeId)) reason="原款或履约证据已更新，请重评，不自动归档。";
        if(reason!=null) issue(chargeId,"BENEFIT",key,refs,totals+" · "+reason,null);
    }

    private boolean tracked(String category,Ref key,String source) {
        return db.queryForObject("""
            SELECT COUNT(*) FROM billing_review_cases c JOIN billing_review_sources s ON c.case_ref=s.case_ref
            WHERE c.environment=? AND c.merchant=? AND c.queue_code='FINANCE' AND c.category=? AND c.subject_kind=?
            AND c.subject_ref=? AND s.source_code='STRIPE' AND s.source_key=?
            """,Integer.class,env,shop,category,key.kind(),key.id(),source)>0;
    }

    private boolean valid(Receipt item,Receipt paid) {
        return item.currency.equals(paid.currency) && (item.payment==null || item.payment.equals(paid.payment));
    }

    // A decision can only use local, complete observations. Never fetch provider data on a case request.
    record Verification(String digest,boolean simulation) {}
    static Verification proof(JdbcTemplate db,String caseRef,boolean decision,Set<String> orderIds,List<List<String>> refs) {
        var keys=db.queryForList("""
            SELECT c.environment,c.merchant,s.source_key FROM billing_review_cases c
            LEFT JOIN billing_review_sources s ON s.case_ref=c.case_ref AND s.source_code='STRIPE'
            WHERE c.case_ref=? ORDER BY s.source_key
            """,caseRef);
        String env=str(keys.get(0),"environment"),shop=str(keys.get(0),"merchant");
        long now=Instant.now().getEpochSecond();
        var cash=new ReviewCash(db,env,shop,now);
        var targets=new TreeSet<String>();
        var summary=new ArrayList<Object>();
        for(var row:keys) if(present(str(row,"source_key"))) targets.add(str(row,"source_key"));
        for(var ref:refs) if(Set.of("REFUND","CHARGE","PAYMENT","DISPUTE","INVOICE","CHECKOUT").contains(ref.get(0)))
            targets.add(ref.get(1));
        for(String orderId:orderIds) {
            for(var order:cash.orders("id",orderId)) {
                for(String col:List.of("stripe_invoice_id","stripe_payment_intent_id","stripe_session_id"))
                    if(present(str(order,col))) targets.add(str(order,col));
                summary.add(cash.benefit(order));
            }
            targets.addAll(db.queryForList("SELECT payment_ref FROM billing_review_payment_links WHERE environment=? AND merchant=? AND order_id=?",
                    String.class,env,shop,Long.parseLong(orderId)));
        }
        var receipts=new TreeMap<String,Receipt>();
        for(String key:List.copyOf(targets)) {
            for(var r:cash.rows("object_ref",key)) {
                receipts.put(r.id,r);
                if(r.payment!=null) targets.add(r.payment);
                if(r.charge!=null) targets.add(r.charge);
            }
        }
        for(String target:List.copyOf(targets)) if(target.startsWith("pi_"))
            for(var r:cash.rows("payment_ref",target)) {
                receipts.put(r.id,r);
                if(r.charge!=null) targets.add(r.charge);
            }
        for(String target:List.copyOf(targets)) if(target.startsWith("ch_"))
            for(var r:cash.rows("charge_ref",target)) receipts.put(r.id,r);
        targets.addAll(receipts.keySet());
        boolean simulation=false;
        for(Receipt r:receipts.values()) if(r.kind.equals("charge")) {
            Long reported=cash.reported(r.id);
            long refunds=0;
            for(var child:receipts.values()) if(child.kind.equals("refund") && child.status.equals("succeeded")
                    && r.id.equals(child.charge) && cash.valid(child,r)) refunds=Math.addExact(refunds,child.amount);
            if(decision && (refunds>r.amount || (reported!=null && reported!=refunds))) throw new Conflict();
            summary.add(reported);
            if(r.payment!=null) {
                var payments=db.queryForList("""
                    SELECT source_ref,amount_minor,currency,order_id FROM billing_review_payment_links
                    WHERE environment=? AND merchant=? AND payment_ref=? ORDER BY source_ref,order_id
                    """,env,shop,r.payment);
                summary.add(payments);
                var passes=db.queryForList("""
                    SELECT id,stripe_payment_intent_id,status,expires_at FROM simulation_lab_passes
                    WHERE stripe_payment_intent_id=? LIMIT 2
                    """,r.payment);
                if(passes.size()==1 && r.payment.equals(str(passes.get(0),"stripe_payment_intent_id"))
                        && cash.linked(r.payment).isEmpty() && refs.contains(List.of("CHARGE",r.id))) {
                    simulation=true;
                    summary.add(LocalReviewSources.fingerprint(passes.get(0)));
                }
            }
        }
        if(decision) {
            String health=db.queryForObject("SELECT health FROM billing_review_run WHERE environment=? AND merchant=?",
                    String.class,env,shop);
            if(!Set.of("RUNNING","OK").contains(health) || db.queryForObject("""
                SELECT COUNT(*) FROM billing_review_reads WHERE environment=? AND merchant=? AND target_ref=''
                  AND state='OK' AND covered_at>=CASE WHEN kind IN ('CHARGES','ORDERS') THEN ? ELSE ? END
                """,Integer.class,env,shop,now-90000,now-3900)!=4) throw new Conflict();
            for(String id:targets) if(db.queryForObject("""
                SELECT COUNT(*) FROM billing_review_reads WHERE environment=? AND merchant=? AND target_ref=?
                AND (state<>'OK' OR next_at<=?)
                """,Integer.class,env,shop,id,now)>0) throw new Conflict();
            for(var r:receipts.values()) {
                if(r.kind.equals("dispute") && !Set.of("lost","won","warning_closed","prevented").contains(r.status)
                        || r.kind.equals("refund") && !Set.of("succeeded","failed","canceled").contains(r.status)) throw new Conflict();
            }
        }
        summary.add(receipts);
        return new Verification(BillingReviewCases.digest(summary),simulation);
    }

    private String benefit(Map<String,Object> order) {
        String user=str(order,"clerk_user_id"),invoice=str(order,"stripe_invoice_id");
        long id=Long.parseLong(str(order,"id"));
        if(!present(user)) return "UNKNOWN";
        String type=str(order,"order_type");
        if(type.equals("addon") || type.equals("study_pass")) {
            String from=type.equals("addon")?"user_addon_grants WHERE source_order_id=? AND grant_type='addon'":"study_passes WHERE order_id=?";
            var records=db.queryForList("SELECT clerk_user_id,status,expires_at FROM "+from+" LIMIT 16",id);
            for(var grant:records) if(user.equals(str(grant,"clerk_user_id"))) {
                if(str(grant,"status").equals("active") && (grant.get("expires_at")==null||time(grant,"expires_at")>now))return "ACTIVE";
                if(Set.of("disputed","refunded","revoked","paused").contains(str(grant,"status")))return "HELD";
            }
        } else if(present(invoice)) {
            var grants=db.queryForList("""
                SELECT clerk_user_id,invoice_id FROM quota_ledger
                WHERE clerk_user_id=? AND invoice_id=? AND ledger_type='plan_reset' AND amount>0 LIMIT 16
                """,user,invoice);
            for(var grant:grants) if(user.equals(str(grant,"clerk_user_id")) && invoice.equals(str(grant,"invoice_id")))return "GRANTED";
        }
        return "UNKNOWN";
    }
}
