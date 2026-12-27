package com.studyagent.infra.service.billing;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.util.*;
import java.time.*;
import static org.junit.jupiter.api.Assertions.*;

class RenewalCancellationAlertsTest {
    private final long start = Instant.parse("2026-12-27T06:00:00Z").getEpochSecond();
    private final List<String> messages = new ArrayList<>();
    private JdbcTemplate db;
    private RenewalCancellationAlerts alerts;

    @BeforeEach void init() {
        db = new JdbcTemplate(new DriverManagerDataSource("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL;DB_CLOSE_DELAY=-1"));
        db.execute("CREATE TABLE renewal_cancellation_tasks(invoice_id varchar(255) primary key, subscription_id varchar(255), clerk_user_id varchar(255), attempts int, next_run_at timestamp, last_error varchar(160), created_at timestamp, updated_at timestamp)");
        db.execute("CREATE TABLE user_subscriptions(clerk_user_id varchar_ignorecase(255),stripe_subscription_id varchar_ignorecase(255), current_period_end timestamp,current_period_time_zone varchar(64))");
        db.execute("CREATE TABLE renewal_cancellation_alerts(id bigint auto_increment primary key, invoice_id varchar(255), task_created_at timestamp, opened_at bigint, stage int default 0, urgent_sent boolean default false, failures int default 0, next_check bigint, lease_token varchar(36), last_error varchar(80), unique(invoice_id,task_created_at))");
        db.update("INSERT INTO renewal_cancellation_tasks VALUES ('in_a','sub_a','user_a',10,NULL,'BillingDomainException',?,?)",
                java.sql.Timestamp.from(Instant.ofEpochSecond(start-600)),java.sql.Timestamp.from(Instant.ofEpochSecond(start)));
        db.update("INSERT INTO user_subscriptions VALUES('user_a','sub_a',?,'UTC')",LocalDateTime.ofInstant(Instant.ofEpochSecond(start+4*86400),ZoneOffset.UTC));
        alerts = new RenewalCancellationAlerts(db);
    }
    private void scan(long offset) {
        alerts.scan(start+offset, notice -> { messages.add(notice.kind().name()); return true; });
    }

    @Test void onlyEscalatedTasksTriggerAlertsAndRemindersSurviveRestart() {
        db.update("UPDATE renewal_cancellation_tasks SET attempts=9,next_run_at=CURRENT_TIMESTAMP");
        scan(0);
        assertTrue(messages.isEmpty());
        db.update("UPDATE renewal_cancellation_tasks SET attempts=10,next_run_at=NULL");
        scan(0); scan(60);
        alerts = new RenewalCancellationAlerts(db);
        scan(7200); scan(7260); scan(86400); scan(86500);
        assertEquals(List.of("FIRST","REMINDER","ESCALATION"),messages);
        db.update("DELETE FROM renewal_cancellation_tasks");
        scan(86600); scan(86800);
        assertEquals(List.of("FIRST","REMINDER","ESCALATION","CLOSED"),messages);
    }

    @Test void deliveryFailureRetriesStableIdWithoutChangingTheBillingTask() {
        var ids = new ArrayList<String>();
        alerts.scan(start,n->{ids.add(n.eventId());return false;});
        scan(1);
        assertTrue(messages.isEmpty());
        alerts.scan(start+60,n->{ids.add(n.eventId());return true;});
        assertEquals(2,ids.size());
        assertEquals(ids.get(0),ids.get(1));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM renewal_cancellation_tasks WHERE attempts=10 AND next_run_at IS NULL",Integer.class));
    }

    @Test void noNotificationAfterAnUnsentTaskDisappears() {
        alerts.scan(start,n->{throw new IllegalStateException("offline");});
        db.update("DELETE FROM renewal_cancellation_tasks");
        scan(120); scan(86400);
        assertTrue(messages.isEmpty());
    }

    @Test void competingScanCannotClaimAnInFlightMessage() {
        alerts.scan(start,n->{
            messages.add(n.kind().name());
            new RenewalCancellationAlerts(db).scan(start,duplicate->fail("duplicate"));
            return true;
        });
        scan(60);
        assertEquals(List.of("FIRST"),messages);
    }

    @Test void urgentWindowUsesSameSubscriptionAndShanghaiTime() {
        db.update("UPDATE user_subscriptions SET current_period_end=?, current_period_time_zone='Asia/Shanghai'",
                LocalDateTime.ofInstant(Instant.ofEpochSecond(start+23*3600),ZoneId.of("Asia/Shanghai")));
        scan(0);scan(60);scan(7200);scan(86400);
        assertEquals(List.of("URGENT","REMINDER","ESCALATION"), messages);
    }

    @Test void doNotUseReplacementSubscriptionsDeadline() {
        db.update("UPDATE user_subscriptions SET stripe_subscription_id='sub_new'");
        alerts.scan(start,n->{assertNull(n.periodEnd());messages.add(n.kind().name());return true;});
        assertEquals(List.of("URGENT"),messages);
    }

    @Test void caseInsensitiveUserTableCannotSupplyAnotherAccountsDeadline() {
        db.update("UPDATE user_subscriptions SET clerk_user_id='user_A'");
        scan(0);
        assertEquals(List.of("URGENT"), messages);
    }

    @Test void caseInsensitiveUserTableCannotSupplyAnotherSubscriptionsDeadline() {
        db.update("UPDATE user_subscriptions SET stripe_subscription_id='sub_A'");
        scan(0);
        assertEquals(List.of("URGENT"), messages);
    }

    @Test void oneUrgentAlertCoversACoincidentReminder() {
        db.update("UPDATE user_subscriptions SET current_period_end=?",
                LocalDateTime.ofInstant(Instant.ofEpochSecond(start+26*3600),ZoneOffset.UTC));
        scan(0); scan(7200); scan(7300); scan(86400);
        assertEquals(List.of("FIRST","URGENT","ESCALATION"),messages);
    }

    @Test void restartAfterClaimRecoversOnceAndDoesNotRepeatOverdueAlerts() {
        db.update("INSERT INTO renewal_cancellation_alerts(invoice_id,task_created_at,opened_at,next_check,lease_token) "
                + "SELECT invoice_id,created_at,?,?,'orphaned' FROM renewal_cancellation_tasks",start,start+120);
        scan(60);
        assertTrue(messages.isEmpty());
        scan(120); scan(86500); scan(90000);
        assertEquals(List.of("FIRST","ESCALATION"),messages);
    }
}
