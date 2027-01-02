package com.studyagent.infra.service.billing.review;

import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static com.studyagent.infra.service.billing.review.LocalReviewSources.*;
import static com.studyagent.service.application.billing.review.CaseWorkflow.*;

record ReviewIntake(JdbcTemplate db,String env,String merchant,long now) {
    private record Case(String ref,String stage,long version,long evidence,boolean owned) {}

    private Case lock(Finding f) {
        var existing=db.query("""
            SELECT case_ref,stage,case_version,evidence_version,owner_code FROM billing_review_cases
            WHERE environment=? AND merchant=? AND queue_code=? AND category=? AND subject_kind=? AND subject_ref=?
            FOR UPDATE
            """,(rs,n)->new Case(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getLong(4),rs.getString(5)!=null),
                env,merchant,f.queue(),f.category(),f.primary().kind(),f.primary().id());
        if(!existing.isEmpty()) return existing.get(0);
        String id=UUID.randomUUID().toString();
        long due=f.primary().kind().equals("DISPUTE")?now+86400:
                f.due()!=null?f.due():now+(f.risk().equals("P1")?86400:172800);
        db.update("""
            INSERT INTO billing_review_cases(case_ref,environment,merchant,queue_code,category,risk_level,impact,
             subject_kind,subject_ref,stage,due_at,case_version,evidence_version,created_at,updated_at)
            VALUES(?,?,?,?,?,?,?,?,?,'OPEN',?,0,0,?,?)
            """,id,env,merchant,f.queue(),f.category(),f.risk(),"POSSIBLE",f.primary().kind(),f.primary().id(),due,now,now);
        return new Case(id,null,0,0,false);
    }

    void accept(Source source,Map<String,Object> raw,Finding f) {
        if(f==null) return;
        String key=str(raw,source.key);
        // Include later corroboration (e.g. a Recovery that appeared after a dead letter).
        // Equivalent deliveries have distinct event ids but represent the same provider fact.
        var linked=f.refs().stream().filter(ref->!ref.kind().equals("EVENT")).toList();
        String hash=BillingReviewCases.digest(Arrays.asList(material(raw),linked,f.note(),f.due()));
        accept(source.name(),key,hash,f);
    }

    void stripe(String object,Finding f) {
        accept("STRIPE",object,BillingReviewCases.digest(f),f);
    }

    private void accept(String source,String key,String hash,Finding f) {
        Case c=lock(f);
        var prior=db.queryForList("""
            SELECT fingerprint FROM billing_review_sources
            WHERE case_ref=? AND source_code=? AND source_key=?
            """,String.class,c.ref,source,key);
        if(prior.contains(hash)) return;
        boolean duplicate=source.equals("WEBHOOK") && !f.primary().kind().equals("EVENT") &&
                db.queryForObject("SELECT COUNT(*) FROM billing_review_sources WHERE case_ref=? AND source_code=? AND fingerprint=?",
                        Integer.class,c.ref,source,hash)>0;
        if(prior.isEmpty()) db.update("INSERT INTO billing_review_sources(environment,merchant,source_code,source_key,case_ref,fingerprint) VALUES(?,?,?,?,?,?)",
                env,merchant,source,key,c.ref,hash);
        else db.update("UPDATE billing_review_sources SET fingerprint=? WHERE case_ref=? AND source_code=? AND source_key=?",
                hash,c.ref,source,key);
        var refs=new LinkedHashSet<Ref>();
        refs.add(f.primary()); refs.addAll(f.refs());
        long version=c.evidence;
        for(Ref ref:refs) {
            if(!present(ref.id()) || ref.id().length()>128) continue;
            db.update("""
                INSERT INTO billing_review_evidence(case_ref,evidence_version,subject_kind,subject_ref,evidence_source,
                  statement_text,recorded_by,recorded_at) VALUES(?,?,?,?,?,?,'SYSTEM',?)
                """,c.ref,++version,ref.kind(),ref.id(),"SCAN_"+source,
                    version==c.evidence+1?f.note():"关联凭证",now);
        }
        if(duplicate && "CLOSED".equals(c.stage)) {
            db.update("UPDATE billing_review_cases SET case_version=case_version+1,evidence_version=?,updated_at=? WHERE case_ref=?",
                    version,now,c.ref);
            journal(c,"CLOSED",version,"DISCOVER");
            return;
        }
        String stage=c.owned?"ACTIVE":"OPEN";
        db.update("""
            UPDATE billing_review_cases SET stage=?,case_version=case_version+1,evidence_version=?,updated_at=?,
                reviewer_code=NULL,submitted_snapshot=NULL,risk_level=LEAST(risk_level,?),due_at=LEAST(due_at,?)
            WHERE case_ref=?
            """,stage,version,now,f.risk(),f.primary().kind().equals("DISPUTE") || f.due()==null?253402300799L:f.due(),c.ref);
        if(source.equals("STRIPE") && f.primary().kind().equals("DISPUTE"))
            db.update("UPDATE billing_review_cases SET external_at=? WHERE case_ref=?",f.due(),c.ref);
        journal(c,stage,version,"DISCOVER");
    }

    private void journal(Case c,String stage,long version,String action) {
        db.update("""
            INSERT INTO billing_review_activities(environment,merchant,case_ref,actor,request_id,request_digest,action_code,
              from_stage,to_stage,case_version,evidence_version,created_at)
            VALUES(?,?,?,'SYSTEM',?,'',?,?,?,?,?,?)
            """,env,merchant,c.ref,UUID.randomUUID().toString(),action,c.stage,stage,c.version+1,version,now);
    }

    // Only untouched, purely analytical incidents with explicit successful receipts qualify.
    void archive(Case c,LocalReviewSources reader) {
        var ids=db.queryForList("SELECT source_key FROM billing_review_sources WHERE case_ref=? AND source_code='ACTION'",
                String.class,c.ref);
        if(ids.isEmpty() || ids.size()>100) return;
        for(String id:ids) {
            var row=reader.read(Source.ACTION,id);
            if(!"CAPTURE_FAILURE".equals(str(row,"action_type")) || !"SUCCEEDED".equals(str(row,"status"))) return;
        }
        if(db.update("""
                UPDATE billing_review_cases SET stage='CLOSED',impact='NONE',updated_at=?,case_version=case_version+1
                WHERE case_ref=? AND stage='OPEN' AND owner_code IS NULL AND case_version=?
                """,now,c.ref,c.version)==1) journal(c,"CLOSED",c.evidence,"AUTO_ARCHIVE");
    }

    void recovered(LocalReviewSources reader) {
        String cursor=db.queryForObject("SELECT archive_cursor FROM billing_review_scans WHERE environment=? AND merchant=? AND source_code='ACTION'",
                String.class,env,merchant);
        var rows=db.query("""
            SELECT case_ref,stage,case_version,evidence_version FROM billing_review_cases
            WHERE environment=? AND merchant=? AND subject_kind='CHANNEL' AND subject_ref LIKE 'CAPTURE_FAILURE.%'
            AND stage='OPEN' AND owner_code IS NULL AND case_ref>? ORDER BY case_ref LIMIT 16
            """,(rs,n)->new Case(rs.getString(1),rs.getString(2),rs.getLong(3),rs.getLong(4),false),env,merchant,cursor);
        for(Case c:rows) archive(c,reader);
        db.update("UPDATE billing_review_scans SET archive_cursor=? WHERE environment=? AND merchant=? AND source_code='ACTION'",
                rows.size()<16?"":rows.get(15).ref,env,merchant);
    }

    void legacyAlert(Map<String,Object> row) {
        String ref=BillingReviewCases.digest(List.of(str(row,"invoice_id"),time(row,"task_created_at")));
        var ids=db.queryForList("SELECT case_ref FROM billing_review_cases WHERE environment=? AND merchant=? AND subject_kind='CANCEL' AND subject_ref=?",
                String.class,env,merchant,ref);
        if(ids.isEmpty()) return;
        String id=ids.get(0),stage=str(row,"stage");
        history(id,"B30_"+stage,stage.equals("0")?"PENDING":stage.equals("4")?"ENDED":"SENT",0);
        if(Set.of("1","true").contains(str(row,"urgent_sent"))) history(id,"B30_URGENT","SENT",0);
        if(Integer.parseInt(str(row,"failures"))>0) {
            String failed=switch(str(row,"last_error")) {
                case "ESCALATION_UNCONFIRMED" -> "3";
                case "REMINDER_UNCONFIRMED" -> "2";
                case "URGENT_UNCONFIRMED" -> "URGENT";
                case "CLOSED_UNCONFIRMED" -> "4";
                default -> "1";
            };
            history(id,"B30_"+failed,"UNKNOWN",0);
        }
    }

    void history(String id,String stage,String state,long deadline) {
        if(db.update("UPDATE billing_review_notices SET state=?,recorded_at=? WHERE case_ref=? AND milestone=? AND episode=0 AND deadline_at=? AND state<>?",
                state,now,id,stage,deadline,state)==0 && db.queryForObject("SELECT COUNT(*) FROM billing_review_notices WHERE case_ref=? AND milestone=? AND episode=0 AND deadline_at=?",Integer.class,id,stage,deadline)==0)
            db.update("INSERT INTO billing_review_notices(case_ref,milestone,episode,state,recorded_at,deadline_at) VALUES(?,?,0,?,?,?)",id,stage,state,now,deadline);
    }
}
