package com.studyagent.infra.service.billing.review;

import com.fasterxml.jackson.databind.*;
import com.studyagent.service.application.billing.review.CaseWorkflow.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.assertj.core.api.Assertions.*;
import static com.studyagent.infra.service.billing.review.BillingReviewCasesTest.*;

class BillingReviewReconciliationTest {
    final BillingReviewPatrolTest t=new BillingReviewPatrolTest();
    final long now=1800000000L;
    final Map<String,String> pages=new HashMap<>();
    final List<String> requests=new ArrayList<>();
    JdbcTemplate db;
    BillingReviewReconciliation job;
    static final ObjectMapper JSON=new ObjectMapper();

    @BeforeEach void setup() throws Exception {
        t.init(); db=t.db;
        var ddl=java.nio.file.Files.readString(java.nio.file.Path.of("../sql/121_billing_review_reconciliation.sql"));
        for(String sql:ddl.replaceAll(" ENGINE=InnoDB[^;]*","").split(";")) if(!sql.isBlank()) db.execute(sql);
        db.execute("CREATE TABLE quota_ledger(id BIGINT PRIMARY KEY,clerk_user_id VARCHAR(128),invoice_id VARCHAR(128),ledger_type VARCHAR(64),amount BIGINT)");
        db.execute("CREATE TABLE study_passes(id BIGINT PRIMARY KEY,clerk_user_id VARCHAR(128),order_id BIGINT,status VARCHAR(32),expires_at TIMESTAMP)");
        db.execute("CREATE TABLE simulation_lab_passes(id BIGINT PRIMARY KEY,stripe_payment_intent_id VARCHAR(128),status VARCHAR(32),expires_at TIMESTAMP)");
        pages.put("/account","{\"object\":\"account\",\"id\":\"acct_shop\"}");
        job=runner(40);t.f.service.setReconciliation(job);
    }

    BillingReviewReconciliation runner(int budget) {
        return new BillingReviewReconciliation(db,"TEST","shop","acct_shop",now-3600,budget,this::read);
    }
    JsonNode read(String path,Map<String,String> params) {
        assertThat(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
        String key=path+(params.containsKey("starting_after")?":"+params.get("starting_after"):"");
        requests.add(key);
        if(params.containsKey("payment_intent")) requests.add(params.get("payment_intent"));
        String body=pages.getOrDefault(key,list(false));
        if(body.equals("LIMIT")) throw new StripeReviewReader.Limited(120);
        try {return JSON.readTree(body);} catch(Exception error) {throw new AssertionError(error);}
    }
    static String list(boolean more,String... data) {
        return "{\"object\":\"list\",\"has_more\":"+more+",\"data\":["+String.join(",",data)+"]}";
    }
    static String money(String kind,String id,String state,int amount,String extra) {
        return "{\"object\":\""+kind+"\",\"id\":\""+id+"\",\"created\":1799999980,\"livemode\":false,\"currency\":\"hkd\",\"payment_intent\":\"pi_A\",\"status\":\""+state+"\",\"amount\":"+amount+","+extra+"}";
    }
    String charge(String id) {
        return money("charge",id,"succeeded",18900,"\"paid\":true,\"captured\":true,\"amount_captured\":18900");
    }
    String refund(String id,String state,int amount) {return money("refund",id,state,amount,"\"charge\":\"ch_A\"");}
    String dispute(String state,long due) {
        return money("dispute","dp_A",state,18900,"\"charge\":\"ch_A\",\"evidence_details\":{\"due_by\":"+due+"}");
    }
    void order(String status) {
        db.update("INSERT INTO recharge_orders(id,order_no,status,paid_at,created_at,order_type,clerk_user_id,stripe_invoice_id,stripe_payment_intent_id,currency,price_cents) VALUES(3477,'o_A',?,'2027-01-15 15:59:00','2027-01-15 15:57:00','subscription','u','in_A','pi_A','HKD',18900)",status);
    }
    List<Row> cases(String kind) {return t.list("alice",null).stream().filter(c->c.category().equals(kind)).toList();}
    Detail detail(Row c) {return t.f.service.read(t.f.a,c.caseRef());}
    List<String> notes(Row c) {return detail(c).evidence().stream().map(Evidence::note).toList();}
    void sweep(long at) {job.run(at);}

    @Test void capturedOnlyAndEachRefundOnceEvenWithoutWebhooks() {
        order("completed");
        pages.put("/charges",list(false,charge("ch_A"),charge("ch_pending").replace("true","false")));
        pages.put("/refunds",list(false,refund("re_1","succeeded",5000),refund("re_2","succeeded",3000),refund("re_3","failed",2000)));
        sweep(now);
        assertThat(cases("REFUND")).hasSize(1);
        var row=cases("REFUND").get(0);
        assertThat(notes(row)).anyMatch(n->n.contains("HKD")&&n.contains("18900")&&n.contains("8000")&&n.contains("2000"));
        assertThat(cases("DOUBLE")).isEmpty();
        assertThat(t.list("tech",null)).isEmpty();
        assertThat(db.queryForObject("SELECT COUNT(*) FROM stripe_webhook_events",Integer.class)).isZero();
        int evidence=t.count("evidence");sweep(now+70);
        assertThat(t.count("evidence")).isEqualTo(evidence);
    }

    @Test void disputeHasIndependentDeadlineAndPendingObjectSurvivesRestart() {
        order("disputed");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/disputes",list(false,dispute("needs_response",now+7200)));
        sweep(now);
        var c=cases("DISPUTE").get(0);
        assertThat(c.externalAt()).isEqualTo(now+7200);
        assertThat(c.risk()).isEqualTo("P0");
        assertThat(job.coverage(now)).anyMatch(s->s.name().equals("FOLLOWUP") && s.outstanding()>0 && s.nextReview()!=null);
        pages.put("/disputes",list(false));
        pages.put("/disputes/dp_A",dispute("needs_response",now+5000));
        job=runner(40);sweep(now+3700);
        assertThat(requests).contains("/disputes/dp_A");
        assertThat(cases("DISPUTE")).singleElement().satisfies(row->{
            assertThat(row.caseRef()).isEqualTo(c.caseRef());
            assertThat(row.externalAt()).isEqualTo(now+5000);
        });
    }

    @Test void interruptedListRetriesSamePageAndNeverAdvancesOnWrongAccountOrWrongMode() {
        pages.put("/disputes",list(true,dispute("needs_response",now+5000)));
        pages.put("/disputes:dp_A","LIMIT");
        sweep(now);
        assertThat(requests).contains("/disputes:dp_A");
        assertThat(job.coverage(now)).anyMatch(c->c.name().equals("DISPUTES") && c.state().equals("LIMITED") && c.coveredAt()==null);
        int size=requests.size();runner(40).run(now+10);assertThat(requests).hasSize(size);
        pages.put("/disputes:dp_A",list(false));job=runner(40);sweep(now+121);
        assertThat(Collections.frequency(requests,"/disputes:dp_A")).isEqualTo(2);
        assertThat(job.coverage(now+121)).anyMatch(c->c.name().equals("DISPUTES") && c.coveredAt()!=null);
        pages.put("/account","{\"object\":\"account\",\"id\":\"acct_wrong\"}");
        requests.clear();sweep(now+7200);
        assertThat(requests).containsExactly("/account");
    }

    @Test void staleRefundCannotReplaceConfirmedFailureOrDoubleCountWebhook() {
        order("review_required");
        db.update("UPDATE recharge_orders SET order_type='addon',failure_reason='checkout_refund_returned:re_X'");
        db.update("INSERT INTO stripe_webhook_events(event_id,event_type,object_id,status) VALUES('evt_X','refund.failed','re_X','review_required')");
        t.patrol.cycle(now);
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_X","failed",18900)));
        sweep(now);var row=cases("REFUND").get(0);
        pages.put("/refunds",list(false,refund("re_X","pending",18900)));
        sweep(now+3601);
        assertThat(cases("REFUND")).containsExactly(row);
        assertThat(notes(row)).anyMatch(n->n.contains("failed"));
    }

    @Test void invoiceAllocationConnectsMissingPaymentAndKeepsLaterProSeparate() {
        order("completed");
        db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL");
        db.update("INSERT INTO recharge_orders(id,status,clerk_user_id,stripe_invoice_id) VALUES(3520,'completed','u','in_new')");
        pages.put("/invoice_payments",list(false,"{\"id\":\"inpay_A\",\"object\":\"invoice_payment\",\"invoice\":\"in_A\",\"status\":\"paid\",\"currency\":\"hkd\",\"amount_paid\":18900,\"livemode\":false,\"payment\":{\"type\":\"payment_intent\",\"payment_intent\":\"pi_A\"}}"));
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/disputes",list(false,dispute("needs_response",now+9000)));
        sweep(now);
        assertThat(requests).contains("/invoice_payments");
        assertThat(t.list("alice","3477")).anyMatch(c->c.category().equals("DISPUTE"));
        assertThat(t.list("alice","3520")).isEmpty();
        assertThat(db.queryForObject("SELECT stripe_payment_intent_id FROM recharge_orders WHERE id=3477",String.class)).isNull();
    }

    @Test void localPaidOrderMissingReceiptIsNotReportedAsPaidByQuote() {
        order("completed");sweep(now);
        assertThat(cases("PAYMENT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("待核")));
        assertThat(db.queryForObject("SELECT status FROM recharge_orders WHERE id=3477",String.class)).isEqualTo("completed");
    }

    @Test void twoReceiptsAndMissingGrantAreSuspicionsNotAutomaticCompensation() {
        order("completed");pages.put("/charges",list(false,charge("ch_A"),charge("ch_B")));
        sweep(now);
        assertThat(cases("DOUBLE")).hasSize(1);
        assertThat(cases("BENEFIT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("待核")));
        assertThat(db.queryForObject("SELECT COUNT(*) FROM quota_ledger",Integer.class)).isZero();
    }

    @Test void fullRefundWithRemainingAddonIsVisibleWithoutChangingIt() {
        order("completed");db.update("UPDATE recharge_orders SET order_type='addon'");
        db.update("INSERT INTO user_addon_grants(id,source_order_id,grant_type,clerk_user_id,status,expires_at) VALUES(1,3477,'addon','u','active','2028-01-01')");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));
        sweep(now);
        assertThat(cases("BENEFIT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("全退")));
        assertThat(db.queryForObject("SELECT status FROM user_addon_grants",String.class)).isEqualTo("active");
    }

    @Test void invalidSecondRowRollsBackPageAndLeaseAndBudgetAreShared() {
        pages.put("/disputes",list(false,dispute("needs_response",now+7200),dispute("lost",now).replace("false","true")));
        job=runner(2);sweep(now);runner(2).run(now+60);
        assertThat(requests).hasSize(2);
        assertThat(cases("DISPUTE")).isEmpty();
        assertThat(job.coverage(now)).noneMatch(c->c.state().equals("OK"));
    }

    @Test void reverseLookupFallsBackToPaidCheckoutWithoutTrustingAnEmptyInvoice() {
        order("completed");db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL,stripe_session_id='cs_A'");
        pages.put("/checkout/sessions/cs_A","{\"object\":\"checkout.session\",\"id\":\"cs_A\",\"livemode\":false,\"payment_status\":\"paid\",\"currency\":\"hkd\",\"amount_total\":18900,\"payment_intent\":\"pi_A\"}");
        pages.put("/charges",list(false,charge("ch_A")));
        sweep(now);
        assertThat(requests).contains("/checkout/sessions/cs_A");
        assertThat(t.list("alice","3477")).anyMatch(c->c.category().equals("BENEFIT"));
    }

    @Test void providerEvidenceIsReadLocallyAndPendingReviewDetectsNewReceipts() {
        order("completed");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","failed",5000)));
        sweep(now);int calls=requests.size();
        Row c=cases("REFUND").get(0);
        var pending=t.f.change(t.f.a,t.f.change(t.f.a,c,"CLAIM"),"SUBMIT");
        assertThat(requests).hasSize(calls);
        pages.put("/refunds",list(false,refund("re_B","succeeded",3000)));
        sweep(now+3601);
        assertThat(detail(pending).item().stage()).isEqualTo("ACTIVE");
        assertThatThrownBy(()->t.f.change(t.f.r,pending,"APPROVE")).isInstanceOfAny(Denied.class,Conflict.class);
    }

    @Test void anIndependentPaymentAndRefundCoverageIsNotVisibleToTech() {
        pages.put("/refunds","LIMIT");
        sweep(now);
        t.patrol.setReconciliation(job);
        assertThat(t.f.service.overview(t.f.a,t.patrol).reconciliation()).anyMatch(c->c.state().equals("LIMITED"));
        assertThat(t.f.service.overview(person("tech"),t.patrol).reconciliation()).isEmpty();
    }

    private void allocation(long value) {
        pages.put("/invoice_payments",list(false,"{\"id\":\"inpay_A\",\"object\":\"invoice_payment\",\"invoice\":\"in_A\",\"status\":\"paid\",\"currency\":\"hkd\",\"amount_paid\":"+value+",\"livemode\":false,\"payment\":{\"type\":\"payment_intent\",\"payment_intent\":\"pi_A\"}}"));
    }

    @Test void newDisputeRecoversHistoricalInvoiceViaExactPaymentAndMergesLocalHold() {
        order("disputed");
        db.update("UPDATE recharge_orders SET paid_at='2025-01-01',stripe_payment_intent_id=NULL,failure_reason='charge.dispute.created:dp_A'");
        t.patrol.cycle(now);
        allocation(18900);
        pages.put("/disputes",list(false,dispute("needs_response",now+300)));
        pages.put("/charges/ch_A",charge("ch_A"));pages.put("/charges",list(false));
        sweep(now);
        assertThat(requests).contains("/invoice_payments");
        assertThat(cases("DISPUTE")).hasSize(1);
        assertThat(t.list("alice","3477")).anyMatch(c->c.externalAt()!=null && c.externalAt()==now+300);
    }

    @Test void partialAllocationNeverAssignsTheWholeReceiptToOneOrder() {
        order("completed");db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL");
        allocation(5000);pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));sweep(now);
        assertThat(cases("PAYMENT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("待核")));
        assertThat(cases("BENEFIT")).isEmpty();
        assertThat(t.list("alice","3477")).noneMatch(r->r.kind().equals("REFUND"));
    }

    @Test void historicRefundGapIsNotClaimedAsComplete() {
        order("completed");
        pages.put("/charges",list(false,charge("ch_A").replace("\"paid\":true","\"paid\":true,\"amount_refunded\":8000")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",3000)));sweep(now);
        assertThat(cases("PAYMENT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("累计待核")));
    }

    @Test void fullRefundWithPlanGrantRequiresCheckingAvailability() {
        order("completed");
        db.update("INSERT INTO quota_ledger VALUES(1,'u','in_A','plan_reset',100)");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));sweep(now);
        assertThat(cases("BENEFIT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("全退")));
        assertThat(db.queryForObject("SELECT amount FROM quota_ledger",Long.class)).isEqualTo(100);
    }

    @Test void standaloneSimulationPassUsesItsOwnReceiptAndNeverOrderId() {
        db.update("INSERT INTO simulation_lab_passes VALUES(3477,'pi_A','active','2028-01-01')");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));sweep(now);
        assertThat(cases("BENEFIT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("模拟通行证")));
        assertThat(t.list("alice","3477")).noneMatch(c->c.kind().equals("ORDER"));
    }

    @Test void chargebackUnderReviewOrFailedRecheckCannotBeApproved() {
        order("disputed");
        pages.put("/disputes",list(false,dispute("under_review",now+7200)));
        pages.put("/charges",list(false,charge("ch_A")));sweep(now);
        var c=cases("DISPUTE").get(0);
        Row submitted=t.f.change(t.f.a,t.f.change(t.f.a,c,"CLAIM"),"SUBMIT");
        assertThatThrownBy(()->t.f.change(t.f.r,submitted,"APPROVE")).isInstanceOf(Conflict.class);
        pages.put("/disputes",list(false));sweep(now+3601);
        sweep(now+3670);
        assertThatThrownBy(()->t.f.change(t.f.r,submitted,"APPROVE")).isInstanceOf(Conflict.class);
    }

    @Test void identicalOrderManualReviewNoticesNewExternalCharge() {
        order("completed");
        db.update("UPDATE recharge_orders SET id=3811");
        pages.put("/charges",list(false,charge("ch_A")));sweep(now);
        Row c=t.f.start();
        Row pending=t.f.change(t.f.a,t.f.change(t.f.a,c,"CLAIM"),"SUBMIT");
        pages.put("/charges",list(false,charge("ch_A"),charge("ch_B")));sweep(now+86401);
        assertThat(t.f.change(t.f.r,pending,"APPROVE").stage()).isEqualTo("ACTIVE");
    }

    @Test void cannotSilentlyIncreaseSharedBudgetOnAnotherInstance() {
        job=runner(2);pages.put("/disputes","{}");sweep(now);int count=requests.size();
        runner(40).run(now+301);
        assertThat(requests).hasSize(count);
    }

    @Test void backdatedPaymentWrittenAfterCursorIsStillInspected() {
        sweep(now);
        order("completed");
        db.update("UPDATE recharge_orders SET paid_at='2027-01-15 15:02:00',updated_at='2027-01-15 18:00:00'");
        sweep(now+86401);requests.clear();
        db.update("UPDATE recharge_orders SET stripe_payment_intent_id='pi_new',updated_at='2027-01-16 18:00:00'");
        sweep(now+172802);
        assertThat(requests).contains("pi_new");
    }

    @Test void highPriorityDisputesCannotBeStarvedByOldPaymentLookups() {
        sweep(now);
        for(int i=0;i<50;i++)BillingReviewReconciliation.enqueue(db,"TEST","shop","PAYMENT","pi_"+i,now+1);
        requests.clear();sweep(now+3601);
        assertThat(requests).contains("/disputes","pi_0");
    }

    @Test void resolutionOfAFullRefundReopensAnExistingImpactAssessment() {
        order("completed");db.update("UPDATE recharge_orders SET order_type='addon'");
        db.update("INSERT INTO user_addon_grants(id,source_order_id,grant_type,clerk_user_id,status,expires_at) VALUES(1,3477,'addon','u','active','2028-01-01')");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));sweep(now);
        db.update("UPDATE billing_review_cases SET stage='CLOSED'");
        pages.put("/refunds",list(false,refund("re_A","failed",18900)));
        pages.put("/refunds/re_A",refund("re_A","failed",18900));sweep(now+3601);
        assertThat(cases("BENEFIT").get(0).stage()).isEqualTo("OPEN");
    }

    @Test void rescanOfSameMissingReceiptDoesNotReopenAfterManualClose() {
        order("completed");sweep(now);
        db.update("UPDATE billing_review_cases SET stage='CLOSED'");
        int count=t.count("evidence");sweep(now+3601);
        assertThat(t.count("evidence")).isEqualTo(count);
        assertThat(cases("PAYMENT")).allMatch(c->c.stage().equals("CLOSED"));
    }

    @Test void laterFullRefundRechecksCachedChargeBeforeEvaluatingBenefit() {
        order("completed");db.update("UPDATE recharge_orders SET order_type='addon'");
        db.update("INSERT INTO user_addon_grants(id,source_order_id,grant_type,clerk_user_id,status,expires_at) VALUES(1,3477,'addon','u','active','2028-01-01')");
        String initial=charge("ch_A").replace("\"paid\":true","\"paid\":true,\"amount_refunded\":0");
        pages.put("/charges",list(false,initial));sweep(now);
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));
        pages.put("/charges/ch_A",initial.replace("refunded\":0","refunded\":18900"));sweep(now+3601);
        assertThat(requests).contains("/charges/ch_A");
        assertThat(cases("BENEFIT")).anyMatch(c->notes(c).stream().anyMatch(n->n.contains("全退")));
    }

    @Test void missingRefundDetailsBlockAManualDecisionEvenIfOrderIsUnchanged() {
        order("completed");db.update("UPDATE recharge_orders SET id=3811");
        pages.put("/charges",list(false,charge("ch_A")));sweep(now);
        Row pending=t.f.change(t.f.a,t.f.change(t.f.a,t.f.start(),"CLAIM"),"SUBMIT");
        pages.put("/charges",list(false,charge("ch_A").replace("\"paid\":true","\"paid\":true,\"amount_refunded\":8000")));
        sweep(now+86401);
        assertThatThrownBy(()->t.f.change(t.f.r,pending,"APPROVE")).isInstanceOf(Conflict.class);
    }

    @Test void uniqueSimulationReceiptSupportsReviewWithoutInventingAnOrder() {
        db.update("INSERT INTO simulation_lab_passes VALUES(8,'pi_A','active','2028-01-01')");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/refunds",list(false,refund("re_A","succeeded",18900)));sweep(now);
        Row c=cases("BENEFIT").get(0);
        var pending=t.f.change(t.f.a,t.f.change(t.f.a,c,"CLAIM"),"SUBMIT");
        db.update("UPDATE simulation_lab_passes SET status='revoked'");
        assertThat(t.f.change(t.f.r,pending,"APPROVE").stage()).isEqualTo("ACTIVE");
        assertThat(db.queryForObject("SELECT COUNT(*) FROM recharge_orders",Integer.class)).isZero();
    }

    @Test void changingDisputeDeadlineDoesNotBecomeTheInternalDeadline() {
        order("completed");
        pages.put("/charges",list(false,charge("ch_A")));
        pages.put("/disputes",list(false,dispute("needs_response",now+1800)));
        sweep(now);
        var c=cases("DISPUTE").get(0);
        assertThat(c.externalAt()).isEqualTo(now+1800);
        assertThat(c.dueAt()).isGreaterThan(c.externalAt());
    }

    @Test void overlappingWorkersAreFencedAndExpiredOwnerCannotCommit() throws Exception {
        var gate=new CountDownLatch(1);var release=new CountDownLatch(1);
        var old=new BillingReviewReconciliation(db,"TEST","shop","acct_shop",now-3600,40,(path,args)->{
            if(path.equals("/disputes")) {
                gate.countDown();
                try {release.await(8,TimeUnit.SECONDS);} catch(InterruptedException ex){throw new AssertionError(ex);}
                return JSON.readTree(list(false,dispute("needs_response",now+600)));
            }
            return read(path,args);
        });
        var pool=Executors.newSingleThreadExecutor();
        try {
            var work=pool.submit(()->old.run(now));assertThat(gate.await(5,TimeUnit.SECONDS)).isTrue();
            int n=requests.size();runner(40).run(now+5);assertThat(requests).hasSize(n);
            runner(40).run(now+600);
            release.countDown();work.get(8,TimeUnit.SECONDS);
            assertThat(cases("DISPUTE")).isEmpty();
        } finally {release.countDown();pool.shutdownNow();}
    }
}
