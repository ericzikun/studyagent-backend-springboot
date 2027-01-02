package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.service.application.billing.review.CaseWorkflow.*;
import static com.studyagent.service.application.billing.review.CaseWorkflow.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Semaphore;
import java.util.function.Function;

/** Manual cases only. All mutations and their immutable journal entries commit together. */
@Service
public class BillingReviewCases {
    private final String merchant;
    private BillingReviewReconciliation reconciliation;

    @org.springframework.beans.factory.annotation.Autowired
    void setReconciliation(BillingReviewReconciliation reconciliation) { this.reconciliation=reconciliation; }
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Semaphore slots = new Semaphore(3);
    private static final ObjectMapper JSON = new ObjectMapper();

    public BillingReviewCases(JdbcTemplate jdbc, @Value("${billing.review.merchant:}") String merchant) {
        this.merchant = merchant;
        var source = Objects.requireNonNull(jdbc.getDataSource());
        db = new JdbcTemplate(source);
        db.setQueryTimeout(3);
        tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        tx.setTimeout(6);
    }

    private record Scope(String env, String actor, Map<String,Set<String>> roles) {
        Set<String> rights(String queue) {
            if (!roles.containsKey(queue)) throw new Denied();
            return roles.get(queue);
        }
    }

    private static final String BINDINGS = """
            FROM billing_review_role_grants g
            JOIN billing_review_case_scopes s ON s.grant_id=g.id
            JOIN billing_review_operators o ON o.environment=g.environment AND o.merchant=s.merchant
              AND o.clerk_user_id=g.clerk_user_id
            JOIN user_profiles u ON u.clerk_user_id=g.clerk_user_id AND u.is_active=TRUE
            WHERE g.environment=? AND s.merchant=? AND g.access_issuer=?
              AND g.valid_from_epoch<=UNIX_TIMESTAMP() AND g.revoked_at_epoch IS NULL
              AND (g.valid_until_epoch IS NULL OR g.valid_until_epoch>UNIX_TIMESTAMP())
            """;

    private Scope scope(Person p) {
        if (!merchant.matches("[a-zA-Z0-9_-]{1,64}")) throw new Denied();
        Map<String,Set<String>> roles = new TreeMap<>();
        var codes = db.query("SELECT o.operator_code, s.queue_code, g.role_code " + BINDINGS +
                        " AND g.access_subject=? AND g.clerk_user_id=?", (rs,n)->{
            String queue = rs.getString(2), role = rs.getString(3);
            if (QUEUES.contains(queue) && (queue.equals(role) || Set.of("REVIEW","ASSIGN","AUDIT").contains(role)))
                roles.computeIfAbsent(queue,k->new TreeSet<>()).add(role);
            return rs.getString(1);
        },p.environment(),merchant,p.issuer(),p.subject(),p.user());
        if (roles.isEmpty()) throw new Denied();
        return new Scope(p.environment(),codes.get(0),roles);
    }

    public String scopeVersion(Person p) {
        if (merchant.isBlank()) return null;
        try { return run(p, s -> digest(List.of(merchant,s.actor,s.roles))); }
        catch (Denied ignored) { return null; }
    }

    private <T> T run(Person p, Function<Scope,T> action) {
        if (!slots.tryAcquire()) throw new IllegalStateException("Case queue busy");
        try { return tx.execute(status -> action.apply(scope(p))); }
        finally { slots.release(); }
    }

    private List<String> operators(Person p,String queue) {
        return db.queryForList("SELECT DISTINCT o.operator_code " + BINDINGS +
                " AND s.queue_code=? AND g.role_code=? ORDER BY o.operator_code",
                String.class,p.environment(),merchant,p.issuer(),queue,queue);
    }

    private static final RowMapper<Row> ROW = (rs,n) -> new Row(rs.getString("case_ref"),rs.getString("queue_code"),
            rs.getString("category"),rs.getString("risk_level"),rs.getString("impact"),rs.getString("subject_kind"),
            mask(rs.getString("subject_ref")),rs.getString("stage"),rs.getString("owner_code"),
            rs.getString("helper_code"),rs.getString("reviewer_code"),rs.getString("waiting_for"),
            rs.getLong("due_at"),rs.getObject("external_at",Long.class),rs.getObject("follow_at",Long.class),
            rs.getLong("case_version"),rs.getLong("evidence_version"),rs.getLong("created_at"),rs.getLong("updated_at"));

    private Row find(Scope s, String id, boolean lock) {
        checkId(id);
        var result = db.query("SELECT * FROM billing_review_cases WHERE environment=? AND merchant=? AND case_ref=?"
                +(lock?" FOR UPDATE":""), ROW, s.env,merchant,id);
        if (result.isEmpty()) throw new Denied();
        Row item=result.get(0);
        s.rights(item.queue());
        return item;
    }

    public BillingReviewPatrol.Overview overview(Person p,BillingReviewPatrol patrol) {
        return run(p,s->patrol.overview(db,s.env,merchant,s.actor,s.roles));
    }

    public Page search(Person p, Search filter) {
        return run(p,s->{
            require(filter.page()>0 && filter.page()<=10000);
            var params=new ArrayList<Object>(List.of(s.env,merchant));
            String sql="SELECT c.* FROM billing_review_cases c WHERE environment=? AND merchant=? AND queue_code IN ("+
                    String.join(",",Collections.nCopies(s.roles.size(),"?"))+")";
            params.addAll(s.roles.keySet());
            for (String q:s.roles.keySet()) if(reviewOnly(s,q)) {
                sql+=" AND (queue_code<>? OR stage='REVIEW')";
                params.add(q);
            }
            if (present(filter.queue())) {sql+=" AND queue_code=?"; params.add(filter.queue());}
            if (present(filter.risk())) {sql+=" AND risk_level=?"; params.add(filter.risk());}
            if (present(filter.owner())) {sql+=" AND owner_code=?"; params.add(filter.owner().equals("ME")?s.actor:filter.owner());}
            long now=Instant.now().getEpochSecond();
            if ("HIGH".equals(filter.stage())) sql+=" AND stage<>'CLOSED' AND risk_level IN ('P0','P1')";
            else if ("SOON".equals(filter.stage()) || "OVERDUE".equals(filter.stage())) {
                sql+=" AND stage<>'CLOSED' AND LEAST(due_at,COALESCE(external_at,due_at),COALESCE(follow_at,due_at))";
                if ("SOON".equals(filter.stage())) { sql+=">? AND LEAST(due_at,COALESCE(external_at,due_at),COALESCE(follow_at,due_at))<=?"; params.add(now); params.add(now+7200); }
                else {sql+="<=?";params.add(now);}
            }
            else if ("WAITING".equals(filter.stage())) sql+=" AND waiting_for IS NOT NULL";
            else if ("PENDING".equals(filter.stage())) sql+=" AND stage<>'CLOSED'";
            else if (present(filter.stage())) {sql+=" AND stage=?"; params.add(filter.stage());}
            if (present(filter.query())) {
                require(filter.query().length()<=128);
                sql+=" AND (case_ref=? OR EXISTS (SELECT 1 FROM billing_review_evidence e WHERE e.case_ref=c.case_ref AND e.subject_ref=?))";
                params.add(filter.query()); params.add(filter.query());
            }
            sql+=" ORDER BY risk_level, LEAST(due_at,COALESCE(external_at,due_at),COALESCE(follow_at,due_at)),case_ref LIMIT 21 OFFSET ?";
            params.add((filter.page()-1)*20);
            List<Row> rows=db.query(sql,ROW,params.toArray());
            Set<String> create=new TreeSet<>();
            s.roles.forEach((q,r)->{if(r.contains(q)) create.add(q);});
            return new Page(rows.stream().limit(20).toList(),rows.size()>20,s.actor,create);
        });
    }

    public Detail read(Person p,String ref) {
        return run(p,s->detail(p,s,find(s,ref,true),true,false));
    }

    private Detail detail(Person p, Scope s, Row c, boolean audit, boolean changed) {
        visible(s,c);
        var rights=s.rights(c.queue());
        boolean full=rights.contains(c.queue()) || (rights.contains("REVIEW") && c.stage().equals("REVIEW"));
        if (audit) journal(s,c,c.stage(),"VIEW",UUID.randomUUID().toString(),null,null,null);
        var events=db.query("""
                SELECT * FROM billing_review_activities WHERE case_ref=? AND action_code<>'VIEW' ORDER BY id
                """,(rs,n)->new Event(rs.getLong("created_at"),rs.getString("actor"),rs.getString("action_code"),
                rs.getString("from_stage"),rs.getString("to_stage"),rs.getString("target_code"),
                full ? rs.getString("note_text") : null,rs.getObject("follow_at",Long.class),rs.getString("waiting_for"),
                rs.getLong("evidence_version")),c.caseRef());
        var facts=db.query("SELECT * FROM billing_review_evidence WHERE case_ref=? ORDER BY evidence_version",
                (rs,n)->new Evidence(rs.getString("subject_kind"),mask(rs.getString("subject_ref")),
                        rs.getString("evidence_source"),rs.getString("statement_text"),rs.getString("recorded_by"),
                        rs.getLong("recorded_at")),c.caseRef());
        var actions=allowed(c,s.actor,s.rights(c.queue()));
        List<String> assignees=actions.contains("ASSIGN") || actions.contains("TRANSFER") ?
                operators(p,c.queue()) : List.of();
        return new Detail(c,events,full?facts:List.of(),assignees,actions,changed);
    }

    static String digest(Object payload) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(JSON.writeValueAsBytes(payload))); }
        catch (Exception failure) { throw new IllegalStateException("Cannot compare case data"); }
    }

    private void journal(Scope s,Row row,String before,String action,String request,String fingerprint,String target,String note) {
        db.update("""
                INSERT INTO billing_review_activities
                  (environment,merchant,case_ref,actor,request_id,request_digest,action_code,from_stage,to_stage,
                   target_code,note_text,waiting_for,follow_at,case_version,evidence_version,created_at)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """,s.env,merchant,row.caseRef(),s.actor,request,fingerprint==null?"":fingerprint,action,before,row.stage(),
                target,note,row.waitingFor(),row.followAt(),row.caseVersion(),row.evidenceVersion(),Instant.now().getEpochSecond());
    }

    private void record(Scope s,String id,long version,String kind,String ref,String source,String note) {
        db.update("""
            INSERT INTO billing_review_evidence
             (case_ref,evidence_version,subject_kind,subject_ref,evidence_source,statement_text,recorded_by,recorded_at)
            VALUES(?,?,?,?,?,?,?,?)
            """,id,version,kind,ref,source,note,s.actor,Instant.now().getEpochSecond());
    }
    private Detail replay(Person p,Scope s,String request,String hash) {
        var ids=db.query("""
             SELECT case_ref,request_digest,action_code FROM billing_review_activities
             WHERE environment=? AND merchant=? AND actor=? AND request_id=?
             """,(rs,n)->{
            if (!hash.equals(rs.getString(2))) throw new Conflict();
            return List.of(rs.getString(1),rs.getString(3));
        },s.env,merchant,s.actor,request);
        return ids.isEmpty()?null:receipt(p,s,find(s,ids.get(0).get(0),true),ids.get(0).get(1).equals("SOURCE_CHANGED"));
    }

    private Detail write(Person p,String request,String hash,Function<Scope,Detail> work) {
        checkId(request);
        try {
            return run(p,s->{
                Detail prior=replay(p,s,request,hash);
                return prior!=null ? prior : work.apply(s);
            });
        } catch (DuplicateKeyException | Conflict duplicate) {
            // A concurrent transaction may have completed while waiting for a row lock.
            return run(p,s->{
                Detail prior=replay(p,s,request,hash);
                if (prior==null) throw new Conflict();
                return prior;
            });
        }
    }

    public Detail create(Person p,Create input) {
        String hash=digest(input);
        return write(p,input.requestId(),hash,s->{
            require(present(input.queue()) && present(input.category()) && present(input.impact()));
            if (!s.rights(input.queue()).contains(input.queue())) throw new Denied();
            require((input.queue().equals("FINANCE") ? Set.of("PAYMENT","REFUND","DISPUTE","DOUBLE","BENEFIT","RENEWAL")
                    : Set.of("BLOCKED","DELIVERY","WEBHOOK","OTHER")).contains(input.category()));
            require(present(input.risk()) && input.risk().matches("P[0-3]"));
            require(Set.of("CONFIRMED","POSSIBLE","NONE","UNKNOWN").contains(input.impact()));
            validateEvidence(input.kind(),input.reference(),input.source());
            validateNote(input.note());
            deadline(input.dueAt());
            if (input.externalAt()!=null) deadline(input.externalAt());
            String id=UUID.randomUUID().toString();
            long now=Instant.now().getEpochSecond();
            db.update("""
                INSERT INTO billing_review_cases
                  (case_ref,environment,merchant,queue_code,category,risk_level,impact,subject_kind,subject_ref,
                   stage,due_at,external_at,case_version,evidence_version,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?,?,'OPEN',?,?,1,1,?,?)
                """,id,s.env,merchant,input.queue(),input.category(),input.risk(),input.impact(),input.kind(),
                    input.reference(),input.dueAt(),input.externalAt(),now,now);
            record(s,id,1,input.kind(),input.reference(),input.source(),input.note());
            Row row=find(s,id,false);
            journal(s,row,null,"CREATE",input.requestId(),hash,null,null);
            return detail(p,s,row,false,false);
        });
    }

    private record Snapshot(String hash, String summary, boolean linked) {}

    // Read-only local observations. Provider outcomes still need manual verification in this batch.
    private List<List<String>> orderRows(String kind, String ref) {
        String column=switch(kind) {
            case "ORDER" -> "id";
            case "ORDER_NO" -> "order_no";
            case "CHECKOUT" -> "stripe_session_id";
            case "USER" -> "clerk_user_id";
            case "INVOICE" -> "stripe_invoice_id";
            case "PAYMENT" -> "stripe_payment_intent_id";
            case "SUBSCRIPTION" -> "stripe_subscription_id";
            default -> null;
        };
        if(column==null) return List.of();
        List<List<String>> rows=db.query("""
                SELECT id,status,paid_at,updated_at,price_cents,currency,stripe_payment_intent_id,
                       stripe_invoice_id,stripe_subscription_id,clerk_user_id,order_no,stripe_session_id
                FROM recharge_orders WHERE """+" "+column+"=? ORDER BY id LIMIT 101",
                (rs,n)->{
                    // Preserve timestamp text regardless of the JDBC driver's DateTime mapping.
                    var values=new ArrayList<String>();
                    for(int i=1;i<=12;i++) values.add(rs.getString(i));
                    if (!ref.equals(rs.getString(column))) throw new Conflict();
                    return values;
                },column.equals("id")?Long.valueOf(ref):ref);
        if(rows.size()>100) throw new Conflict();
        return rows;
    }

    private Snapshot snapshot(Row item) {
        var keys=db.query("""
                SELECT DISTINCT subject_kind,subject_ref FROM billing_review_evidence
                WHERE case_ref=? AND evidence_source<>'LOCAL_ORDER' ORDER BY subject_kind,subject_ref
                """,(rs,n)->List.of(rs.getString(1),rs.getString(2)),item.caseRef());
        var facts=new ArrayList<Object>();
        var orderIds=new TreeSet<String>();
        var subscriptions=new TreeSet<String>();
        var users=new TreeSet<String>();
        var summaries=new LinkedHashSet<String>();
        boolean linked=false;
        for(var key:keys) {
            String kind=key.get(0);
            var rows=orderRows(kind,key.get(1));
            facts.add(rows);
            if (kind.equals("USER") || kind.equals("SUBSCRIPTION")) continue;
            if(rows.size()==1) linked=true;
            for(var values:rows) {
                orderIds.add(values.get(0));
                if(present(values.get(8))) subscriptions.add(values.get(8));
                else if(present(values.get(9))) users.add(values.get(9));
                String marker=mask(values.get(0))+" · "+values.get(1);
                if(item.queue().equals("FINANCE")) {
                    marker+=" · paid_at="+values.get(2)+" · "+values.get(5)+" "+values.get(4)+" (订单最小单位，非核实实收)";
                }
                summaries.add(marker+" · "+digest(values).substring(0,10));
            }
        }
        // A later payment may create a different row. Compare related orders without displaying them.
        for(String subscription:subscriptions) facts.add(orderRows("SUBSCRIPTION",subscription));
        for(String user:users) facts.add(orderRows("USER",user));
        if(db.queryForObject("SELECT COUNT(*) FROM billing_review_activities WHERE case_ref=? AND action_code='DISCOVER'",
                Integer.class,item.caseRef())>0) {
            var source=new LocalReviewSources(db,"",Instant.now().getEpochSecond());
            for(var key:keys) {
                var table=switch(key.get(0)) {
                    case "RECOVERY" -> LocalReviewSources.Source.RECOVERY;
                    case "REPLACEMENT" -> LocalReviewSources.Source.REPLACEMENT;
                    case "GRANT" -> LocalReviewSources.Source.ADDON;
                    default -> null;
                };
                if(table!=null) facts.add(LocalReviewSources.fingerprint(source.read(table,key.get(1))));
            }
            if((reconciliation==null || !reconciliation.enabled()) && db.queryForObject("SELECT COUNT(*) FROM billing_review_sources WHERE case_ref=? AND source_code='STRIPE'",Integer.class,item.caseRef())>0) throw new Conflict();
            var live=db.query("SELECT source_code,source_key FROM billing_review_sources WHERE case_ref=? AND source_code<>'STRIPE' ORDER BY source_code,source_key",
                    (rs,n)->Map.entry(LocalReviewSources.Source.valueOf(rs.getString(1)),rs.getString(2)),item.caseRef());
            for(var entry:live) facts.add(LocalReviewSources.fingerprint(source.read(entry.getKey(),entry.getValue())));
        }
        if(item.queue().equals("FINANCE") && reconciliation!=null && reconciliation.enabled()) {
            var proof=ReviewCash.proof(db,item.caseRef(),item.stage().equals("REVIEW"),orderIds,keys);
            facts.add(proof.digest());
            linked|=proof.simulation();
        }
        String hash=digest(facts);
        String summary=summaries.isEmpty()?"无直接订单摘要":String.join(" / ",summaries.stream().limit(3).toList());
        return new Snapshot(hash,summary+" · "+hash.substring(0,12),linked);
    }

    private boolean reviewOnly(Scope s,String queue) {
        return s.rights(queue).equals(Set.of("REVIEW"));
    }

    private void visible(Scope s,Row row) {
        if(reviewOnly(s,row.queue()) && !row.stage().equals("REVIEW")) throw new Denied();
    }

    private Detail receipt(Person p,Scope s,Row row,boolean changed) {
        if(reviewOnly(s,row.queue()) && !row.stage().equals("REVIEW"))
            return new Detail(null,List.of(),List.of(),List.of(),Set.of(),changed);
        return detail(p,s,row,false,changed);
    }

    public Detail act(Person p,String ref,Action a) {
        String hash=digest(List.of(ref,a));
        return write(p,a.requestId(),hash,s->{
            Row c=find(s,ref,true);
            s=scope(p);
            // A second reviewer request may have waited until the first removed REVIEW visibility.
            Detail prior=replay(p,s,a.requestId(),hash);
            if(prior!=null) return prior;
            visible(s,c);
            if (c.caseVersion()!=a.caseVersion() || c.evidenceVersion()!=a.evidenceVersion()) throw new Conflict();
            String action=a.action();
            if (!present(action) || !allowed(c,s.actor,s.rights(c.queue())).contains(action)) throw new Denied();
            if (!action.equals("CLAIM") || present(a.note())) validateNote(a.note());
            String owner=c.owner(),helper=c.helper(),stage=c.stage(),reviewer=c.reviewer();
            String wait=c.waitingFor(), target=null;
            Long follow=c.followAt();
            long ev=c.evidenceVersion();
            String saved=db.queryForObject("SELECT submitted_snapshot FROM billing_review_cases WHERE case_ref=?",String.class,ref);
            String note=a.note();
            boolean changed=false;
            if (Set.of("ASSIGN","TRANSFER","COLLABORATE").contains(action)) {
                target=a.target();
                if (!present(target) || target.equals(owner) || !operators(p,c.queue()).contains(target)) throw new Denied();
            }
            switch (action) {
                case "CLAIM" -> { owner=s.actor; stage="ACTIVE"; }
                case "ASSIGN","TRANSFER" -> {
                    if(action.equals("TRANSFER")){
                        deadline(a.followAt());
                        require(a.followAt()>Instant.now().getEpochSecond());
                        follow=a.followAt();
                    }
                    owner=target; helper=null; stage="ACTIVE";
                }
                case "COLLABORATE" -> helper=target;
                case "NOTE" -> {}
                case "WAIT","FOLLOW" -> {
                    deadline(a.followAt());
                    require(a.followAt()>Instant.now().getEpochSecond());
                    follow=a.followAt();
                    if (action.equals("WAIT")) {
                        require(present(a.waitingFor()) && REASONS.contains(a.waitingFor()));
                        wait=a.waitingFor();
                    }
                }
                case "RESUME" -> { wait=null; follow=null; }
                case "EVIDENCE" -> {
                    validateEvidence(a.kind(),a.reference(),a.source());
                    record(s,ref,++ev,a.kind(),a.reference(),a.source(),note);
                    note=null;
                    if(stage.equals("REVIEW")) stage="ACTIVE";
                }
                case "SUBMIT" -> {
                    Snapshot snap=snapshot(c);
                    if(c.queue().equals("FINANCE") && !snap.linked()) throw new MissingOrder();
                    saved=snap.hash();
                    record(s,ref,++ev,"CASE",ref,"LOCAL_ORDER",snap.summary());
                    stage="REVIEW"; reviewer=null;
                }
                case "RETURN" -> { reviewer=s.actor; stage="ACTIVE"; }
                case "APPROVE" -> {
                    require(a.confirmed());
                    reviewer=s.actor;
                    Snapshot snap=snapshot(c);
                    if (!snap.hash().equals(saved)) {
                        action="SOURCE_CHANGED";
                        stage="ACTIVE";
                        note="关联订单已变化，请重新核对资金和履约。";
                        changed=true;
                        record(s,ref,++ev,"CASE",ref,"LOCAL_ORDER",snap.summary());
                    } else {
                        stage="CLOSED";
                        follow=null;
                    }
                }
                case "REOPEN" -> { stage="ACTIVE"; reviewer=null; }
                default -> throw new Invalid();
            }
            int updated=db.update("""
                UPDATE billing_review_cases SET stage=?,owner_code=?,helper_code=?,reviewer_code=?,waiting_for=?,
                  follow_at=?,case_version=case_version+1,evidence_version=?,submitted_snapshot=?,updated_at=?
                WHERE case_ref=? AND case_version=? AND evidence_version=?
                """,stage,owner,helper,reviewer,wait,follow,ev,stage.equals("REVIEW")?saved:null,Instant.now().getEpochSecond(),
                    ref,c.caseVersion(),c.evidenceVersion());
            if(updated!=1) throw new Conflict();
            Row current=find(s,ref,false);
            journal(s,current,c.stage(),action,a.requestId(),hash,target,note);
            Detail result=receipt(p,s,current,changed);
            // Recheck at the end of this short transaction without locking business rows.
            if(stage.equals("CLOSED") && !snapshot(c).hash().equals(saved)) throw new Conflict();
            return result;
        });
    }
}
