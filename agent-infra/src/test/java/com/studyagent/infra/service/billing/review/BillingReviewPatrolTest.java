package com.studyagent.infra.service.billing.review;

import com.studyagent.service.application.billing.review.CaseWorkflow.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static com.studyagent.infra.service.billing.review.BillingReviewCasesTest.*;

class BillingReviewPatrolTest {
    BillingReviewCasesTest f=new BillingReviewCasesTest();
    JdbcTemplate db;
    BillingReviewPatrol patrol;
    long now=1800000000L;
    @BeforeEach void init() throws Exception {
        f.schema(); f.setup(); db=f.db;
        db.execute("ALTER TABLE recharge_orders ADD feature_code VARCHAR(64)");
        db.execute("ALTER TABLE recharge_orders ADD addon_code VARCHAR(64)");
        db.execute("ALTER TABLE recharge_orders ADD quota_amount BIGINT");
        db.execute("ALTER TABLE recharge_orders ADD order_type VARCHAR(60)");
        db.execute("ALTER TABLE recharge_orders ADD biz_context VARCHAR(512)");
        db.execute("ALTER TABLE recharge_orders ADD failure_reason VARCHAR(160)");
        db.execute("ALTER TABLE recharge_orders ADD created_at TIMESTAMP DEFAULT '2026-01-01'");
        db.execute("CREATE TABLE renewal_cancellation_tasks(invoice_id VARCHAR(128) PRIMARY KEY,created_at TIMESTAMP,attempts INT,next_run_at TIMESTAMP)");
        db.execute("CREATE TABLE renewal_cancellation_alerts(id BIGINT PRIMARY KEY,invoice_id VARCHAR(128),task_created_at TIMESTAMP,stage INT,failures INT,urgent_sent BOOLEAN,next_check BIGINT,last_error VARCHAR(80))");
        db.execute("CREATE TABLE subscription_payment_recoveries(id BIGINT PRIMARY KEY,owner_recovery_id BIGINT,stripe_invoice_id VARCHAR(128),stripe_livemode BOOLEAN DEFAULT FALSE,review_state VARCHAR(32),status VARCHAR(32),review_reason VARCHAR(128),review_due_at TIMESTAMP,review_next_followup_at TIMESTAMP,amount_paid_minor BIGINT,amount_due_minor BIGINT,currency VARCHAR(8),entitlement_invoice_id VARCHAR(128),clerk_user_id VARCHAR(128),refund_state VARCHAR(32),dispute_state VARCHAR(32))");
        db.execute("CREATE TABLE subscription_payment_recovery_actions(id BIGINT PRIMARY KEY,recovery_id BIGINT,action_type VARCHAR(48),action_key VARCHAR(255),payment_intent_id VARCHAR(64),charge_id VARCHAR(64),status VARCHAR(32),target_id VARCHAR(128),created_at TIMESTAMP DEFAULT '2026-01-01',updated_at TIMESTAMP DEFAULT '2026-01-01')");
        db.execute("CREATE TABLE subscription_payment_recovery_replacements(id BIGINT PRIMARY KEY,recovery_id BIGINT,order_no VARCHAR(128),state VARCHAR(32),active_subscription_key VARCHAR(128),checkout_session_id VARCHAR(128),new_subscription_id VARCHAR(128),closed_at TIMESTAMP,clerk_user_id VARCHAR(128),created_at TIMESTAMP DEFAULT '2026-01-01',expires_at TIMESTAMP)");
        db.execute("CREATE TABLE stripe_webhook_events(event_id VARCHAR(128) PRIMARY KEY,object_id VARCHAR(128),event_type VARCHAR(128),status VARCHAR(24),received_at TIMESTAMP DEFAULT '2026-01-01', payload_json VARCHAR(512))");
        db.execute("CREATE TABLE billing_checkout_attempts(attempt_id VARCHAR(64) PRIMARY KEY,purchase_scope VARCHAR(128),session_id VARCHAR(128),created_at TIMESTAMP,clerk_user_id VARCHAR(128))");
        db.execute("CREATE TABLE user_addon_grants(id BIGINT PRIMARY KEY,status VARCHAR(32),source_order_id BIGINT,migration_key VARCHAR(128),grant_type VARCHAR(40),addon_code VARCHAR(64),feature_code VARCHAR(64),initial_amount BIGINT,stripe_payment_intent_id VARCHAR(128),stripe_session_id VARCHAR(128),clerk_user_id VARCHAR(128),created_at TIMESTAMP DEFAULT '2026-01-01',expires_at TIMESTAMP)");
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,null);
    }
    List<Row> list(String actor,String query) {
        return f.service.search(person(actor),new Search(query,null,null,null,null,1)).items();
    }
    int count(String name) {return db.queryForObject("SELECT COUNT(*) FROM billing_review_"+name,Integer.class);}
    void recovery(int id,String review) {
        db.update("INSERT INTO subscription_payment_recoveries(id,stripe_invoice_id,review_state,status,clerk_user_id,currency,amount_due_minor,amount_paid_minor) VALUES(?,?,?,'OPEN_MANUAL','alice','HKD',18900,0)",id,"in_"+id,review);
    }

    @Test void missingAlertsAndDisappearingTaskCannotEraseCancellationOrReuseBatch() {
        db.update("INSERT INTO renewal_cancellation_tasks VALUES('in_X','2026-01-01',10,NULL),('in_Y','2026-01-01',9,NULL)");
        db.execute("DROP TABLE renewal_cancellation_alerts");
        patrol.cycle(now);
        assertThat(list("alice","in_X")).hasSize(1);
        assertThat(count("cases")).isOne();
        db.update("DELETE FROM renewal_cancellation_tasks");
        patrol.cycle(now+60);
        assertThat(list("alice","in_X").get(0).stage()).isEqualTo("OPEN");
        db.update("INSERT INTO renewal_cancellation_tasks VALUES('in_X','2026-01-02',10,NULL)");
        patrol.cycle(now+120);
        assertThat(count("cases")).isEqualTo(2);
    }

    @Test void recoveryReplacementAndOrderAreOneProblemAndReviewRechecksFacts() {
        recovery(102,"OPEN"); recovery(91,"NONE"); recovery(92,"NONE"); recovery(93,"OPEN");
        db.update("UPDATE subscription_payment_recoveries SET stripe_livemode=TRUE WHERE id=93");
        db.update("INSERT INTO subscription_payment_recovery_replacements(id,recovery_id,order_no,state,clerk_user_id) VALUES(7,102,'new3811','UNKNOWN','alice')");
        db.update("INSERT INTO recharge_orders(id,order_type,order_no,status,clerk_user_id) VALUES(3811,'subscription_replacement','new3811','review_required','alice')");
        db.update("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,status,target_id) VALUES(5,102,'VOID_INVOICE','REVIEW','in_102')");
        patrol.cycle(now); patrol.cycle(now+60);
        assertThat(count("cases")).isOne();
        Row c=list("alice","3811").get(0);
        assertThat(list("alice","102")).containsExactly(c);
        assertThat(list("alice","in_102")).containsExactly(c);
        var pending=f.change(f.a,f.change(f.a,c,"CLAIM"),"SUBMIT");
        db.update("UPDATE subscription_payment_recoveries SET amount_paid_minor=18900 WHERE id=102");
        assertThat(f.change(f.r,pending,"APPROVE").stage()).isEqualTo("ACTIVE");
    }

    @Test void sixDeadLettersMeanTwoTechnicalChecksNotSixPayments() {
        recovery(91,"NONE");recovery(92,"NONE");
        for(int i=0;i<6;i++) db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES(?,?,'invoice.payment_failed','dead_letter')","evt_"+i,i==0?"in_91":"in_92");
        patrol.cycle(now);
        assertThat(list("alice",null)).isEmpty();
        assertThat(list("tech",null)).hasSize(2);
        assertThat(list("tech","evt_4")).hasSize(1);
        var c=list("tech","in_92").get(0);
        assertThat(f.service.read(person("tech"),c.caseRef()).evidence()).extracting(Evidence::note).anyMatch(s->s.contains("接管"));
        int evidence=count("evidence");patrol.cycle(now+60);
        assertThat(count("evidence")).isEqualTo(evidence);
    }

    @Test void replacementWithoutOpenRecoveryStillRechecksTheOriginalPayment() {
        recovery(102,"NONE");
        db.update("INSERT INTO subscription_payment_recovery_replacements(id,recovery_id,order_no,state,clerk_user_id) VALUES(7,102,'new3811','UNKNOWN','alice')");
        db.update("INSERT INTO recharge_orders(id,order_type,order_no,status,clerk_user_id) VALUES(3811,'subscription_replacement','new3811','pending','alice')");
        patrol.cycle(now);
        Row c=list("alice","102").get(0);
        Row pending=f.change(f.a,f.change(f.a,c,"CLAIM"),"SUBMIT");
        db.update("UPDATE subscription_payment_recoveries SET amount_paid_minor=18900");
        assertThat(f.change(f.r,pending,"APPROVE").stage()).isEqualTo("ACTIVE");
    }

    @Test void mismatchedOwnerCannotProvideClosureEvidence() {
        recovery(102,"NONE");
        db.update("INSERT INTO subscription_payment_recovery_replacements(id,recovery_id,order_no,state,clerk_user_id) VALUES(7,102,'new3811','UNKNOWN','alice')");
        db.update("INSERT INTO recharge_orders(id,order_type,order_no,status,clerk_user_id) VALUES(3811,'subscription_replacement','new3811','completed','bob')");
        patrol.cycle(now);
        var active=f.change(f.a,list("alice",null).get(0),"CLAIM");
        assertThatThrownBy(()->f.change(f.a,active,"SUBMIT")).isInstanceOf(MissingOrder.class);
    }

    @Test void returnedAddonAndThreeReceiptsUseOneExactRefundWithoutMergingOtherRefunds() {
        db.update("INSERT INTO recharge_orders(id,order_type,status,failure_reason) VALUES(911,'addon','review_required','checkout_refund_returned:re_X')");
        for(String type:List.of("refund.failed","refund.updated","charge.refund.updated"))
            db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES(?,'re_X',?,'review_required')","evt_"+type,type);
        db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES('evt_other','re_x','refund.failed','review_required')");
        patrol.cycle(now);
        assertThat(count("cases")).isEqualTo(2);
        assertThat(list("alice","911")).isEqualTo(list("alice","re_X")).hasSize(1);
        assertThat(list("alice","re_x")).doesNotContainAnyElementsOf(list("alice","911"));
    }

    @Test void closedRefundKeepsEquivalentDeliveriesWithoutReopening() {
        db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES('evt_1','re_X','refund.failed','review_required')");
        patrol.cycle(now);
        String ref=list("alice","re_X").get(0).caseRef();
        db.update("UPDATE billing_review_cases SET stage='CLOSED'");
        db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES('evt_2','re_X','refund.failed','review_required')");
        patrol.cycle(now+60);
        assertThat(list("alice","evt_2").get(0).caseRef()).isEqualTo(ref);
        assertThat(list("alice","evt_2").get(0).stage()).isEqualTo("CLOSED");
    }

    @Test void deliveryAndConfirmedCheckoutRejectionDoNotOpenFinancialCases() {
        recovery(102,"NONE");
        db.update("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,status,action_key) VALUES(2,102,'CREATE_CHECKOUT','FAILED','recovery-replacement:x:create'),(3,102,'NOTIFY_REVIEW','REVIEW','mail:delivery-review')");
        db.update("INSERT INTO subscription_payment_recovery_replacements(id,recovery_id,order_no,state,clerk_user_id,closed_at) VALUES(7,102,'x','CANCELED','alice',CURRENT_TIMESTAMP)");
        db.update("INSERT INTO recharge_orders(id,order_type,order_no,status,clerk_user_id,failure_reason) VALUES(3811,'subscription_replacement','x','failed','alice','replacement_checkout_rejected')");
        patrol.cycle(now);
        assertThat(list("alice",null)).isEmpty();
        assertThat(list("tech",null)).hasSize(1);
        var before=count("evidence");
        db.update("UPDATE subscription_payment_recovery_actions SET updated_at='2026-02-02'");
        patrol.cycle(now+60);
        assertThat(count("evidence")).isEqualTo(before);
    }

    @Test void boundedPagesResumeAfterInterruptionAndNewRowsDoNotWaitForHistory() {
        for(int i=1;i<=130;i++) db.update("INSERT INTO recharge_orders(id,status) VALUES(?,'completed')",i);
        db.update("UPDATE recharge_orders SET status='review_required' WHERE id IN (2,130)");
        patrol.cycle(now);
        assertThat(db.queryForObject("SELECT state FROM billing_review_scans WHERE source_code='ORDER'",String.class)).isEqualTo("PARTIAL");
        assertThat(list("alice","130")).hasSize(1);
        db.update("INSERT INTO recharge_orders(id,status) VALUES(131,'review_required')");
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,null);
        patrol.cycle(now+60);
        assertThat(list("alice","131")).hasSize(1);
        assertThat(list("alice","2")).hasSize(1);
        assertThat(count("cases")).isEqualTo(3);
    }

    @Test void oldRefundNeverTouchesLaterProAndReading3560HasNoSideEffects() {
        db.update("INSERT INTO recharge_orders(id,status,clerk_user_id,stripe_invoice_id,biz_context) VALUES(2552,'refunded','H01','in_old',null),(3509,'refunded','H01','in_old2',null),(3520,'completed','H01','in_pro',null),(3560,'completed','H02','in_3560',null),(3561,'completed','other','in_3561','{\"initial_payment_review\":\"pending\"}')");
        db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES('evt_a','in_old','invoice.paid','review_required')");
        var rows=db.queryForList("SELECT * FROM recharge_orders ORDER BY id");
        patrol.cycle(now);
        assertThat(list("alice","3520")).isEmpty();
        assertThat(list("alice","in_old")).hasSize(1);
        assertThat(list("alice","3560")).isEmpty();
        assertThat(list("alice","3561")).hasSize(1);
        var c=f.service.create(f.a,new Create(key(),"FINANCE","BENEFIT","P1","UNKNOWN","ORDER","3560","SUPPORT","核查发额",2100000000L,null));
        f.service.read(f.a,c.item().caseRef());
        assertThat(db.queryForList("SELECT * FROM recharge_orders ORDER BY id")).isEqualTo(rows);
    }

    @Test void heldReturnsAndCheckoutGuardsOnlyEscalateWithEvidence() {
        db.update("INSERT INTO billing_checkout_attempts VALUES('fresh','simulation_lab_pass','cs_X','2027-01-15 15:59:00','x'),('old','membership',NULL,'2026-01-01','y')");
        db.update("INSERT INTO user_addon_grants(id,status,migration_key,clerk_user_id) VALUES(5,'active',null,'x'),(6,'return_review','task-return:5:8:1','x'),(7,'return_held','task-return:5:8:2','x')");
        patrol.cycle(now);
        assertThat(list("tech","old")).hasSize(1);
        assertThat(list("tech","fresh")).isEmpty();
        assertThat(list("alice",null)).hasSize(1);
        assertThat(db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts",Integer.class)).isEqualTo(2);
    }

    @Test void onlyProvenAnalyticsRecoveryCanArchiveAndMissingSourceReportsGap() {
        recovery(91,"NONE");
        db.update("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,status) VALUES(11,91,'CAPTURE_FAILURE','REVIEW'),(12,91,'CAPTURE_FAILURE','UNKNOWN')");
        patrol.cycle(now);
        assertThat(list("tech",null)).hasSize(1);
        db.update("UPDATE subscription_payment_recovery_actions SET status='SUCCEEDED' WHERE id=11");
        patrol.cycle(now+60);
        assertThat(list("tech",null).get(0).stage()).isEqualTo("OPEN");
        db.update("UPDATE subscription_payment_recovery_actions SET status='SUCCEEDED'");
        db.execute("DROP TABLE stripe_webhook_events");
        patrol.cycle(now+120);
        assertThat(list("tech",null).get(0).stage()).isEqualTo("CLOSED");
        var board=f.service.overview(person("tech"),patrol);
        assertThat(board.sources()).anyMatch(s->s.name().equals("WEBHOOK") && s.state().equals("FAILED"));
    }

    @Test void differentDeadlinesAndRestoredTransportHaveIndependentProgress() {
        f.start();
        db.update("UPDATE billing_review_cases SET follow_at=?",now);
        patrol.cycle(now);
        var sends=new ArrayList<String>();
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,n->{sends.add(n.stage());return sends.size()==1?"FAILED":"SENT";});
        patrol.cycle(now+61);
        patrol.cycle(now+120);
        patrol.cycle(now+1200);
        db.update("UPDATE billing_review_cases SET follow_at=?",now+1500);
        patrol.cycle(now+1500);patrol.cycle(now+1800);
        assertThat(sends).containsExactly("OVERDUE","OVERDUE","OVERDUE");
    }

    @Test void lateTakeoverAddsEvidenceEvenWhenOriginalWebhookDoesNotChange() {
        db.update("INSERT INTO stripe_webhook_events(event_id,object_id,event_type,status) VALUES('evt_91','in_91','invoice.payment_failed','dead_letter')");
        patrol.cycle(now);
        var ref=list("tech","evt_91").get(0).caseRef();
        recovery(91,"NONE"); patrol.cycle(now+60);
        assertThat(f.service.read(person("tech"),ref).evidence()).extracting(Evidence::note).anyMatch(n->n.contains("接管"));
        assertThat(count("cases")).isOne();
    }

    @Test void brokenLegacyLookupDoesNotStarveTheNextPage() {
        for(int i=0;i<12;i++)db.update("INSERT INTO renewal_cancellation_tasks VALUES(?,'2026-01-01',10,NULL)","in_"+i);
        db.execute("DROP TABLE renewal_cancellation_alerts");
        patrol.cycle(now);
        Row c=f.start();
        db.update("UPDATE billing_review_cases SET due_at=? WHERE case_ref=?",now+86401,c.caseRef());
        var sent=new ArrayList<String>();
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,n->{sent.add(n.caseRef());return "SENT";});
        patrol.cycle(now+86402);patrol.cycle(now+86462);
        assertThat(sent).containsExactly(c.caseRef());
        assertThat(f.service.overview(f.a,patrol).notices()).anyMatch(n->n.state().equals("PENDING"));
    }

    @Test void pendingRecoveryDeliveryIsRecheckedUntilDefinitiveFailure() {
        recovery(102,"OPEN");
        db.update("UPDATE subscription_payment_recoveries SET review_due_at='2027-01-15 16:00:00'");
        db.update("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,status,action_key) VALUES(5,102,'NOTIFY_REVIEW','READY','recovery:102:review:1800000000')");
        var sent=new ArrayList<String>();
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,n->{sent.add(n.stage());return "SENT";});
        patrol.cycle(now);
        assertThat(sent).isEmpty();
        db.update("UPDATE subscription_payment_recovery_actions SET status='FAILED'");
        patrol.cycle(now+60);patrol.cycle(now+120);
        assertThat(sent).containsExactly("OVERDUE");
        assertThat(f.service.overview(f.a,patrol).notices()).anyMatch(n->n.stage().equals("RECOVERY")&&n.state().equals("FAILED"));
    }

    @Test void originalUncertainEscalationAndRecoveryNoticeAreNotRebroadcast() {
        db.update("INSERT INTO renewal_cancellation_tasks VALUES('in_X','2026-01-01',10,NULL)");
        db.update("INSERT INTO renewal_cancellation_alerts VALUES(1,'in_X','2026-01-01',2,1,FALSE,1,'ESCALATION_UNCONFIRMED')");
        recovery(102,"OPEN");
        db.update("UPDATE subscription_payment_recoveries SET review_due_at='2027-01-15 16:00:00'");
        db.update("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,status,action_key) VALUES(5,102,'NOTIFY_REVIEW','UNKNOWN','recovery:102:review:1800000000')");
        var sends=new ArrayList<String>();
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,n->{sends.add(n.stage());return "SENT";});
        patrol.cycle(now); patrol.cycle(now+86401);
        var notices=f.service.overview(f.a,patrol).notices();
        assertThat(notices).anyMatch(n->n.stage().equals("B30_2") && n.state().equals("SENT"))
                .anyMatch(n->n.stage().equals("B30_3") && n.state().equals("UNKNOWN"))
                .anyMatch(n->n.stage().equals("RECOVERY") && n.state().equals("UNKNOWN"));
        assertThat(sends).isEmpty();
    }

    @Test void deliveryTargetsMustExistAndBeDistinctAfterNormalization() {
        var sender=org.mockito.Mockito.mock(com.studyagent.infra.service.notify.RobotNotifySender.class);
        org.mockito.Mockito.when(sender.supportsTarget("ops")).thenReturn(true);
        assertThat(new ReviewDelivery(sender,"true","true","ops"," OPS ").enabled()).isFalse();
        assertThat(new ReviewDelivery(sender,"true","true","ops","missing").enabled()).isFalse();
    }

    @Test void overdueEscalatesOnceUnknownDeliveryIsNeverRetriedAndIsScoped() {
        Row c=f.start();
        var sends=new ArrayList<String>();
        patrol=new BillingReviewPatrol(db,"TEST","shop",true,n->{sends.add(n.stage());return "UNKNOWN";});
        long due=java.time.Instant.now().getEpochSecond()-10;
        db.update("UPDATE billing_review_cases SET external_at=?",due);
        patrol.cycle(due-90);
        assertThat(sends).containsExactly("BACKUP");
        patrol.cycle(due+1);patrol.cycle(due+120);
        assertThat(Collections.frequency(sends,"OVERDUE")).isEqualTo(1);
        var board=f.service.overview(f.a,patrol);
        assertThat(board.overdue()).isOne();
        assertThat(board.notices()).anyMatch(n->n.state().equals("UNKNOWN"));
        assertThat(f.service.overview(person("tech"),patrol).notices()).isEmpty();
        assertThat(f.service.overview(f.r,patrol).open()).isZero();
    }
}
