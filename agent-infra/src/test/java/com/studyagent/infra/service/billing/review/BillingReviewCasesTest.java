package com.studyagent.infra.service.billing.review;

import org.junit.jupiter.api.*;
import com.studyagent.service.application.billing.review.CaseWorkflow.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

class BillingReviewCasesTest {
    JdbcTemplate db;
    @BeforeEach void schema() throws Exception {
        db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"));
        db.execute("CREATE TABLE user_profiles(clerk_user_id VARCHAR(128) PRIMARY KEY,is_active BOOLEAN)");
        db.execute("CREATE TABLE recharge_orders(id BIGINT PRIMARY KEY,status VARCHAR(64),paid_at TIMESTAMP,updated_at TIMESTAMP,price_cents BIGINT,currency VARCHAR(8),stripe_payment_intent_id VARCHAR(128),stripe_invoice_id VARCHAR(128),stripe_subscription_id VARCHAR(128),clerk_user_id VARCHAR(128),order_no VARCHAR(128),stripe_session_id VARCHAR(128))");
        for (String file : List.of("118_billing_review_role_grants","119_billing_review_cases","120_billing_review_patrol")) {
            var path = Path.of("../sql/"+file+".sql");
            assertThat(path).isRegularFile();
            String sql = Files.readString(path).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                    .replaceAll(" ENGINE=InnoDB[^;]*","");
            for (String stmt : sql.split(";")) if (!stmt.isBlank()) db.execute(stmt);
        }
    }
    @Test void schemaStartsEmpty() {
        for (String name : List.of("cases","activities","evidence","case_scopes")) {
            assertThat(db.queryForObject("SELECT COUNT(*) FROM billing_review_"+name, Integer.class)).isZero();
        }
    }

    BillingReviewCases service;
    Person a = person("alice"), b = person("bob"), r = person("reviewer");
    static Person person(String id) {return new Person("TEST","issuer","sub-"+id,"user-"+id);}
    static String key() {return UUID.randomUUID().toString();}
    void grant(String name,String role,String queue) {
        long id = db.queryForObject("SELECT COUNT(*) FROM billing_review_role_grants",Long.class)+1;
        db.update("MERGE INTO user_profiles KEY(clerk_user_id) VALUES(?,TRUE)","user-"+name);
        db.update("MERGE INTO billing_review_operators KEY(environment,merchant,operator_code) VALUES ('TEST','shop',?,?)",name,"user-"+name);
        db.update("INSERT INTO billing_review_role_grants(id,environment,access_issuer,access_subject,clerk_user_id,role_code,valid_from_epoch,granted_by) VALUES(?,'TEST','issuer',?,?,?,1,'fixture')",
                id,"sub-"+name,"user-"+name,role);
        db.update("INSERT INTO billing_review_case_scopes VALUES(?,'shop',?)",id,queue);
    }
    void setup() {
        grant("alice","FINANCE","FINANCE");
        grant("bob","FINANCE","FINANCE");
        grant("reviewer","REVIEW","FINANCE");
        grant("tech","TECHNICAL","TECHNICAL");
        grant("lead","ASSIGN","FINANCE");
        service=new BillingReviewCases(db,"shop");
    }
    Create ticket() {return new Create(key(),"FINANCE","PAYMENT","P1","POSSIBLE","ORDER","3811","SUPPORT","核对付款凭证",2100000000L,2050000000L);}
    Action op(Row row,String action) {
        return new Action(key(),action,row.caseVersion(),row.evidenceVersion(),"已核对依据",null,null,null,null,null,null,true);
    }
    Row change(Person who,Row row,String action) {var receipt=service.act(who,row.caseRef(),op(row,action));
        return receipt.item()==null ? service.read(a,row.caseRef()).item() : receipt.item();}
    Row start() {return service.create(a,ticket()).item();}

    @Test void queueIsExplicitAndNeverConfersAccessAcrossScopes() {
        setup();
        var filter=new Search(null,null,null,null,null,1);
        assertThatCode(()->service.search(a,filter)).doesNotThrowAnyException();
        Row c=start();
        assertThat(service.search(person("tech"),filter).items()).isEmpty();
        assertThatThrownBy(()->service.read(person("tech"),c.caseRef())).isInstanceOf(Denied.class);
        assertThatThrownBy(()->new BillingReviewCases(db,"other").read(a,c.caseRef())).isInstanceOf(Denied.class);
        assertThatThrownBy(()->service.read(new Person("TEST","issuer","sub-bob","user-alice"),c.caseRef())).isInstanceOf(Denied.class);
        db.update("UPDATE billing_review_role_grants SET revoked_at_epoch=2 WHERE clerk_user_id='user-alice'");
        assertThatThrownBy(()->change(a,c,"CLAIM")).isInstanceOf(Denied.class);
    }
    @Test void retryAndContendedClaimProduceOneOwnerAndOneAction() throws Exception {
        setup();
        var create=ticket();
        Row c=service.create(a,create).item();
        assertThat(service.create(a,create).item()).isEqualTo(c);
        assertThatThrownBy(this::start).isInstanceOf(Conflict.class);
        var action=op(c,"CLAIM");
        var pool=Executors.newFixedThreadPool(2);
        var gate=new CyclicBarrier(2);
        try {
            var attempts=List.of(a,b).stream().map(who->pool.submit(()->{
                gate.await(5,TimeUnit.SECONDS);
                try { service.act(who,c.caseRef(),action); return true; }
                catch(Conflict e) {return false;}
            })).toList();
            assertThat(List.of(attempts.get(0).get(),attempts.get(1).get())).containsExactlyInAnyOrder(true,false);
        } finally {pool.shutdownNow();}
        var current=service.read(a,c.caseRef());
        var retried=service.act(person(current.item().owner()),c.caseRef(),action);
        assertThat(retried.events()).hasSize(2);
        assertThat(retried.item().caseVersion()).isEqualTo(2);
        assertThatThrownBy(()->service.act(a,c.caseRef(),op(c,"CLAIM"))).isInstanceOf(Conflict.class);
    }
    @Test void transferWaitingEvidenceAndTwoPersonReview() {
        setup();
        db.update("INSERT INTO recharge_orders(id,status,price_cents) VALUES(3811,'completed',100)");
        Row c=start();
        Action assign=new Action(key(),"ASSIGN",1,1,"指派","alice",null,null,null,null,null,false);
        Row owned=service.act(person("lead"),c.caseRef(),assign).item();
        Row waiting=service.act(a,c.caseRef(),new Action(key(),"WAIT",2,1,"待回执",null,"STRIPE",2000000000L,null,null,null,false)).item();
        assertThat(waiting.dueAt()).isEqualTo(owned.dueAt());
        Row active=change(a,waiting,"RESUME");
        Row moved=service.act(a,c.caseRef(),new Action(key(),"TRANSFER",active.caseVersion(),1,"交接","bob",null,2000000000L,null,null,null,false)).item();
        assertThatThrownBy(()->change(a,moved,"SUBMIT")).isInstanceOf(Denied.class);
        Row pending=change(b,moved,"SUBMIT");
        grant("bob","REVIEW","FINANCE");
        assertThatThrownBy(()->change(b,pending,"APPROVE")).isInstanceOf(Denied.class);
        var evidence=new Action(key(),"EVIDENCE",pending.caseVersion(),pending.evidenceVersion(),"退款退回","",null,null,"REFUND","re_example1234","RECEIPT",false);
        Row added=service.act(b,c.caseRef(),evidence).item();
        assertThat(added.stage()).isEqualTo("ACTIVE");
        assertThat(added.evidenceVersion()).isGreaterThan(1);
        // Pure reviewers lose visibility immediately on return to ACTIVE.
        assertThatThrownBy(()->change(r,pending,"APPROVE")).isInstanceOf(Denied.class);
        assertThatThrownBy(()->change(b,pending,"NOTE")).isInstanceOf(Conflict.class);
        var hits=service.search(a,new Search("re_example1234",null,null,null,null,1)).items();
        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).reference()).doesNotContain("3811");
        Row returned=change(r,change(b,added,"SUBMIT"),"RETURN");
        Row closed=change(r,change(b,returned,"SUBMIT"),"APPROVE");
        assertThat(closed.stage()).isEqualTo("CLOSED");
        assertThat(change(b,closed,"REOPEN").stage()).isEqualTo("ACTIVE");
        assertThat(service.read(a,c.caseRef()).evidence()).hasSizeGreaterThan(2);
    }
    @Test void paymentAfterSubmissionInvalidatesConclusionWithoutBusinessWrites() {
        setup();
        db.update("INSERT INTO recharge_orders(id,status,price_cents) VALUES(3811,'pending',100)");
        Row pending=change(a,change(a,start(),"CLAIM"),"SUBMIT");
        db.update("UPDATE recharge_orders SET status='completed',paid_at=CURRENT_TIMESTAMP");
        var result=service.act(r,pending.caseRef(),op(pending,"APPROVE"));
        assertThat(result.changed()).isTrue();
        assertThat(result.item()).isNull();
        result=service.read(a,pending.caseRef());
        assertThat(result.item().stage()).isEqualTo("ACTIVE");
        assertThat(result.events()).extracting(Event::action).contains("SOURCE_CHANGED");
        assertThat(db.queryForObject("SELECT status FROM recharge_orders WHERE id=3811",String.class)).isEqualTo("completed");
    }

    @Test void limitsReviewerAndCoordinatorAndKeepsSnapshot() {
        setup();
        Row row=start();
        assertThatThrownBy(()->service.read(r,row.caseRef())).isInstanceOf(Denied.class);
        assertThat(service.search(r,new Search(null,null,null,null,null,1)).items()).isEmpty();
        assertThat(service.read(person("lead"),row.caseRef()).evidence()).isEmpty();
        Row owned=change(a,row,"CLAIM");
        assertThatThrownBy(()->change(a,owned,"SUBMIT")).isInstanceOf(Invalid.class);
        db.update("INSERT INTO recharge_orders(id,status,price_cents) VALUES(3811,'pending',100)");
        Row pending=change(a,owned,"SUBMIT");
        assertThat(service.read(person("lead"),row.caseRef()).actions()).doesNotContain("ASSIGN");
        assertThat(service.read(r,row.caseRef()).evidence()).extracting(Evidence::source).contains("LOCAL_ORDER");
        assertThatThrownBy(()->change(a,pending,"APPROVE")).isInstanceOf(Denied.class);
    }

    @Test void checkoutChangeAndResponseLossRequireNewReview() {
        setup();
        db.update("INSERT INTO recharge_orders(id,status,stripe_session_id) VALUES(10,'pending','cs_1')");
        var c=service.create(a,new Create(key(),"FINANCE","PAYMENT","P1","POSSIBLE","CHECKOUT","cs_1","RECEIPT","待确认",2000000000L,null)).item();
        var pending=change(a,change(a,c,"CLAIM"),"SUBMIT");
        db.update("UPDATE recharge_orders SET status='completed'");
        var command=op(pending,"APPROVE");
        assertThat(service.act(r,c.caseRef(),command).changed()).isTrue();
        assertThat(service.act(r,c.caseRef(),command).changed()).isTrue();
        assertThat(service.read(a,c.caseRef()).evidence()).hasSize(3);
    }

    @Test void newOrderForSameSubscriptionRequiresAnotherReview() {
        setup();
        db.update("INSERT INTO recharge_orders(id,status,stripe_subscription_id) VALUES(3811,'pending','sub_A')");
        Row pending=change(a,change(a,start(),"CLAIM"),"SUBMIT");
        db.update("INSERT INTO recharge_orders(id,status,stripe_subscription_id) VALUES(3812,'completed','sub_A')");
        assertThat(change(r,pending,"APPROVE").stage()).isEqualTo("ACTIVE");
    }

    @Test void technicalSnapshotDoesNotCarryFinancialFields() {
        setup();
        var tech=person("tech");
        db.update("INSERT INTO recharge_orders(id,status,price_cents,currency) VALUES(3811,'completed',123456,'USD')");
        var c=service.create(tech,new Create(key(),"TECHNICAL","DELIVERY","P2","NONE","ORDER","3811","OTHER","检查",2000000000L,null)).item();
        var pending=change(tech,change(tech,c,"CLAIM"),"SUBMIT");
        var facts=service.read(tech,pending.caseRef()).evidence();
        assertThat(facts.get(1).note()).contains("completed").doesNotContain("paid_at","USD","123456 (");
    }

    @Test void simultaneousApprovalRetriesGetOneDecisionAndTwoReceipts() throws Exception {
        setup();
        db.update("INSERT INTO recharge_orders(id,status) VALUES(3811,'completed')");
        Row pending=change(a,change(a,start(),"CLAIM"),"SUBMIT");
        Action approve=op(pending,"APPROVE");
        var gate=new CyclicBarrier(2);
        var pool=Executors.newFixedThreadPool(2);
        try {
            Callable<Detail> attempt=()->{
                gate.await(5,TimeUnit.SECONDS);
                return service.act(r,pending.caseRef(),approve);
            };
            var results=pool.invokeAll(List.of(attempt,attempt));
            for(var result:results) assertThat(result.get().item()).isNull();
        } finally {pool.shutdownNow();}
        var detail=service.read(a,pending.caseRef());
        assertThat(detail.item().stage()).isEqualTo("CLOSED");
        assertThat(detail.events()).extracting(Event::action).containsOnlyOnce("APPROVE");
        assertThatThrownBy(this::start).isInstanceOf(Conflict.class);
        assertThat(service.read(a,pending.caseRef()).item()).isEqualTo(detail.item());
    }

    @Test void collaborationAndSameKeyConflict() {
        setup();
        Row c=change(a,start(),"CLAIM");
        var invite=new Action(key(),"COLLABORATE",2,1,"协作","bob",null,null,null,null,null,false);
        Row shared=service.act(a,c.caseRef(),invite).item();
        Row annotated=change(b,shared,"NOTE");
        assertThatThrownBy(()->service.act(a,c.caseRef(),new Action(invite.requestId(),"NOTE",4,1,"changed",null,null,null,null,null,null,false))).isInstanceOf(Conflict.class);
        assertThatThrownBy(()->service.act(a,c.caseRef(),new Action(key(),"TRANSFER",4,1,"交接","bob",null,null,null,null,null,false))).isInstanceOf(Invalid.class);
        db.update("UPDATE billing_review_role_grants SET revoked_at_epoch=3 WHERE clerk_user_id='user-bob'");
        assertThatThrownBy(()->change(b,annotated,"NOTE")).isInstanceOf(Denied.class);
    }
}
