package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.studyagent.common.datetime.DateTimeFormats;
import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import com.studyagent.infra.service.billing.review.BillingReviewPatrol.Coverage;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/** Independently authorized feeds, normalized receipts and resumable reverse lookups.
 * No external request is executed while holding a connection or a billing row lock. */
@Component
class BillingReviewReconciliation {
    private static final List<String> FEEDS=List.of("DISPUTES","REFUNDS","CHARGES","ORDERS");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String env,shop,account;
    private final long start,budget;
    private final StripeReviewReader reader;
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new SynchronousQueue<>(),
            r->{Thread t=new Thread(r,"billing-review-reconciliation");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardPolicy());

    @Autowired
    BillingReviewReconciliation(JdbcTemplate jdbc,@Value("${billing.review.environment:}") String env,
            @Value("${billing.review.merchant:}") String shop,@Value("${billing.review.account:}") String account,
            @Value("${billing.review.from:}") String start,@Value("${billing.review.budget:}") String budget,
            @Value("${billing.review.reconcile:false}") String enabled,@Value("${billing.review.read-key:}") String key) {
        this(jdbc,env,shop,account,number(start),number(budget),
                "true".equalsIgnoreCase(enabled)?StripeReviewReader.restricted(env,key):null);
    }

    private static long number(String v) {return v.matches("[0-9]{1,11}")?Long.parseLong(v):0;}

    BillingReviewReconciliation(JdbcTemplate jdbc,String env,String shop,String account,long start,long budget,StripeReviewReader reader) {
        var source=Objects.requireNonNull(jdbc.getDataSource());
        db=new JdbcTemplate(source); db.setQueryTimeout(3);
        tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(10);
        this.env=env; this.shop=shop; this.account=account; this.start=start; this.budget=budget;
        this.reader=Environment.configured(env)!=null && shop.matches("[a-zA-Z0-9_-]{1,64}")
                && account.matches("acct_[a-zA-Z0-9]{1,110}") && start>0 && budget>=2 && budget<=1000?reader:null;
    }

    boolean enabled() {return reader!=null;}

    @Scheduled(fixedDelay=60000,initialDelay=45000)
    public void schedule() {
        if(reader!=null) worker.execute(()->run(Instant.now().getEpochSecond()));
    }
    @PreDestroy public void stop() {worker.shutdownNow();}

    private record Work(String kind,String ref,String cursor,Long covered,Long end,int found) {}
    private record Page(List<JsonNode> items,String next) {}
    private static void check(boolean ok) {if(!ok) throw new IllegalStateException("Incomplete reconciliation");}

    private void initialize(long now) {
        if(db.queryForObject("SELECT COUNT(*) FROM billing_review_run WHERE environment=? AND merchant=?",Integer.class,env,shop)==0)
            db.update("INSERT INTO billing_review_run(environment,merchant,account_ref,start_at,hourly_cap,health) VALUES(?,?,?,?,?,'NEW')",
                    env,shop,account,start,budget);
        for(String feed:FEEDS) enqueue(db,env,shop,feed,"",now);
    }

    static void enqueue(JdbcTemplate db,String env,String shop,String kind,String key,long due) {
        if(db.update("UPDATE billing_review_reads SET next_at=LEAST(next_at,?) WHERE environment=? AND merchant=? AND kind=? AND target_ref=? AND target_ref<>''",
                due,env,shop,kind,key)>0) return;
        if(db.queryForObject("SELECT COUNT(*) FROM billing_review_reads WHERE environment=? AND merchant=? AND kind=? AND target_ref=?",
                Integer.class,env,shop,kind,key)==0)
            db.update("INSERT INTO billing_review_reads(environment,merchant,kind,target_ref,next_at,state) VALUES(?,?,?,?,?,'NEW')",
                    env,shop,kind,key,due);
    }

    private Work next(long now) {
        // Persist the rotation across instances. One oldest-page slot for every two urgent slots.
        long turn=db.queryForObject("SELECT turn_no FROM billing_review_run WHERE environment=? AND merchant=?",Long.class,env,shop);
        return db.query("""
            SELECT kind,target_ref,cursor_value,covered_at,window_end,found_count FROM billing_review_reads
            WHERE environment=? AND merchant=? AND next_at<=?
            ORDER BY CASE WHEN kind=? THEN 0 ELSE 1 END,next_at,CASE kind WHEN 'DISPUTE' THEN 0 WHEN 'DISPUTES' THEN 1 WHEN 'REFUNDS' THEN 2
            WHEN 'ORDERS' THEN 3 WHEN 'CHARGES' THEN 4 ELSE 5 END,kind,target_ref LIMIT 1
            """,(rs,n)->new Work(rs.getString(1),rs.getString(2),rs.getString(3),
                    rs.getObject(4,Long.class),rs.getObject(5,Long.class),rs.getInt(6)),env,shop,now,turn%3==0?"DISPUTES":turn%3==1?"DISPUTE":"OLDEST")
                .stream().findFirst().orElse(null);
    }

    private boolean reserve(String owner,long now) {
        return db.update("""
            UPDATE billing_review_run SET requests_used=CASE WHEN hour_slot=? THEN requests_used+1 ELSE 1 END,hour_slot=?
            WHERE environment=? AND merchant=? AND lease_id=? AND (hour_slot<>? OR requests_used<?)
            """,now/3600,now/3600,env,shop,owner,now/3600,budget)==1;
    }

    void run(long now) {
        if(reader==null || now<=start) return;
        String owner=UUID.randomUUID().toString();
        try {
            initialize(now);
            if(next(now)==null || db.update("""
                UPDATE billing_review_run SET lease_id=?,lease_end=?,health='RUNNING'
                WHERE environment=? AND merchant=? AND account_ref=? AND start_at=? AND hourly_cap=? AND lease_end<=? AND blocked_until<=?
                """,owner,now+300,env,shop,account,start,budget,now,now)!=1) return;
            String health="OK";long until=0;
            Work current=null;
            try {
                if(!reserve(owner,now)) {health="BUDGET";until=(now/3600+1)*3600;return;}
                var identity=reader.get("/account",Map.of());
                check(account.equals(identity.path("id").asText()) && "account".equals(identity.path("object").asText()));
                for(int i=1;i<20;i++) {
                    Work w=next(now); current=w;
                    if(w==null) break;
                    if(!w.kind.equals("ORDERS") && !reserve(owner,now)) {
                        health="BUDGET";until=(now/3600+1)*3600;break;
                    }
                    long end=w.end==null?now:w.end;
                    Page page=w.kind.equals("ORDERS")?null:fetch(w,end);
                    tx.executeWithoutResult(status->{
                        fence(owner);
                        commit(w,page,end,now);
                        db.update("UPDATE billing_review_run SET turn_no=turn_no+1 WHERE environment=? AND merchant=?",env,shop);
                    });
                }
            } catch(StripeReviewReader.Limited limited) {
                health="LIMITED";until=now+Math.min(86400,limited.seconds);
            } catch(Exception failure) {
                health="FAILED";until=now+60;
                if(current!=null) {
                    Work w=current;
                    tx.executeWithoutResult(status->{
                        fence(owner);
                        db.update("""
                            UPDATE billing_review_reads SET state='FAILED',checked_at=?,next_at=?
                            WHERE environment=? AND merchant=? AND kind=? AND target_ref=?
                            """,now,now+300,env,shop,w.kind,w.ref);
                    });
                }
            } finally {
                db.update("""
                    UPDATE billing_review_run SET health=?,blocked_until=?,lease_end=0,lease_id=NULL
                    WHERE environment=? AND merchant=? AND lease_id=?
                    """,health,until,env,shop,owner);
            }
        } catch(RuntimeException unavailable) { /* No progress on failure. Expired leases are reclaimable. */ }
    }

    private void fence(String owner) {
        check(owner.equals(db.queryForObject("SELECT lease_id FROM billing_review_run WHERE environment=? AND merchant=? FOR UPDATE",
                String.class,env,shop)));
    }

    private Page fetch(Work w,long end) throws Exception {
        var args=new HashMap<String,String>();
        args.put("limit","10");
        if(!w.cursor.isEmpty()) args.put("starting_after",w.cursor);
        String path;
        switch(w.kind) {
            case "DISPUTES","REFUNDS","CHARGES" -> {
                path="/"+w.kind.toLowerCase(Locale.ROOT);
                args.put("created[gte]",Long.toString(w.covered==null?start:Math.max(start,w.covered-300)));
                args.put("created[lt]",Long.toString(end));
            }
            case "PAYMENT" -> {path="/charges";args.put("payment_intent",w.ref);}
            case "ALLOCATION" -> {
                path="/invoice_payments";args.put("payment[type]","payment_intent");
                args.put("payment[payment_intent]",w.ref);args.put("status","paid");
            }
            case "INVOICE" -> {path="/invoice_payments";args.put("invoice",w.ref);args.put("status","paid");}
            case "SESSION","CHARGE","REFUND","DISPUTE" -> {
                path=(w.kind.equals("SESSION")?"/checkout/sessions":"/"+w.kind.toLowerCase(Locale.ROOT)+"s")+"/"+w.ref;
                var obj=reader.get(path,Map.of());
                check(w.ref.equals(obj.path("id").asText()));
                return new Page(List.of(obj),"");
            }
            default -> throw new IllegalStateException();
        }
        var list=reader.get(path,args);
        check("list".equals(list.path("object").asText()) && list.path("has_more").isBoolean() && list.path("data").isArray());
        var items=new ArrayList<JsonNode>();
        list.get("data").forEach(items::add);
        check(items.size()<=10);
        String cursor="";
        if(list.get("has_more").booleanValue()) {
            check(!items.isEmpty());
            cursor=items.get(items.size()-1).path("id").asText();
            check(cursor.matches("[A-Za-z0-9_]{1,128}") && !cursor.equals(w.cursor));
        }
        return new Page(items,cursor);
    }

    private void commit(Work w,Page page,long end,long now) {
        ReviewCash cash=new ReviewCash(db,env,shop,now);
        long delay=w.kind.equals("CHARGES")||w.kind.equals("ORDERS")?86400:3600;
        String cursor;
        int found=w.found;
        if(page==null) {
            cursor=cash.queueOrders(start,w.covered==null?start:Math.max(start,w.covered-3600),end,w.cursor);
        } else {
            cursor=page.next;
            for(var object:page.items) {
                if(cash.observe(w.kind,w.ref,object)) found++;
            }
            if(cursor.isEmpty() && !w.ref.isEmpty()) {
                if(w.kind.equals("ALLOCATION")) cash.finishAllocation(w.ref);
                if(found==0) cash.missing(w.kind,w.ref);
                if(w.kind.equals("ALLOCATION") || (found>0 && !cash.pending(w.kind,w.ref))) delay=Long.MAX_VALUE-now;
            }
        }
        boolean done=cursor.isEmpty();
        db.update("""
            UPDATE billing_review_reads SET cursor_value=?,window_end=?,covered_at=?,complete_at=CASE WHEN ?=1 THEN ? ELSE complete_at END,
            checked_at=?,state=?,next_at=?,found_count=? WHERE environment=? AND merchant=? AND kind=? AND target_ref=?
            """,cursor,done?null:end,done?Long.valueOf(end):w.covered,done?1:0,now,now,done?"OK":"PARTIAL",
                done?now+delay:now,done?0:found,env,shop,w.kind,w.ref);
    }

    List<Coverage> coverage(long now) {
        if(reader==null) return List.of();
        try {
            var health=db.queryForObject("""
                SELECT health FROM billing_review_run WHERE environment=? AND merchant=? AND account_ref=? AND start_at=? AND hourly_cap=?
                """,String.class,env,shop,account,start,budget);
            var out=new ArrayList<Coverage>();
            for(String feed:FEEDS) {
                out.add(db.queryForObject("""
                    SELECT state,complete_at,covered_at,checked_at FROM billing_review_reads
                    WHERE environment=? AND merchant=? AND kind=? AND target_ref=''
                    """,(rs,n)->{
                    String state=rs.getString(1);
                    if(!Set.of("OK","RUNNING").contains(health)) state=health;
                    else if("OK".equals(state) && rs.getLong(3)<now-(feed.equals("CHARGES")||feed.equals("ORDERS")?90000:3900))
                        state="STALE";
                    return new Coverage(feed,state,rs.getObject(2,Long.class),rs.getObject(3,Long.class),rs.getObject(4,Long.class));
                },env,shop,feed));
            }
            var gaps=db.queryForObject("""
                SELECT COUNT(*) FROM billing_review_reads WHERE environment=? AND merchant=? AND target_ref<>''
                AND (state<>'OK' OR next_at<=?)
                """,Integer.class,env,shop,now);
            String state=Set.of("OK","RUNNING").contains(health)?(gaps==0?"OK":"PARTIAL"):health;
            out.add(db.queryForObject("""
                SELECT COUNT(*),MIN(next_at) FROM billing_review_reads WHERE environment=? AND merchant=? AND target_ref<>'' AND next_at<?
                """,(rs,n)->new Coverage("FOLLOWUP",state,null,null,now,rs.getLong(1),rs.getObject(2,Long.class)),env,shop,Long.MAX_VALUE));
            return out;
        } catch(RuntimeException unavailable) {return List.of(new Coverage("FOLLOWUP","FAILED",null,null,now));}
    }
}
