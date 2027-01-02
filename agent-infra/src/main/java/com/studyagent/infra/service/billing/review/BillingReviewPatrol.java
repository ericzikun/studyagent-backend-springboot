package com.studyagent.infra.service.billing.review;

import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import com.studyagent.service.application.billing.review.CaseWorkflow.Denied;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import static com.studyagent.infra.service.billing.review.LocalReviewSources.*;

@Component
public class BillingReviewPatrol {
    public record Coverage(String name,String state,Long lastSuccess,Long coveredAt,Long checkedAt,Long outstanding,Long nextReview) {
        Coverage(String name,String state,Long lastSuccess,Long coveredAt,Long checkedAt) {
            this(name,state,lastSuccess,coveredAt,checkedAt,null,null);
        }
    }
    public record Notice(String caseRef,String stage,String state,long at) {}
    public record Overview(long open,long mine,long unclaimed,long pendingReview,long soon,long overdue,long high,
                           boolean enabled,boolean delivery,List<Coverage> sources,List<Notice> notices,List<Coverage> reconciliation) {}
    record Dispatch(String env,String queue,String stage,String caseRef) {}
    private BillingReviewReconciliation reconciliation;

    @Autowired
    void setReconciliation(BillingReviewReconciliation reconciliation) {this.reconciliation=reconciliation;}

    private final String env,merchant;
    private final boolean enabled;
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Function<Dispatch,String> sender;
    private final ExecutorService worker=new ThreadPoolExecutor(1,1,0,TimeUnit.SECONDS,new SynchronousQueue<>(),
            r->{Thread t=new Thread(r,"billing-review-patrol");t.setDaemon(true);return t;},new ThreadPoolExecutor.DiscardPolicy());

    @Autowired
    BillingReviewPatrol(JdbcTemplate jdbc,@Value("${billing.review.environment:}") String env,
                        @Value("${billing.review.merchant:}") String merchant,
                        @Value("${billing.review.patrol:false}") String enabled,ReviewDelivery delivery) {
        this(jdbc,env,merchant,"true".equalsIgnoreCase(enabled),delivery.enabled()?delivery::send:null);
    }

    BillingReviewPatrol(JdbcTemplate jdbc,String env,String merchant,boolean enabled,Function<Dispatch,String> sender) {
        this.env=env; this.merchant=merchant; this.sender=sender;
        this.enabled=enabled && Environment.configured(env)!=null && merchant.matches("[a-zA-Z0-9_-]{1,64}");
        var source=Objects.requireNonNull(jdbc.getDataSource());
        db=new JdbcTemplate(source); db.setQueryTimeout(3);
        tx=new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(8);
    }

    @Scheduled(fixedDelay=60000,initialDelay=30000)
    public void schedule() {
        if(enabled) worker.execute(()->cycle(Instant.now().getEpochSecond()));
    }
    @PreDestroy public void stop() {worker.shutdownNow();}

    void cycle(long now) {
        if(!enabled) return;
        var reader=new LocalReviewSources(db,env,now);
        var intake=new ReviewIntake(db,env,merchant,now);
        for(Source s:Source.values()) {
            if(Thread.currentThread().isInterrupted()) return;
            try {
                if(db.queryForObject("SELECT COUNT(*) FROM billing_review_scans WHERE environment=? AND merchant=? AND source_code=?",
                        Integer.class,env,merchant,s.name())==0) {
                    db.update("INSERT INTO billing_review_scans(environment,merchant,source_code,state) VALUES(?,?,?,'NEW')",
                            env,merchant,s.name());
                }
                tx.executeWithoutResult(status->scan(s,now,reader,intake));
            } catch(RuntimeException unavailable) {
                try {
                    db.update("""
                        UPDATE billing_review_scans SET state='FAILED',checked_at=?
                        WHERE environment=? AND merchant=? AND source_code=? AND checked_at<?
                        """,now,env,merchant,s.name(),now);
                } catch(RuntimeException missing) { /* Missing control tables are reported by overview. */ }
            }
        }
        try { notifyDue(now); }
        catch(RuntimeException unavailable) { /* Durable intent stays unconfirmed. Never retry an ambiguous delivery. */ }
    }

    private record Progress(String cursor,Long started,long checked) {}

    private void scan(Source source,long now,LocalReviewSources reader,ReviewIntake intake) {
        var p=db.queryForObject("""
                SELECT cursor_value,started_at,checked_at FROM billing_review_scans
                WHERE environment=? AND merchant=? AND source_code=? FOR UPDATE
                """,(rs,n)->new Progress(rs.getString(1),rs.getObject(2,Long.class),rs.getLong(3)),env,merchant,source.name());
        if(p.checked()>=now) return;
        var page=reader.page(source,p.cursor());
        for(var row:page) {
            if(source==Source.ALERT) intake.legacyAlert(row);
            else intake.accept(source,row,reader.classify(source,row));
        }
        if(source==Source.ORDER && (page.size()==LIMIT || !p.cursor().isEmpty())) {
            for(var row:reader.newestOrders()) intake.accept(source,row,reader.classify(source,row));
        }
        if(source==Source.ACTION) intake.recovered(reader);
        long start=p.started()==null?now:p.started();
        if(page.size()<LIMIT) db.update("""
            UPDATE billing_review_scans SET cursor_value='',started_at=NULL,covered_at=?,complete_at=?,checked_at=?,state='OK'
            WHERE environment=? AND merchant=? AND source_code=?
            """,start,now,now,env,merchant,source.name());
        else db.update("""
            UPDATE billing_review_scans SET cursor_value=?,started_at=?,checked_at=?,state='PARTIAL'
            WHERE environment=? AND merchant=? AND source_code=?
            """,str(page.get(page.size()-1),source.key),start,now,env,merchant,source.name());
    }

    private static final String DEADLINE="LEAST(c.due_at,COALESCE(c.external_at,c.due_at),COALESCE(c.follow_at,c.due_at))";
    private record Reminder(String ref,String queue,String stage,long episode,long version,long deadline,
                            String kind,String subject) {}

    private void notifyDue(long now) {
        var reminders=db.query("""
            SELECT d.case_ref,d.queue_code,d.milestone,d.episode,d.case_version,d.due,d.subject_kind,d.subject_ref FROM (
                SELECT c.case_ref,c.queue_code,c.case_version,c.subject_kind,c.subject_ref,
                 COALESCE((SELECT MAX(a.case_version) FROM billing_review_activities a
                    WHERE a.case_ref=c.case_ref AND a.from_stage='CLOSED' AND a.to_stage<>'CLOSED'),0) AS episode,
                 CASE WHEN @due<=? THEN 'OVERDUE'
                      WHEN c.owner_code IS NULL AND (@due<=? OR c.risk_level='P0' OR c.created_at<=?) THEN 'BACKUP'
                      WHEN c.subject_kind IN ('CANCEL','RECOVERY') THEN NULL
                      WHEN @due<=? THEN 'SOON' ELSE 'FIRST' END AS milestone,
                 @due AS due
                FROM billing_review_cases c WHERE c.environment=? AND c.merchant=? AND c.stage<>'CLOSED'
            ) d LEFT JOIN billing_review_notices n ON n.case_ref=d.case_ref AND n.episode=d.episode AND n.milestone=d.milestone
              AND n.deadline_at=CASE WHEN d.milestone='FIRST' THEN 0 ELSE d.due END
            WHERE d.milestone IS NOT NULL AND (n.id IS NULL OR (n.state='PENDING' AND n.recorded_at<=?) OR (?=1 AND
               (n.state='OFF' OR (n.state='FAILED' AND n.recorded_at<=?))))
            ORDER BY CASE WHEN n.id IS NULL THEN 0 ELSE 1 END,n.recorded_at,d.due,d.case_ref LIMIT 12
            """.replace("@due",DEADLINE),(rs,i)->new Reminder(rs.getString(1),rs.getString(2),rs.getString(3),
                        rs.getLong(4),rs.getLong(5),"FIRST".equals(rs.getString(3))?0:rs.getLong(6),rs.getString(7),rs.getString(8)),
                now,now+7200,now-7200,now+7200,env,merchant,now-60,sender==null?0:1,now-900);
        for(var r:reminders) {
            try {
                if(!Boolean.TRUE.equals(tx.execute(status->reserve(r,now)))) continue;
                // Commit UNKNOWN before network I/O. Lost acknowledgements are never redelivered blindly.
                String outcome=sender.apply(new Dispatch(env,r.queue,r.stage,r.ref));
                if(Set.of("SENT","FAILED","OFF").contains(outcome))
                    db.update("""
                        UPDATE billing_review_notices SET state=?
                        WHERE case_ref=? AND episode=? AND milestone=? AND deadline_at=? AND state='UNKNOWN'
                        """,outcome,r.ref,r.episode,r.stage,r.deadline);
            } catch(RuntimeException ambiguous) { /* Other cases can still advance. */ }
        }
    }

    private boolean reserve(Reminder r,long now) {
        long version=db.queryForObject("SELECT case_version FROM billing_review_cases WHERE case_ref=? FOR UPDATE",Long.class,r.ref);
        if(version!=r.version) return false;
        String state;
        try {state=legacyState(r,now);}
        catch(org.springframework.dao.DataAccessException unavailable) {
            // An unreadable previous channel cannot prove non-delivery. Let later cases advance.
            state="PENDING";
        }
        if(state==null) state=sender==null?"OFF":"UNKNOWN";
        int changed=db.update("""
                UPDATE billing_review_notices SET state=?,recorded_at=?
                WHERE case_ref=? AND episode=? AND milestone=? AND deadline_at=?
                AND (state IN ('OFF','PENDING') OR (state='FAILED' AND recorded_at<=?))
                """,state,now,r.ref,r.episode,r.stage,r.deadline,now-900);
        if(changed==0) {
            if(db.queryForObject("SELECT COUNT(*) FROM billing_review_notices WHERE case_ref=? AND episode=? AND milestone=? AND deadline_at=?",
                    Integer.class,r.ref,r.episode,r.stage,r.deadline)>0) return false;
            db.update("INSERT INTO billing_review_notices(case_ref,milestone,episode,deadline_at,state,recorded_at) VALUES(?,?,?,?,?,?)",
                    r.ref,r.stage,r.episode,r.deadline,state,now);
        }
        return state.equals("UNKNOWN");
    }

    // Check the exact original occurrence even if its scan cursor has not reached this page.
    private String legacyState(Reminder r,long now) {
        if(r.episode!=0) return null;
        var intake=new ReviewIntake(db,env,merchant,now);
        if(r.kind.equals("CANCEL")) {
            for(String invoice:db.queryForList("SELECT source_key FROM billing_review_sources WHERE case_ref=? AND source_code='CANCEL'",
                    String.class,r.ref)) {
                for(var alert:db.queryForList("SELECT "+Source.ALERT.fields+" FROM renewal_cancellation_alerts WHERE invoice_id=? ORDER BY id DESC LIMIT 32",invoice)) {
                    if(!r.subject.equals(BillingReviewCases.digest(List.of(str(alert,"invoice_id"),time(alert,"task_created_at"))))) continue;
                    intake.legacyAlert(alert);
                    return str(alert,"stage").equals("3") || str(alert,"last_error").equals("ESCALATION_UNCONFIRMED") ? "LEGACY" : null;
                }
            }
        } else if(r.kind.equals("RECOVERY")) {
            String key="recovery:"+r.subject+":review:"+r.deadline;
            for(var action:db.queryForList("SELECT action_key,status FROM subscription_payment_recovery_actions WHERE recovery_id=? AND action_key=? AND action_type='NOTIFY_REVIEW'",
                    Long.parseLong(r.subject),key)) {
                if(!key.equals(str(action,"action_key"))) continue;
                String state=switch(str(action,"status")) {
                    case "SUCCEEDED" -> "SENT";
                    case "FAILED","SKIPPED" -> "FAILED";
                    case "READY" -> "PENDING";
                    default -> "UNKNOWN";
                };
                intake.history(r.ref,"RECOVERY",state,r.deadline);
                return state.equals("FAILED")?null:state.equals("PENDING")?"PENDING":"LEGACY";
            }
        }
        return null;
    }

    Overview overview(JdbcTemplate jdbc,String environment,String shop,String actor,Map<String,Set<String>> roles) {
        if(!merchant.equals(shop) || !env.equals(environment)) throw new Denied();
        long now=Instant.now().getEpochSecond();
        List<Object> scope=new ArrayList<>(List.of(env,merchant));
        StringJoiner queues=new StringJoiner(" OR ","(",")");
        roles.forEach((queue,rights)->{
            queues.add(rights.equals(Set.of("REVIEW"))?"(c.queue_code=? AND c.stage='REVIEW')":"c.queue_code=?");
            scope.add(queue);
        });
        String where=" WHERE c.environment=? AND c.merchant=? AND "+queues;
        var params=new ArrayList<Object>(List.of(actor,now,now+7200,now));params.addAll(scope);
        long[] counts=jdbc.queryForObject("""
            SELECT COUNT(*),SUM(CASE WHEN c.owner_code=? THEN 1 ELSE 0 END),
            SUM(CASE WHEN c.stage='OPEN' THEN 1 ELSE 0 END),SUM(CASE WHEN c.stage='REVIEW' THEN 1 ELSE 0 END),
            SUM(CASE WHEN @due>? AND @due<=? THEN 1 ELSE 0 END),SUM(CASE WHEN @due<=? THEN 1 ELSE 0 END),
            SUM(CASE WHEN c.risk_level IN ('P0','P1') THEN 1 ELSE 0 END)
            FROM billing_review_cases c
            """.replace("@due",DEADLINE)+where+" AND c.stage<>'CLOSED'",(rs,n)->{
                long[] out=new long[7]; for(int i=0;i<7;i++)out[i]=rs.getLong(i+1); return out;
            },params.toArray());
        Map<String,Coverage> progress=new HashMap<>();
        if(enabled) jdbc.query("""
            SELECT source_code,state,complete_at,covered_at,checked_at FROM billing_review_scans WHERE environment=? AND merchant=?
            """,rs->{
                long checked=rs.getLong(5);
                String state=checked<now-300?"STALE":rs.getString(2);
                progress.put(rs.getString(1),new Coverage(rs.getString(1),state,rs.getObject(3,Long.class),
                        rs.getObject(4,Long.class),checked));
            },env,merchant);
        boolean finance=roles.containsKey("FINANCE"), tech=roles.containsKey("TECHNICAL");
        List<Coverage> sources=Arrays.stream(Source.values()).filter(s->switch(s){
            case CANCEL,ALERT,RECOVERY,REPLACEMENT,ADDON -> finance;
            case ATTEMPT -> tech;
            default -> true;
        }).map(s->progress.getOrDefault(s.name(),new Coverage(s.name(),enabled?"NEW":"OFF",null,null,null))).toList();
        List<Notice> notices=enabled?jdbc.query("""
            SELECT c.case_ref,n.milestone,n.state,n.recorded_at FROM billing_review_notices n
            JOIN billing_review_cases c ON c.case_ref=n.case_ref
            """+where+" ORDER BY n.id DESC LIMIT 30",(rs,n)->new Notice(rs.getString(1),rs.getString(2),rs.getString(3),rs.getLong(4)),scope.toArray()):List.of();
        return new Overview(counts[0],counts[1],counts[2],counts[3],counts[4],counts[5],counts[6],
                enabled,enabled && sender!=null,sources,notices,
                reconciliation!=null && finance && roles.get("FINANCE").contains("FINANCE") ?
                        reconciliation.coverage(now) : List.of());
    }
}
