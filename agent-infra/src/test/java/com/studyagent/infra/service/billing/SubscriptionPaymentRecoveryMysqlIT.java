package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.infra.mapper.*;
import com.studyagent.service.domain.billing.BillingRobotNotifyGateway;
import com.zaxxer.hikari.*;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import java.nio.file.*;
import java.sql.*;
import java.time.LocalDateTime;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

/** An explicitly supplied empty local test schema only; never loads application datasource configuration. */
@EnabledIfEnvironmentVariable(named="PAYMENT_RECOVERY_DB_IT", matches="true")
class SubscriptionPaymentRecoveryMysqlIT {
    private static HikariDataSource ds;
    private static SqlSessionFactory factory;
    private static String schema;
    private static boolean created;
    private static final LocalDateTime NOW = LocalDateTime.of(2026,11,11,10,0);

    @Test void publicReferenceMigrationBackfillsOnceAndPreservesTheBillingRecord() throws Exception {
        migrate();
        String reference;
        try(var session=factory.openSession(true)) {
            var roots=session.getMapper(SubscriptionPaymentRecoveryMapper.class);
            var root=roots.selectById(1L);reference=root.getPublicReference();
            assertTrue(reference.matches("pr_[0-9a-f]{32}"));
            assertEquals("in_test",root.getStripeInvoiceId());assertEquals(2900L,root.getAmountDueMinor());
            assertNotNull(roots.selectByPublicReferenceAndUser(reference,"test_user"));
            assertNull(roots.selectByPublicReferenceAndUser(reference,"another_user"));
            assertNull(roots.selectByPublicReferenceAndUser(reference.toUpperCase(),"test_user"));
        }
        migrate();
        try(var session=factory.openSession(true)) {
            assertEquals(reference,session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L).getPublicReference());
        }
    }

    @Test void publicReferenceIsUniqueAndCompareAndSetCannotReplaceTheWinner() throws Exception {
        try(var session=factory.openSession(true)) {
            var roots=session.getMapper(SubscriptionPaymentRecoveryMapper.class);
            String reference=RecoveryPublicLinks.newReference();
            assertEquals(1,roots.assignPublicReferenceIfAbsent(1L,reference));
            assertEquals(0,roots.assignPublicReferenceIfAbsent(1L,RecoveryPublicLinks.newReference()));
            assertEquals(reference,roots.selectById(1L).getPublicReference());
            var other=roots.selectById(1L);other.setId(null);other.setStripeInvoiceId("in_another");
            var failure=assertThrows(RuntimeException.class,()->roots.insert(other));
            assertTrue(failure.toString().contains("uk_recovery_public_reference"));
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"month","year"})
    void normalCallbackKeepsUtcStorageAndApiReturnsActualEpochAfterRecoveryHandoff(String interval) throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE user_subscriptions SET tier='pro',status='active',stripe_subscription_id='sub_test',payment_recovery_id=NULL WHERE id=1");
            q.executeUpdate("UPDATE subscription_payment_recoveries SET status='PAID',grant_state='GRANTED',review_state='NONE',entitlement_invoice_id='in_test',entitlement_start_at='2026-12-27 14:28:34',entitlement_end_at='2027-01-27 14:28:34' WHERE id=1");
        }
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var users=sessions.getMapper(UserSubscriptionMapper.class);
        var roots=sessions.getMapper(SubscriptionPaymentRecoveryMapper.class);
        var recovery=new SubscriptionPaymentRecoveryService(users,roots,sessions.getMapper(SubscriptionRecoveryActionMapper.class),null,null,null,null,null,null,null);
        var webhook=new StripeBillingWebhookService(null,users,null,null,null,null,null,null,null,null,null,null);
        var start=java.time.Instant.parse("year".equals(interval)?"2027-01-30T20:30:00Z":"2027-01-27T06:28:34Z");
        var end=java.time.Instant.parse("year".equals(interval)?"2028-01-30T20:30:00Z":"2027-02-27T06:28:34Z");
        var quotaEnd="year".equals(interval)?java.time.Instant.parse("2027-02-28T20:30:00Z"):end;
        var sub=new com.stripe.model.Subscription();sub.setId("sub_test");sub.setCustomer("cus_test");sub.setStatus("active");sub.setCurrentPeriodStart(start.getEpochSecond());sub.setCurrentPeriodEnd(end.getEpochSecond());
        var plan=new com.studyagent.infra.entity.SubscriptionPlanEntity();plan.setTier("pro");plan.setPlanCode("pro_"+("year".equals(interval)?"yearly":"monthly"));plan.setBillingInterval(interval);
        var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        for(int repeat=0;repeat<2;repeat++)tx.executeWithoutResult(state->{
            var user=users.selectByUserForUpdate("test_user");webhook.applySubscription(user,sub,plan,false,true,null,null,NOW);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(webhook,"updateSubscriptionEntity",user,false);
        });
        var stored=users.selectByUser("test_user");assertNull(stored.getPaymentRecoveryId());
        assertEquals(LocalDateTime.ofInstant(start,java.time.ZoneOffset.UTC),stored.getCurrentPeriodStart());
        assertEquals(LocalDateTime.ofInstant(end,java.time.ZoneOffset.UTC),stored.getCurrentPeriodEnd());
        assertEquals("UTC",stored.getCurrentPeriodTimeZone());assertEquals("UTC",stored.getQuotaPeriodTimeZone());
        var billing=org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        com.studyagent.service.domain.billing.SubscriptionResult view=org.springframework.test.util.ReflectionTestUtils.invokeMethod(billing,"toResult",stored);
        var values=java.util.List.of(view.getCurrentPeriodStart(),view.getCurrentPeriodEnd(),view.getQuotaPeriodStart(),view.getQuotaPeriodEnd());
        var instants=java.util.List.of(start,end,start,quotaEnd);
        for(int n=0;n<4;n++)assertEquals(instants.get(n),java.time.OffsetDateTime.parse(com.studyagent.common.datetime.DateTimeFormats.formatApi(values.get(n))).toInstant());
        for(String type:java.util.List.of("customer.subscription.updated","customer.subscription.deleted")){
            var event=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_next_period\",\"type\":\""+type+"\",\"data\":{\"object\":{\"id\":\"sub_test\"}}}",com.stripe.model.Event.class);
            assertFalse(recovery.tryProcessEvent(event));
        }
        assertEquals("GRANTED",roots.selectById(1L).getGrantState());assertEquals("NONE",roots.selectById(1L).getReviewState());
        for(String table:java.util.List.of("recharge_orders","quota_ledger","subscription_payment_recovery_actions"))assertEquals(0,scalar("SELECT COUNT(*) FROM "+table));
    }

    @Test void sourceZoneMigrationIsIdempotentAndDoesNotGuessOrRewriteHistoricalDates() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE user_subscriptions SET current_period_start='2027-01-27 06:28:34',current_period_end='2027-02-27 06:28:34',quota_period_start='2027-01-27 14:28:34',quota_period_end='2027-02-27 14:28:34' WHERE id=1");
        }
        var users=new org.mybatis.spring.SqlSessionTemplate(factory).getMapper(UserSubscriptionMapper.class);
        var before=users.selectByUser("test_user");migrate();migrate();var after=users.selectByUser("test_user");
        assertEquals(before.getCurrentPeriodStart(),after.getCurrentPeriodStart());assertEquals(before.getCurrentPeriodEnd(),after.getCurrentPeriodEnd());
        assertEquals(before.getQuotaPeriodStart(),after.getQuotaPeriodStart());assertEquals(before.getQuotaPeriodEnd(),after.getQuotaPeriodEnd());
        assertNull(after.getCurrentPeriodTimeZone());assertNull(after.getQuotaPeriodTimeZone());assertEquals(before.getVersion(),after.getVersion());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"month","year"})
    void mixedSourceRepairClearsPersistedMarkerInsteadOfRetainingTheOldZone(String interval) throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE user_subscriptions SET current_period_start='2027-01-27 14:28:34',current_period_end='2027-02-27 14:28:34',current_period_time_zone='Asia/Shanghai',quota_period_time_zone='Asia/Shanghai',stripe_subscription_id='sub_test' WHERE id=1");
        }
        var users=new org.mybatis.spring.SqlSessionTemplate(factory).getMapper(UserSubscriptionMapper.class);
        var billing=org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        org.springframework.test.util.ReflectionTestUtils.setField(billing,"userSubscriptionMapper",users);
        var user=users.selectByUser("test_user");var originalEnd=user.getCurrentPeriodEnd();
        var plan=new com.studyagent.infra.entity.SubscriptionPlanEntity();plan.setTier("pro");plan.setPlanCode("pro_monthly");plan.setBillingInterval(interval);
        var sub=new com.stripe.model.Subscription();sub.setId("sub_test");sub.setStatus("active");sub.setCurrentPeriodStart(java.time.Instant.parse("2027-01-27T06:28:34Z").getEpochSecond());
        try(var stripe=org.mockito.Mockito.mockStatic(com.stripe.model.Subscription.class)){
            stripe.when(()->com.stripe.model.Subscription.retrieve("sub_test")).thenReturn(sub);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(billing,"repairActivatedInitialSubscription",user,plan);
        }
        var stored=users.selectByUser("test_user");assertNull(stored.getCurrentPeriodTimeZone());
        assertEquals(LocalDateTime.parse("2027-01-27T06:28:34"),stored.getCurrentPeriodStart());assertEquals(originalEnd,stored.getCurrentPeriodEnd());
        assertEquals("year".equals(interval)?"UTC":null,stored.getQuotaPeriodTimeZone());
    }

    @BeforeAll static void setup() throws Exception {
        String url = System.getenv("PAYMENT_RECOVERY_TEST_JDBC_URL");
        Assumptions.assumeTrue(url != null, "Dedicated test JDBC URL is missing");
        assertTrue(url.matches("jdbc:mysql://(?:127\\.0\\.0\\.1|localhost):[0-9]+/payment_recovery_test_[a-z0-9_]+\\?.*serverTimezone=Asia/Shanghai.*"), "Only isolated local test schemas are allowed");
        schema = url.split("/")[3].split("\\?")[0];
        HikariConfig config = new HikariConfig();config.setJdbcUrl(url);
        config.setUsername(System.getenv("PAYMENT_RECOVERY_TEST_DB_USER"));config.setPassword(System.getenv("PAYMENT_RECOVERY_TEST_DB_PASSWORD"));
        config.setMaximumPoolSize(4);ds = new HikariDataSource(config);
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            try (ResultSet tables = s.executeQuery("SHOW TABLES")) { assertFalse(tables.next(), "Test schema must be empty"); }
            created = true;
            String original=Files.readString(Path.of("../sql/057_user_subscriptions_and_webhook_events.sql"));
            int start=original.indexOf("CREATE TABLE IF NOT EXISTS user_subscriptions");
            s.execute(original.substring(start,original.indexOf(";\n",start)));
            int inbox=original.indexOf("CREATE TABLE IF NOT EXISTS stripe_webhook_events");s.execute(original.substring(inbox,original.indexOf(";\n",inbox)));
            String integrity=Files.readString(Path.of("../sql/069_commercialization_integrity.sql"));int inboxAlter=integrity.indexOf("ALTER TABLE stripe_webhook_events");s.execute(integrity.substring(inboxAlter,integrity.indexOf(";\n",inboxAlter)));
            for(String migration:java.util.List.of("066_manual_subscription_upgrade_checkout.sql","069_commercialization_integrity.sql","073_user_subscriptions_intro_trial_fields.sql")){
                String body=Files.readString(Path.of("../sql/"+migration));int alter=body.indexOf("ALTER TABLE user_subscriptions");
                s.execute(body.substring(alter,body.indexOf(";\n",alter)));
            }
            s.execute("ALTER TABLE user_subscriptions ADD COLUMN pricing_zone VARCHAR(8), ADD COLUMN price_version VARCHAR(32), ADD COLUMN currency CHAR(3), ADD COLUMN pricing_country CHAR(2)");
            s.execute("CREATE TABLE subscription_price_rollouts(id BIGINT PRIMARY KEY,contract_kind VARCHAR(32),clerk_user_id VARCHAR(128),stripe_subscription_id VARCHAR(128),status VARCHAR(24),status_reason VARCHAR(255),updated_at DATETIME(3))");
            created = true;
        }
        // Reuse production add-on DDL, including integrity columns read by the real mapper.
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            String ddl=Files.readString(Path.of("../sql/059_user_addon_grants.sql"));
            int start=ddl.indexOf("CREATE TABLE IF NOT EXISTS user_addon_grants");
            q.execute(ddl.substring(start,ddl.indexOf(';',start)));
            String allocations=Files.readString(Path.of("../sql/060_quota_ledger_allocations.sql"));
            q.execute(allocations.substring(allocations.indexOf("CREATE TABLE")));
            String integrity=Files.readString(Path.of("../sql/069_commercialization_integrity.sql"));
            int alter=integrity.indexOf("ALTER TABLE user_addon_grants");
            q.execute(integrity.substring(alter,integrity.indexOf(';',alter)));
        }
        // Execute production Study Pass DDL; include every field selected by the real entity mapper.
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            String ddl=Files.readString(Path.of("../sql/086_study_passes.sql"));
            for(String table:java.util.List.of("study_pass_products","study_passes")){
                int start=ddl.indexOf("CREATE TABLE IF NOT EXISTS "+table+" (");
                q.execute(ddl.substring(start,ddl.indexOf(';',start)));
            }
            String recurring=Files.readString(Path.of("../sql/087_study_pass_subscriptions.sql")).replaceAll("(?m)^--.*$", "");
            for(String sql:recurring.split(";"))if(!sql.isBlank())q.execute(sql);
            String pricing=Files.readString(Path.of("../sql/091_zone_pricing_tables.sql"));
            var blocks=java.util.regex.Pattern.compile("(?s)SET @zp_ddl = IF\\(.*?DEALLOCATE PREPARE zp_stmt;").matcher(pricing);
            while(blocks.find())if(blocks.group().contains("table_name='study_passes'"))
                for(String sql:blocks.group().split(";"))if(!sql.isBlank())q.execute(sql);
        }
        migrate(); migrate();
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.execute(Files.readString(Path.of("../sql/116_billing_checkout_attempts.sql")));
            q.execute("CREATE TABLE user_ai_quotas(id BIGINT PRIMARY KEY AUTO_INCREMENT,clerk_user_id VARCHAR(128) NOT NULL,feature_code VARCHAR(64) NOT NULL,free_balance BIGINT,free_period_start DATETIME,free_period_end DATETIME,plan_balance BIGINT,plan_period_start DATETIME,plan_period_end DATETIME,paid_balance BIGINT,version INT NOT NULL DEFAULT 0,created_at DATETIME,updated_at DATETIME,UNIQUE KEY uk_quota_user_feature(clerk_user_id,feature_code))");
            q.execute("CREATE TABLE quota_ledger(id BIGINT PRIMARY KEY AUTO_INCREMENT,ledger_no VARCHAR(128),clerk_user_id VARCHAR(128),feature_code VARCHAR(64),ledger_type VARCHAR(64),amount BIGINT,source_type VARCHAR(64),source_id VARCHAR(128),idempotency_key VARCHAR(255),subscription_id VARCHAR(128),invoice_id VARCHAR(128),free_balance_after BIGINT,plan_balance_after BIGINT,addon_balance_after BIGINT,paid_balance_after BIGINT,biz_context JSON,created_at DATETIME,UNIQUE KEY uk_ledger_idem(feature_code,ledger_type,idempotency_key))");
            q.execute("CREATE TABLE recharge_orders(id BIGINT PRIMARY KEY AUTO_INCREMENT,order_no VARCHAR(128) UNIQUE,order_type VARCHAR(64),clerk_user_id VARCHAR(128),feature_code VARCHAR(64),package_code VARCHAR(64),plan_code VARCHAR(64),target_plan_code VARCHAR(64),addon_code VARCHAR(64),quota_amount BIGINT,validity_months_snapshot INT,price_cents INT,quoted_amount_cents INT,upgrade_charge_type VARCHAR(64),currency VARCHAR(3),stripe_session_id VARCHAR(128),stripe_payment_intent_id VARCHAR(128),stripe_invoice_id VARCHAR(128) UNIQUE,stripe_subscription_id VARCHAR(128),status VARCHAR(64),failure_reason VARCHAR(255),paid_at DATETIME,upgrade_effective_at DATETIME,switch_attempts INT,biz_context JSON,created_at DATETIME,updated_at DATETIME)");
        }
        var bean = new MybatisSqlSessionFactoryBean();bean.setDataSource(ds);
        bean.setPlugins(new com.studyagent.infra.config.MyBatisConfig().mybatisPlusInterceptor());factory = bean.getObject();
        factory.getConfiguration().addMapper(UserSubscriptionMapper.class);
        factory.getConfiguration().addMapper(StripeWebhookEventMapper.class);
        factory.getConfiguration().addMapper(UserAiQuotaMapper.class);
        factory.getConfiguration().addMapper(UserAddonGrantMapper.class);
        factory.getConfiguration().addMapper(StudyPassMapper.class);
        factory.getConfiguration().addMapper(QuotaLedgerMapper.class);
        factory.getConfiguration().addMapper(QuotaLedgerAllocationMapper.class);
        factory.getConfiguration().addMapper(RechargeOrderMapper.class);
        factory.getConfiguration().addMapper(SubscriptionRecoveryActionMapper.class);
        factory.getConfiguration().addMapper(SubscriptionPaymentRecoveryMapper.class);
        factory.getConfiguration().addMapper(SubscriptionRecoveryReplacementMapper.class);
        factory.getConfiguration().addMapper(SubscriptionPriceRolloutMapper.class);
    }
    private static void migrate() throws Exception {
        for(String name:java.util.List.of("097_subscription_payment_recovery.sql","098_subscription_period_time_zones.sql","104_payment_recovery_public_reference.sql")){
            String sql=Files.readString(Path.of("../sql/"+name)).replace("USE studyagent;", "USE " + schema + ";");
            try(Connection c=ds.getConnection();Statement s=c.createStatement()) {
                for(String part:sql.split(";")) if(!part.isBlank()) s.execute(part);
            }
        }
    }
    @BeforeEach void fixtures() throws Exception {
        try(Connection c=ds.getConnection(); Statement s=c.createStatement()) {
            s.executeUpdate("DELETE FROM billing_checkout_attempts");
            s.executeUpdate("DELETE FROM stripe_webhook_events");
            s.executeUpdate("DELETE FROM study_passes");
            s.executeUpdate("DELETE FROM user_addon_grants");
            s.executeUpdate("DELETE FROM quota_ledger_allocations");
            s.executeUpdate("DELETE FROM quota_ledger");s.executeUpdate("DELETE FROM user_ai_quotas");s.executeUpdate("DELETE FROM recharge_orders");
            s.executeUpdate("DELETE FROM subscription_price_rollouts");
            s.executeUpdate("DELETE FROM subscription_payment_recovery_actions");
            s.executeUpdate("DELETE FROM subscription_payment_recovery_replacements");
            s.executeUpdate("DELETE FROM subscription_payment_recoveries");
            s.executeUpdate("DELETE FROM user_subscriptions");
            s.executeUpdate("INSERT INTO user_subscriptions(id,clerk_user_id) VALUES(1,'test_user')");
            s.executeUpdate("""
                INSERT INTO subscription_payment_recoveries(id,clerk_user_id,stripe_livemode,stripe_customer_id,stripe_subscription_id,
                stripe_invoice_id,stripe_invoice_status,plan_code,display_tier,billing_interval,contract_snapshot,currency,
                amount_due_minor,amount_remaining_minor,first_failed_at,deadline_at,status)
                VALUES(1,'test_user',0,'cus_test','sub_test','in_test','open','pro_monthly','pro','month','{}','usd',2900,2900,
                '2026-11-04 10:00:00','2026-12-04 10:00:00','OPEN_AUTO')
                """);
        }
    }
    // Real inbox, transaction, subscription, order and quota mappers. No live Stripe or mail.
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "activation", "discount", "legacy_failure", "foreign_sale", "pending_other", "preconsumed",
            "late_backfill", "renewal", "failed", "action", "amount", "checkout_pi", "same_order", "partial_invoice",
            "balance_conflict_zero", "balance_conflict_missing", "balance_conflict_known",
            "balance_conflict_sibling", "balance_conflict_event_pi", "balance_conflict_currency",
            "balance_conflict_customer", "balance_conflict_header_missing", "balance_conflict_allocation",
            "balance_conflict_alloc_amount","balance_conflict_alloc_pi","balance_conflict_open_paid",
            "balance_conflict_open_sibling", "balance_open_to_settled",
            "balance_credit", "balance_verified", "balance_only", "balance_failed", "balance_pending", "balance_projection", "balance_backfill", "balance_blank", "balance_refund", "balance_during", "known_conflict", "page_local_conflict", "open_paid", "open_succeeded", "trial",
            "refund_initial", "refund_renewal", "refund_sibling", "refund_payment", "refund_pending", "refund_failed", "refund_remote", "refund_sync", "refund_checkout", "refund_win",
            "refund_other_sync", "refund_other_checkout", "refund_window",
            "refund_other_unsettled_checkout", "refund_other_unknown_sync"})
    @SuppressWarnings("unchecked")
    void firstInvoiceAttribution(String scenario) throws Exception {
        assertNull(com.stripe.Stripe.apiKey);
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        var users = sessions.getMapper(UserSubscriptionMapper.class);
        boolean consumed = scenario.equals("preconsumed");
        boolean activation = scenario.equals("activation") || consumed;
        boolean failure = scenario.equals("failed") || scenario.equals("action");
        boolean reversed = scenario.startsWith("refund_");
        boolean renewal = scenario.equals("renewal") || (reversed && !scenario.equals("refund_initial"));
        boolean backfill = scenario.equals("late_backfill");
        boolean same = scenario.equals("same_order");
        boolean discount = scenario.equals("discount");
        boolean partial = scenario.equals("partial_invoice");
        boolean balance = scenario.startsWith("balance_");
        boolean onlyCredit = scenario.equals("balance_only");
        boolean knownConflict = scenario.equals("known_conflict");
        boolean pageConflict = scenario.equals("page_local_conflict");
        boolean open = scenario.startsWith("open_");
        boolean trial = scenario.equals("trial");
        boolean review = !(activation || discount || same || partial || balance || open || trial);
        boolean occupied = review && !reversed && !scenario.equals("amount") && !scenario.equals("checkout_pi") && !pageConflict;
        db.update("""
                UPDATE user_subscriptions SET tier='pro', plan_code='pro_monthly', status=?,
                    stripe_subscription_id='sub_b32',stripe_customer_id='cus_b32' WHERE id=1
                """, activation || failure ? "incomplete" : "active");
        db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,plan_code,status,currency,price_cents,stripe_session_id)
                VALUES (10,'test_user','subscription_initial','pro_monthly','pending','usd',2999,'cs_original'),
                       (11,'test_user','subscription_initial','pro_monthly','pending','usd',2999,'cs_later')
                """);
        if (failure || backfill) db.update("""
                UPDATE recharge_orders SET stripe_invoice_id='in_b32',stripe_subscription_id='sub_b32',status=? WHERE id=10
                """, backfill ? "completed" : "pending");
        if (same || knownConflict || pageConflict)
            db.update("UPDATE recharge_orders SET stripe_payment_intent_id='pi_b32' WHERE id=10");
        if (occupied) db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,stripe_payment_intent_id,package_code,quota_amount)
                VALUES (12,?,'legacy_recharge',?,'pi_b32','unknown',0)
                """, scenario.equals("foreign_sale") ? "other" : "test_user",
                scenario.equals("foreign_sale") ? "completed" : scenario.equals("pending_other") ? "pending" : "failed");

        var plan = new com.studyagent.infra.entity.SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly"); plan.setTier("pro"); plan.setBillingInterval("month");
        plan.setStripePriceId("price_b32"); plan.setDetectionQuota(100L);
        var plans = org.mockito.Mockito.mock(SubscriptionPlanMapper.class);
        org.mockito.Mockito.when(plans.selectOne(org.mockito.ArgumentMatchers.any())).thenReturn(plan);
        var quotaService = new com.studyagent.infra.service.PlanQuotaServiceImpl(plans, org.mockito.Mockito.mock(AiFeatureDefsMapper.class),
                sessions.getMapper(UserAiQuotaMapper.class), sessions.getMapper(QuotaLedgerMapper.class), users);
        var quota = new BillingQuotaGatewayImpl(quotaService,
                org.mockito.Mockito.mock(com.studyagent.service.domain.quota.AddonGrantService.class));
        var quotas = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(quotas.getIfAvailable()).thenReturn(quota);
        var webhook = org.mockito.Mockito.spy(new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                users, plans, null, sessions.getMapper(RechargeOrderMapper.class), org.mockito.Mockito.mock(AnalyticsService.class),
                quotas, org.mockito.Mockito.mock(ObjectProvider.class), org.mockito.Mockito.mock(ObjectProvider.class),
                new DataSourceTransactionManager(ds), org.mockito.Mockito.mock(BillingPricingService.class),
                org.mockito.Mockito.mock(ZonePricingSelectionService.class)));
        var sub = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_b32","customer":"cus_b32","status":"active","currency":"usd","latest_invoice":"in_b32",
                 "metadata":{"clerk_user_id":"test_user","plan_code":"pro_monthly","purchase_type":"subscription"},
                 "current_period_start":1803643200,"current_period_end":1806062400,
                 "items":{"data":[{"id":"si_b32","price":{"id":"price_b32","recurring":{"interval":"month"}}}]}}
                """, com.stripe.model.Subscription.class);
        if (activation || failure) sub.setStatus("incomplete");
        org.mockito.Mockito.doReturn(sub).when(webhook).retrieveStripeSubscription("sub_b32");
        var page = new com.stripe.model.checkout.Session();
        page.setId("cs_original"); page.setInvoice("in_b32"); page.setStatus("complete"); page.setMode("subscription");
        page.setPaymentStatus("paid"); page.setCurrency("usd"); page.setAmountSubtotal(2999L);
        page.setAmountTotal(discount || scenario.equals("amount") ? 1999L : 2999L);
        page.setCustomer("cus_b32"); page.setSubscription("sub_b32"); page.setMetadata(sub.getMetadata());
        if (scenario.equals("checkout_pi") || pageConflict) page.setPaymentIntent("pi_other");
        if (trial) {
            db.update("""
                    UPDATE recharge_orders SET order_type='subscription_intro_trial',
                      plan_code='pro_trial_to_monthly',price_cents=299 WHERE id=10
                    """);
            plan.setPlanCode("pro_trial_to_monthly");
            sub.setMetadata(java.util.Map.of("purchase_type", "subscription_intro_trial",
                    "clerk_user_id", "test_user", "plan_code", plan.getPlanCode()));
            page.setMetadata(sub.getMetadata());
            page.setAmountSubtotal(299L);
            page.setAmountTotal(299L);
        }
        org.mockito.Mockito.doReturn(page).when(webhook).initialSession("sub_b32");
        String type = failure ? (scenario.equals("action") ? "invoice.payment_action_required" : "invoice.payment_failed") : "invoice.paid";
        String json = """
                {"id":"evt_b32","object":"event","type":"%s","created":1803643201,"api_version":"2023-10-16",
                 "data":{"object":{"id":"in_b32","object":"invoice","customer":"cus_b32","subscription":"sub_b32",
                   "billing_reason":"%s","payment_intent":"pi_b32","amount_paid":%d,"total":%d,"subtotal":2999,"currency":"usd",
                   "lines":{"data":[{"id":"il_b32","type":"subscription","price":{"id":"price_b32"},
                   "period":{"start":1803643200,"end":1806062400}}]}}}}
                """.formatted(type, renewal ? "subscription_cycle" : "subscription_create",
                        failure ? 0 : discount ? 1999 : 2999, discount ? 1999 : 2999);
        if (balance) json = json.replace("\"amount_paid\":2999", onlyCredit
                ? "\"starting_balance\":-2999,\"amount_paid\":0"
                : "\"starting_balance\":-1000,\"amount_paid\":1999");
        if (trial) json = json.replace("2999", "299");
        String first = balance || knownConflict || pageConflict ? json.replace("\"payment_intent\":\"pi_b32\",", "") : json;
        var event = com.stripe.net.ApiResource.GSON.fromJson(first, com.stripe.model.Event.class);
        var refunds = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        ReflectionTestUtils.setField(webhook, "refundGateway", refunds);
        var header = new com.stripe.model.Invoice();
        header.setId("in_b32"); header.setSubscription("sub_b32");
        if (!balance) header.setPaymentIntent("pi_b32");
        if (balance || knownConflict || pageConflict) {
            header.setStatus("paid"); header.setPaid(true); header.setCurrency("usd");
            header.setAmountPaid(onlyCredit ? 0L : balance ? 1999L : 2999L); header.setCustomer("cus_b32");
            org.mockito.Mockito.doReturn(header).when(webhook).retrieveStripeInvoice("in_b32");
        }
        org.mockito.Mockito.when(refunds.readInvoiceHeader("in_b32")).thenReturn(header);
        if (balance) {
            if (scenario.startsWith("balance_conflict_")) {
                String mismatch = first.replace("\"starting_balance\":-1000,\"amount_paid\":1999",
                        scenario.endsWith("_missing") && !scenario.contains("header") ? "\"starting_balance\":-1000"
                                : "\"starting_balance\":-2999,\"amount_paid\":0");
                if (scenario.endsWith("known")) header.setPaymentIntent("pi_b32");
                if (scenario.endsWith("sibling")) mismatch = mismatch.replace("invoice.paid","invoice.payment_succeeded");
                if (scenario.endsWith("event_pi")) mismatch = mismatch.replace("\"amount_paid\":0",
                        "\"payment_intent\":\"pi_b32\",\"amount_paid\":0");
                if (scenario.endsWith("currency")) { header.setAmountPaid(0L); header.setCurrency("sgd"); }
                if (scenario.endsWith("customer")) { header.setAmountPaid(0L); header.setCustomer("cus_other"); }
                if (scenario.endsWith("header_missing")) header.setAmountPaid(null);
                if (scenario.endsWith("allocation") || scenario.contains("_alloc_") || scenario.contains("_open_")) {
                    var zero = com.stripe.model.StripeObject.deserializeStripeObject(
                            com.google.gson.JsonParser.parseString(mismatch).getAsJsonObject()
                                    .getAsJsonObject("data").getAsJsonObject("object").toString(),
                            com.stripe.model.Invoice.class, null);
                    zero.setStatus("paid"); zero.setPaid(true);
                    org.mockito.Mockito.doReturn(zero).when(webhook).retrieveStripeInvoice("in_b32");
                    mismatch = """
                            {"id":"evt_b32","object":"event","type":"invoice_payment.paid","created":1803643201,
                             "data":{"object":{"id":"inpay_b32","object":"invoice_payment","invoice":"in_b32"}}}
                            """;
                    if (!scenario.endsWith("allocation")) header.setAmountPaid(0L);
                    if (scenario.contains("_alloc_")) {
                        String evidence = scenario.endsWith("_pi")
                                ? "\"payment\":{\"type\":\"payment_intent\",\"payment_intent\":\"pi_b32\"}"
                                : "\"amount_paid\":1999";
                        mismatch = mismatch.replace("\"invoice\":", evidence + ",\"invoice\":");
                    } else if (scenario.contains("_open_")) {
                        mismatch = first.replace("\"amount_paid\":1999", "\"amount_paid\":500,\"status\":\"open\",\"paid\":false");
                        if (scenario.endsWith("sibling")) mismatch = mismatch.replace("invoice.paid","invoice.payment_succeeded");
                    }
                }
                assertFalse(webhook.process(com.stripe.net.ApiResource.GSON.fromJson(mismatch,com.stripe.model.Event.class)));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending' AND paid_at IS NULL"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                // A later matching receipt must still complete exactly the intended order.
                org.mockito.Mockito.doReturn(header).when(webhook).retrieveStripeInvoice("in_b32");
                event = com.stripe.net.ApiResource.GSON.fromJson(json.replace("evt_b32","evt_confirmed"),
                        com.stripe.model.Event.class);
            } else if (scenario.equals("balance_open_to_settled")) {
                var partialHeader = new com.stripe.model.Invoice();
                partialHeader.setId("in_b32"); partialHeader.setSubscription("sub_b32");
                partialHeader.setAmountPaid(500L); partialHeader.setStatus("open");
                partialHeader.setAmountRemaining(1499L);
                header.setPaymentIntent("pi_b32");
                org.mockito.Mockito.when(refunds.readInvoiceHeader("in_b32")).thenReturn(partialHeader,header);
                var delivery = event;
                assertThrows(IllegalStateException.class, () -> webhook.process(delivery));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='failed'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                db.update("UPDATE stripe_webhook_events SET next_retry_at=DATE_SUB(NOW(),INTERVAL 1 SECOND)");
            } else if (scenario.equals("balance_failed") || scenario.equals("balance_pending")) {
                db.update("""
                        UPDATE recharge_orders SET status=?, stripe_invoice_id='in_b32', stripe_subscription_id='sub_b32',
                          stripe_payment_intent_id='pi_failed' WHERE id=10
                        """, scenario.substring("balance_".length()));
                assertFalse(webhook.process(event));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                org.mockito.Mockito.verify(refunds,org.mockito.Mockito.never()).hasPaymentRefund("pi_failed");
                return;
            }
            if (scenario.equals("balance_projection")) {
                header.setStartingBalance(-1000L);
                header.setTotal(2999L);
                db.update("UPDATE user_subscriptions SET status='incomplete'");
                var sync = com.stripe.net.ApiResource.GSON.fromJson("""
                        {"id":"evt_sync","object":"event","type":"customer.subscription.created","created":1803643201,
                        "data":{"object":{"id":"sub_b32","object":"subscription","status":"incomplete","latest_invoice":"in_b32",
                        "customer":"cus_b32","metadata":{"clerk_user_id":"test_user","purchase_type":"subscription"}}}}
                        """, com.stripe.model.Event.class);
                assertFalse(webhook.process(sync));
                assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE status='incomplete'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
                return;
            }
            if (scenario.equals("balance_verified")) header.setPaymentIntent("pi_b32");
            if (scenario.equals("balance_credit")) {
                assertFalse(webhook.process(event));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                // A sibling with a verifiable payment may now fulfill the same original order.
                event = com.stripe.net.ApiResource.GSON.fromJson(json.replace("evt_b32","evt_confirmed")
                        .replace("invoice.paid","invoice.payment_succeeded"),com.stripe.model.Event.class);
            } else if (java.util.Set.of("balance_backfill","balance_blank","balance_refund","balance_during").contains(scenario)) {
                db.update("""
                        UPDATE recharge_orders SET status='completed',stripe_invoice_id='in_b32',
                          stripe_subscription_id='sub_b32',price_cents=1999,paid_at=NOW(),biz_context='{"history":7}' WHERE id=10
                        """);
                db.update("INSERT INTO user_ai_quotas(clerk_user_id,feature_code,plan_balance) VALUES('test_user','ai_detection',44)");
                org.mockito.Mockito.when(refunds.hasPaymentRefund("pi_b32")).thenAnswer(call -> {
                    assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                    if ("balance_during".equals(scenario)) db.update("""
                            INSERT INTO stripe_webhook_events(event_id,event_type,payload_json) VALUES
                            ('evt_refund','refund.created','{"data":{"object":{"payment_intent":"pi_b32"}}}')
                            """);
                    return "balance_refund".equals(scenario);
                });
                var late = com.stripe.net.ApiResource.GSON.fromJson(json,com.stripe.model.Event.class);
                if (scenario.equals("balance_blank")) db.update("UPDATE recharge_orders SET stripe_payment_intent_id='' WHERE id=10");
                boolean clean = scenario.equals("balance_backfill") || scenario.equals("balance_blank");
                assertEquals(clean,webhook.process(late));
                org.mockito.Mockito.verify(refunds).hasPaymentRefund("pi_b32");
                assertEquals(clean ? "succeeded" : "review_required",
                        db.queryForObject("SELECT status FROM stripe_webhook_events WHERE event_id='evt_b32'",String.class));
                assertEquals(clean ? 1 : 0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND status='completed' AND stripe_payment_intent_id='pi_b32'"));
                assertEquals(7,scalar("SELECT biz_context->>'$.history' FROM recharge_orders WHERE id=10"));
                if (clean) {
                    assertEquals(1,scalar("SELECT biz_context->>'$.invoice_pi_backfilled' FROM recharge_orders WHERE id=10"));
                    var sibling = com.stripe.net.ApiResource.GSON.fromJson(json.replace("evt_b32","evt_later")
                            .replace("invoice.paid","invoice.payment_succeeded"),com.stripe.model.Event.class);
                    assertTrue(webhook.process(sibling));
                }
                assertEquals(44,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                return;
            }
        }
        if ("refund_remote".equals(scenario)) {
            org.mockito.Mockito.when(refunds.hasPaymentRefund("pi_b32")).thenReturn(true);
        } else if ("refund_window".equals(scenario)) {
            org.mockito.Mockito.when(refunds.hasPaymentRefund("pi_b32")).thenAnswer(call -> {
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                webhook.process(oldFinancialEvent("refund.created",
                        "\"id\":\"re_race\",\"object\":\"refund\",\"status\":\"pending\",\"payment_intent\":\"pi_b32\""));
                return false;
            });
        } else if (reversed) {
            var signal = switch (scenario) {
                case "refund_pending" -> oldFinancialEvent("refund.created", "\"id\":\"re_first\",\"object\":\"refund\",\"status\":\"pending\",\"payment_intent\":\"pi_b32\"");
                case "refund_failed" -> oldFinancialEvent("refund.failed", "\"id\":\"re_first\",\"object\":\"refund\",\"status\":\"failed\",\"payment_intent\":\"pi_b32\"");
                default -> oldFinancialEvent("charge.refunded", "\"id\":\"ch_first\",\"object\":\"charge\",\"currency\":\"usd\",\"payment_intent\":\"pi_b32\",\"amount\":2999,\"amount_refunded\":2999,\"refunded\":true");
            };
            if ("refund_win".equals(scenario)) {
                db.update("""
                    UPDATE recharge_orders SET status='disputed',stripe_subscription_id='sub_b32',
                      stripe_payment_intent_id='pi_old',stripe_invoice_id='in_old', failure_reason='charge.dispute.created:dp_b32'
                    WHERE id=10
                    """);
                db.update("""
                    INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id)
                    VALUES ('test_user','ai_detection','plan_reset','sub_b32','invoice','in_old')
                    """);
                db.update("UPDATE user_subscriptions SET status='unpaid' WHERE id=1");
                var won = new com.stripe.model.Dispute();
                won.setId("dp_b32"); won.setStatus("won"); won.setPaymentIntent("pi_old"); won.setCharge("ch_old");
                won.setAmount(2999L); won.setCurrency("usd");
                db.update("UPDATE recharge_orders SET paid_at=NOW() WHERE id=10");
                var old = com.stripe.net.ApiResource.GSON.fromJson("""
                        {"id":"ch_old","object":"charge","customer":"cus_b32","currency":"usd","invoice":"in_old",
                         "payment_intent":"pi_old","status":"succeeded","paid":true,"captured":true,
                         "amount":2999,"amount_captured":2999,"amount_refunded":0}
                        """,com.stripe.model.Charge.class);
                org.mockito.Mockito.when(refunds.readCharge("ch_old")).thenReturn(old);
                org.mockito.Mockito.when(refunds.readDispute("dp_b32")).thenReturn(won);
                org.mockito.Mockito.when(refunds.hasPaymentRefund("pi_b32")).thenReturn(true);
                header.setPaid(true); header.setStatus("paid"); header.setAmountPaid(2999L);
                org.mockito.Mockito.doReturn(header).when(webhook).retrieveStripeInvoice("in_b32");
                assertFalse(webhook.process(oldFinancialEvent("charge.dispute.closed",
                        "\"id\":\"dp_b32\",\"object\":\"dispute\",\"status\":\"won\",\"currency\":\"usd\",\"amount\":2999,\"payment_intent\":\"pi_old\",\"charge\":\"ch_old\"")));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND status='disputed'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='unpaid'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required' AND last_error LIKE '%in_b32%'"));
                return;
            }
            boolean unrelated = scenario.startsWith("refund_other");
            if (unrelated) signal = oldFinancialEvent("refund.created",
                    "\"id\":\"re_other\",\"object\":\"refund\",\"status\":\"pending\",\"payment_intent\":\"pi_different\"");
            webhook.process(signal);
            assertEquals(1, scalar("SELECT COUNT(*) FROM stripe_webhook_events"));
            if (unrelated || "refund_sync".equals(scenario) || "refund_checkout".equals(scenario)) {
                db.update("UPDATE user_subscriptions SET status='incomplete' WHERE id=1");
                event = com.stripe.net.ApiResource.GSON.fromJson((scenario.endsWith("_sync") ? """
                        {"id":"evt_b32","object":"event","type":"customer.subscription.created","created":1803643201,
                         "data":{"object":{"id":"sub_b32","object":"subscription","status":"incomplete","latest_invoice":"in_old",
                         "customer":"cus_b32","metadata":{"clerk_user_id":"test_user","purchase_type":"subscription"}}}}
                        """ : """
                        {"id":"evt_b32","object":"event","type":"checkout.session.completed","created":1803643201,
                         "data":{"object":{"id":"cs_original","object":"checkout.session","subscription":"sub_b32","customer":"cus_b32",
                         "mode":"subscription","payment_status":"paid","metadata":{"clerk_user_id":"test_user","purchase_type":"subscription","plan_code":"pro_monthly"}}}}
                        """), com.stripe.model.Event.class);
                if (unrelated) {
                    if ("refund_other_unknown_sync".equals(scenario)) {
                        assertFalse(webhook.process(event));
                        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='incomplete'"));
                        assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id='evt_b32' AND status='review_required'"));
                        return;
                    }
                    if ("refund_other_unsettled_checkout".equals(scenario)) {
                        header.setStatus("open"); header.setPaid(false); header.setAmountPaid(700L); header.setAmountRemaining(2299L);
                        var unsettled = event;
                        assertThrows(RuntimeException.class, () -> webhook.process(unsettled));
                        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='incomplete'"));
                        assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id='evt_b32' AND status='failed'"));
                        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                        event.setId("evt_checkout_settled");
                    }
                    // The unrelated refund cannot block a verified, fully paid receipt.
                    header.setStatus("paid"); header.setPaid(true); header.setAmountPaid(2999L); header.setAmountRemaining(0L);
                    assertTrue(webhook.process(event));
                    assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='active'"));
                    assertEquals("succeeded",db.queryForObject("SELECT status FROM stripe_webhook_events WHERE event_id=?",
                            String.class,event.getId()));
                    return;
                }
                assertFalse(webhook.process(event));
                assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id='evt_b32' AND status='review_required' AND last_error LIKE '%in_b32%'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='incomplete'"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
                return;
            }
            if ("refund_sibling".equals(scenario))
                event = com.stripe.net.ApiResource.GSON.fromJson(json.replace("invoice.paid","invoice.payment_succeeded"), com.stripe.model.Event.class);
            if ("refund_payment".equals(scenario)) {
                var snapshot = com.stripe.model.StripeObject.deserializeStripeObject(
                        event.getDataObjectDeserializer().getRawJson(), com.stripe.model.Invoice.class, null);
                snapshot.setPaid(true); snapshot.setStatus("paid");
                org.mockito.Mockito.doReturn(snapshot).when(webhook).retrieveStripeInvoice("in_b32");
                event = com.stripe.net.ApiResource.GSON.fromJson("""
                        {"id":"evt_b32","object":"event","type":"invoice_payment.paid","created":1803643201,
                         "data":{"object":{"id":"inpay_first","object":"invoice_payment","invoice":"in_b32"}}}
                        """, com.stripe.model.Event.class);
            }
        }
        if (open) {
            String stale = json.replace("evt_b32", "evt_open")
                    .replace("\"amount_paid\":2999", "\"amount_paid\":999,\"amount_remaining\":2000,\"paid\":false,\"status\":\"open\"");
            if (scenario.equals("open_succeeded")) stale = stale.replace("invoice.paid", "invoice.payment_succeeded");
            var staleEvent = com.stripe.net.ApiResource.GSON.fromJson(stale, com.stripe.model.Event.class);
            var live = com.stripe.model.StripeObject.deserializeStripeObject(
                    staleEvent.getDataObjectDeserializer().getRawJson(), com.stripe.model.Invoice.class, null);
            org.mockito.Mockito.doReturn(live).when(webhook).retrieveStripeInvoice("in_b32");
            assertThrows(IllegalStateException.class, () -> webhook.process(staleEvent));
            assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
            live.setPaid(true); live.setStatus("paid"); live.setAmountPaid(2999L); live.setAmountRemaining(0L);
            db.update("UPDATE stripe_webhook_events SET next_retry_at=DATE_SUB(NOW(),INTERVAL 1 SECOND)");
            assertTrue(webhook.process(staleEvent));
            assertEquals(2999, scalar("SELECT price_cents FROM recharge_orders WHERE id=10 AND status='completed'"));
        }
        if (partial) {
            var payment = com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_partial","object":"event","type":"invoice_payment.paid","created":1803643201,
                    "data":{"object":{"id":"inpay_partial","object":"invoice_payment","invoice":"in_b32"}}}
                    """, com.stripe.model.Event.class);
            var invoice = com.stripe.model.StripeObject.deserializeStripeObject(
                    event.getDataObjectDeserializer().getRawJson(), com.stripe.model.Invoice.class, null);
            invoice.setPaid(false); invoice.setStatus("open"); invoice.setAmountPaid(999L); invoice.setAmountRemaining(2000L);
            try (var stripe = org.mockito.Mockito.mockStatic(com.stripe.model.Invoice.class)) {
                stripe.when(() -> com.stripe.model.Invoice.retrieve("in_b32")).thenReturn(invoice);
                assertThrows(IllegalStateException.class, () -> webhook.process(payment));
                assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
                assertEquals(0, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                invoice.setPaid(true); invoice.setStatus("paid"); invoice.setAmountPaid(2999L); invoice.setAmountRemaining(0L);
                db.update("UPDATE stripe_webhook_events SET next_retry_at=DATE_SUB(NOW(),INTERVAL 1 SECOND)");
                assertTrue(webhook.process(payment));
                assertEquals(2, scalar("SELECT attempt_count FROM stripe_webhook_events WHERE event_id='evt_partial'"));
            }
        }
        if (activation) {
            var beforeActivation = event;
            assertThrows(IllegalStateException.class, () -> webhook.process(beforeActivation));
            assertEquals(1, scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='failed'"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
            assertEquals(2, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
            sub.setStatus("active");
            if (consumed) {
                var start = LocalDateTime.ofEpochSecond(1803643200, 0, java.time.ZoneOffset.UTC);
                var end = LocalDateTime.ofEpochSecond(1806062400, 0, java.time.ZoneOffset.UTC);
                db.update("""
                        INSERT INTO user_ai_quotas(clerk_user_id,feature_code,plan_period_start,plan_period_end,plan_balance)
                        VALUES('test_user','ai_detection',?,?,44)
                        """, start, end);
                db.update("""
                        INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id,biz_context)
                        VALUES('test_user','ai_detection','plan_refresh','sub_b32','subscription','sub_b32',
                          JSON_OBJECT('plan_code','pro_monthly','quota_period_start',?,'quota_period_end',?))
                        """, start.toString(), end.toString());
            }
            db.update("UPDATE stripe_webhook_events SET next_retry_at=DATE_SUB(NOW(),INTERVAL 1 SECOND)");
        }
        boolean processed = webhook.process(event);
        assertEquals(review ? "review_required" : "succeeded",
                db.queryForObject("SELECT status FROM stripe_webhook_events WHERE event_id=?", String.class, event.getId()));
        assertEquals(!review, processed);
        assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=11 AND status='pending' AND stripe_invoice_id IS NULL"));
        if (review) {
            assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
            assertEquals(knownConflict || pageConflict ? 1 : 0, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id<>12 AND stripe_payment_intent_id IS NOT NULL"));
            assertEquals(backfill ? 1 : 0, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND status='completed'"));
            assertEquals(occupied ? 1 : 0, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=12 AND stripe_payment_intent_id='pi_b32'"));
        } else {
            assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND status='completed' AND stripe_invoice_id='in_b32'"));
            assertEquals(onlyCredit ? 0 : 1, scalar("SELECT COUNT(stripe_payment_intent_id) FROM recharge_orders WHERE id=10"));
            assertEquals(onlyCredit ? 0 : trial ? 299 : discount || balance ? 1999 : 2999, scalar("SELECT price_cents FROM recharge_orders WHERE id=10"));
            if (!consumed) assertEquals(1, db.update("UPDATE user_ai_quotas SET plan_balance=44 WHERE feature_code='ai_detection' AND plan_balance=100"));
            assertEquals(44, scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            assertFalse(webhook.process(event));
            if (onlyCredit) return;
            var sibling = com.stripe.net.ApiResource.GSON.fromJson(json.replace("evt_b32", "evt_second")
                    .replace("invoice.paid", "invoice.payment_succeeded"), com.stripe.model.Event.class);
            assertTrue(webhook.process(sibling));
            assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND stripe_payment_intent_id='pi_b32'"));
            assertEquals(44, scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM quota_ledger WHERE feature_code='ai_detection'"));
            assertEquals(consumed ? 0 : 1, scalar("SELECT COUNT(*) FROM quota_ledger WHERE feature_code='ai_detection' AND ledger_type='plan_reset'"));
            assertEquals(com.studyagent.common.datetime.DateTimeFormats.fromInstant(java.time.Instant.ofEpochSecond(1806062400)),
                    db.queryForObject("SELECT plan_period_end FROM user_ai_quotas WHERE feature_code='ai_detection'", LocalDateTime.class));
        }
    }

    // B39: separate buyers can both hold next-key locks on the same empty order range.
    // Align the inserts after both scans, as when both provider calls have just returned.
    @ParameterizedTest
    @CsvSource({"subscription,subscription","addon,addon","study_pass,study_pass","subscription,addon"})
    void independentBuyersCanInsertAfterBothCheckoutScans(String first, String second) throws Exception {
        var db = new JdbcTemplate(ds);
        db.update("INSERT INTO user_subscriptions(id,clerk_user_id) VALUES(2,'other_user')");
        var ready = new CyclicBarrier(2);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var a = pool.submit(() -> checkoutScanAndInsert(first, "test_user", ready));
            var b = pool.submit(() -> checkoutScanAndInsert(second, "other_user", ready));
            a.get(15, TimeUnit.SECONDS);
            b.get(15, TimeUnit.SECONDS);
            assertEquals(2, scalar("SELECT COUNT(DISTINCT clerk_user_id) FROM recharge_orders WHERE status='pending'"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM billing_checkout_attempts"));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @CsvSource({"subscription,false","subscription,true","addon,false","addon,true","study_pass,false","study_pass,true"})
    void adjacentBuyerCanCheckoutBeforePreviousInsertCommits(String kind, boolean reverse) throws Exception {
        var db = new JdbcTemplate(ds);
        db.execute("CREATE INDEX idx_clerk_user_id ON recharge_orders(clerk_user_id)");
        var pool = Executors.newSingleThreadExecutor();
        try {
            db.update("INSERT INTO user_subscriptions(id,clerk_user_id) VALUES(2,'test_user_b')");
            db.update("""
                    INSERT INTO recharge_orders(clerk_user_id,order_type,status)
                    WITH RECURSIVE seed AS (SELECT 1 n UNION ALL SELECT n+1 FROM seed WHERE n<900)
                    SELECT CASE n WHEN 1 THEN 'test_user' WHEN 2 THEN 'test_user_b' ELSE CONCAT('u',n) END,
                           'subscription_initial','completed' FROM seed
                    """);
            db.execute("ANALYZE TABLE recharge_orders");
            var hold = new TransactionTemplate(new DataSourceTransactionManager(ds));
            hold.setIsolationLevel(Connection.TRANSACTION_READ_COMMITTED);
            hold.executeWithoutResult(tx -> {
                db.update("INSERT INTO recharge_orders(clerk_user_id,order_type,status,addon_code) VALUES(?,?,'pending',?)",
                        reverse ? "test_user_b" : "test_user", "subscription".equals(kind) ? "subscription_initial" : kind,
                        "addon".equals(kind) ? "pack" : null);
                var other = pool.submit(() -> checkoutScanAndInsert(kind,reverse ? "test_user" : "test_user_b",new CyclicBarrier(1)));
                try {
                    other.get(5,TimeUnit.SECONDS);
                } catch (Exception e) { throw new IllegalStateException("Adjacent buyer blocked",e); }
            });
            assertEquals(2, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
        } finally {
            pool.shutdownNow();
            assertTrue(pool.awaitTermination(10,TimeUnit.SECONDS));
            db.execute("DROP INDEX idx_clerk_user_id ON recharge_orders");
        }
    }

    private void checkoutScanAndInsert(String kind, String user, CyclicBarrier ready) {
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        var orders = sessions.getMapper(RechargeOrderMapper.class);
        var manager = new DataSourceTransactionManager(ds);
        var guard = new CheckoutCreationGuard(db, manager);
        var method = switch (kind) {
            case "subscription" -> "createSubscriptionCheckout";
            case "addon" -> "createAddonCheckout";
            default -> "createStudyPassCheckout";
        };
        var entry = org.springframework.util.ReflectionUtils.findMethod(BillingDomainServiceImpl.class, method,
                String.class,String.class,String.class,String.class,String.class,String.class);
        assertNotNull(entry);
        var attr = new org.springframework.transaction.annotation.AnnotationTransactionAttributeSource()
                .getTransactionAttribute(entry, BillingDomainServiceImpl.class);
        assertNotNull(attr);
        new TransactionTemplate(manager, attr).executeWithoutResult(tx -> {
            var member = sessions.getMapper(UserSubscriptionMapper.class).selectByUserForUpdate(user);
            assertNotNull(member);
            var service = org.mockito.Mockito.mock(BillingDomainServiceImpl.class, org.mockito.Mockito.CALLS_REAL_METHODS);
            ReflectionTestUtils.setField(service, "rechargeOrderMapper", orders);
            switch (kind) {
                case "subscription" -> {
                    guard.checkMembership(user, null);
                    BillingDomainServiceImpl.assertMembershipPaymentSettled(orders,user,true);
                    assertTrue(BillingDomainServiceImpl.membershipCheckoutOrders(orders,user,true).isEmpty());
                }
                case "addon" -> {
                    var product = new com.studyagent.infra.entity.AddonPackageDefEntity();
                    product.setAddonCode("pack");
                    assertNull(ReflectionTestUtils.invokeMethod(service,"reusableAddon",member,product,null));
                }
                case "study_pass" -> assertNull(ReflectionTestUtils.invokeMethod(service,"findReusableStudyPassCheckout",
                        user,null,new com.studyagent.infra.entity.StudyPassProductEntity()));
            }
            try {
                String scope = switch (kind) {
                    case "subscription" -> "membership";
                    case "addon" -> "addon:pack";
                    default -> "study_pass";
                };
                guard.create(user, scope, "cus_"+user, user, "key_"+user, () -> {
                    var page = new com.stripe.model.checkout.Session();
                    page.setId("cs_"+user);
                    page.setUrl("https://checkout.stripe.test/"+user);
                    return page;
                }, (customer,attempt,id) -> { throw new AssertionError("Unexpected previous page"); });
                ready.await(8, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
            db.update("INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status,stripe_session_id,addon_code) VALUES(?,?,?,'pending',?,?)",
                    "order_"+user,user,"subscription".equals(kind) ? "subscription_initial" : kind,
                    "cs_"+user,"addon".equals(kind) ? "pack" : null);
        });
    }

    @ParameterizedTest
    @CsvSource({"subscription_initial,review_required","subscription_upgrade_manual,refund_pending",
            "subscription_intro_trial,paid","subscription_upgrade,switch_failed"})
    void checkoutCannotMissOrderTransitionBetweenChecks(String type, String changed) throws Exception {
        var db = new JdbcTemplate(ds);
        db.update("INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status) VALUES('old','test_user',?,'pending')", type);
        var orders = new SqlSessionTemplate(factory).getMapper(RechargeOrderMapper.class);
        var checkout = new TransactionTemplate(new DataSourceTransactionManager(ds));
        checkout.setIsolationLevel(Connection.TRANSACTION_READ_COMMITTED);
        var other = Executors.newSingleThreadExecutor();
        try {
            checkout.executeWithoutResult(tx -> {
                db.queryForObject("SELECT id FROM user_subscriptions WHERE id=1 FOR UPDATE",Long.class);
                BillingDomainServiceImpl.assertMembershipPaymentSettled(orders,"test_user",true);
                // A historical order can enter review without taking this user's lock.
                try {
                    assertEquals(1,other.submit(() -> db.update(
                            "UPDATE recharge_orders SET status=? WHERE order_no='old'", changed)).get(5,TimeUnit.SECONDS));
                } catch (Exception e) { throw new IllegalStateException(e); }
                var blocked = assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                        () -> BillingDomainServiceImpl.membershipCheckoutOrders(orders,"test_user",true));
                assertEquals("SUBSCRIPTION_CHANGE_PENDING",blocked.getCode());
            });
        } finally {
            other.shutdownNow();
        }
    }

    @Test void recoveryCheckoutScansUseLocalIsolationAndKeepOneReservation() throws Exception {
        var fixture = paymentFixture(false);
        var unpaid = unpaidSnapshot();
        unpaid.invoice().setHostedInvoiceUrl("https://invoice.stripe.test/test");
        paymentReads(fixture.stripe(), java.util.Map.of("in_test", unpaid), false);
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recoveries SET protection_state='ACTIVE',deadline_at=DATE_ADD(NOW(),INTERVAL 30 DAY) WHERE id=1");
        var actual = new SqlSessionTemplate(factory).getMapper(RechargeOrderMapper.class);
        var delegate = org.mockito.AdditionalAnswers.delegatesTo(actual);
        var lockedScans = new java.util.concurrent.atomic.AtomicInteger();
        var observed = org.mockito.Mockito.mock(RechargeOrderMapper.class, call -> {
            if ("selectList".equals(call.getMethod().getName())
                    && org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive()) {
                assertEquals("READ-COMMITTED",db.queryForObject("SELECT @@transaction_isolation",String.class));
                lockedScans.incrementAndGet();
            }
            return delegate.answer(call);
        });
        var service = fixture.service();
        ReflectionTestUtils.setField(service,"orders",observed);
        service.assertReplacementEligible("test_user",1L);
        assertNotNull(service.createHostedInvoice("test_user",1L));
        assertTrue(reserveOne(service,"reservation"));
        assertFalse(reserveOne(service,"duplicate"));
        assertEquals(4,lockedScans.get());
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE active_subscription_key='sub_test'"));
        assertEquals("REPEATABLE-READ",db.queryForObject("SELECT @@transaction_isolation",String.class));
    }

    // Reproduce order 891 with independent purchase, webhook and REQUIRES_NEW connections.
    @ParameterizedTest
    @CsvSource({
            "subscription_intro_trial,subscription_intro_trial,membership",
            "subscription,subscription_initial,membership",
            "subscription_upgrade_manual,subscription_upgrade_manual,membership",
            "addon,addon,addon:extra",
            "study_pass,study_pass,study_pass"})
    void checkoutExpiryCannotBlockReplacementMarker(String type, String orderType, String scope) throws Exception {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var guard = new CheckoutCreationGuard(db, tx);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_session_id,status)
                VALUES ('old',?,'test_user','cs_old','pending')
                """, orderType);
        db.update("UPDATE user_subscriptions SET pending_upgrade_order_no='old' WHERE id=1");
        var enteringLock = new CountDownLatch(1);
        var users = observeLock(sessions.getMapper(UserSubscriptionMapper.class),
                UserSubscriptionMapper.class, "selectByUserForUpdate", enteringLock);
        var orders = observeLock(sessions.getMapper(RechargeOrderMapper.class),
                RechargeOrderMapper.class, "update", enteringLock);
        var webhook = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                users, null, null, orders, org.mockito.Mockito.mock(AnalyticsService.class),
                null, org.mockito.Mockito.mock(ObjectProvider.class), null, tx, null, null);
        ReflectionTestUtils.setField(webhook, "checkoutGuard", guard);
        var event = checkoutExpiry(type);
        var executor = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> processed = new TransactionTemplate(tx).execute(t -> {
                db.queryForObject("SELECT id FROM user_subscriptions WHERE clerk_user_id='test_user' FOR UPDATE", Long.class);
                db.queryForObject("SELECT id FROM recharge_orders WHERE order_no='old' FOR UPDATE", Long.class);
                var task = executor.submit(() -> webhook.process(event));
                try {
                    assertTrue(enteringLock.await(10, TimeUnit.SECONDS), "Expiry did not reach the locked row");
                    guard.create("test_user", scope, "cus_test", "new", "key-new", () -> {
                        var page = new com.stripe.model.checkout.Session();
                        page.setId("cs_new");
                        page.setUrl("https://checkout.stripe.test/new");
                        return page;
                    }, (customer, attempt, id) -> { throw new AssertionError("Unexpected previous marker"); });
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                db.update("UPDATE user_subscriptions SET pending_upgrade_order_no='new' WHERE id=1");
                return task;
            });
            assertTrue(processed.get(10, TimeUnit.SECONDS));
            var sequence = org.mockito.Mockito.inOrder(users, orders);
            sequence.verify(users).selectByUserForUpdate("test_user");
            sequence.verify(orders).update(org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.any());
            assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='checkout_expired'"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM user_subscriptions WHERE pending_upgrade_order_no='new'"));
            assertEquals(0, scalar("SELECT COUNT(*) FROM billing_checkout_attempts"));
            assertEquals(1, scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='succeeded' AND attempt_count=1"));
        } finally {
            executor.shutdownNow();
            assertTrue(executor.awaitTermination(10, TimeUnit.SECONDS));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"failed","processing","paid","wrong_attempt","wrong_session",
            "wrong_user","wrong_pi","missing_pi","old_failure","rollback"})
    void simulationOnlyReleasesItsOwnConfirmedAsyncFailure(String scenario) {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO billing_checkout_attempts(clerk_user_id,purchase_scope,customer_id,attempt_id,request_key,session_id)
                VALUES ('test_user','simulation_lab_pass','','attempt_a','sim_key','cs_sim')
                """);
        var page = new com.stripe.model.checkout.Session();
        page.setId("cs_sim");
        page.setClientReferenceId("test_user");
        page.setPaymentIntent("pi_sim");
        page.setStatus("complete");
        page.setMode("payment");
        page.setPaymentStatus("unpaid");
        page.setMetadata(java.util.Map.of("clerk_user_id","test_user","purchase_type","simulation_lab_pass",
                "checkout_attempt_id","attempt_a","pass_code","simulation_lab_7d"));
        var intent = new com.stripe.model.PaymentIntent();
        intent.setId("pi_sim");
        intent.setAmountReceived(0L);
        intent.setStatus("requires_payment_method");
        intent.setLastPaymentError(new com.stripe.model.StripeError());
        var event = com.stripe.net.ApiResource.GSON.fromJson(page.toJson(),com.stripe.model.checkout.Session.class);
        switch (scenario) {
            case "wrong_session" -> db.update("UPDATE billing_checkout_attempts SET session_id='cs_other'");
            case "wrong_attempt" -> db.update("UPDATE billing_checkout_attempts SET attempt_id='newer'");
            case "paid" -> page.setPaymentStatus("paid");
            case "wrong_user" -> page.setClientReferenceId("other");
            case "wrong_pi" -> page.setPaymentIntent("pi_other");
            case "missing_pi" -> event.setPaymentIntent((String)null);
            case "processing" -> intent.setStatus("processing");
        }
        var handler = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,tx,null,null) {
            @Override com.stripe.model.checkout.Session retrieveStripeCheckoutSession(String id) {return page;}
            @Override com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String id) {return intent;}
        };
        var guard = new CheckoutCreationGuard(db,tx);
        ReflectionTestUtils.setField(handler,"checkoutGuard",guard);
        var transaction = new TransactionTemplate(tx);
        Runnable failure = () -> ReflectionTestUtils.invokeMethod(handler,"handleCheckoutAsyncPaymentFailed",
                "checkout.session.async_payment_failed",event);
        transaction.executeWithoutResult(st -> {
            failure.run();
            if ("rollback".equals(scenario)) st.setRollbackOnly();
        });
        if ("old_failure".equals(scenario)) {
            assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts",Integer.class));
            db.update("""
                    INSERT INTO billing_checkout_attempts(clerk_user_id,purchase_scope,customer_id,attempt_id,request_key,session_id)
                    VALUES ('test_user','simulation_lab_pass','','next','second','cs_new')
                    """);
            transaction.executeWithoutResult(st -> failure.run());
        }
        assertEquals("failed".equals(scenario) ? 0 : 1,
                db.queryForObject("SELECT COUNT(*) FROM billing_checkout_attempts",Integer.class));
    }

    @ParameterizedTest
    @CsvSource({"match,failed","user,pending","type,pending","paid,pending","pi,pending","late,completed"})
    void asyncFailureOnlyClosesMatchingOpenAddon(String scenario,String expected) {
        var tx = new DataSourceTransactionManager(ds);
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status,paid_at,stripe_session_id,stripe_payment_intent_id)
                VALUES ('addon_retry',?,?,?,?, 'cs_addon',?)
                ""","user".equals(scenario) ? "other" : "test_user", "type".equals(scenario) ? "study_pass" : "addon",
                "late".equals(scenario) ? "completed" : "pending","paid".equals(scenario) ? NOW : null,
                "pi".equals(scenario) ? "pi_other" : "pi_addon");
        var event = new com.stripe.model.checkout.Session();
        event.setId("cs_addon"); event.setStatus("complete"); event.setPaymentStatus("unpaid"); event.setMode("payment");
        event.setClientReferenceId("test_user"); event.setPaymentIntent("pi_addon");
        event.setMetadata(java.util.Map.of("purchase_type","addon","clerk_user_id","test_user",
                "addon_code","addon_assignment_3","checkout_attempt_id","addon_attempt"));
        var handler = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,tx,null,null) {
            @Override com.stripe.model.checkout.Session retrieveStripeCheckoutSession(String id) { return event; }
            @Override com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String id) {
                var intent = new com.stripe.model.PaymentIntent();
                intent.setId(id); intent.setStatus("canceled"); intent.setAmountReceived(0L);
                return intent;
            }
        };
        new TransactionTemplate(tx).executeWithoutResult(st -> ReflectionTestUtils.invokeMethod(
                handler,"handleCheckoutAsyncPaymentFailed","checkout.session.async_payment_failed",event));
        assertEquals(expected,db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='addon_retry'",String.class));
    }

    private static com.stripe.model.Event checkoutExpiry(String type) {
        return com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_891","type":"checkout.session.expired","data":{"object":{
                  "object":"checkout.session","id":"cs_old","customer":"cus_test","client_reference_id":"test_user",
                  "status":"expired","payment_status":"unpaid","metadata":{"purchase_type":"%s",
                  "clerk_user_id":"test_user","checkout_attempt_id":"old"}}}}
                """.formatted(type), com.stripe.model.Event.class);
    }

    @ParameterizedTest
    @CsvSource({
            "pending,old,checkout_expired,true",
            "checkout_expired,old,checkout_expired,true",
            "checkout_expired,new,checkout_expired,false",
            "completed,old,completed,false",
            "review_required,old,review_required,false"})
    void delayedUpgradeExpiryPreservesNewAttemptAndPaidOrder(String status, String pointer,
                                                             String expected, boolean cleared) {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_session_id,status)
                VALUES ('old','subscription_upgrade_manual','test_user','cs_old',?)
                """, status);
        db.update("UPDATE user_subscriptions SET pending_upgrade_order_no=?,pending_upgrade_expires_at=NOW() WHERE id=1", pointer);
        db.update("""
                INSERT INTO billing_checkout_attempts(clerk_user_id,purchase_scope,customer_id,attempt_id,request_key)
                VALUES ('test_user','membership','cus_test','new','new-key')
                """);
        var webhook = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class), null, null, sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class), null, org.mockito.Mockito.mock(ObjectProvider.class),
                null, tx, null, null);
        ReflectionTestUtils.setField(webhook, "checkoutGuard", new CheckoutCreationGuard(db, tx));
        assertTrue(webhook.process(checkoutExpiry("subscription_upgrade_manual")));
        assertEquals(expected, db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='old'", String.class));
        assertEquals(cleared ? null : pointer, db.queryForObject("SELECT pending_upgrade_order_no FROM user_subscriptions WHERE id=1", String.class));
        assertEquals(cleared, db.queryForObject("SELECT pending_upgrade_expires_at IS NULL FROM user_subscriptions WHERE id=1", Boolean.class));
        assertEquals("new", db.queryForObject("SELECT attempt_id FROM billing_checkout_attempts WHERE clerk_user_id='test_user'", String.class));
    }

    private static <T> T observeLock(T mapper, Class<T> type, String method, CountDownLatch enteringLock) {
        var delegate = org.mockito.AdditionalAnswers.delegatesTo(mapper);
        return org.mockito.Mockito.mock(type, call -> {
            if (method.equals(call.getMethod().getName())) enteringLock.countDown();
            return delegate.answer(call);
        });
    }

    @Test void concurrentPaidExpiryPersistsFreeAndNullsAndClearsQuotaOnce() throws Exception {
        var fixture=paidExpiryFixture();var service=fixture.service();var restarted=restart(service);
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var roots=sessions.getMapper(SubscriptionPaymentRecoveryMapper.class);
        var original=roots.selectById(1L);String admission=original.getContractSnapshot();
        concurrently(()->{service.reconcile(1L);return true;},()->{restarted.reconcile(1L);return true;});
        service.reconcile(1L);assertTrue(service.tryProcessEvent(paidEvent("in_test")));
        var user=sessions.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");
        assertEquals("free",user.getTier());assertEquals("canceled",user.getStatus());assertEquals("cus_test",user.getStripeCustomerId());
        assertNull(user.getPlanCode());assertNull(user.getStripeSubscriptionId());assertNull(user.getStripeScheduleId());assertNull(user.getPaymentRecoveryId());
        assertNull(user.getCurrentPeriodStart());assertNull(user.getCurrentPeriodEnd());assertNull(user.getQuotaPeriodStart());assertNull(user.getQuotaPeriodEnd());
        assertNull(user.getCurrentPeriodTimeZone());assertNull(user.getQuotaPeriodTimeZone());assertNull(user.getPendingPlanCode());assertNull(user.getPendingUpgradeOrderNo());
        assertNull(user.getPricingZone());assertNull(user.getPriceVersion());assertNull(user.getCurrency());
        var root=roots.selectById(1L);assertEquals("PAID",root.getStatus());assertEquals("GRANTED",root.getGrantState());assertEquals("NONE",root.getReviewState());
        assertNotNull(root.getAccountClosedAt());assertNull(root.getNextReconcileAt());assertEquals("PAID_PERIOD_ENDED",root.getCloseReason());
        assertEquals(admission,root.getContractSnapshot());assertEquals(original.getEntitlementEndAt(),root.getEntitlementEndAt());assertEquals("in_test",root.getEntitlementInvoiceId());
        assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_clear' AND idempotency_key='recovery:1:paid-period-ended'"));
        assertEquals(0,scalar("SELECT COALESCE(SUM(plan_balance),0) FROM user_ai_quotas"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_pause' AND idempotency_key='recovery:1:paid-period-ended:addons'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE id=1 AND status='paused' AND remaining_amount=700"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).preview(org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @Test void paidExpiryFailureRollsBackQuotaAndAccountBeforeRetry() throws Exception {
        var fixture=paidExpiryFixture();var failing=org.mockito.Mockito.spy(fixture.quota());
        org.mockito.Mockito.doThrow(new IllegalStateException("test addon failure")) .when(failing).pauseAddonsAt(
                org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        var provider=org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(failing);
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"quotaProvider",provider);
        assertThrows(IllegalStateException.class,()->fixture.service().reconcile(1L));
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);
        var user=sessions.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");
        assertEquals("pro",user.getTier());assertEquals(1L,user.getPaymentRecoveryId());assertEquals("sub_test",user.getStripeSubscriptionId());
        assertNull(sessions.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L).getAccountClosedAt());
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_clear'"));
        assertEquals(30012,scalar("SELECT SUM(plan_balance) FROM user_ai_quotas"));
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(fixture.quota());fixture.service().reconcile(1L);
        assertEquals("free",sessions.getMapper(UserSubscriptionMapper.class).selectByUser("test_user").getTier());
        assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_clear'"));
    }

    private PaymentFixture paidExpiryFixture() throws Exception {
        var f=paymentFixture(false);var paid=paidSnapshot("in_test","hkd",18900,false);
        paymentReads(f.stripe(),java.util.Map.of("in_test",paid),false);assertTrue(f.service().tryProcessEvent(paidEvent("in_test")));
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var roots=sessions.getMapper(SubscriptionPaymentRecoveryMapper.class);
        var root=roots.selectById(1L);assertEquals("GRANTED",root.getGrantState());root.setAnchorSyncState("CONFIRMED");root.setReviewState("NONE");roots.updateById(root);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='SUCCEEDED' WHERE action_type='SHIFT_RENEWAL'");
            q.executeUpdate("UPDATE user_subscriptions SET stripe_schedule_id='sched_obsolete',pending_plan_code='plus_monthly',pending_upgrade_order_no='old_order',pricing_zone='Z080',price_version='old',currency='hkd' WHERE id=1");
        }
        insertAddon(1,"test_user","active","addon",700,NOW.plusDays(180));
        var end=root.getEntitlementEndAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant();
        paid.subscription().setStatus("canceled");paid.subscription().setEndedAt(end.getEpochSecond());
        var expired=new SubscriptionRecoveryStripeGateway.Snapshot(paid.invoice(),paid.subscription(),null,paid.lines(),paid.paymentIntent(),paid.charge(),end.plusSeconds(1));
        paymentReads(f.stripe(),java.util.Map.of("in_test",expired),false);return f;
    }

    @Test void resolvedContractReviewPersistsNullsWithoutChangingPaidRightsOrAdmission() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE subscription_payment_recoveries SET status='PAID',grant_state='GRANTED',anchor_sync_state='REVIEW',entitlement_invoice_id='in_test',entitlement_start_at='2026-11-11 10:00:00',entitlement_end_at='2026-12-11 10:00:00',review_state='OPEN',review_reason='CONTRACT_CHANGED_AFTER_ADMISSION',review_entered_at='2026-11-11 10:00:00',review_due_at='2026-11-13 10:00:00',review_next_followup_at='2026-11-13 10:00:00' WHERE id=1");
        }
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var roots=sessions.getMapper(SubscriptionPaymentRecoveryMapper.class);
        var service=new SubscriptionPaymentRecoveryService(null,roots,null,null,null,null,null,null,null,null);
        var original=roots.selectById(1L);var tx=new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        tx.executeWithoutResult(state->{
            var root=roots.selectForUpdate(1L);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(service,"resolveRenewalContractReview",root);
            root.setAnchorSyncState("PENDING");assertEquals(1,roots.updateById(root));
        });
        var stored=roots.selectById(1L);
        assertEquals("PENDING",stored.getAnchorSyncState());assertEquals("NONE",stored.getReviewState());
        assertNull(stored.getReviewReason());assertNull(stored.getReviewEnteredAt());assertNull(stored.getReviewDueAt());assertNull(stored.getReviewNextFollowupAt());
        assertEquals("PAID",stored.getStatus());assertEquals("GRANTED",stored.getGrantState());
        assertEquals(original.getContractSnapshot(),stored.getContractSnapshot());assertEquals(original.getEntitlementEndAt(),stored.getEntitlementEndAt());
        assertEquals(original.getVersion()+1,stored.getVersion());
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
    }

    @Test void duplicateFirstFailuresUseTheRealUserTransactionAndCreateOneRecovery() throws Exception {
        clearAdmissionFixture();var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        var ready=new CountDownLatch(2);var go=new CountDownLatch(1);var service=admissionService(stripe,null);
        org.mockito.Mockito.when(stripe.readFirstFailure(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            ready.countDown();assertTrue(go.await(5,TimeUnit.SECONDS));
            return new SubscriptionRecoveryStripeGateway.FirstFailure(NOW.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),"test_invoice_failure_event","evt_admit","ch_admit");
        });
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            Callable<Boolean> admission=()->{try{return service.tryProcessEvent(admissionEvent());}catch(IllegalStateException stale){assertTrue(stale.getMessage().startsWith("RECOVERY_ADMISSION_INCOMPLETE_EVIDENCE"));return false;}};
            var first=pool.submit(admission);var second=pool.submit(admission);assertTrue(ready.await(5,TimeUnit.SECONDS));go.countDown();
            boolean a=first.get(10,TimeUnit.SECONDS),b=second.get(10,TimeUnit.SECONDS);assertTrue(a||b);
            assertTrue(service.tryProcessEvent(admissionEvent()));
            try(Connection c=ds.getConnection();Statement q=c.createStatement()){
                try(ResultSet rows=q.executeQuery("SELECT COUNT(*) FROM subscription_payment_recoveries")){assertTrue(rows.next());assertEquals(1,rows.getInt(1));}
                try(ResultSet rows=q.executeQuery("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY'")){assertTrue(rows.next());assertEquals(4,rows.getInt(1));}
                try(ResultSet rows=q.executeQuery("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type IN ('CAPTURE_FAILURE','NOTIFY_INTERNAL_FAILURE')")){assertTrue(rows.next());assertEquals(2,rows.getInt(1));}
                try(ResultSet rows=q.executeQuery("SELECT u.payment_recovery_id,u.grace_end_at,r.id FROM user_subscriptions u JOIN subscription_payment_recoveries r ON u.payment_recovery_id=r.id WHERE u.clerk_user_id='test_user'")){assertTrue(rows.next(),"The recovery pointer must commit with its root");assertEquals(rows.getLong(3),rows.getLong(1));assertNull(rows.getObject(2),"Admission must persist SQL NULL for the old grace");}
            }
            org.mockito.Mockito.verify(stripe,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
        }finally{go.countDown();pool.shutdownNow();}
    }
    @Test void legacyInvoiceSourceEvidenceCommitsWithTheRecoveryPointerInTheRealTransaction() throws Exception {
        clearAdmissionFixture();var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);var service=admissionService(stripe,null);var snapshot=stripe.readInvoice("in_admit");
        snapshot.subscription().setMetadata(java.util.Map.of("purchase_type","subscription_intro_trial","plan_code","pro_trial_to_monthly","conversion_plan_code","pro_monthly"));snapshot.invoice().setBillingReason("subscription_update");
        ((PaymentRecoveryProperties)org.springframework.test.util.ReflectionTestUtils.getField(service,"config")).setVerifiedCohorts(java.util.Set.of("pro_trial_to_monthly:pro_monthly:month_1:NO_SCHEDULE:RENEW"));
        var intro=com.stripe.net.ApiResource.GSON.fromJson(snapshot.invoice().toJson(),com.stripe.model.Invoice.class);intro.setId("in_intro_admit");intro.setCreated(snapshot.invoice().getCreated()-7*86400L);intro.setBillingReason("subscription_create");intro.setStatus("paid");intro.setAmountPaid(299L);intro.setAmountRemaining(0L);intro.setPaidOutOfBand(false);intro.setPaymentIntent("pi_intro_admit");
        var line=com.stripe.net.ApiResource.GSON.fromJson(snapshot.lines().get(0).toJson(),com.stripe.model.InvoiceLineItem.class);line.getPrice().setId("price_intro_admit");line.getPrice().getRecurring().setInterval("week");line.getPeriod().setStart(snapshot.invoice().getCreated()-7*86400L);line.getPeriod().setEnd(snapshot.invoice().getCreated());
        var lines=new com.stripe.model.InvoiceLineItemCollection();lines.setHasMore(false);lines.setData(java.util.List.of(line));intro.setLines(lines);
        org.mockito.Mockito.when(stripe.listInvoices("sub_admit")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return java.util.List.of(intro,snapshot.invoice());});
        org.mockito.Mockito.when(stripe.listSubscriptionSchedules("cus_admit","sub_admit")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return java.util.List.of();});
        var plans=(SubscriptionPlanMapper)org.springframework.test.util.ReflectionTestUtils.getField(service,"plans");com.studyagent.infra.testutil.MybatisPlusTableInfoTestHelper.initTableInfo(com.studyagent.infra.entity.SubscriptionPlanEntity.class);
        org.mockito.Mockito.when(plans.selectList(org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenAnswer(call->{
            var query=(com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.studyagent.infra.entity.SubscriptionPlanEntity>)call.getArgument(0);query.getSqlSegment();var plan=new com.studyagent.infra.entity.SubscriptionPlanEntity();plan.setTier("pro");plan.setPlanCode(query.getParamNameValuePairs().containsValue("price_intro_admit")?"pro_trial_to_monthly":"pro_monthly");return java.util.List.of(plan);
        });
        assertTrue(service.tryProcessEvent(admissionEvent()));
        try(var session=factory.openSession(true)){
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectByInvoice("in_admit");assertNotNull(root);assertTrue(root.getContractSnapshot().contains("historical_invoice_pair"));assertTrue(root.getContractSnapshot().contains("in_intro_admit"));assertTrue(root.getContractSnapshot().contains("pro_trial_to_monthly:pro_monthly:month_1:NO_SCHEDULE:RENEW"));var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals(root.getId(),user.getPaymentRecoveryId());assertNull(user.getGraceEndAt());assertEquals(4,session.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(root.getId()).stream().filter(a->"RETRY_PAY".equals(a.getActionType())).count());
        }
        org.mockito.Mockito.verify(stripe,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void aConcurrentUserVersionChangeRejectsStaleAdmissionThenRereadsBeforeOneSuccessfulTakeover() throws Exception {
        clearAdmissionFixture();var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);var service=admissionService(stripe,null);
        var snapshot=stripe.readInvoice("in_admit");var proof=stripe.readFirstFailure(snapshot,admissionEvent());var changed=new java.util.concurrent.atomic.AtomicBoolean();
        org.mockito.Mockito.doAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if(changed.compareAndSet(false,true))try(Connection c=ds.getConnection();Statement q=c.createStatement()){assertEquals(1,q.executeUpdate("UPDATE user_subscriptions SET version=version+1 WHERE id=1"));}
            return proof;
        }).when(stripe).readFirstFailure(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.clearInvocations(stripe);
        assertTrue(assertThrows(IllegalStateException.class,()->service.tryProcessEvent(admissionEvent())).getMessage().contains("INCOMPLETE_EVIDENCE:in_admit"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries"));assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
        try(var sql=factory.openSession(true)){var user=sql.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertNull(user.getPaymentRecoveryId());assertEquals(NOW.plusDays(19),user.getGraceEndAt());}
        assertTrue(service.tryProcessEvent(admissionEvent()));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries"));assertEquals(4,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY'"));
        try(var sql=factory.openSession(true)){var user=sql.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");var root=sql.getMapper(SubscriptionPaymentRecoveryMapper.class).selectByInvoice("in_admit");assertEquals(root.getId(),user.getPaymentRecoveryId());assertNull(user.getGraceEndAt());assertEquals(NOW,root.getFirstFailedAt());assertEquals(NOW.plusDays(30),root.getDeadlineAt());assertTrue(root.getContractSnapshot().contains("price_admit"));}
        org.mockito.Mockito.verify(stripe,org.mockito.Mockito.times(2)).readInvoice("in_admit");org.mockito.Mockito.verify(stripe,org.mockito.Mockito.times(2)).readFirstFailure(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());org.mockito.Mockito.verify(stripe,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void aFailedOutboxInsertRollsBackRecoveryPointerGraceAndAllPriorActions() throws Exception {
        clearAdmissionFixture();var template=new org.mybatis.spring.SqlSessionTemplate(factory);var actual=template.getMapper(SubscriptionRecoveryActionMapper.class);
        var failing=org.mockito.Mockito.mock(SubscriptionRecoveryActionMapper.class,org.mockito.AdditionalAnswers.delegatesTo(actual));
        var inserts=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call->{if(inserts.incrementAndGet()==3)throw new IllegalStateException("TEST_OUTBOX_INSERT_FAILURE");return actual.insert((com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0));}).when(failing).insert(org.mockito.ArgumentMatchers.any(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity.class));
        var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);var service=admissionService(stripe,failing);
        assertEquals("TEST_OUTBOX_INSERT_FAILURE",assertThrows(IllegalStateException.class,()->service.tryProcessEvent(admissionEvent())).getMessage());
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            for(String table:java.util.List.of("subscription_payment_recoveries","subscription_payment_recovery_actions"))try(ResultSet rows=q.executeQuery("SELECT COUNT(*) FROM "+table)){assertTrue(rows.next());assertEquals(0,rows.getInt(1));}
            try(ResultSet rows=q.executeQuery("SELECT payment_recovery_id,grace_end_at FROM user_subscriptions WHERE clerk_user_id='test_user'")){assertTrue(rows.next());assertNull(rows.getObject(1));assertNotNull(rows.getObject(2));}
        }
        org.mockito.Mockito.verify(stripe,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void terminalReplacementReleasesItsSlotThroughTheActualEntityUpdate() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){insertReplacement(q,1,"before_expiry");}
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryReplacementMapper.class);var replacement=mapper.selectByOrder("before_expiry");
            replacement.setState("EXPIRED");replacement.setActiveSubscriptionKey(null);replacement.setClosedAt(NOW);assertEquals(1,mapper.updateById(replacement));
            assertNull(mapper.selectActive("sub_test"),"Expired entity updates must clear the unique active slot in SQL");
        }
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){insertReplacement(q,2,"after_expiry");}
    }
    @Test void stoppedReconciliationPersistsNullThroughEntityUpdates() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE subscription_payment_recoveries SET status='PAID',next_reconcile_at='2026-11-11 09:00:00' WHERE id=1");
            insertAction(q,1,"release-lease",1);q.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='DISPATCHING',lease_token='old-worker',lease_until='2026-11-11 09:00:00' WHERE id=1");
        }
        try(var session=factory.openSession(true)){
            var roots=session.getMapper(SubscriptionPaymentRecoveryMapper.class);var root=roots.selectById(1L);root.setNextReconcileAt(null);assertEquals(1,roots.updateById(root));
            assertTrue(roots.selectDueIds(NOW,10).isEmpty(),"A stopped paid recovery cannot keep polling from an old SQL timestamp");
        }
    }
    @Test void releasedLeasesPersistNullThroughEntityUpdates() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            insertAction(q,1,"release-lease",1);q.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='DISPATCHING',lease_token='old-worker',lease_until='2026-11-11 09:00:00' WHERE id=1");
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);var action=mapper.selectById(1L);action.setStatus("UNKNOWN");action.setLeaseToken(null);action.setLeaseUntil(null);assertEquals(1,mapper.updateById(action));
            var saved=mapper.selectById(1L);assertNull(saved.getLeaseToken());assertNull(saved.getLeaseUntil());
        }
    }
    private void clearAdmissionFixture() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("DELETE FROM subscription_payment_recoveries");
            q.executeUpdate("UPDATE user_subscriptions SET stripe_customer_id='cus_admit',stripe_subscription_id='sub_admit',tier='pro',plan_code='pro_monthly',status='past_due',grace_end_at='2026-11-30 10:00:00' WHERE id=1");
        }
    }
    private SubscriptionPaymentRecoveryService admissionService(SubscriptionRecoveryStripeGateway stripe,SubscriptionRecoveryActionMapper supplied){
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var config=new PaymentRecoveryProperties();
        config.setAcceptNew(true);config.setAcceptInvoicesCreatedAfter(NOW.minusDays(1).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant());config.setAllowedUserIds(java.util.Set.of("test_user"));config.setVerifiedCohorts(java.util.Set.of("formal:pro_monthly:month_1:NO_SCHEDULE:RENEW"));
        var plans=org.mockito.Mockito.mock(SubscriptionPlanMapper.class);var plan=new com.studyagent.infra.entity.SubscriptionPlanEntity();plan.setPlanCode("pro_monthly");plan.setTier("pro");org.mockito.Mockito.when(plans.selectList(org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(java.util.List.of(plan));
        var snapshot=admissionSnapshot();
        org.mockito.Mockito.when(stripe.readInvoice(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return snapshot;});
        org.mockito.Mockito.when(stripe.readInvoiceHeader("in_admit")).thenReturn(snapshot.invoice());org.mockito.Mockito.when(stripe.listInvoices("sub_admit")).thenReturn(java.util.List.of(snapshot.invoice()));
        org.mockito.Mockito.when(stripe.readFirstFailure(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenReturn(new SubscriptionRecoveryStripeGateway.FirstFailure(snapshot.businessNow(),"test_invoice_failure_event","evt_admit","ch_admit"));
        return new SubscriptionPaymentRecoveryService(sessions.getMapper(UserSubscriptionMapper.class),sessions.getMapper(SubscriptionPaymentRecoveryMapper.class),supplied==null?sessions.getMapper(SubscriptionRecoveryActionMapper.class):supplied,sessions.getMapper(SubscriptionRecoveryReplacementMapper.class),plans,org.mockito.Mockito.mock(RechargeOrderMapper.class),stripe,config,org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class),new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
    }
    private static com.stripe.model.Event admissionEvent(){return com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_admit\",\"type\":\"invoice.payment_failed\",\"created\":1794362400,\"data\":{\"object\":{\"id\":\"in_admit\",\"object\":\"invoice\",\"subscription\":\"sub_admit\",\"charge\":\"ch_admit\"}}}",com.stripe.model.Event.class);}
    private static SubscriptionRecoveryStripeGateway.Snapshot admissionSnapshot(){
        var invoice=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"in_admit\",\"object\":\"invoice\",\"customer\":\"cus_admit\",\"subscription\":\"sub_admit\",\"status\":\"open\",\"created\":1794362400,\"billing_reason\":\"subscription_cycle\",\"currency\":\"usd\",\"amount_due\":2900,\"amount_paid\":0,\"amount_remaining\":2900,\"livemode\":false,\"auto_advance\":false,\"payment_intent\":\"pi_admit\"}",com.stripe.model.Invoice.class);
        var subscription=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"sub_admit\",\"customer\":\"cus_admit\",\"status\":\"past_due\",\"cancel_at_period_end\":false,\"pause_collection\":{\"behavior\":\"keep_as_draft\"},\"items\":{\"data\":[{\"price\":{\"id\":\"price_admit\"},\"quantity\":1}]}}",com.stripe.model.Subscription.class);
        var line=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"il_admit\",\"type\":\"subscription\",\"subscription\":\"sub_admit\",\"subscription_item\":\"si_admit\",\"proration\":false,\"currency\":\"usd\",\"price\":{\"id\":\"price_admit\",\"type\":\"recurring\",\"currency\":\"usd\",\"recurring\":{\"interval\":\"month\",\"interval_count\":1}},\"period\":{\"start\":1794362400,\"end\":1796954400},\"quantity\":1}",com.stripe.model.InvoiceLineItem.class);
        var intent=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"pi_admit\",\"status\":\"requires_payment_method\",\"latest_charge\":\"ch_admit\",\"last_payment_error\":{\"decline_code\":\"insufficient_funds\"}}",com.stripe.model.PaymentIntent.class);
        var charge=com.stripe.net.ApiResource.GSON.fromJson("{\"object\":\"charge\",\"id\":\"ch_admit\",\"customer\":\"cus_admit\",\"invoice\":\"in_admit\",\"payment_intent\":\"pi_admit\",\"status\":\"failed\"}",com.stripe.model.Charge.class);
        return new SubscriptionRecoveryStripeGateway.Snapshot(invoice,subscription,null,java.util.List.of(line),intent,charge,NOW.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant());
    }
    @Test void unknownScheduleInboxRetriesWithCompleteEvidenceWithoutRebasingItsFirstFailure() throws Exception {
        var fixture=incompleteScheduleInboxFixture();var event=admissionEvent();
        assertTrue(assertThrows(IllegalStateException.class,()->fixture.inbox().process(event)).getMessage().contains("UNKNOWN_SCHEDULE"));
        assertUnknownInboxHasNoRecoveryLock("failed",1);assertNotNull(inboxRow().getNextRetryAt());
        var old=fixture.snapshot().get();var complete=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"sched_admit\",\"customer\":\"cus_admit\",\"subscription\":\"sub_admit\",\"status\":\"active\",\"end_behavior\":\"release\",\"default_settings\":{\"collection_method\":\"charge_automatically\"},\"current_phase\":{\"start_date\":1794362400,\"end_date\":1796954400},\"phases\":[{\"start_date\":1794362400,\"end_date\":1796954400,\"items\":[{\"price\":\"price_admit\",\"quantity\":1}]}]}",com.stripe.model.SubscriptionSchedule.class);
        fixture.snapshot().set(new SubscriptionRecoveryStripeGateway.Snapshot(old.invoice(),old.subscription(),complete,old.lines(),old.paymentIntent(),old.charge(),old.businessNow()));
        makeInboxDue();assertEquals(1,fixture.inbox().retryDueEvents(10));assertFalse(fixture.inbox().process(event));assertEquals(0,fixture.inbox().retryDueEvents(10));
        var saved=inboxRow();assertEquals("succeeded",saved.getStatus());assertEquals(2,saved.getAttemptCount());assertNull(saved.getLastError());assertNull(saved.getNextRetryAt());
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries"));assertEquals(4,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY'"));
        try(var session=factory.openSession(true)){
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(user.getPaymentRecoveryId());
            assertEquals(NOW,root.getFirstFailedAt());assertEquals(NOW.plusDays(30),root.getDeadlineAt());assertNull(user.getGraceEndAt());
            var retry=session.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(root.getId()).stream().filter(a->"RETRY_PAY".equals(a.getActionType())).map(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity::getScheduledAt).sorted().toList();
            assertEquals(java.util.List.of(NOW.plusDays(7),NOW.plusDays(14),NOW.plusDays(21),NOW.plusDays(28)),retry);
        }
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());org.mockito.Mockito.verifyNoInteractions(fixture.robot());
    }
    @Test void persistentUnknownScheduleUsesTheRealInboxDeadLetterAndNotifiesOnceWithoutLegacyGrant() throws Exception {
        var fixture=incompleteScheduleInboxFixture();assertThrows(IllegalStateException.class,()->fixture.inbox().process(admissionEvent()));
        for(int attempt=2;attempt<=8;attempt++){makeInboxDue();assertEquals(0,fixture.inbox().retryDueEvents(10));}
        assertUnknownInboxHasNoRecoveryLock("dead_letter",8);assertNotNull(inboxRow().getDeadLetteredAt());assertNull(inboxRow().getNextRetryAt());assertFalse(fixture.inbox().process(admissionEvent()));assertEquals(0,fixture.inbox().retryDueEvents(10));
        var request=org.mockito.ArgumentCaptor.forClass(com.studyagent.service.domain.billing.BillingReviewNotifyRequest.class);
        org.mockito.Mockito.verify(fixture.robot(),org.mockito.Mockito.times(1)).notifyBillingReviewRequired(request.capture());assertEquals("dead_letter",request.getValue().getStatus());assertEquals("evt_admit",request.getValue().getStripeEventId());assertEquals(8,request.getValue().getAttemptCount());
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    private record InboxFixture(StripeBillingWebhookService inbox,SubscriptionRecoveryStripeGateway stripe,com.studyagent.service.domain.billing.BillingRobotNotifyGateway robot,java.util.concurrent.atomic.AtomicReference<SubscriptionRecoveryStripeGateway.Snapshot> snapshot){}
    private InboxFixture incompleteScheduleInboxFixture() throws Exception {
        clearAdmissionFixture();var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);var recovery=admissionService(stripe,null);var initial=stripe.readInvoice("in_admit");initial.subscription().setSchedule("sched_admit");
        var incomplete=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"sched_admit\",\"customer\":\"cus_admit\",\"subscription\":\"sub_admit\",\"status\":\"active\"}",com.stripe.model.SubscriptionSchedule.class);
        var observed=new java.util.concurrent.atomic.AtomicReference<>(new SubscriptionRecoveryStripeGateway.Snapshot(initial.invoice(),initial.subscription(),incomplete,initial.lines(),initial.paymentIntent(),initial.charge(),initial.businessNow().plus(java.time.Duration.ofDays(2))));
        org.mockito.Mockito.when(stripe.readInvoice("in_admit")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return observed.get();});
        org.mockito.Mockito.when(stripe.readFirstFailure(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any())).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return new SubscriptionRecoveryStripeGateway.FirstFailure(initial.businessNow(),"test_invoice_failure_event","evt_first","ch_admit",observed.get().businessNow());});
        ((PaymentRecoveryProperties)org.springframework.test.util.ReflectionTestUtils.getField(recovery,"config")).setVerifiedCohorts(java.util.Set.of("formal:pro_monthly:month_1:EQUIVALENT_SCHEDULE:RENEW"));
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var robot=org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingRobotNotifyGateway.class);
        @SuppressWarnings("unchecked") var robots=(org.springframework.beans.factory.ObjectProvider<com.studyagent.service.domain.billing.BillingRobotNotifyGateway>)org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);org.mockito.Mockito.when(robots.getIfAvailable()).thenReturn(robot);
        var pricing=org.mockito.Mockito.mock(BillingPricingService.class);var zone=org.mockito.Mockito.mock(ZonePricingSelectionService.class);
        var inbox=new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),sessions.getMapper(UserSubscriptionMapper.class),org.mockito.Mockito.mock(SubscriptionPlanMapper.class),org.mockito.Mockito.mock(AddonPackageDefMapper.class),sessions.getMapper(RechargeOrderMapper.class),org.mockito.Mockito.mock(com.studyagent.common.analytics.AnalyticsService.class),null,robots,null,new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds),pricing,zone);
        org.springframework.test.util.ReflectionTestUtils.setField(inbox,"paymentRecoveryService",recovery);
        return new InboxFixture(inbox,stripe,robot,observed);
    }
    private com.studyagent.infra.entity.StripeWebhookEventEntity inboxRow(){try(var session=factory.openSession(true)){return session.getMapper(StripeWebhookEventMapper.class).selectById("evt_admit");}}
    private void makeInboxDue() throws Exception {try(Connection c=ds.getConnection();Statement q=c.createStatement()){assertEquals(1,q.executeUpdate("UPDATE stripe_webhook_events SET next_retry_at=DATE_SUB(NOW(),INTERVAL 1 SECOND) WHERE event_id='evt_admit' AND status='failed'"));}}
    private void assertUnknownInboxHasNoRecoveryLock(String expected,int attempts)throws Exception{
        var row=inboxRow();assertEquals(expected,row.getStatus());assertEquals(attempts,row.getAttemptCount());assertTrue(row.getLastError().contains("UNKNOWN_SCHEDULE"));assertNotNull(row.getPayloadJson());
        for(String table:java.util.List.of("subscription_payment_recoveries","subscription_payment_recovery_actions","subscription_payment_recovery_replacements","recharge_orders","user_ai_quotas","quota_ledger"))assertEquals(0,scalar("SELECT COUNT(*) FROM "+table));
        try(var session=factory.openSession(true)){var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertNull(user.getPaymentRecoveryId());assertEquals(java.time.LocalDateTime.of(2026,11,30,10,0),user.getGraceEndAt());assertNull(user.getCurrentPeriodEnd());}
    }

    @Test void paidCallbacksRespectLegacyOrderNotNullConstraintsAndGrantOnce() throws Exception {
        try(Connection c=ds.getConnection();Statement q=c.createStatement()) {
            q.execute("ALTER TABLE recharge_orders MODIFY feature_code VARCHAR(64) NOT NULL, MODIFY package_code VARCHAR(64) NOT NULL, MODIFY quota_amount BIGINT NOT NULL");
        }
        try {
            var fixture=paymentFixture(false);var paid=paidSnapshot("in_test","hkd",18900,false);
            paymentReads(fixture.stripe(),java.util.Map.of("in_test",paid),false);
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
            assertGranted("in_test",1,1,false);
            try(Connection c=ds.getConnection();Statement q=c.createStatement();ResultSet row=q.executeQuery("SELECT feature_code,package_code,quota_amount,price_cents,status FROM recharge_orders WHERE stripe_invoice_id='in_test'")) {
                assertTrue(row.next());assertEquals("subscription",row.getString(1));assertEquals("pro_monthly",row.getString(2));
                assertEquals(0L,row.getLong(3));assertEquals(18900,row.getInt(4));assertEquals("completed",row.getString(5));assertFalse(row.next());
            }
            org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
        } finally {
            try(Connection c=ds.getConnection();Statement q=c.createStatement()) {
                q.execute("ALTER TABLE recharge_orders MODIFY feature_code VARCHAR(64) NULL, MODIFY package_code VARCHAR(64) NULL, MODIFY quota_amount BIGINT NULL");
            }
        }
    }
    @Test void modernTechnicalInvoiceCallbacksWaitForRegistrationAndNeverGrantAgain() throws Exception {
        var fixture=paymentFixture(false);var paid=paidSnapshot("in_test","hkd",18900,false);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paid),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));assertGranted("in_test",1,1,false);
        var technical=com.stripe.net.ApiResource.GSON.fromJson(paid.invoice().toJson(),com.stripe.model.Invoice.class);
        technical.setId("in_technical");technical.setBillingReason("subscription_update");technical.setAmountDue(0L);technical.setAmountPaid(0L);technical.setAmountRemaining(0L);
        org.mockito.Mockito.when(fixture.stripe().readInvoiceHeader("in_technical")).thenReturn(technical);
        org.mockito.Mockito.when(fixture.stripe().readInvoice("in_technical")).thenReturn(new SubscriptionRecoveryStripeGateway.Snapshot(technical,paid.subscription(),null,java.util.List.of(),null,null,paid.businessNow()));
        try(Connection c=ds.getConnection();Statement q=c.createStatement()) {
            assertEquals(1,q.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='SUCCEEDED',result_json='{\"latest_invoice\":\"in_technical\",\"before_latest_invoice\":\"in_test\"}' WHERE recovery_id=1 AND action_type='SHIFT_RENEWAL'"));
        }
        for(String type:java.util.List.of("invoice.paid","invoice.payment_succeeded","invoice.finalized")) {
            var event=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_modern_"+type+"\",\"api_version\":\"2025-12-15.clover\",\"type\":\""+type+"\",\"data\":{\"object\":{\"id\":\"in_technical\",\"object\":\"invoice\",\"parent\":{\"type\":\"subscription_details\",\"subscription_details\":{\"subscription\":\"sub_test\"}}}}}",com.stripe.model.Event.class);
            assertTrue(assertThrows(IllegalStateException.class,()->fixture.service().tryProcessEvent(event)).getMessage().contains("TECHNICAL_INVOICE_PENDING"));
        }
        try(Connection c=ds.getConnection();Statement q=c.createStatement()) {
            assertEquals(1,q.executeUpdate("UPDATE subscription_payment_recoveries SET technical_invoice_ids='[\"in_technical\"]' WHERE id=1"));
        }
        for(String type:java.util.List.of("invoice.paid","invoice.payment_succeeded","invoice.finalized")) {
            var event=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_registered_"+type+"\",\"type\":\""+type+"\",\"data\":{\"object\":{\"id\":\"in_technical\",\"object\":\"invoice\",\"parent\":{\"type\":\"subscription_details\",\"subscription_details\":{\"subscription\":\"sub_test\"}}}}}",com.stripe.model.Event.class);
            assertTrue(fixture.service().tryProcessEvent(event));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_technical'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void duplicatePaidCallbacksCommitOneOrderOneQuotaGrantAndOneAnchorIntent() throws Exception {
        var fixture=paymentFixture(false);var paid=paidSnapshot("in_test","hkd",18900,false);var service=fixture.service();
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paid),true);
        concurrently(()->service.tryProcessEvent(paidEvent("in_test")),()->service.tryProcessEvent(paidEvent("in_test")));
        assertGranted("in_test",1,1,false);org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void simultaneousMainAndChildPaymentsKeepOneSourceAndOneAddonResume() throws Exception {
        var fixture=paymentFixture(false);insertPaidChild();var main=paidSnapshot("in_test","hkd",18900,false);var child=paidSnapshot("in_child","hkd",18900,false);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",main,"in_child",child),true);
        concurrently(()->fixture.service().tryProcessEvent(paidEvent("in_test")),()->fixture.service().tryProcessEvent(paidEvent("in_child")));
        try(var session=factory.openSession(true)){var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertTrue(java.util.Set.of("in_test","in_child").contains(root.getEntitlementInvoiceId()));assertGranted(root.getEntitlementInvoiceId(),2,1,false);assertEquals("OPEN",root.getReviewState());}
    }
    @Test void childPaymentSurvivesTheUnpaidMainInvoiceBeingVoided() throws Exception {
        var fixture=paymentFixture(false);insertPaidChild();var main=paidSnapshot("in_test","hkd",18900,false);main.invoice().setStatus("open");main.invoice().setAmountPaid(0L);main.invoice().setAmountRemaining(18900L);var child=paidSnapshot("in_child","hkd",18900,false);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",main,"in_child",child),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_child")));assertGranted("in_child",1,1,false);
        main.invoice().setStatus("void");assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));assertGranted("in_child",1,1,false);
        try(var session=factory.openSession(true)){assertEquals("void",session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L).getStripeInvoiceStatus());}
        new JdbcTemplate(ds).update("UPDATE user_subscriptions SET payment_recovery_id=NULL");
        var access = (com.studyagent.service.domain.billing.PaymentRecoveryAccessService)
                ReflectionTestUtils.getField(fixture.service(),"access");
        org.mockito.Mockito.when(access.resolve("test_user","sub_test"))
                .thenReturn(com.studyagent.service.domain.billing.PaymentRecoveryAccess.none());
        var summary = fixture.service().summary("test_user",1L);
        assertEquals("paid",summary.invoiceStatus());
        assertEquals(18900L,summary.amountPaidMinor());
        assertEquals(0L,summary.amountRemainingMinor());
    }
    @Test void annualCashGrantsOneYearButOnlyOneMonthlyQuotaWindow() throws Exception {
        var fixture=paymentFixture(true);paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","usd",38388,true)),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));assertGranted("in_test",1,1,true);
    }
    @Test void paidRecoveryUsesTheGatewayBusinessTimeWithoutStripeReadsInsideTheGrantTransaction() throws Exception {
        var fixture=paymentFixture(false);var paidAt=NOW.plusDays(28);
        insertAddon(1,"test_user","paused","addon",700,paidAt.plusDays(4));
        insertAddon(2,"test_user","paused","addon",300,paidAt.minusSeconds(1));
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        var oldKey=com.stripe.Stripe.apiKey;
        try(var subscriptions=org.mockito.Mockito.mockStatic(com.stripe.model.Subscription.class)){
            subscriptions.when(()->com.stripe.model.Subscription.retrieve(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call->{
                assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive(),
                        "Add-on lifecycle must use the gateway business time instead of reading Stripe in the grant transaction");
                throw new AssertionError("The gateway snapshot already supplies the add-on business time");
            });
            com.stripe.Stripe.apiKey="sk_test_local_db_fixture_not_a_credential";
            // Deliberately leave the local clock untouched: expiry must follow the gateway snapshot.
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        }finally{com.stripe.Stripe.apiKey=oldKey;}
        assertGranted("in_test",1,1,false);
        assertAddon(1,"active",700,paidAt.plusDays(4),null,1);
        assertAddon(2,"expired",300,paidAt.minusSeconds(1),null,1);
    }
    @Test void aMissingGatewayBusinessTimeRollsBackTheWholeRecoveryGrant() throws Exception {
        var fixture=paymentFixture(false);var paidAt=NOW.plusDays(28);
        insertAddon(1,"test_user","paused","addon",700,paidAt.plusDays(4));
        var paid=paidSnapshot("in_test","hkd",18900,false);
        var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(paid.invoice(),paid.subscription(),paid.schedule(),paid.lines(),paid.paymentIntent(),paid.charge(),null);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        assertEquals("RECOVERY_BUSINESS_TIME_MISSING",assertThrows(IllegalStateException.class,()->fixture.service().tryProcessEvent(paidEvent("in_test"))).getMessage());
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM user_ai_quotas"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
        assertAddon(1,"paused",700,paidAt.plusDays(4),NOW,0);
        try(var session=factory.openSession(true)){
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);
            assertEquals("OPEN_AUTO",root.getStatus());assertNull(root.getEntitlementInvoiceId());assertNull(root.getEntitlementEndAt());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");
            assertEquals("past_due",user.getStatus());assertEquals(1L,user.getPaymentRecoveryId());assertNull(user.getCurrentPeriodEnd());
        }
    }
    @Test void paidRecoveryResumesOnlyEligibleAddonsWithoutExtendingTheirOriginalExpiry() throws Exception {
        var fixture=paymentFixture(false);
        var paidAt=NOW.plusDays(28);
        insertAddon(1,"test_user","paused","addon",700,paidAt.plusDays(4));
        insertAddon(2,"test_user","paused","addon",300,paidAt.minusSeconds(1));
        insertAddon(3,"test_user","paused","addon",200,paidAt);
        insertAddon(4,"test_user","depleted","addon",0,paidAt.plusDays(4));
        insertAddon(5,"test_user","refunded","addon",100,paidAt.plusDays(4));
        insertAddon(6,"test_user","disputed","addon",100,paidAt.plusDays(4));
        insertAddon(7,"other_user","paused","addon",100,paidAt.plusDays(4));
        insertAddon(8,"test_user","paused","compensation",100,paidAt.plusDays(4));
        insertAddon(9,"test_user","paused","addon",50,null);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        try(var clock=addonBusinessClock()){
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        }
        assertGranted("in_test",1,1,false);
        assertAddon(1,"active",700,paidAt.plusDays(4),null,1);
        assertAddon(2,"expired",300,paidAt.minusSeconds(1),null,1);
        assertAddon(3,"expired",200,paidAt,null,1);
        assertAddon(4,"depleted",0,paidAt.plusDays(4),NOW,0);
        assertAddon(5,"refunded",100,paidAt.plusDays(4),NOW,0);
        assertAddon(6,"disputed",100,paidAt.plusDays(4),NOW,0);
        assertAddon(7,"paused",100,paidAt.plusDays(4),NOW,0);
        assertAddon(8,"paused",100,paidAt.plusDays(4),NOW,0);
        assertAddon(9,"active",50,null,null,1);
        assertEquals(9,scalar("SELECT COUNT(*) FROM user_addon_grants"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_expired'"));
        assertEquals(-500,scalar("SELECT SUM(amount) FROM quota_ledger WHERE ledger_type='addon_expired'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_expired' AND source_id='2' AND idempotency_key='addon-expire:2'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_expired' AND source_id='3' AND idempotency_key='addon-expire:3'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND subscription_id='sub_test' AND source_id='sub_test' AND idempotency_key='recovery:in_test:addons' AND amount=0"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void paidRecoverySupersedesOnlyItsOwnActiveAndPendingPassesAndFreezesCleanupEvidence() throws Exception {
        var fixture=paymentFixture(false);var expires=NOW.plusDays(40);
        insertPass(1,"test_user","active",expires);insertPass(2,"test_user","pending",expires.plusDays(1));
        insertPass(3,"other_user","active",expires);insertPass(4,"other_user","pending",expires);
        insertPass(5,"test_user","expired",NOW.minusDays(1));insertPass(6,"test_user","superseded",expires);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        // A new Pass purchased after the recovery commit is not a target of replay.
        insertPass(7,"test_user","active",expires.plusDays(2));
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        assertGranted("in_test",1,1,false);
        assertPass(1,"superseded",expires);assertPass(2,"superseded",expires.plusDays(1));
        assertPass(3,"active",expires);assertPass(4,"pending",expires);
        assertPass(5,"expired",NOW.minusDays(1));assertPass(6,"superseded",expires);assertPass(7,"active",expires.plusDays(2));
        assertEquals(2,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);
            for(long id:java.util.List.of(1L,2L)){
                var action=mapper.selectByKey("recovery:1:end-pass:"+id);assertNotNull(action);
                assertEquals(String.valueOf(id),action.getTargetId());assertEquals("READY",action.getStatus());
                var payload=SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson());
                assertEquals(id,((Number)payload.get("study_pass_id")).longValue());
                assertEquals(id==1?"active":"pending",payload.get("original_status"));
                assertEquals(com.studyagent.common.datetime.DateTimeFormats.formatApi(id==1?expires:expires.plusDays(1)),payload.get("original_expires_at"));
                assertEquals("sub_pass_"+id,payload.get("subscription_id"));assertEquals("cs_pass_"+id,payload.get("checkout_id"));
            }
        }
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).readSubscription(org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).readCheckout(org.mockito.ArgumentMatchers.anyString());
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void aFailureAfterRealPassCleanupIntentInsertRollsBackTheGrantAndReplaysOnce() throws Exception {
        var fixture=paymentFixture(false);var expires=NOW.plusDays(40);insertPass(1,"test_user","pending",expires);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var actual=sessions.getMapper(SubscriptionRecoveryActionMapper.class);
        var failing=org.mockito.Mockito.mock(SubscriptionRecoveryActionMapper.class,org.mockito.AdditionalAnswers.delegatesTo(actual));
        org.mockito.Mockito.doAnswer(call->{
            var action=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);int inserted=actual.insert(action);
            if("END_STUDY_PASS".equals(action.getActionType())){
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals("superseded",sessions.getMapper(StudyPassMapper.class).selectById(1L).getStatus());
                assertNotNull(actual.selectByKey("recovery:1:end-pass:1"));
                throw new IllegalStateException("TEST_AFTER_REAL_PASS_INTENT_INSERT");
            }
            return inserted;
        }).when(failing).insert(org.mockito.ArgumentMatchers.any(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity.class));
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"actions",failing);
        assertEquals("TEST_AFTER_REAL_PASS_INTENT_INSERT",assertThrows(IllegalStateException.class,()->fixture.service().tryProcessEvent(paidEvent("in_test"))).getMessage());
        assertPass(1,"pending",expires);
        for(String table:java.util.List.of("recharge_orders","user_ai_quotas","quota_ledger","subscription_payment_recovery_actions"))assertEquals(0,scalar("SELECT COUNT(*) FROM "+table));
        try(var session=factory.openSession(true)){
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("OPEN_AUTO",root.getStatus());assertNull(root.getEntitlementInvoiceId());assertNull(root.getEntitlementEndAt());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("past_due",user.getStatus());assertNull(user.getCurrentPeriodEnd());assertEquals(1L,user.getPaymentRecoveryId());
        }
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"actions",actual);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        assertGranted("in_test",1,1,false);assertPass(1,"superseded",expires);
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"FAILED","UNKNOWN"})
    void renewalShiftFailureAfterPassCleanupPreservesTheCommittedNativeCashAndFullPaidCycle(String outcome) throws Exception {
        var fixture=paymentFixture(false);var snapshot=paidSnapshot("in_test","hkd",18900,false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        insertPass(1,"test_user","active",NOW.plusDays(40));assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        var checkout=new com.stripe.model.checkout.Session();checkout.setId("cs_pass_1");checkout.setCustomer("cus_test");checkout.setStatus("expired");checkout.setPaymentStatus("unpaid");
        var passSubscription=new com.stripe.model.Subscription();passSubscription.setId("sub_pass_1");passSubscription.setCustomer("cus_test");passSubscription.setStatus("canceled");
        org.mockito.Mockito.when(fixture.stripe().readCheckout("cs_pass_1")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return checkout;});
        org.mockito.Mockito.when(fixture.stripe().readSubscription("sub_pass_1")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return passSubscription;});
        var mapper=new org.mybatis.spring.SqlSessionTemplate(factory).getMapper(SubscriptionRecoveryActionMapper.class);
        var cleanup=mapper.selectByKey("recovery:1:end-pass:1");cleanup.setNextRunAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(1));mapper.updateById(cleanup);fixture.service().runDueAction(cleanup.getId());assertEquals("SUCCEEDED",mapper.selectById(cleanup.getId()).getStatus());
        var shift=mapper.selectByRecovery(1L).stream().filter(a->"SHIFT_RENEWAL".equals(a.getActionType())).findFirst().orElseThrow();String frozen=shift.getPayloadJson(),key=shift.getProviderIdempotencyKey();shift.setNextRunAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(1));mapper.updateById(shift);
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());var action=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);assertEquals("SHIFT_RENEWAL",action.getActionType());assertEquals(frozen,action.getPayloadJson());assertEquals(key,action.getProviderIdempotencyKey());return new SubscriptionRecoveryStripeGateway.WriteResult(outcome,"req_shift_"+outcome,"test_shift_receipt",null);});
        fixture.service().runDueAction(shift.getId());restart(fixture.service()).runDueAction(shift.getId());assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        var stored=mapper.selectById(shift.getId());assertEquals(outcome,stored.getStatus());assertEquals(frozen,stored.getPayloadJson());assertEquals(key,stored.getProviderIdempotencyKey());assertPass(1,"superseded",NOW.plusDays(40));
        try(var sql=factory.openSession(true)){var root=sql.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("PAID",root.getStatus());assertEquals("GRANTED",root.getGrantState());assertEquals("in_test",root.getEntitlementInvoiceId());assertEquals(NOW.plusDays(28),root.getEntitlementStartAt());assertEquals(NOW.plusDays(28).plusMonths(1),root.getEntitlementEndAt());assertNull(root.getAccountClosedAt());
            var user=sql.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("pro_monthly",user.getPlanCode());assertEquals(root.getEntitlementEndAt(),user.getCurrentPeriodEnd());assertEquals(1L,user.getPaymentRecoveryId());
            for(var quota:sql.getMapper(UserAiQuotaMapper.class).selectList(null)){assertEquals(root.getQuotaPeriodEndAt(),quota.getPlanPeriodEnd());assertEquals(expectedPaidQuota(quota.getFeatureCode()),quota.getPlanBalance());}}
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed' AND stripe_invoice_id='in_test'"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset' AND invoice_id='in_test'"));org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.times(1)).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void aRemotePassCleanupReadFailureKeepsTheCommittedPaidMembershipAndQuota() throws Exception {
        var fixture=paymentFixture(false);var expires=NOW.plusDays(40);insertPass(1,"test_user","active",expires);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        org.mockito.Mockito.when(fixture.stripe().readCheckout("cs_pass_1")).thenAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            throw new IllegalStateException("TEST_PASS_CLEANUP_READ_UNAVAILABLE");
        });
        long cleanupId;
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);var cleanup=mapper.selectByKey("recovery:1:end-pass:1");cleanupId=cleanup.getId();
            cleanup.setNextRunAt(NOW.minusDays(1));mapper.updateById(cleanup);
        }
        fixture.service().runDueAction(cleanupId);
        assertGranted("in_test",1,1,false);assertPass(1,"superseded",expires);
        try(var session=factory.openSession(true)){
            var cleanup=session.getMapper(SubscriptionRecoveryActionMapper.class).selectById(cleanupId);
            assertEquals("UNKNOWN",cleanup.getStatus());assertNotNull(cleanup.getFirstDispatchedAt());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("pro_monthly",user.getPlanCode());assertEquals(NOW.plusDays(28).plusMonths(1),user.getCurrentPeriodEnd());
        }
        org.mockito.Mockito.verify(fixture.stripe()).readCheckout("cs_pass_1");
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void anAddonResumeFailureRollsBackRealOrdersQuotaLedgerAndPaidRightsThenReplaysOnce() throws Exception {
        var fixture=paymentFixture(false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
        var paidAt=NOW.plusDays(28);
        insertPass(1,"test_user","active",paidAt.plusDays(4));
        insertAddon(1,"test_user","paused","addon",700,paidAt.plusDays(4));
        insertAddon(2,"test_user","paused","addon",300,paidAt.minusSeconds(1));
        org.mockito.Mockito.doAnswer(call->{
            assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            call.callRealMethod();
            // Observe the real mutations inside the same SqlSession/transaction before failing.
            var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);
            assertEquals("active",sessions.getMapper(UserAddonGrantMapper.class).selectById(1L).getStatus());
            assertEquals("expired",sessions.getMapper(UserAddonGrantMapper.class).selectById(2L).getStatus());
            assertEquals(PLAN_FEATURE_COUNT + 2L,sessions.getMapper(QuotaLedgerMapper.class).selectCount(null));
            assertEquals("superseded",sessions.getMapper(StudyPassMapper.class).selectById(1L).getStatus());
            assertEquals(1,sessions.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(1L).stream().filter(a->"END_STUDY_PASS".equals(a.getActionType())).count());
            throw new IllegalStateException("TEST_AFTER_REAL_ADDON_FAILURE");
        }).when(fixture.addons()).resumeEligibleAt(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        try(var clock=addonBusinessClock()){
            assertEquals("TEST_AFTER_REAL_ADDON_FAILURE",assertThrows(IllegalStateException.class,()->fixture.service().tryProcessEvent(paidEvent("in_test"))).getMessage());
        }
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(0,scalar("SELECT COUNT(*) FROM user_ai_quotas"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
        assertPass(1,"active",paidAt.plusDays(4));
        assertAddon(1,"paused",700,paidAt.plusDays(4),NOW,0);
        assertAddon(2,"paused",300,paidAt.minusSeconds(1),NOW,0);
        try(var session=factory.openSession(true)){var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("OPEN_AUTO",root.getStatus());assertNull(root.getEntitlementInvoiceId());assertNull(root.getEntitlementEndAt());assertNull(session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user").getCurrentPeriodEnd());}
        org.mockito.Mockito.doCallRealMethod().when(fixture.addons()).resumeEligibleAt(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any());
        try(var clock=addonBusinessClock()){
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
            assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        }
        assertGranted("in_test",1,1,false);
        assertPass(1,"superseded",paidAt.plusDays(4));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        assertAddon(1,"active",700,paidAt.plusDays(4),null,1);
        assertAddon(2,"expired",300,paidAt.minusSeconds(1),null,1);
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_expired'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND idempotency_key='recovery:in_test:addons'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void lateOldChildCashAfterANewPaidSubscriptionNeverReplacesItsQuotaOrMembership() throws Exception {
        var fixture=paymentFixture(false);insertPaidChild();var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var newerStart=NOW.plusDays(27);var newerEnd=newerStart.plusMonths(1);
        insertAddon(1,"test_user","paused","addon",700,NOW.plusDays(60));
        try(var clock=addonBusinessClock()){
        new org.springframework.transaction.support.TransactionTemplate(new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds)).executeWithoutResult(tx->{
            var replacement=new com.studyagent.infra.entity.SubscriptionRecoveryReplacementEntity();replacement.setRecoveryId(1L);replacement.setClerkUserId("test_user");replacement.setOldSubscriptionId("sub_test");replacement.setNewSubscriptionId("sub_new");replacement.setOrderNo("new_paid_order");replacement.setTargetPlanCode("pro_monthly");replacement.setState("PAID");replacement.setPausedAt(NOW);replacement.setClosedAt(newerStart);replacement.setQuoteSnapshot("{}");sessions.getMapper(SubscriptionRecoveryReplacementMapper.class).insert(replacement);
            var users=sessions.getMapper(UserSubscriptionMapper.class);var user=users.selectByUserForUpdate("test_user");user.setStripeSubscriptionId("sub_new");user.setPlanCode("pro_monthly");user.setStatus("active");user.setCurrentPeriodStart(newerStart);user.setCurrentPeriodEnd(newerEnd);user.setQuotaPeriodStart(newerStart);user.setQuotaPeriodEnd(newerEnd);
            users.update(user,new com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper<com.studyagent.infra.entity.UserSubscriptionEntity>().eq(com.studyagent.infra.entity.UserSubscriptionEntity::getId,user.getId()).set(com.studyagent.infra.entity.UserSubscriptionEntity::getPaymentRecoveryId,null));
            fixture.quota().resetFromPaidInvoice("test_user","sub_new","pro_monthly",newerStart.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),newerEnd.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),"in_new");
            fixture.quota().resumeEligibleAddonsAt("test_user","sub_new","replacement:new_paid_order:addons",newerStart.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant());
            var order=new com.studyagent.infra.entity.RechargeOrderEntity();order.setOrderNo("new_paid_order");order.setOrderType("subscription");order.setClerkUserId("test_user");order.setPlanCode("pro_monthly");order.setCurrency("hkd");order.setPriceCents(18900);order.setStripeInvoiceId("in_new");order.setStripeSubscriptionId("sub_new");order.setStatus("completed");sessions.getMapper(RechargeOrderMapper.class).insert(order);
        });
        assertAddon(1,"active",700,NOW.plusDays(60),null,1);
        var main=paidSnapshot("in_test","hkd",18900,false);main.invoice().setStatus("open");main.invoice().setAmountPaid(0L);main.invoice().setAmountRemaining(18900L);var child=paidSnapshot("in_child","hkd",18900,false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",main,"in_child",child),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_child")));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_new'"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_child'"));assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SHIFT_RENEWAL'"));
        assertAddon(1,"active",700,NOW.plusDays(60),null,1);
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND idempotency_key='replacement:new_paid_order:addons' AND subscription_id='sub_new'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE idempotency_key='recovery:in_child:addons'"));
        var user=sessions.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("sub_new",user.getStripeSubscriptionId());assertEquals("active",user.getStatus());assertNull(user.getPaymentRecoveryId());assertEquals(newerEnd,user.getCurrentPeriodEnd());
        var old=sessions.getMapper(SubscriptionPaymentRecoveryMapper.class).selectByInvoice("in_child");assertEquals("paid",old.getStripeInvoiceStatus());assertEquals(18900L,old.getAmountPaidMinor());assertEquals("HELD",old.getGrantState());assertEquals("OPEN",sessions.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L).getReviewState());
        for(var q:sessions.getMapper(UserAiQuotaMapper.class).selectList(null))assertEquals(newerEnd,q.getPlanPeriodEnd());org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
        }
    }
    @Test void checkoutPaidBeforeCreateResultCommitsOneReplacementUnderConcurrentCallbacks() throws Exception {
        var fixture=paymentFixture(false);prepareReplacement(fixture,"checkout_success");assertUnpaidReplacementCreatedDoesNotGrant(fixture,"checkout_success");
        var paid=replacementPayment("checkout_success");replacementReads(fixture,paid,true);
        var event=replacementCheckoutEvent("checkout_success");
        concurrently(()->fixture.service().tryProcessEvent(event),()->fixture.service().tryProcessEvent(event));
        assertReplacementGranted("checkout_success");
        // Replayed callbacks cannot supersede a Pass acquired after the successful switch.
        insertPass(3,"test_user","active",NOW.plusDays(45));
        assertTrue(fixture.service().tryProcessEvent(event));
        assertReplacementGranted("checkout_success");assertPass(3,"active",NOW.plusDays(45));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void replacementInvoicePaidBeforeCheckoutResultRoutesThroughItsNativeSubscriptionMetadata() throws Exception {
        var fixture=paymentFixture(false);prepareReplacement(fixture,"invoice_first");assertUnpaidReplacementCreatedDoesNotGrant(fixture,"invoice_first");
        var paid=replacementPayment("invoice_first");replacementReads(fixture,paid,false);
        var object=new java.util.LinkedHashMap<String,Object>();object.put("id","in_replacement");object.put("object","invoice");
        object.put("subscription","sub_replacement");object.put("customer","cus_test");
        object.put("subscription_details",java.util.Map.of("metadata",replacementMetadata("invoice_first")));
        var event=com.stripe.net.ApiResource.GSON.fromJson(new com.google.gson.Gson().toJson(java.util.Map.of("id","evt_replacement_invoice","type","invoice.paid","data",java.util.Map.of("object",object))),com.stripe.model.Event.class);
        assertTrue(fixture.service().tryProcessEvent(event));assertReplacementGranted("invoice_first");
        assertTrue(fixture.service().tryProcessEvent(replacementCheckoutEvent("invoice_first")));
        assertTrue(fixture.service().tryProcessEvent(event));assertReplacementGranted("invoice_first");
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void replacementFailureAfterRealAddonAndPassMutationsRollsBackEverythingAndReplaysOnce() throws Exception {
        var fixture=paymentFixture(false);prepareReplacement(fixture,"rollback_checkout");
        var paid=replacementPayment("rollback_checkout");replacementReads(fixture,paid,false);
        var event=replacementCheckoutEvent("rollback_checkout");
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var actual=sessions.getMapper(SubscriptionRecoveryActionMapper.class);
        var failing=org.mockito.Mockito.mock(SubscriptionRecoveryActionMapper.class,org.mockito.AdditionalAnswers.delegatesTo(actual));
        org.mockito.Mockito.doAnswer(call->{
            var action=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);int inserted=actual.insert(action);
            if("END_STUDY_PASS".equals(action.getActionType())){
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                assertEquals("PAID",sessions.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder("rollback_checkout").getState());
                assertEquals("sub_replacement",sessions.getMapper(UserSubscriptionMapper.class).selectByUser("test_user").getStripeSubscriptionId());
                assertEquals("active",sessions.getMapper(UserAddonGrantMapper.class).selectById(1L).getStatus());
                assertEquals("expired",sessions.getMapper(UserAddonGrantMapper.class).selectById(2L).getStatus());
                assertEquals("superseded",sessions.getMapper(StudyPassMapper.class).selectById(1L).getStatus());
                assertEquals(PLAN_FEATURE_COUNT + 2L,sessions.getMapper(QuotaLedgerMapper.class).selectCount(null));
                throw new IllegalStateException("TEST_AFTER_REPLACEMENT_ADDON_PASS_MUTATIONS");
            }
            return inserted;
        }).when(failing).insert(org.mockito.ArgumentMatchers.any(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity.class));
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"actions",failing);
        assertEquals("TEST_AFTER_REPLACEMENT_ADDON_PASS_MUTATIONS",assertThrows(IllegalStateException.class,()->fixture.service().tryProcessEvent(event)).getMessage());
        assertEquals(0,scalar("SELECT COUNT(*) FROM user_ai_quotas"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE order_no='rollback_checkout' AND status='pending' AND stripe_invoice_id IS NULL"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY' AND status='READY'"));
        try(var session=factory.openSession(true)){
            var replacement=session.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder("rollback_checkout");
            assertEquals("CREATING",replacement.getState());assertEquals("sub_test",replacement.getActiveSubscriptionKey());assertNull(replacement.getNewSubscriptionId());assertNull(replacement.getCheckoutSessionId());
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("OPEN_AUTO",root.getStatus());assertNull(root.getCloseReason());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("sub_test",user.getStripeSubscriptionId());assertEquals(1L,user.getPaymentRecoveryId());assertEquals("sched_old",user.getStripeScheduleId());assertEquals(NOW.plusDays(29),user.getGraceEndAt());assertNull(user.getCurrentPeriodEnd());
        }
        assertPass(1,"active",NOW.plusDays(40));assertPass(2,"pending",NOW.plusDays(41));
        assertAddon(1,"paused",700,NOW.plusDays(40),NOW,0);assertAddon(2,"paused",300,NOW.plusDays(27),NOW,0);
        org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"actions",actual);
        assertTrue(fixture.service().tryProcessEvent(event));assertTrue(fixture.service().tryProcessEvent(event));assertReplacementGranted("rollback_checkout");
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"old_first,UNKNOWN","new_first,UNKNOWN","concurrent,UNKNOWN","old_first,FAILED","new_first,FAILED","concurrent,FAILED"})
    void realOldAndReplacementCashAlwaysKeepTheNewMembershipEvenWhenOldCancellationFailsOrIsUnknown(String order,String cancellationOutcome)throws Exception{
        String orderNo="dual_cash_"+order+"_"+cancellationOutcome;var fixture=paymentFixture(false);prepareReplacement(fixture,orderNo);
        var old=paidSnapshot("in_test","hkd",18900,false);old.invoice().getStatusTransitions().setPaidAt(NOW.plusDays(27).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond());
        var replacement=replacementPayment(orderNo);replacementReads(fixture,replacement,false);
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",old,"in_replacement",replacement),"concurrent".equals(order));
        org.mockito.Mockito.when(fixture.stripe().listInvoices("sub_test")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return java.util.List.of(old.invoice());});
        var oldEvent=paidEvent("in_test");var newEvent=replacementCheckoutEvent(orderNo);
        if("concurrent".equals(order))concurrently(()->fixture.service().tryProcessEvent(oldEvent),()->fixture.service().tryProcessEvent(newEvent));
        else{assertTrue(fixture.service().tryProcessEvent("old_first".equals(order)?oldEvent:newEvent));assertTrue(fixture.service().tryProcessEvent("old_first".equals(order)?newEvent:oldEvent));}
        assertTrue(fixture.service().tryProcessEvent(oldEvent));assertTrue(fixture.service().tryProcessEvent(newEvent));
        assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset' AND invoice_id='in_replacement' AND subscription_id='sub_replacement'"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        assertDualCashKeptNewMembership(orderNo);
        fixture.service().reconcile(1L);
        long cancel;
        try(var session=factory.openSession(true)){
            var actions=session.getMapper(SubscriptionRecoveryActionMapper.class);var action=actions.selectByRecovery(1L).stream().filter(a->"CANCEL_SUBSCRIPTION".equals(a.getActionType())&&"sub_test".equals(a.getTargetId())).findFirst().orElseThrow();cancel=action.getId();action.setNextRunAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(1));actions.updateById(action);
        }
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());var action=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);assertEquals("CANCEL_SUBSCRIPTION",action.getActionType());assertEquals("sub_test",action.getTargetId());return new SubscriptionRecoveryStripeGateway.WriteResult(cancellationOutcome,"req_old_cancel_"+cancellationOutcome,"FAILED".equals(cancellationOutcome)?"test_rejected":null,null);});
        fixture.service().runDueAction(cancel);assertDualCashKeptNewMembership(orderNo);
        fixture.service().runDueAction(cancel);assertDualCashKeptNewMembership(orderNo);
        try(var session=factory.openSession(true)){var cancelled=session.getMapper(SubscriptionRecoveryActionMapper.class).selectById(cancel);assertEquals(cancellationOutcome,cancelled.getStatus());assertEquals("req_old_cancel_"+cancellationOutcome,cancelled.getProviderRequestId());if("FAILED".equals(cancellationOutcome))assertTrue(cancelled.getResultJson().contains("test_rejected"));}
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.times(1)).execute(org.mockito.ArgumentMatchers.any());
    }
    @ParameterizedTest
    @CsvSource({"refunded,refunded", "disputed,disputed", "local_review,review_required",
            "partial,partially_refunded", "pending_refund,refund_pending", "canceled,review_required",
            "cross_cycle,review_required", "ended,review_required", "foreign_invoice,pending"})
    void replacementCannotGrantFromStalePayment(String scenario, String expected) throws Exception {
        String order = "guard_" + scenario;
        var f = paymentFixture(false);
        prepareReplacement(f, order);
        var db = new JdbcTemplate(ds);
        var paid = replacementPayment(order);
        var sub = paid.subscription();
        replacementReads(f, paid, false);
        switch (scenario) {
            case "refunded", "disputed" -> {
                if ("refunded".equals(scenario)) {
                    var receipt = recoveryRefund("re_new", "succeeded", 18900L);
                    receipt.setCharge(paid.charge().getId()); receipt.setPaymentIntent(paid.paymentIntent().getId());
                    org.mockito.Mockito.when(f.stripe().listChargeRefunds(receipt.getCharge()))
                            .thenReturn(java.util.List.of(receipt)).thenReturn(java.util.List.of());
                }
                paid.charge().setAmountRefunded("refunded".equals(scenario) ? 18900L : 0L);
                paid.charge().setDisputed("disputed".equals(scenario));
                assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
                assertEquals(expected, db.queryForObject("SELECT status FROM recharge_orders", String.class));
                // A worker that read before the financial event gets the lock second.
                paid.charge().setAmountRefunded(0L);
                paid.charge().setDisputed(false);
            }
            case "local_review", "pending_refund", "partial" ->
                    db.update("UPDATE recharge_orders SET status=? WHERE order_no=?", expected, order);
            case "canceled" -> sub.setStatus("canceled");
            case "ended" -> sub.setCurrentPeriodEnd(paid.businessNow().getEpochSecond());
            case "cross_cycle" -> sub.setCurrentPeriodStart(sub.getCurrentPeriodStart() + 86400);
            case "foreign_invoice" -> db.update("UPDATE recharge_orders SET stripe_invoice_id='in_foreign'");
        }
        if ("foreign_invoice".equals(scenario)) {
            assertThrows(IllegalStateException.class, () -> f.service().tryProcessEvent(replacementCheckoutEvent(order)));
            assertEquals("in_foreign", db.queryForObject("SELECT stripe_invoice_id FROM recharge_orders", String.class));
        } else {
            assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
            assertEquals("OPEN", db.queryForObject("SELECT review_state FROM subscription_payment_recoveries WHERE id=1", String.class));
        }
        assertEquals(expected, db.queryForObject("SELECT status FROM recharge_orders", String.class));
        assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE state='PAID'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_test' AND payment_recovery_id=1"));
        assertEquals(0, scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type LIKE 'CANCEL_%'"));
    }

    private record DualReceipt(PaymentFixture f, SubscriptionRecoveryStripeGateway.Snapshot old, String order) {}

    private DualReceipt settleBoth(boolean oldFirst) throws Exception {
        String order = "both_" + oldFirst;
        var f = paymentFixture(false);
        prepareReplacement(f, order);
        var original = paidSnapshot("in_test", "hkd", 18900, false);
        var replacement = replacementPayment(order);
        replacementReads(f, replacement, false);
        paymentReads(f.stripe(), java.util.Map.of("in_test", original, "in_replacement", replacement), false);
        org.mockito.Mockito.when(f.stripe().listInvoices("sub_test")).thenReturn(java.util.List.of(original.invoice()));
        if (oldFirst) assertTrue(f.service().tryProcessEvent(paidEvent("in_test")));
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        if (!oldFirst) assertTrue(f.service().tryProcessEvent(paidEvent("in_test")));
        org.mockito.Mockito.when(f.stripe().readCharge("ch_in_test")).thenReturn(original.charge());
        return new DualReceipt(f, original, order);
    }

    private static com.stripe.model.Event oldFinancialEvent(String type, String object) {
        return com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_financial","type":"%s","data":{"object":{%s}}}
                """.formatted(type, object), com.stripe.model.Event.class);
    }

    @ParameterizedTest
    @CsvSource({"true,initial", "false,initial", "true,won", "false,won", "true,lost", "false,lost"})
    void detachedOldCashCannotRestoreGrant(boolean oldFirst, String status) throws Exception {
        var both = settleBoth(oldFirst);
        if (!"initial".equals(status)) {
            var dispute = new com.stripe.model.Dispute();
            dispute.setId("dp_original");
            dispute.setCharge("ch_in_test");
            dispute.setAmount(18900L); dispute.setCurrency("hkd"); dispute.setPaymentIntent("pi_in_test");
            dispute.setStatus("needs_response");
            org.mockito.Mockito.when(both.f().stripe().readDispute("dp_original")).thenReturn(dispute);
            String body = "\"id\":\"dp_original\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\","
                    + "\"amount\":18900,\"currency\":\"hkd\",\"payment_intent\":\"pi_in_test\",\"status\":";
            assertTrue(both.f().service().tryProcessEvent(oldFinancialEvent("charge.dispute.created",body+"\"needs_response\"")));
            dispute.setStatus(status);
            var event = oldFinancialEvent("charge.dispute.closed", body+"\""+status+"\"");
            assertTrue(both.f().service().tryProcessEvent(event));
            assertTrue(both.f().service().tryProcessEvent(event));
        }
        assertDualCashKeptNewMembership(both.order());
        assertEquals(1, scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries
                WHERE id=1 AND grant_state='HELD' AND review_reason='OLD_PAYMENT_AFTER_REPLACEMENT'
                """));
        assertEquals(2, scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(PLAN_FEATURE_COUNT, scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_replacement'"));
    }

    private static com.stripe.model.Refund recoveryRefund(String id, String status, long amount) {
        var refund = new com.stripe.model.Refund();
        refund.setId(id);
        refund.setStatus(status);
        refund.setAmount(amount);
        refund.setCurrency("hkd");
        refund.setCharge("ch_in_test");
        refund.setPaymentIntent("pi_in_test");
        return refund;
    }

    @ParameterizedTest
    @CsvSource({"true,succeeded,FULL,18900,refunded", "false,succeeded,FULL,18900,refunded",
            "true,partial,PARTIAL,700,partially_refunded", "false,multiple,FULL,18900,refunded",
            "true,pending,PENDING,0,review_required", "false,requires_action,PENDING,0,review_required",
            "true,failed,FAILED,0,review_required", "false,canceled,FAILED,0,review_required",
            "false,mixed,FAILED,700,review_required", "true,returned,FAILED,0,review_required"})
    void dualRefundTracksOnlyConfirmedOldCash(boolean oldFirst, String outcome, String state,
                                              long confirmed, String orderState) throws Exception {
        var both = settleBoth(oldFirst);
        var service = both.f().service();
        var stripe = both.f().stripe();
        var db = new JdbcTemplate(ds);
        var charge = both.old().charge();
        var refund = recoveryRefund("re_old", outcome, 18900L);
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        receipts.add(refund);
        org.mockito.Mockito.when(stripe.listChargeRefunds("ch_in_test")).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return java.util.List.copyOf(receipts);
        });
        org.mockito.Mockito.when(stripe.invoiceForPayment("pi_in_test","ch_in_test")).thenReturn(both.old().invoice());
        charge.setAmountRefunded(18900L);
        String eventType = "charge.refunded";
        switch (outcome) {
            case "returned" -> {
                refund.setStatus("succeeded");
                assertTrue(service.tryProcessEvent(oldFinancialEvent("charge.refunded", "\"id\":\"ch_in_test\",\"invoice\":\"in_test\"")));
                assertEquals("refunded", db.queryForObject("SELECT status FROM recharge_orders WHERE stripe_invoice_id='in_test'", String.class));
                refund.setStatus("failed"); charge.setAmountRefunded(0L); eventType = "refund.failed";
            }
            case "partial" -> { refund.setAmount(700L); refund.setStatus("succeeded"); charge.setAmountRefunded(700L); }
            case "multiple", "mixed" -> {
                refund.setAmount(18200L); refund.setStatus("multiple".equals(outcome) ? "succeeded" : "failed");
                receipts.add(recoveryRefund("re_second", "succeeded", 700));
                charge.setAmountRefunded(confirmed); eventType = "refund.updated";
            }
            case "failed", "canceled" -> { charge.setAmountRefunded(0L); eventType = "failed".equals(outcome) ? "refund.failed" : "refund.updated"; }
            case "requires_action" -> eventType = "refund.created";
        }
        var event = oldFinancialEvent(eventType, "charge.refunded".equals(eventType)
                ? "\"id\":\"ch_in_test\",\"invoice\":\"in_test\""
                : "\"id\":\"re_old\",\"charge\":\"ch_in_test\",\"payment_intent\":\"pi_in_test\"");
        db.update("UPDATE subscription_payment_recoveries SET review_state='IN_PROGRESS',review_assignee='operator' WHERE id=1");
        assertTrue(service.tryProcessEvent(event));
        assertTrue(service.tryProcessEvent(event));
        assertTrue(service.tryProcessEvent(paidEvent("in_test")));
        assertEquals(state, db.queryForObject("SELECT refund_state FROM subscription_payment_recoveries WHERE id=1", String.class));
        assertEquals(confirmed, scalar("SELECT refunded_amount_minor FROM subscription_payment_recoveries WHERE id=1"));
        assertEquals(1, scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='HELD'
                AND review_state='IN_PROGRESS' AND review_assignee='operator'
                AND review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' AND close_reason='REPLACEMENT_PAID'
                """));
        assertEquals(orderState, db.queryForObject("SELECT status FROM recharge_orders WHERE stripe_invoice_id='in_test'", String.class));
        assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_replacement' AND status='completed'"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_replacement' AND status='active'"));
        assertEquals(PLAN_FEATURE_COUNT, scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_replacement'"));
        assertEquals(20000, scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
        org.mockito.Mockito.verify(stripe,org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"charge","payment","currency","missing","over","duplicate","timeout","order"})
    void dualRefundCannotApplyUnverifiedReceipt(String mismatch) throws Exception {
        var both = settleBoth(false);
        var stripe = both.f().stripe();
        both.old().charge().setAmountRefunded(18900L);
        var refund = recoveryRefund("re_old","succeeded",18900L);
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        receipts.add(refund);
        switch (mismatch) {
            case "payment" -> refund.setPaymentIntent("pi_foreign");
            case "currency" -> refund.setCurrency("usd");
            case "missing" -> receipts.clear();
            case "over" -> refund.setAmount(19900L);
            case "duplicate" -> receipts.add(refund);
            case "order" -> new JdbcTemplate(ds).update("UPDATE recharge_orders SET clerk_user_id='other' WHERE stripe_invoice_id='in_test'");
        }
        org.mockito.Mockito.when(stripe.listChargeRefunds("ch_in_test")).thenAnswer(call -> {
            if ("timeout".equals(mismatch)) throw new IllegalStateException("simulated timeout");
            return receipts;
        });
        var event = oldFinancialEvent("charge.refunded","\"id\":\"" + ("charge".equals(mismatch) ? "ch_other" : "ch_in_test") + "\",\"invoice\":\"in_test\"");
        assertThrows(IllegalStateException.class, () -> both.f().service().tryProcessEvent(event));
        assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
        assertEquals(0,scalar("SELECT refunded_amount_minor FROM subscription_payment_recoveries WHERE id=1"));
        assertDualCashKeptNewMembership(both.order());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"old_failed","stale_charge","missing_id","other_dispute",
            "other_order","other_pi","credit_note","backfill","occupied","stale_paid","pending_then_paid"})
    void switchedReceiptNeverMovesToAnotherPayment(String scenario) throws Exception {
        var both = settleBoth(true);
        var service = both.f().service();
        var stripe = both.f().stripe();
        var db = new JdbcTemplate(ds);
        var charge = both.old().charge();
        var refund = recoveryRefund("re_old", "succeeded", 18900L);
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        receipts.add(refund);
        org.mockito.Mockito.when(stripe.listChargeRefunds("ch_in_test")).thenReturn(receipts);
        org.mockito.Mockito.when(stripe.invoiceForPayment("pi_in_test","ch_in_test")).thenReturn(both.old().invoice());
        var returned = oldFinancialEvent("refund.failed",
                "\"id\":\"re_old\",\"charge\":\"ch_in_test\",\"payment_intent\":\"pi_in_test\"");
        var event = oldFinancialEvent("charge.refunded","\"id\":\"ch_in_test\",\"invoice\":\"in_test\"");
        if (java.util.Set.of("other_dispute","other_order","credit_note","other_pi").contains(scenario)) {
            var dispute = new com.stripe.model.Dispute();
            dispute.setId("dp_old"); dispute.setStatus("lost");
            dispute.setAmount(18900L); dispute.setCurrency("hkd"); dispute.setPaymentIntent("pi_in_test");
            dispute.setCharge("other_dispute".equals(scenario) ? "ch_foreign" : "ch_in_test");
            org.mockito.Mockito.when(stripe.readDispute("dp_old")).thenReturn(dispute);
            if (!"other_dispute".equals(scenario)) {
                db.update("UPDATE recharge_orders SET " + ("other_pi".equals(scenario) ?
                        "stripe_payment_intent_id='pi_foreign'" : "clerk_user_id='other'") + " WHERE stripe_invoice_id='in_test'");
            }
            var other = oldFinancialEvent("credit_note".equals(scenario) ? "credit_note.created" : "charge.dispute.closed",
                    "\"id\":\"dp_old\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\","
                    + "\"status\":\"lost\",\"amount\":18900,\"currency\":\"hkd\",\"payment_intent\":\"pi_in_test\"");
            assertThrows(IllegalStateException.class, () -> service.tryProcessEvent(other));
            assertEquals(2, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
        } else if ("stale_paid".equals(scenario)) {
            both.old().invoice().setPaymentIntent((String)null);
            both.old().invoice().getStatusTransitions().setPaidAt(null);
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertEquals(1, scalar("""
                    SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND paid_at IS NOT NULL
                    AND JSON_UNQUOTE(JSON_EXTRACT(payment_evidence,'$.payment_intent_id'))='pi_in_test'
                    """));
        } else {
            charge.setAmountRefunded(18900L);
            if ("backfill".equals(scenario) || "occupied".equals(scenario)) {
                db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL WHERE stripe_invoice_id='in_test'");
                if ("occupied".equals(scenario)) {
                    db.update("INSERT INTO recharge_orders(order_no,status,stripe_payment_intent_id) VALUES('other','failed','pi_in_test')");
                    assertThrows(IllegalStateException.class, () -> service.tryProcessEvent(event));
                    assertEquals(0,scalar("SELECT COUNT(stripe_payment_intent_id) FROM recharge_orders WHERE stripe_invoice_id='in_test'"));
                    return;
                }
            }
            if ("pending_then_paid".equals(scenario)) {
                refund.setStatus("pending");
                assertTrue(service.tryProcessEvent(event));
                refund.setStatus("succeeded");
            }
            assertTrue(service.tryProcessEvent(event));
            if (java.util.Set.of("old_failed","stale_charge","missing_id").contains(scenario)) {
                refund.setStatus("failed");
                if (!"stale_charge".equals(scenario)) charge.setAmountRefunded(0L);
                if ("old_failed".equals(scenario)) refund.setId("re_unrelated");
                if ("missing_id".equals(scenario)) refund.setAmount(500L);
                assertThrows(IllegalStateException.class, () -> service.tryProcessEvent(
                        "old_failed".equals(scenario) ? event : returned));
            }
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded' AND stripe_payment_intent_id='pi_in_test'"));
            assertEquals(18900,scalar("SELECT refunded_amount_minor FROM subscription_payment_recoveries WHERE id=1"));
        }
        assertDualCashKeptNewMembership(both.order());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"occupied_paid","occupied_refund","paid_backfill","tiny_pending","extra_pending"})
    void switchedPaymentChecksEveryBindingAndRefundTotal(String scenario) throws Exception {
        var both = settleBoth(false);
        var db = new JdbcTemplate(ds);
        var service = both.f().service();
        if ("paid_backfill".equals(scenario)) {
            db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL WHERE stripe_invoice_id='in_test'");
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_payment_intent_id='pi_in_test'"));
            return;
        }
        var event = oldFinancialEvent("charge.refunded","\"id\":\"ch_in_test\",\"invoice\":\"in_test\"");
        var refund = recoveryRefund("re_original","succeeded",18900L);
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        receipts.add(refund);
        org.mockito.Mockito.when(both.f().stripe().listChargeRefunds("ch_in_test")).thenReturn(receipts);
        if (scenario.startsWith("occupied")) {
            // Prior receipt was lost locally. Only the old decline owns this PI.
            db.update("DELETE FROM recharge_orders WHERE stripe_invoice_id='in_test'");
            db.update("INSERT INTO recharge_orders(order_no,status,stripe_payment_intent_id) VALUES('other','failed','pi_in_test')");
            if ("occupied_refund".equals(scenario)) both.old().charge().setAmountRefunded(18900L);
            assertThrows(IllegalStateException.class, () -> service.tryProcessEvent(
                    "occupied_paid".equals(scenario) ? paidEvent("in_test") : event));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_payment_intent_id='pi_in_test'"));
        } else {
            both.old().charge().setAmountRefunded(18900L);
            assertTrue(service.tryProcessEvent(event));
            if ("tiny_pending".equals(scenario)) refund.setStatus("failed");
            receipts.add(recoveryRefund("re_extra","pending",1L));
            assertThrows(IllegalStateException.class, () -> service.tryProcessEvent(event));
            assertEquals(18900,scalar("SELECT refunded_amount_minor FROM subscription_payment_recoveries WHERE id=1"));
        }
        assertDualCashKeptNewMembership(both.order());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","failed","succeeded","partial","unverified"})
    void replacementNeedsFinalRefundEvidenceBeforeGrant(String outcome) throws Exception {
        String order = "refund_before_switch";
        var f = paymentFixture(false);
        prepareReplacement(f,order);
        var paid = replacementPayment(order);
        replacementReads(f,paid,false);
        boolean partial = "partial".equals(outcome);
        var refund = recoveryRefund("re_new",partial ? "succeeded" : "unverified".equals(outcome) ? "failed" : outcome,partial ? 700L : 18900L);
        refund.setCharge(paid.charge().getId());
        refund.setPaymentIntent(paid.paymentIntent().getId());
        paid.charge().setAmountRefunded("failed".equals(outcome) ? 0L : refund.getAmount());
        org.mockito.Mockito.when(f.stripe().listChargeRefunds(refund.getCharge())).thenReturn(java.util.List.of(refund));
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        var db = new JdbcTemplate(ds);
        String result = "succeeded".equals(outcome) ? "full" : outcome;
        assertEquals("replacement_refund_" + result, db.queryForObject("SELECT failure_reason FROM recharge_orders", String.class));
        assertEquals("cs_replacement", db.queryForObject("SELECT stripe_session_id FROM recharge_orders", String.class));
        assertEquals("cs_replacement", db.queryForObject("SELECT checkout_session_id FROM subscription_payment_recovery_replacements", String.class));
        assertEquals("succeeded".equals(outcome) ? "refunded" : "review_required",
                new JdbcTemplate(ds).queryForObject("SELECT status FROM recharge_orders",String.class));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_test'"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"old","new","old_owner","prior_page"})
    void recoveryCashCannotClaimOccupiedIdentity(String scenario) throws Exception {
        String order = "occupied";
        var f = paymentFixture(false);
        prepareReplacement(f, order);
        var old = paidSnapshot("in_test", "hkd", 18900, false);
        var replacement = replacementPayment(order);
        replacementReads(f, replacement, false);
        paymentReads(f.stripe(), java.util.Map.of("in_test",old,"in_replacement",replacement),false);
        org.mockito.Mockito.when(f.stripe().listInvoices("sub_test")).thenReturn(java.util.List.of(old.invoice()));
        var db = new JdbcTemplate(ds);
        if ("prior_page".equals(scenario)) db.update("UPDATE recharge_orders SET stripe_session_id='cs_foreign'");
        else if ("old_owner".equals(scenario)) db.update("""
                INSERT INTO recharge_orders(order_no,status,stripe_invoice_id,clerk_user_id)
                VALUES('other','completed','in_test','another')
                """);
        else db.update("INSERT INTO recharge_orders(order_no,status,stripe_payment_intent_id) VALUES('other','failed',?)",
                    "old".equals(scenario) ? "pi_in_test" : "pi_in_replacement");
        var event = scenario.startsWith("old") ? paidEvent("in_test") : replacementCheckoutEvent(order);
        assertThrows(IllegalStateException.class, () -> f.service().tryProcessEvent(event));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_test'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE clerk_user_id='test_user' AND stripe_payment_intent_id IS NOT NULL"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"refund.failed","refund.created","refund.updated","charge.refunded"})
    void refundArrivingBeforeCheckoutRecoveryStopsTheSwitch(String type) throws Exception {
        String order = "refund_first";
        var f = paymentFixture(false);
        prepareReplacement(f, order);
        var paid = replacementPayment(order);
        replacementReads(f, paid, false);
        var stripe = f.stripe();
        org.mockito.Mockito.when(stripe.invoiceForPayment("pi_in_replacement","ch_in_replacement")).thenReturn(paid.invoice());
        org.mockito.Mockito.when(stripe.readSubscription("sub_replacement")).thenReturn(paid.subscription());
        var event = oldFinancialEvent(type, "charge.refunded".equals(type)
                ? "\"id\":\"ch_in_replacement\",\"invoice\":\"in_replacement\""
                : "\"id\":\"re_new\",\"charge\":\"ch_in_replacement\",\"payment_intent\":\"pi_in_replacement\"");
        // Charge and refund listing not yet updated. This event is the first reversal evidence.
        assertTrue(f.service().tryProcessEvent(event));
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required' AND stripe_session_id='cs_replacement'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_test'"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"incomplete","missing","period"})
    void lateActivationRetriesWithoutPermanentlyHoldingReplacement(String status) throws Exception {
        String order = "wait_for_activation";
        var f = paymentFixture(false);
        prepareReplacement(f, order);
        var paid = replacementPayment(order);
        replacementReads(f, paid, false);
        var sub = paid.subscription();
        Long start = sub.getCurrentPeriodStart();
        if ("period".equals(status)) sub.setCurrentPeriodStart(null);
        else sub.setStatus("missing".equals(status) ? null : "incomplete");
        assertThrows(IllegalStateException.class, () -> f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        assertEquals(0, scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
        sub.setStatus("active"); sub.setCurrentPeriodStart(start);
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        assertReplacementGranted(order);
    }

    @Test
    void distinctRecoveryInvoicesCanInsertAfterConcurrentMisses() throws Exception {
        var barrier = new CyclicBarrier(2);
        concurrently(() -> insertAfterRecoveryMiss("a", barrier), () -> insertAfterRecoveryMiss("b", barrier));
        assertEquals(2, scalar("SELECT COUNT(*) FROM recharge_orders WHERE order_type='subscription'"));
    }

    private boolean insertAfterRecoveryMiss(String suffix, CyclicBarrier barrier) {
        var sessions = new SqlSessionTemplate(factory);
        var delegate = sessions.getMapper(RechargeOrderMapper.class);
        var orders = org.mockito.Mockito.mock(RechargeOrderMapper.class, org.mockito.AdditionalAnswers.delegatesTo(delegate));
        org.mockito.Mockito.doAnswer(call -> {
            var row = delegate.selectOne(call.getArgument(0));
            assertNull(row);
            barrier.await(5, TimeUnit.SECONDS);
            return row;
        }).when(orders).selectOne(org.mockito.ArgumentMatchers.any());
        var service = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(service,"orders",orders);
        ReflectionTestUtils.setField(service,"replacements",sessions.getMapper(SubscriptionRecoveryReplacementMapper.class));
        var row = new com.studyagent.infra.entity.SubscriptionPaymentRecoveryEntity();
        row.setId("a".equals(suffix) ? 2L : 3L); row.setClerkUserId("buyer_" + suffix);
        row.setStripeSubscriptionId("sub_" + suffix); row.setStripeInvoiceId("in_" + suffix);
        row.setAmountPaidMinor(18900L); row.setCurrency("hkd"); row.setPlanCode("pro_monthly");
        var snap = paidSnapshot(row.getStripeInvoiceId(),"hkd",18900,false);
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx ->
                ReflectionTestUtils.invokeMethod(service, "recordPaidOrder",row,row,snap));
        return true;
    }

    private static com.stripe.model.Event inboxEvent(String type, String kind, String objectId) {
        return com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_admit","object":"event","api_version":"2025-12-15.clover","type":"%s",
                 "data":{"object":{"object":"%s","id":"%s","customer":"cus_other","payment_intent":"pi_other"},
                         "previous_attributes":{"id":"old"}}}
                """.formatted(type, kind, objectId), com.stripe.model.Event.class);
    }

    private static SubscriptionPaymentRecoveryService stubRecovery(InboxFixture fixture) {
        var recovery = org.mockito.Mockito.mock(SubscriptionPaymentRecoveryService.class);
        ReflectionTestUtils.setField(fixture.inbox(), "paymentRecoveryService", recovery);
        return recovery;
    }

    @ParameterizedTest
    @CsvSource({"charge.refunded,charge,ch_test","charge.refund.updated,refund,re_test","refund.failed,refund,re_test",
            "customer.updated,customer,cus_test","customer.subscription.deleted,subscription,sub_test",
            "invoice_payment.paid,invoice_payment,inpay_test","subscription_schedule.canceled,subscription_schedule,sub_sched_test",
            "invoice.paid,invoice,in_test","checkout.session.completed,checkout.session,cs_test",
            "charge.dispute.created,dispute,dp_test","credit_note.created,credit_note,cn_test"})
    void inboxIndexesOnlyTheCloverEventObject(String type, String kind, String id) throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        var recovery = stubRecovery(fixture);
        var event = inboxEvent(type, kind, id);
        org.mockito.Mockito.when(recovery.tryProcessEvent(event)).thenReturn(true);
        assertTrue(fixture.inbox().process(event));
        assertFalse(fixture.inbox().process(event));
        assertEquals(id, inboxRow().getObjectId());
        assertEquals(1, inboxRow().getAttemptCount());
    }

    @ParameterizedTest
    @CsvSource({"success,review_required", "failed,succeeded", "review,succeeded", "failed,processing"})
    void supersededInboxAttemptCannotOverwriteOrAlert(String outcome, String winner) throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        var recovery = stubRecovery(fixture);
        var event = "review".equals(outcome) ? inboxEvent("charge.dispute.created","dispute","dp_test")
                : inboxEvent("charge.refunded","charge","ch_test");
        var db = new JdbcTemplate(ds);
        org.mockito.Mockito.when(recovery.tryProcessEvent(event)).thenAnswer(call -> {
            // Simulate a timeout reclaim by a different worker while the original request is away.
            assertEquals(1, db.update("UPDATE stripe_webhook_events SET status=?,attempt_count=8,last_error='winner' WHERE event_id='evt_admit' AND status='processing'",winner));
            if ("failed".equals(outcome)) throw new IllegalStateException("late error");
            return !"review".equals(outcome);
        });

        if ("failed".equals(outcome)) assertThrows(IllegalStateException.class, () -> fixture.inbox().process(event));
        else assertFalse(fixture.inbox().process(event));
        assertEquals(winner,inboxRow().getStatus());
        assertEquals("winner",inboxRow().getLastError());
        org.mockito.Mockito.verifyNoInteractions(fixture.robot());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"json","null","id","type","object","missing"})
    void invalidInboxRetryIsQuarantinedWithoutDispatch(String mismatch) throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        var recovery = stubRecovery(fixture);
        var event = inboxEvent("charge.refunded","charge","ch_test");
        String json = com.stripe.net.ApiResource.GSON.toJson(event);
        String payload = switch (mismatch) {
            case "json" -> "{";
            case "null" -> "null";
            case "id" -> json.replace("evt_admit","evt_foreign");
            case "type" -> json.replace("charge.refunded","refund.failed");
            case "missing" -> "{}";
            default -> json.replace("ch_test","ch_other");
        };
        var db = new JdbcTemplate(ds);
        db.update("""
                INSERT INTO stripe_webhook_events(event_id,event_type,object_id,status,attempt_count,payload_json,next_retry_at)
                VALUES ('evt_admit','charge.refunded','ch_test','failed',1,?,DATE_SUB(NOW(),INTERVAL 1 DAY))
                """,payload);
        assertEquals(0,fixture.inbox().retryDueEvents(1));
        assertEquals("review_required",inboxRow().getStatus());
        assertEquals(2,inboxRow().getAttemptCount());
        assertNull(inboxRow().getNextRetryAt());
        assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events"));
        assertEquals(0,fixture.inbox().retryDueEvents(1));
        org.mockito.Mockito.verifyNoInteractions(recovery);
        org.mockito.Mockito.verify(fixture.robot()).notifyBillingReviewRequired(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"empty","long","foreign_kind","legacy_conflict","legacy_same","legacy_retry","legacy_foreign_kind"})
    void deliveryAndRetryRequireTheSameNativeObject(String scenario) throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        var recovery = stubRecovery(fixture);
        org.mockito.Mockito.when(recovery.tryProcessEvent(org.mockito.ArgumentMatchers.any())).thenReturn(true);
        var event = inboxEvent("charge.refunded","foreign_kind".equals(scenario) ? "refund" : "charge",
                switch (scenario) { case "empty" -> ""; case "long" -> "x".repeat(256); default -> "ch_test"; });
        if (scenario.startsWith("legacy_")) {
            var saved = inboxEvent("charge.refunded","legacy_foreign_kind".equals(scenario) ? "refund" : "charge",
                    "legacy_conflict".equals(scenario) ? "ch_other" : "ch_test");
            new JdbcTemplate(ds).update("""
                    INSERT INTO stripe_webhook_events(event_id,event_type,status,attempt_count,payload_json,next_retry_at)
                    VALUES ('evt_admit','charge.refunded','failed',1,?,DATE_SUB(NOW(),INTERVAL 1 DAY))
                    """,com.stripe.net.ApiResource.GSON.toJson(saved));
        }
        boolean expected = "legacy_same".equals(scenario) || "legacy_retry".equals(scenario);
        boolean retry = "legacy_retry".equals(scenario) || "legacy_foreign_kind".equals(scenario);
        assertEquals(expected, retry ? fixture.inbox().retryDueEvents(1) == 1 : fixture.inbox().process(event));
        assertEquals(expected ? "succeeded" : "review_required",inboxRow().getStatus());
        if (!expected) org.mockito.Mockito.verifyNoInteractions(recovery);
        if (scenario.startsWith("legacy_")) assertNull(inboxRow().getObjectId());
    }

    @Test
    void twoWorkersCannotClaimTheSameFailedAttemptEvenAfterAnotherFailure() throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        var recovery = stubRecovery(fixture);
        var event = inboxEvent("charge.refunded","charge","ch_test");
        org.mockito.Mockito.when(recovery.tryProcessEvent(org.mockito.ArgumentMatchers.any()))
                .thenThrow(new IllegalStateException("temporary read error"));
        assertThrows(IllegalStateException.class, () -> fixture.inbox().process(event));
        makeInboxDue();
        var snapshot = inboxRow();
        var start = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        Callable<Boolean> task = () -> {
            start.await(5, TimeUnit.SECONDS);
            try {
                return ReflectionTestUtils.invokeMethod(fixture.inbox(),"processInbox",snapshot,null);
            } catch (IllegalStateException expected) {
                assertEquals("temporary read error",expected.getMessage());
                return true;
            }
        };
        try {
            var a = workers.submit(task);
            var b = workers.submit(task);
            assertNotEquals(a.get(10,TimeUnit.SECONDS), b.get(10,TimeUnit.SECONDS));
            assertEquals("failed",inboxRow().getStatus());
            assertFalse((Boolean)ReflectionTestUtils.invokeMethod(fixture.inbox(),"processInbox",snapshot,null));
            assertEquals(2,inboxRow().getAttemptCount());
            org.mockito.Mockito.verify(recovery,org.mockito.Mockito.times(2)).tryProcessEvent(org.mockito.ArgumentMatchers.any());
        } finally {
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @CsvSource({"refund.failed,failed","refund.updated,failed","refund.created,canceled","charge.refund.updated,failed"})
    void unownedRefundFailureNeedsReviewWithoutReversingEntitlements(String type,String status) throws Exception {
        var fixture = incompleteScheduleInboxFixture();
        stubRecovery(fixture);
        var event = inboxEvent(type,"refund","re_test");
        var json = com.stripe.net.ApiResource.GSON.toJson(event)
                .replace("\"id\":\"re_test\"","\"id\":\"re_test\",\"status\":\""+status+"\"");
        assertFalse(fixture.inbox().process(com.stripe.net.ApiResource.GSON.fromJson(json,com.stripe.model.Event.class)));
        assertEquals("review_required",inboxRow().getStatus());
        assertEquals("re_test",inboxRow().getObjectId());
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));
        org.mockito.Mockito.verify(fixture.robot()).notifyBillingReviewRequired(org.mockito.ArgumentMatchers.any());
    }

    private com.stripe.model.Event refundInboxEvent(String id,String type,String status) {
        String object = "charge.refunded".equals(type)
                ? """
                  {"object":"charge","id":"ch_async","customer":"cus_test","amount":100,"amount_refunded":100,
                   "currency":"sgd","refunded":true,"payment_intent":"pi_async","status":"succeeded"}
                  """
                : """
                  {"object":"refund","id":"re_async","charge":"ch_async","payment_intent":"pi_async","amount":100,
                   "currency":"sgd","status":"%s"}
                  """.formatted(status);
        return com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"%s","object":"event","api_version":"2025-12-15.clover","type":"%s","data":{"object":%s}}
                """.formatted(id,type,object),com.stripe.model.Event.class);
    }

    @ParameterizedTest
    @CsvSource({"addon,pending","study_pass,pending","subscription_initial,pending","addon,requires_action",
            "addon,failed","study_pass,canceled","addon,foreign","addon,price","addon,duplicate","addon,timeout",
            "addon,unknown","study_pass,customer","addon,missing","addon,wrong_pi","addon,partial","addon,returned","study_pass,partial","subscription_initial,partial",
            "study_pass,returned","addon,succeeded","study_pass,succeeded","addon,stale","addon,wrong_currency",
            "study_pass,foreign_user","addon,foreign_user","addon,wrong_invoice","study_pass,wrong_invoice",
            "addon,concurrent_failure","study_pass,concurrent_failure","addon,wrong_amount","addon,foreign_event","addon,concurrent_charge"})
    void asynchronousRefundInboxProtectsEntitlements(String kind,String scenario) throws Exception {
        var f = incompleteScheduleInboxFixture();
        stubRecovery(f);
        var db = new JdbcTemplate(ds);
        db.update("UPDATE user_subscriptions SET stripe_customer_id=? WHERE clerk_user_id='test_user'",
                "foreign_user".equals(scenario) ? "cus_someone_else" : "cus_test");
        db.update("""
                INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status,paid_at,price_cents,currency,stripe_payment_intent_id)
                VALUES ('async','test_user',?,'completed',NOW(),?,'sgd','pi_async')
                """,kind,"price".equals(scenario)?200:100);
        var quota = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingQuotaGateway.class);
        var domain = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingDomainService.class);
        var quotas = org.mockito.Mockito.mock(ObjectProvider.class);
        var domains = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(quotas.getIfAvailable()).thenReturn(quota);
        org.mockito.Mockito.when(domains.getIfAvailable()).thenReturn(domain);
        ReflectionTestUtils.setField(f.inbox(),"quotaGatewayProvider",quotas);
        ReflectionTestUtils.setField(f.inbox(),"billingDomainServiceProvider",domains);
        ReflectionTestUtils.setField(f.inbox(),"refundGateway",f.stripe());
        var charge = com.stripe.net.ApiResource.GSON.fromJson("""
                {"object":"charge","id":"ch_async","amount":100,"amount_captured":100,"currency":"sgd","customer":"cus_test",
                 "status":"succeeded","paid":true,"captured":true,"payment_intent":"pi_async","amount_refunded":100,"refunded":true}
                """,com.stripe.model.Charge.class);
        var r = com.stripe.net.ApiResource.GSON.fromJson("""
                {"object":"refund","id":"re_async","charge":"ch_async","payment_intent":"pi_async","currency":"sgd","amount":100,"status":"succeeded"}
                """,com.stripe.model.Refund.class);
        org.mockito.Mockito.when(f.stripe().readCharge("ch_async")).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return charge;
        });
        org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_async")).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return switch (scenario) {
                case "duplicate" -> java.util.List.of(r,r);
                case "missing" -> java.util.List.of();
                case "timeout" -> throw new IllegalStateException("temporary refund read failure");
                default -> java.util.List.of(r);
            };
        });
        var paid = refundInboxEvent("evt_admit","charge.refunded","succeeded");
        switch (scenario) {
            case "wrong_invoice" -> {
                db.update("UPDATE recharge_orders SET stripe_invoice_id='in_original' WHERE order_no='async'");
                charge.setInvoice("in_foreign");
            }
            case "foreign_event" -> charge.setInvoice("in_foreign");
            case "foreign" -> r.setCharge("ch_other");
            case "customer" -> charge.setCustomer("cus_other");
            case "wrong_pi" -> r.setPaymentIntent("pi_other");
            case "wrong_currency" -> r.setCurrency("usd");
            case "partial" -> { r.setAmount(50L); charge.setAmountRefunded(50L); charge.setRefunded(false);
                paid = com.stripe.net.ApiResource.GSON.fromJson(com.stripe.net.ApiResource.GSON.toJson(paid)
                        .replace("\"amount_refunded\":100","\"amount_refunded\":50").replace("\"refunded\":true","\"refunded\":false"),com.stripe.model.Event.class); }
            case "failed","canceled","stale" -> { r.setStatus("canceled".equals(scenario)?"canceled":"failed");
                charge.setAmountRefunded(0L);charge.setRefunded(false); }
            case "pending","requires_action","unknown" -> r.setStatus(scenario);
        }
        if ("wrong_amount".equals(scenario) || "foreign_event".equals(scenario)) {
            var json = com.stripe.net.ApiResource.GSON.toJson(paid);
            json = "wrong_amount".equals(scenario) ? json.replace("\"amount_refunded\":100","\"amount_refunded\":120")
                    : json.replace("\"id\":\"ch_async\"","\"id\":\"ch_async\",\"invoice\":\"in_original\"");
            paid = com.stripe.net.ApiResource.GSON.fromJson(json,com.stripe.model.Event.class);
        }
        var incoming = java.util.Set.of("stale","foreign_user","concurrent_charge").contains(scenario)
                ? refundInboxEvent("evt_admit","refund.updated","succeeded") : paid;
        if (scenario.startsWith("concurrent_")) {
            var observed = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var executor = Executors.newSingleThreadExecutor();
            var firstRead = new java.util.concurrent.atomic.AtomicBoolean(true);
            org.mockito.Mockito.doAnswer(call -> {
                if (firstRead.getAndSet(false)) {
                    observed.countDown();
                    assertTrue(release.await(10,TimeUnit.SECONDS));
                }
                return java.util.List.of(r);
            }).when(f.stripe()).listChargeRefunds("ch_async");
            try {
                var late = executor.submit(() -> f.inbox().process(incoming));
                assertTrue(observed.await(5,TimeUnit.SECONDS));
                if ("concurrent_charge".equals(scenario)) {
                    var returned = com.stripe.net.ApiResource.GSON.fromJson(
                            refundInboxEvent("evt_return","charge.refunded","succeeded").getDataObjectDeserializer().getRawJson(),
                            com.stripe.model.Charge.class);
                    returned.setAmountCaptured(100L); returned.setCaptured(true); returned.setPaid(true);
                    returned.setAmountRefunded(0L); returned.setRefunded(false);
                    org.mockito.Mockito.doReturn(returned).when(f.stripe()).readCharge("ch_async");
                    var failed = new com.stripe.model.Refund();
                    failed.setId("re_async"); failed.setPaymentIntent("pi_async"); failed.setCharge("ch_async");
                    failed.setAmount(100L); failed.setCurrency("sgd"); failed.setStatus("failed");
                    org.mockito.Mockito.doReturn(java.util.List.of(failed)).when(f.stripe()).listChargeRefunds("ch_async");
                    assertFalse(f.inbox().process(refundInboxEvent("evt_charge_first","charge.refunded","succeeded")));
                } else assertFalse(f.inbox().process(refundInboxEvent("evt_failed_first","refund.failed","failed")));
                release.countDown();
                assertFalse(late.get(10,TimeUnit.SECONDS));
                assertEquals("review_required",inboxRow().getStatus());
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                org.mockito.Mockito.verifyNoInteractions(quota,domain);
            } finally {
                release.countDown();
                executor.shutdownNow();
            }
            return;
        }
        if ("pending".equals(scenario) || "requires_action".equals(scenario) || "timeout".equals(scenario)) {
            assertThrows(IllegalStateException.class,()->f.inbox().process(incoming));
            assertEquals("failed",inboxRow().getStatus());
            assertNotNull(inboxRow().getNextRetryAt());
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
            org.mockito.Mockito.verifyNoInteractions(quota,domain);
            if (!"pending".equals(scenario)) return;
            r.setStatus("succeeded");
            if (kind.startsWith("subscription")) {
                var handler = org.mockito.Mockito.spy(f.inbox());
                var start = LocalDateTime.of(2026,12,1,0,0);
                db.update("""
                        UPDATE user_subscriptions SET status='active',plan_code='pro_monthly',stripe_subscription_id='sub_async',
                        current_period_start=?, current_period_end=?, current_period_time_zone='UTC', payment_recovery_id=NULL WHERE id=1
                        """,start,start.plusMonths(1));
                db.update("UPDATE recharge_orders SET stripe_invoice_id='in_async',stripe_subscription_id='sub_async',plan_code='pro_monthly' WHERE order_no='async'");
                db.update("""
                        INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id,biz_context)
                        VALUES ('test_user','task_create','plan_reset','sub_async','invoice','in_async','{}')
                        """);
                charge.setInvoice("in_async");
                var sub = com.stripe.net.ApiResource.GSON.fromJson("""
                        {"object":"subscription","id":"sub_async","customer":"cus_test","status":"active","currency":"sgd",
                         "latest_invoice":"in_async","items":{"has_more":false,"data":[{"price":{"id":"price_8"}}]}}
                        """,com.stripe.model.Subscription.class);
                sub.setCurrentPeriodStart(start.toEpochSecond(java.time.ZoneOffset.UTC));
                sub.setCurrentPeriodEnd(start.plusMonths(1).toEpochSecond(java.time.ZoneOffset.UTC));
                var plan = new com.studyagent.infra.entity.SubscriptionPlanEntity();
                plan.setPlanCode("pro_monthly");
                org.mockito.Mockito.doReturn(sub).when(handler).retrieveStripeSubscription("sub_async");
                org.mockito.Mockito.doReturn(StripeBillingWebhookService.ResolvedSubscriptionPlan.legacy(plan))
                        .when(handler).resolveSubscriptionPlan(sub);
                org.mockito.Mockito.doAnswer(call -> { sub.setStatus("canceled"); return sub; }).when(handler).cancelStripeSubscription(sub);
                assertTrue(handler.process(refundInboxEvent("evt_success","refund.updated","succeeded")));
                makeInboxDue();
                assertEquals(1,handler.retryDueEvents(1));
                assertTrue(handler.process(refundInboxEvent("evt_duplicate","charge.refund.updated","succeeded")));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE id=1 AND status='canceled'"));
                org.mockito.Mockito.verify(handler).cancelStripeSubscription(sub);
                org.mockito.Mockito.verify(quota).clearPlanQuota("test_user","sub_async","pro_monthly","refund:ch_async:plan");
                org.mockito.Mockito.verify(quota).pauseAddons("test_user","sub_async","refund:ch_async:addons");
                assertFalse(handler.process(refundInboxEvent("evt_sub_failed","refund.failed","failed")));
                org.mockito.Mockito.verifyNoMoreInteractions(quota,domain);
                return;
            }
            assertTrue(f.inbox().process(refundInboxEvent("evt_done","refund.updated","succeeded")));
            makeInboxDue();
            assertEquals(1,f.inbox().retryDueEvents(1));
        } else if (java.util.Set.of("returned","succeeded","partial").contains(scenario)) {
            assertTrue(f.inbox().process(incoming));
        } else {
            assertFalse(f.inbox().process(incoming));
            assertEquals("review_required",inboxRow().getStatus());
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
            org.mockito.Mockito.verifyNoInteractions(quota,domain);
            return;
        }
        if ("returned".equals(scenario)) {
            r.setStatus("failed");charge.setAmountRefunded(0L);charge.setRefunded(false);
            assertFalse(f.inbox().process(refundInboxEvent("evt_fail","refund.failed","failed")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id='evt_fail' AND status='review_required'"));
            assertFalse(f.inbox().process(refundInboxEvent("evt_late","charge.refunded","succeeded")));
        } else if (!"partial".equals(scenario)) {
            assertTrue(f.inbox().process(refundInboxEvent("evt_extra","charge.refund.updated","succeeded")));
        }
        if ("partial".equals(scenario) && !"addon".equals(kind)) {
            assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required' AND paid_at IS NOT NULL"));
            org.mockito.Mockito.verifyNoInteractions(quota, domain);
            var duplicate = com.stripe.net.ApiResource.GSON.fromJson(com.stripe.net.ApiResource.GSON.toJson(paid)
                    .replace("evt_admit","evt_second_partial"), com.stripe.model.Event.class);
            assertTrue(f.inbox().process(duplicate));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required'"));
            org.mockito.Mockito.verifyNoInteractions(quota, domain);
            if ("study_pass".equals(kind)) {
                var remainder = recoveryRefund("re_remaining","succeeded",50L);
                remainder.setCharge("ch_async"); remainder.setPaymentIntent("pi_async"); remainder.setCurrency("sgd");
                charge.setAmountRefunded(100L); charge.setRefunded(true);
                org.mockito.Mockito.doReturn(java.util.List.of(r,remainder)).when(f.stripe()).listChargeRefunds("ch_async");
                assertTrue(f.inbox().process(refundInboxEvent("evt_all","charge.refunded","succeeded")));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
                org.mockito.Mockito.verify(domain).revokeStudyPassPayment("pi_async");
                org.mockito.Mockito.verifyNoMoreInteractions(quota,domain);
            }
            return;
        }
        long amount = "partial".equals(scenario)?50:100;
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='"+(amount==50?"partially_refunded":"refunded")+"'"));
        if ("addon".equals(kind)) org.mockito.Mockito.verify(quota).adjustAddonForRefund("pi_async","charge:ch_async:"+amount,amount,100L);
        else org.mockito.Mockito.verify(domain).revokeStudyPassPayment("pi_async");
        org.mockito.Mockito.verifyNoMoreInteractions(quota,domain);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","before_grant","return","failed","success","mismatch","won","contradiction","mixed","counter"})
    void recoveryRequiresConfirmedRefundEvenOnPaidReplay(String scenario) throws Exception {
        var f=paymentFixture(false);
        var paid=paidSnapshot("in_test","hkd",18900,false);
        paymentReads(f.stripe(),java.util.Map.of("in_test",paid),false);
        var service=f.service();
        var charge=paid.charge();
        org.mockito.Mockito.when(f.stripe().readCharge("ch_in_test")).thenReturn(charge);
        var refund=recoveryRefund("re_old","pending",18900L);
        var list=new com.stripe.model.RefundCollection();
        list.setHasMore(false);
        list.setData(java.util.List.of(refund));
        org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_in_test")).thenReturn(list.getData());
        var notification=oldFinancialEvent("charge.refunded","\"id\":\"ch_in_test\",\"invoice\":\"in_test\"");
        var changed=oldFinancialEvent("refund.updated","\"id\":\"re_old\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\"");
        if ("before_grant".equals(scenario)) {
            prepareReplacement(f,"waiting");
            new JdbcTemplate(ds).update("UPDATE subscription_payment_recovery_replacements SET state='OPEN',checkout_session_id='cs_waiting' WHERE recovery_id=1");
            paymentReads(f.stripe(),java.util.Map.of("in_test",paid),false);
        } else {
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertGranted("in_test",1,1,false);
        }
        charge.setRefunds(list);
        charge.setRefunded(true);
        charge.setAmountRefunded(18900L);
        if ("mismatch".equals(scenario)) refund.setPaymentIntent("pi_bad");
        if ("before_grant".equals(scenario)) {
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='EXPIRE_CHECKOUT' AND status='READY'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE entitlement_invoice_id='in_test'"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE grant_state='HELD' AND refund_state='PENDING' AND refunded_amount_minor=0"));
        } else {
            assertTrue(service.tryProcessEvent(notification));
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE grant_state='GRANTED' AND status='PAID' AND refunded_amount_minor=0 AND refund_state<>'FULL'"));
            if ("mismatch".equals(scenario)) {
                assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE review_state='OPEN'"));
                return;
            }
        }
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
        if ("pending".equals(scenario) || "before_grant".equals(scenario)) return;
        if (java.util.Set.of("contradiction","mixed","counter").contains(scenario)) {
            refund.setStatus("succeeded");
            if ("mixed".equals(scenario)) list.setData(java.util.List.of(refund,recoveryRefund("re_other","failed",18900L)));
            if ("counter".equals(scenario)) {
                var fresh = paidSnapshot("in_test","hkd",18900,false).charge();
                org.mockito.Mockito.when(f.stripe().readCharge("ch_in_test")).thenReturn(fresh);
            }
            assertTrue(service.tryProcessEvent("contradiction".equals(scenario)
                    ? oldFinancialEvent("refund.failed","\"id\":\"re_old\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\"") : changed));
            assertTrue(service.tryProcessEvent(paidEvent("in_test")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE status='PAID' AND grant_state='GRANTED' AND review_state='OPEN' AND refund_state<>'FULL'"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
            return;
        }
        if (!"failed".equals(scenario)) {
            refund.setStatus("succeeded");
            assertTrue(service.tryProcessEvent(changed));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE grant_state='HELD' AND refund_state='FULL' AND refunded_amount_minor=18900"));
            if ("success".equals(scenario)) return;
        }
        refund.setStatus("failed");
        charge.setAmountRefunded(0L);
        charge.setRefunded(false);
        assertTrue(service.tryProcessEvent(oldFinancialEvent("refund.failed","\"id\":\"re_old\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\"")));
        assertTrue(service.tryProcessEvent(paidEvent("in_test")));
        if ("won".equals(scenario)) {
            var dispute = new com.stripe.model.Dispute();
            dispute.setId("dp_won"); dispute.setCharge("ch_in_test"); dispute.setStatus("won");
            dispute.setAmount(18900L); dispute.setCurrency("hkd"); dispute.setPaymentIntent("pi_in_test");
            org.mockito.Mockito.when(f.stripe().readDispute("dp_won")).thenReturn(dispute);
            assertThrows(SubscriptionPaymentRecoveryService.FinancialReviewRequiredException.class,
                    () -> service.tryProcessEvent(oldFinancialEvent("charge.dispute.closed",
                    "\"id\":\"dp_won\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\","
                    + "\"status\":\"won\",\"amount\":18900,\"currency\":\"hkd\",\"payment_intent\":\"pi_in_test\"")));
        }
        String expected="failed".equals(scenario)?"GRANTED":"HELD";
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE grant_state='"+expected+"' AND refund_state='FAILED' AND review_state='OPEN' AND refunded_amount_minor=0"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required'"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","returned","failed_first","duplicate","concurrent","charge_first","different_order","rollback","canceled","stale_success","previous_failure","stale_partial",
            "charge_failure","late_success","late_dispute","wrong_customer","wrong_invoice","other_refund","inconsistent_amount",
            "no_ledger","unrelated_grant","different_sku","partial_return","mixed","no_failure_receipt","concurrent_return",
            "processing_failure","received_canceled","processing_success","other_processing_failure",
            "legacy_failure","legacy_canceled","legacy_charge","legacy_other","legacy_bad","legacy_case"})
    void linkedAddonRefundIsIsolatedByOrder(String scenario) throws Exception {
        var f=incompleteScheduleInboxFixture();
        stubRecovery(f);
        var db=new JdbcTemplate(ds);
        db.update("UPDATE user_subscriptions SET stripe_customer_id='cus_test', status='trialing' WHERE clerk_user_id='test_user'");
        db.update("""
              INSERT INTO recharge_orders(id,order_no,clerk_user_id,order_type,status,paid_at,price_cents,currency,stripe_payment_intent_id,stripe_session_id,feature_code,quota_amount,addon_code)
              VALUES (41,'pack1','test_user','addon','completed',NOW(),100,'sgd','pi_async','cs_paid1','ai_detection',20000,'addon_detection_5'),
                     (42,'pack2','test_user','addon','completed',NOW(),100,'sgd','pi_unrelated','cs_paid2','ai_detection',20000,'addon_detection_5')
              """);
        db.update("UPDATE recharge_orders SET stripe_invoice_id='in_async' WHERE id=41");
        var sessions=new SqlSessionTemplate(factory);
        var addons=new com.studyagent.infra.service.AddonGrantServiceImpl(
                org.mockito.Mockito.mock(AddonPackageDefMapper.class),sessions.getMapper(UserAddonGrantMapper.class),
                sessions.getMapper(QuotaLedgerMapper.class),sessions.getMapper(UserSubscriptionMapper.class));
        var quota=new BillingQuotaGatewayImpl(null,addons);
        var provider=org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(quota);
        ReflectionTestUtils.setField(f.inbox(),"quotaGatewayProvider",provider);
        ReflectionTestUtils.setField(f.inbox(),"refundGateway",f.stripe());
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        for (int i=1;i<=2;i++) {
            var pack=new com.studyagent.service.domain.quota.AddonGrantSnapshot(40L+i,"addon_detection_5","ai_detection",20000L,2);
            String session="cs_paid"+i;String pi=i==1?"pi_async":"pi_unrelated";
            tx.executeWithoutResult(status -> quota.grantAddonFromCheckout("test_user",pack,session,pi,java.time.Instant.now()));
        }
        assertEquals(40000,scalar("SELECT SUM(remaining_amount) FROM user_addon_grants"));
        var ch=com.stripe.net.ApiResource.GSON.fromJson(refundInboxEvent("evt_admit","charge.refunded","succeeded").getDataObjectDeserializer().getRawJson(),com.stripe.model.Charge.class);
        ch.setInvoice("in_async");
        ch.setCaptured(true);ch.setPaid(true);ch.setAmountCaptured(100L);
        var r = new com.stripe.model.Refund();
        r.setId("re_async");r.setPaymentIntent("pi_async");r.setCharge("ch_async");r.setAmount(100L);r.setCurrency("sgd");r.setStatus("succeeded");
        org.mockito.Mockito.when(f.stripe().readCharge("ch_async")).thenReturn(ch);
        org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_async")).thenReturn(java.util.List.of(r));
        var primary=refundInboxEvent("evt_admit","charge.refunded","succeeded");
        var updated=refundInboxEvent("evt_new","refund.updated","succeeded");
        var sibling=refundInboxEvent("evt_other","charge.refund.updated","succeeded");
        var failure=refundInboxEvent("evt_failed","refund.failed","failed");
        boolean reversed=true;
        boolean review=java.util.Set.of("returned","charge_failure","late_success","late_dispute","concurrent_return").contains(scenario);
        switch(scenario){
            case "pending" -> {
                r.setStatus("pending");
                assertThrows(IllegalStateException.class,()->f.inbox().process(primary));
                assertEquals(40000,scalar("SELECT SUM(remaining_amount) FROM user_addon_grants"));
                assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_refund_adjustment'"));
                r.setStatus("succeeded");
                assertTrue(f.inbox().process(updated));
                makeInboxDue();assertEquals(1,f.inbox().retryDueEvents(10));
                assertTrue(f.inbox().process(sibling));
            }
            case "returned","charge_failure","late_success","late_dispute","wrong_customer","wrong_invoice","other_refund",
                    "inconsistent_amount","no_ledger","unrelated_grant","different_sku","partial_return","mixed",
                    "no_failure_receipt","concurrent_return" -> {
                assertTrue(f.inbox().process(primary));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=41 AND status='refunded'"));
                ch.setAmountRefunded(0L);ch.setRefunded(false);r.setStatus("failed");r.setFailureBalanceTransaction("txn_return");
                var update=refundInboxEvent("evt_returned","charge.refund.updated","failed");
                switch (scenario) {
                    case "wrong_customer" -> ch.setCustomer("cus_other");
                    case "wrong_invoice" -> ch.setInvoice("in_other");
                    case "other_refund" -> r.setId("re_other");
                    case "inconsistent_amount" -> r.setAmount(99L);
                    case "partial_return" -> ch.setAmountRefunded(50L);
                    case "no_failure_receipt" -> r.setFailureBalanceTransaction(null);
                    case "no_ledger" -> db.update("UPDATE quota_ledger SET source_id='unrelated' WHERE ledger_type='addon_refund_adjustment'");
                    case "unrelated_grant" -> db.update("UPDATE user_addon_grants SET stripe_payment_intent_id='pi_bad' WHERE source_order_id=41");
                    case "different_sku" -> db.update("UPDATE user_addon_grants SET addon_code='unrelated' WHERE source_order_id=41");
                    case "mixed" -> org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_async")).thenReturn(java.util.List.of(r,r));
                    default -> {}
                }
                if ("concurrent_return".equals(scenario)) {
                    var pool = Executors.newFixedThreadPool(2);
                    try {
                        var left=pool.submit(()->f.inbox().process(failure));
                        var right=pool.submit(()->f.inbox().process(update));
                        assertFalse(left.get(8,TimeUnit.SECONDS));assertFalse(right.get(8,TimeUnit.SECONDS));
                    } finally {pool.shutdownNow();}
                } else {
                    assertFalse(f.inbox().process("charge_failure".equals(scenario)?update:"late_success".equals(scenario)?updated:failure));
                }
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=41 AND status='"+(review?"review_required":"refunded")+"'"));
                assertFalse(f.inbox().process(primary));
                if (review) {
                    assertFalse(f.inbox().process(refundInboxEvent("evt_repeat","refund.failed","failed")));
                    if ("late_dispute".equals(scenario)) {
                        var won=oldFinancialEvent("charge.dispute.closed","\"id\":\"dp_test\",\"object\":\"dispute\",\"charge\":\"ch_async\",\"status\":\"won\",\"payment_intent\":\"pi_async\"");
                        assertFalse(f.inbox().process(won));
                    }
                    assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=41 AND status='review_required' AND failure_reason='checkout_refund_returned:re_async' AND stripe_payment_intent_id='pi_async' AND paid_at IS NOT NULL"));
                    tx.executeWithoutResult(status -> {
                        var service=org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
                        ReflectionTestUtils.setField(service,"rechargeOrderMapper",sessions.getMapper(RechargeOrderMapper.class));
                        var member=sessions.getMapper(UserSubscriptionMapper.class).selectByUserForUpdate("test_user");
                        var product=new com.studyagent.infra.entity.AddonPackageDefEntity();
                        product.setAddonCode("addon_detection_5");
                        var ex=assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                                () -> ReflectionTestUtils.invokeMethod(service,"reusableAddon",member,product,null));
                        assertEquals("PAYMENT_PROCESSING",ex.getCode());
                        product.setAddonCode("addon_assignment_3");
                        assertNull(ReflectionTestUtils.invokeMethod(service,"reusableAddon",member,product,null));
                    });
                }
            }
            case "failed_first","stale_success","canceled" -> {
                reversed=false;
                r.setStatus(scenario.equals("canceled")?"canceled":"failed");ch.setAmountRefunded(0L);ch.setRefunded(false);
                assertFalse(f.inbox().process(scenario.equals("canceled")?refundInboxEvent("evt_failed","refund.updated","canceled"):failure));
                if(scenario.equals("stale_success")) { r.setStatus("succeeded");ch.setRefunded(true);ch.setAmountRefunded(100L); }
                assertFalse(f.inbox().process(primary));assertFalse(f.inbox().process(updated));
            }
            case "previous_failure" -> {
                reversed=false;var other = new com.stripe.model.Refund();
                other.setId("re_old");other.setCharge("ch_async");other.setAmount(100L);other.setCurrency("sgd");
                other.setPaymentIntent("pi_async");other.setStatus("failed");
                org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_async")).thenReturn(java.util.List.of(r,other));
                assertFalse(f.inbox().process(primary));
            }
            case "legacy_failure","legacy_canceled","legacy_charge","legacy_other","legacy_bad","legacy_case" -> {
                boolean charge="legacy_charge".equals(scenario);
                String type=charge?"charge.refunded":"legacy_canceled".equals(scenario)?"refund.updated":"refund.failed";
                var payload=com.stripe.net.ApiResource.GSON.toJson(refundInboxEvent("evt_early",type,
                        charge?"succeeded":"legacy_canceled".equals(scenario)?"canceled":"failed"));
                if ("legacy_bad".equals(scenario)) payload="broken";
                if ("legacy_other".equals(scenario)) payload=payload.replace("re_async","re_else");
                if ("legacy_case".equals(scenario)) payload=payload.replace("re_async","re_Async");
                db.update("""
                        INSERT INTO stripe_webhook_events(event_id,event_type,object_id,status,attempt_count,payload_json)
                        VALUES ('evt_early',?,NULL,'review_required',1,?)
                        """,type,payload);
                reversed=java.util.Set.of("legacy_other","legacy_bad","legacy_case").contains(scenario);
                assertEquals(reversed,f.inbox().process(updated));
                assertEquals(reversed,f.inbox().process(primary));
            }
            case "processing_failure","received_canceled","processing_success","other_processing_failure" -> {
                var other = "other_processing_failure".equals(scenario);
                String incoming = "received_canceled".equals(scenario) ? "canceled" : "processing_success".equals(scenario) ? "succeeded" : "failed";
                var payload=com.stripe.net.ApiResource.GSON.toJson(refundInboxEvent("evt_early","charge.refund.updated",incoming));
                String id = other ? "re_other" : "re_async";
                db.update("""
                        INSERT INTO stripe_webhook_events(event_id,event_type,object_id,status,attempt_count,payload_json)
                        VALUES ('evt_early','charge.refund.updated',?,?,1,?)
                        """,id,"received_canceled".equals(scenario)?"received":"processing",payload.replace("re_async",id));
                reversed=other || "processing_success".equals(scenario);
                assertEquals(reversed,f.inbox().process(updated));
            }
            case "concurrent" -> concurrently(()->f.inbox().process(primary),()->f.inbox().process(sibling));
            case "different_order" -> {
                reversed=false;ch.setPaymentIntent("pi_unrelated");
                assertFalse(f.inbox().process(primary));
            }
            case "rollback" -> {
                db.execute("ALTER TABLE quota_ledger ADD CONSTRAINT fail_quota_9 CHECK (ledger_type <> 'addon_refund_adjustment')");
                try {
                    assertThrows(RuntimeException.class,()->f.inbox().process(primary));
                } finally {db.execute("ALTER TABLE quota_ledger DROP CHECK fail_quota_9");}
                assertEquals(40000,scalar("SELECT SUM(remaining_amount) FROM user_addon_grants"));
                assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                makeInboxDue();assertEquals(1,f.inbox().retryDueEvents(10));
            }
            case "stale_partial" -> {
                assertTrue(f.inbox().process(primary));
                ch.setAmountRefunded(50L);ch.setRefunded(false);r.setAmount(50L);
                assertTrue(f.inbox().process(refundInboxEvent("evt_stale","charge.refunded","succeeded")));
            }
            default -> {
                var first="charge_first".equals(scenario)?primary:updated;
                assertTrue(f.inbox().process(first));
                assertFalse(f.inbox().process(first));
                assertTrue(f.inbox().process(sibling));
            }
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE source_order_id=42 AND remaining_amount=20000 AND reversed_amount=0 AND status='active'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=42 AND status='completed'"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_grant'"));
        assertEquals(reversed?1:0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_refund_adjustment'"));
        assertEquals(reversed?20000:40000,scalar("SELECT SUM(remaining_amount) FROM user_addon_grants"));
        assertEquals(0,scalar("SELECT SUM(quota_debt_amount) FROM user_addon_grants"));
        assertEquals(reversed?20000:0,scalar("SELECT SUM(reversed_amount) FROM user_addon_grants"));
        assertEquals(reversed&&!review?1:0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded' AND id=41"));
    }

    private static void assertDualCashKeptNewMembership(String orderNo)throws Exception{
        try(var session=factory.openSession(true)){
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("sub_replacement",user.getStripeSubscriptionId());assertEquals("pro_monthly",user.getPlanCode());assertEquals(NOW.plusDays(28),user.getCurrentPeriodStart());assertEquals(NOW.plusDays(28).plusMonths(1),user.getCurrentPeriodEnd());assertNull(user.getPaymentRecoveryId());
            for(var quota:session.getMapper(UserAiQuotaMapper.class).selectList(null)){assertEquals(user.getCurrentPeriodStart(),quota.getPlanPeriodStart());assertEquals(user.getCurrentPeriodEnd(),quota.getPlanPeriodEnd());assertEquals(expectedPaidQuota(quota.getFeatureCode()),quota.getPlanBalance());}
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("CLOSING",root.getStatus());assertEquals("REPLACEMENT_PAID",root.getCloseReason());assertEquals("OPEN",root.getReviewState());
            assertTrue(java.util.Set.of("OLD_PAYMENT_AFTER_SWITCH_OR_CLOSE","OLD_PAYMENT_AFTER_REPLACEMENT").contains(root.getReviewReason()));
            assertEquals("PAID",session.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder(orderNo).getState());
        }
        assertPass(1,"superseded",NOW.plusDays(40));assertPass(2,"superseded",NOW.plusDays(41));
    }

    private static void assertUnpaidReplacementCreatedDoesNotGrant(PaymentFixture fixture,String orderNo)throws Exception{
        var subscription=new com.stripe.model.Subscription();subscription.setId("sub_replacement");subscription.setCustomer("cus_test");subscription.setStatus("incomplete");subscription.setMetadata(replacementMetadata(orderNo));
        var event=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_unpaid_replacement_created\",\"type\":\"customer.subscription.created\",\"data\":{\"object\":"+subscription.toJson()+"}}",com.stripe.model.Event.class);
        int reads=org.mockito.Mockito.mockingDetails(fixture.stripe()).getInvocations().size();assertTrue(fixture.service().tryProcessEvent(event));assertEquals(reads,org.mockito.Mockito.mockingDetails(fixture.stripe()).getInvocations().size());
        assertEquals(0,scalar("SELECT COUNT(*) FROM user_ai_quotas"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
        try(var session=factory.openSession(true)){
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("sub_test",user.getStripeSubscriptionId());assertEquals(1L,user.getPaymentRecoveryId());assertNull(user.getCurrentPeriodEnd());
            var replacement=session.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder(orderNo);assertEquals("CREATING",replacement.getState());assertEquals("sub_test",replacement.getActiveSubscriptionKey());assertNull(replacement.getNewSubscriptionId());assertNull(replacement.getCheckoutSessionId());
        }
        assertPass(1,"active",NOW.plusDays(40));assertPass(2,"pending",NOW.plusDays(41));
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"CAPTURE_FAILURE","NOTIFY_INTERNAL_FAILURE"})
    void externalFailurePublicationTimeoutCannotRollbackAPaymentCommittedDuringDispatch(String channel)throws Exception{
        var fixture=paymentFixture(false);var unpaid=unpaidSnapshot();var paid=paidSnapshot("in_test","hkd",18900,false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaid),false);
        var action=new com.studyagent.infra.entity.SubscriptionRecoveryActionEntity();action.setId(10L);action.setRecoveryId(1L);action.setActionKey("failure-channel-"+channel);action.setActionType(channel);action.setTargetId("in_test");action.setStatus("READY");action.setVersion(0);action.setScheduledAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(2));action.setNextRunAt(action.getScheduledAt());action.setPayloadJson("{\"amount_minor\":18900,\"currency\":\"hkd\",\"decline_code\":\"insufficient_funds\",\"event_type\":\"invoice.payment_failed\"}");
        try(var session=factory.openSession(true)){assertEquals(1,session.getMapper(SubscriptionRecoveryActionMapper.class).insert(action));}
        var analytics=org.mockito.Mockito.mock(com.studyagent.common.analytics.AnalyticsService.class);var internal=org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingRobotNotifyGateway.class);
        java.util.concurrent.atomic.AtomicInteger publications=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.stubbing.Answer<Void> publish=call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"),"Failure publication cannot require an existing paid order");publications.incrementAndGet();
            if("NOTIFY_INTERNAL_FAILURE".equals(channel)){var request=(com.studyagent.service.domain.billing.BillingPaymentFailedNotifyRequest)call.getArgument(0);assertEquals(18900,request.getPriceCents());assertEquals("hkd",request.getCurrency());assertEquals("in_test",request.getInvoiceId());}
            paymentReads(fixture.stripe(),java.util.Map.of("in_test",paid),false);assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));throw new IllegalStateException("TEST_EXTERNAL_PUBLICATION_TIMEOUT_AFTER_PAID_COMMIT");
        };
        if("CAPTURE_FAILURE".equals(channel)){org.mockito.Mockito.doAnswer(publish).when(analytics).capture(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyMap());org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"analytics",analytics);}
        else{
            @SuppressWarnings("unchecked") var provider=(org.springframework.beans.factory.ObjectProvider<com.studyagent.service.domain.billing.BillingRobotNotifyGateway>)org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(internal);org.springframework.test.util.ReflectionTestUtils.setField(fixture.service(),"internalNotifications",provider);
            org.mockito.Mockito.doAnswer(publish).when(internal).notifyPaymentFailed(org.mockito.ArgumentMatchers.any());
        }
        fixture.service().runDueAction(10L);fixture.service().runDueAction(10L);assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));assertEquals(1,publications.get());
        try(var session=factory.openSession(true)){
            var saved=session.getMapper(SubscriptionRecoveryActionMapper.class).selectById(10L);assertEquals("UNKNOWN",saved.getStatus());assertNotNull(saved.getFirstDispatchedAt());
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("PAID",root.getStatus());assertEquals("GRANTED",root.getGrantState());assertEquals("in_test",root.getEntitlementInvoiceId());assertEquals(NOW.plusDays(28).plusMonths(1),root.getEntitlementEndAt());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("pro_monthly",user.getPlanCode());assertEquals(root.getEntitlementEndAt(),user.getCurrentPeriodEnd());
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset' AND invoice_id='in_test'"));org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    private static void openReplacementWindow(Statement statement) throws SQLException {
        // Checkout expiry uses real time even when the Stripe fixture runs on a frozen clock.
        // Keep both clocks inside this test-only window. Other deadline tests retain the original cutoff.
        statement.executeUpdate("""
                UPDATE subscription_payment_recoveries SET protection_state='ACTIVE',
                    deadline_at=GREATEST(deadline_at,DATE_ADD(NOW(), INTERVAL 1 DAY)) WHERE id=1
                """);
    }

    private void prepareReplacement(PaymentFixture fixture,String orderNo)throws Exception{
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSnapshot()),false);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            openReplacementWindow(q);
            q.executeUpdate("UPDATE user_subscriptions SET stripe_schedule_id='sched_old',grace_end_at='2026-12-10 10:00:00' WHERE id=1");
            insertAction(q,1,"replacement-retry",4);
        }
        insertPass(1,"test_user","active",NOW.plusDays(40));insertPass(2,"test_user","pending",NOW.plusDays(41));
        insertAddon(1,"test_user","paused","addon",700,NOW.plusDays(40));insertAddon(2,"test_user","paused","addon",300,NOW.plusDays(27));
        var order=new com.studyagent.infra.entity.RechargeOrderEntity();order.setOrderNo(orderNo);order.setOrderType("subscription_replacement");order.setClerkUserId("test_user");order.setTargetPlanCode("pro_monthly");order.setCurrency("hkd");order.setPriceCents(18900);order.setQuotedAmountCents(18900);order.setStatus("pending");
        var expires=java.time.Instant.now().plusSeconds(1860);
        var params=com.stripe.param.checkout.SessionCreateParams.builder().setCustomer("cus_test").setMode(com.stripe.param.checkout.SessionCreateParams.Mode.SUBSCRIPTION).setCurrency("hkd").setExpiresAt(expires.getEpochSecond())
                .putAllMetadata(replacementMetadata(orderNo)).setSubscriptionData(com.stripe.param.checkout.SessionCreateParams.SubscriptionData.builder().putAllMetadata(replacementMetadata(orderNo)).build())
                .addLineItem(com.stripe.param.checkout.SessionCreateParams.LineItem.builder().setPrice("price_admit").setQuantity(1L).build()).build();
        fixture.service().reserveReplacement("test_user",1L,order,params,expires);
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE state='CREATING' AND active_subscription_key='sub_test' AND checkout_session_id IS NULL"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'"));
    }
    private static java.util.Map<String,String> replacementMetadata(String orderNo){return java.util.Map.of("order_no",orderNo,"purchase_type","subscription_replacement","recovery_id","1","clerk_user_id","test_user","old_subscription_id","sub_test");}
    private static SubscriptionRecoveryStripeGateway.Snapshot replacementPayment(String orderNo){
        var snapshot=paidSnapshot("in_replacement","hkd",18900,false);snapshot.invoice().setSubscription("sub_replacement");snapshot.invoice().setBillingReason("subscription_create");
        snapshot.subscription().setId("sub_replacement");snapshot.subscription().setStatus("active");snapshot.subscription().setPauseCollection(null);snapshot.subscription().setMetadata(replacementMetadata(orderNo));
        long start=NOW.plusDays(28).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond();long end=NOW.plusDays(28).plusMonths(1).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond();
        snapshot.subscription().setCurrentPeriodStart(start);snapshot.subscription().setCurrentPeriodEnd(end);snapshot.lines().get(0).setSubscription("sub_replacement");snapshot.lines().get(0).getPeriod().setStart(start);snapshot.lines().get(0).getPeriod().setEnd(end);return snapshot;
    }
    private static com.stripe.model.checkout.Session replacementSession(String orderNo){
        var session=new com.stripe.model.checkout.Session();session.setObject("checkout.session");session.setId("cs_replacement");session.setCustomer("cus_test");session.setSubscription("sub_replacement");session.setInvoice("in_replacement");session.setStatus("complete");session.setPaymentStatus("paid");session.setCurrency("hkd");session.setAmountTotal(18900L);session.setAmountSubtotal(18900L);session.setMetadata(replacementMetadata(orderNo));return session;
    }
    private static com.stripe.model.Event replacementCheckoutEvent(String orderNo){
        var session=replacementSession(orderNo);
        return com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_replacement_checkout\",\"type\":\"checkout.session.completed\",\"data\":{\"object\":"+session.toJson()+"}}",com.stripe.model.Event.class);
    }
    private void replacementReads(PaymentFixture fixture,SubscriptionRecoveryStripeGateway.Snapshot paid,boolean synchronize){
        String orderNo=paid.subscription().getMetadata().get("order_no");paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSnapshot(),"in_replacement",paid),false);
        var latch=new CountDownLatch(synchronize?2:0);
        org.mockito.Mockito.when(fixture.stripe().findCheckout("cus_test",orderNo)).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());latch.countDown();assertTrue(latch.await(5,TimeUnit.SECONDS));return replacementSession(orderNo);});
        org.mockito.Mockito.when(fixture.stripe().readCheckout("cs_replacement")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return replacementSession(orderNo);});
    }
    private static void assertReplacementGranted(String orderNo)throws Exception{
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM user_ai_quotas"));assertEquals(PLAN_FEATURE_COUNT + 2,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset' AND invoice_id='in_replacement' AND subscription_id='sub_replacement' AND source_id='in_replacement'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_expired' AND source_id='2'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND subscription_id='sub_replacement' AND idempotency_key='replacement:"+orderNo+":addons'"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='END_STUDY_PASS'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SHIFT_RENEWAL'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_replacement' AND payment_recovery_id IS NULL AND grace_end_at IS NULL AND stripe_schedule_id IS NULL"));
        try(var session=factory.openSession(true)){
            var replacement=session.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder(orderNo);assertEquals("PAID",replacement.getState());assertNull(replacement.getActiveSubscriptionKey());assertEquals("sub_replacement",replacement.getNewSubscriptionId());assertEquals("cs_replacement",replacement.getCheckoutSessionId());assertNotNull(replacement.getClosedAt());
            var order=session.getMapper(RechargeOrderMapper.class).selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.studyagent.infra.entity.RechargeOrderEntity>().eq(com.studyagent.infra.entity.RechargeOrderEntity::getOrderNo,orderNo));assertEquals("completed",order.getStatus());assertEquals("subscription_replacement",order.getOrderType());assertEquals("in_replacement",order.getStripeInvoiceId());assertEquals("sub_replacement",order.getStripeSubscriptionId());assertEquals("pi_in_replacement",order.getStripePaymentIntentId());assertEquals(NOW.plusDays(28),order.getPaidAt());assertEquals(18900,order.getPriceCents());
            var user=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");assertEquals("active",user.getStatus());assertEquals("pro_monthly",user.getPlanCode());assertEquals("pro",user.getTier());assertEquals(NOW.plusDays(28),user.getCurrentPeriodStart());assertEquals(NOW.plusDays(28).plusMonths(1),user.getCurrentPeriodEnd());assertEquals(user.getCurrentPeriodStart(),user.getQuotaPeriodStart());assertEquals(user.getCurrentPeriodEnd(),user.getQuotaPeriodEnd());
            for(var quota:session.getMapper(UserAiQuotaMapper.class).selectList(null)){assertEquals(user.getQuotaPeriodStart(),quota.getPlanPeriodStart());assertEquals(user.getQuotaPeriodEnd(),quota.getPlanPeriodEnd());assertEquals(expectedPaidQuota(quota.getFeatureCode()),quota.getPlanBalance());}
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("CLOSING",root.getStatus());assertEquals("REPLACEMENT_PAID",root.getCloseReason());assertNull(root.getEntitlementInvoiceId());
            var retry=session.getMapper(SubscriptionRecoveryActionMapper.class).selectByKey("replacement-retry");assertEquals("SKIPPED",retry.getStatus());assertEquals("SWITCHED",retry.getSkipReason());
        }
        assertPass(1,"superseded",NOW.plusDays(40));assertPass(2,"superseded",NOW.plusDays(41));
        assertAddon(1,"active",700,NOW.plusDays(40),null,1);assertAddon(2,"expired",300,NOW.plusDays(27),null,1);
    }
    @Test void concurrentReplacementReservationsCreateOnlyOneCheckoutAndCoverTheRetrySlot() throws Exception {
        var fixture=paymentFixture(false);var unpaid=unpaidSnapshot();paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaid),true);
        ((PaymentRecoveryProperties)org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(),"config")).setAutomaticPayEnabled(true);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){openReplacementWindow(q);insertAction(q,1,"retry-at-d28",4);q.executeUpdate("UPDATE subscription_payment_recovery_actions SET scheduled_at='2026-12-09 10:00:00',next_run_at='2026-12-09 10:00:00' WHERE id=1");}
        ExecutorService pool=Executors.newFixedThreadPool(2);
        try{
            Callable<Boolean> first=()->reserveOne(fixture.service(),"replacement_a");Callable<Boolean> second=()->reserveOne(fixture.service(),"replacement_b");var a=pool.submit(first);var b=pool.submit(second);assertNotEquals(a.get(10,TimeUnit.SECONDS),b.get(10,TimeUnit.SECONDS));
        }finally{pool.shutdownNow();}
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE active_subscription_key='sub_test'"));assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'"));
        fixture.service().runDueAction(1L);
        try(var session=factory.openSession(true)){var retry=session.getMapper(SubscriptionRecoveryActionMapper.class).selectById(1L);assertEquals("SKIPPED",retry.getStatus());assertEquals("SKIPPED_REPLACEMENT",retry.getSkipReason());}
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void anUnknownOrDispatchedRetryBlocksReplacementBeforeAnyOrderIsInserted() throws Exception {
        var fixture=paymentFixture(false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSnapshot()),false);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){openReplacementWindow(q);insertAction(q,1,"inflight-retry",4);q.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='DISPATCHING',lease_token='worker-pay',lease_until=NOW()+INTERVAL 2 MINUTE WHERE id=1");}
        assertFalse(reserveOne(fixture.service(),"must_not_reserve"));assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements"));assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'"));org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"SUCCEEDED","UNKNOWN"})
    void apiAndWorkerCompeteForOneFrozenCheckoutAndRestartReadsUnknownBeforeAnyRepeatWrite(String receipt) throws Exception {
        var fixture=paymentFixture(false);String orderNo="restart_checkout_"+receipt;prepareReplacement(fixture,orderNo);
        var sql=new org.mybatis.spring.SqlSessionTemplate(factory);var mapper=sql.getMapper(SubscriptionRecoveryActionMapper.class);
        var persisted=mapper.selectByRecovery(1L).stream().filter(a->"CREATE_CHECKOUT".equals(a.getActionType())).findFirst().orElseThrow();
        String frozen=persisted.getPayloadJson(),key=persisted.getProviderIdempotencyKey();
        var params=SubscriptionRecoveryStripeGateway.thaw(frozen);
        var catalog=(SubscriptionPlanMapper)org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(),"plans");org.mockito.Mockito.clearInvocations(catalog);
        var session=replacementSession(orderNo);session.setMode("subscription");session.setStatus("open");session.setPaymentStatus("unpaid");session.setSubscription((String)null);session.setInvoice((String)null);
        session.setExpiresAt(((Number)params.get("expires_at")).longValue());
        var price=new com.stripe.model.Price();price.setId("price_admit");var line=new com.stripe.model.LineItem();line.setPrice(price);line.setQuantity(1L);
        var lines=new com.stripe.model.LineItemCollection();lines.setData(java.util.List.of(line));lines.setHasMore(false);session.setLineItems(lines);
        org.mockito.Mockito.when(fixture.stripe().findCheckout("cus_test",orderNo)).thenReturn(session);
        org.mockito.Mockito.when(fixture.stripe().readCheckout("cs_replacement")).thenReturn(session);
        // A fresh service instance shares only persisted SQL state and collaborators, not action memory.
        var restarted=restart(fixture.service());assertNotSame(fixture.service(),restarted);
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            var dispatched=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);
            assertEquals("CREATE_CHECKOUT",dispatched.getActionType());assertEquals(key,dispatched.getProviderIdempotencyKey());assertEquals(frozen,dispatched.getPayloadJson());
            var before=mapper.selectById(persisted.getId());assertEquals("DISPATCHING",before.getStatus());assertNotNull(before.getLeaseToken());assertNotNull(before.getFirstDispatchedAt());assertEquals(frozen,before.getPayloadJson());
            calls.incrementAndGet();return new SubscriptionRecoveryStripeGateway.WriteResult(receipt,"req_create_once",null,"SUCCEEDED".equals(receipt)?session:null);
        });
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSnapshot()),true);
        concurrently(()->{fixture.service().runDueAction(persisted.getId());return true;},()->{restarted.runDueAction(persisted.getId());return true;});
        assertEquals(1,calls.get());
        if("UNKNOWN".equals(receipt)){
            assertEquals("UNKNOWN",mapper.selectById(persisted.getId()).getStatus(),"Both candidates read READY before the dispatch barrier; neither may already reconcile UNKNOWN");
            // The ordinary replacement poll may already discover its Session, but the action and order remain unresolved.
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_session_id IS NULL"));
            org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).readCheckout("cs_replacement");
        }
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSnapshot()),false);
        // Restart after an uncertain response must find the owned Session and verify its frozen line.
        restart(fixture.service()).runDueAction(persisted.getId());fixture.service().runDueAction(persisted.getId());
        var completed=mapper.selectById(persisted.getId());assertEquals("SUCCEEDED",completed.getStatus());assertEquals(frozen,completed.getPayloadJson());assertEquals(key,completed.getProviderIdempotencyKey());
        var replacement=sql.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder(orderNo);assertEquals("OPEN",replacement.getState());assertEquals("cs_replacement",replacement.getCheckoutSessionId());assertEquals("sub_test",replacement.getActiveSubscriptionKey());assertEquals(frozen,replacement.getQuoteSnapshot());
        var order=sql.getMapper(RechargeOrderMapper.class).selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.studyagent.infra.entity.RechargeOrderEntity>().eq(com.studyagent.infra.entity.RechargeOrderEntity::getOrderNo,orderNo));
        assertEquals("pending",order.getStatus());assertEquals(18900,order.getQuotedAmountCents());assertEquals(18900,order.getPriceCents());assertEquals("cs_replacement",order.getStripeSessionId());
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));assertEquals(1,calls.get());org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.times(1)).execute(org.mockito.ArgumentMatchers.any());
        org.mockito.Mockito.verifyNoInteractions(catalog);
    }
    @Test void anOlderUnknownCardUpdateCanSettleWhileTheNewSelectionSynchronizesWithoutImmediatePayment() throws Exception {
        var fixture=paymentFixture(false);var snapshot=unpaidSnapshot();snapshot.subscription().setDefaultPaymentMethod("pm_previous");snapshot.invoice().setDefaultPaymentMethod("pm_previous");
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        var customer=new com.stripe.model.Customer();customer.setId("cus_test");var settings=new com.stripe.model.Customer.InvoiceSettings();settings.setDefaultPaymentMethod("pm_new");customer.setInvoiceSettings(settings);
        org.mockito.Mockito.when(fixture.stripe().readCustomer("cus_test")).thenReturn(customer);
        var method=new com.stripe.model.PaymentMethod();method.setId("pm_new");method.setCustomer("cus_test");org.mockito.Mockito.when(fixture.stripe().readPaymentMethod("pm_new")).thenReturn(method);
        var sql=new org.mybatis.spring.SqlSessionTemplate(factory);var mapper=sql.getMapper(SubscriptionRecoveryActionMapper.class);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){q.executeUpdate("UPDATE subscription_payment_recoveries SET protection_state='ACTIVE' WHERE id=1");insertAction(q,1,"fixed-d28-card",4);q.executeUpdate("UPDATE subscription_payment_recovery_actions SET scheduled_at='2026-12-09 10:00:00',next_run_at='2026-12-09 10:00:00' WHERE id=1");}
        var old=new com.studyagent.infra.entity.SubscriptionRecoveryActionEntity();old.setRecoveryId(1L);old.setActionType("UPDATE_METHOD");old.setActionKey("recovery:1:method:subscription:pm_previous");old.setProviderIdempotencyKey(old.getActionKey());old.setTargetId("sub_test");old.setStatus("UNKNOWN");old.setPayloadJson("{\"resource\":\"subscription\",\"default_payment_method\":\"pm_previous\"}");old.setFirstDispatchedAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(10));old.setNextRunAt(com.studyagent.common.datetime.DateTimeFormats.now().minusSeconds(1));old.setScheduledAt(old.getNextRunAt());old.setVersion(0);mapper.insert(old);
        String originalPayload=mapper.selectById(old.getId()).getPayloadJson(),originalKey=old.getProviderIdempotencyKey();
        ((PaymentRecoveryProperties)org.springframework.test.util.ReflectionTestUtils.getField(fixture.service(),"config")).setAutomaticPayEnabled(true);
        fixture.service().reconcile(1L);
        var updates=mapper.selectByRecovery(1L).stream().filter(a->"UPDATE_METHOD".equals(a.getActionType())&&"READY".equals(a.getStatus())).toList();assertEquals(2,updates.size());
        long subscriptionUpdate=updates.stream().filter(a->"sub_test".equals(a.getTargetId())).findFirst().orElseThrow().getId();
        long invoiceUpdate=updates.stream().filter(a->"in_test".equals(a.getTargetId())).findFirst().orElseThrow().getId();
        fixture.service().runDueAction(subscriptionUpdate);fixture.service().runDueAction(1L);
        assertEquals("READY",mapper.selectById(subscriptionUpdate).getStatus());assertEquals("READY",mapper.selectById(1L).getStatus());org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
        var writes=new java.util.concurrent.CopyOnWriteArrayList<String>();
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());var action=(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);
            assertEquals("UPDATE_METHOD",action.getActionType());assertEquals("pm_new",SubscriptionRecoveryStripeGateway.thaw(action.getPayloadJson()).get("default_payment_method"));assertEquals("DISPATCHING",mapper.selectById(action.getId()).getStatus());writes.add(action.getTargetId());return new SubscriptionRecoveryStripeGateway.WriteResult("SUCCEEDED","req_method_"+action.getTargetId(),null,null);
        });
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),true);
        concurrently(()->{fixture.service().runDueAction(old.getId());return true;},()->{restart(fixture.service()).runDueAction(subscriptionUpdate);return true;});
        assertEquals("SUCCEEDED",mapper.selectById(old.getId()).getStatus());assertEquals(originalPayload,mapper.selectById(old.getId()).getPayloadJson());assertEquals(originalKey,mapper.selectById(old.getId()).getProviderIdempotencyKey());
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        fixture.service().runDueAction(subscriptionUpdate);snapshot.subscription().setDefaultPaymentMethod("pm_new");
        fixture.service().runDueAction(1L);assertEquals("READY",mapper.selectById(1L).getStatus(),"Invoice synchronization must still block the fixed retry");
        fixture.service().runDueAction(invoiceUpdate);snapshot.invoice().setDefaultPaymentMethod("pm_new");
        restart(fixture.service()).runDueAction(old.getId());fixture.service().reconcile(1L);
        assertEquals(java.util.List.of("in_test","sub_test"),writes.stream().sorted().toList());assertEquals("pm_new",customer.getInvoiceSettings().getDefaultPaymentMethod());assertEquals("pm_new",snapshot.subscription().getDefaultPaymentMethod());assertEquals("pm_new",snapshot.invoice().getDefaultPaymentMethod());
        assertEquals(3,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='UPDATE_METHOD' AND status='SUCCEEDED'"));assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY' AND status='READY' AND scheduled_at='2026-12-09 10:00:00'"));assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
    }
    private static SubscriptionPaymentRecoveryService restart(SubscriptionPaymentRecoveryService original){
        var sql=new org.mybatis.spring.SqlSessionTemplate(factory);
        var service=new SubscriptionPaymentRecoveryService(sql.getMapper(UserSubscriptionMapper.class),sql.getMapper(SubscriptionPaymentRecoveryMapper.class),sql.getMapper(SubscriptionRecoveryActionMapper.class),sql.getMapper(SubscriptionRecoveryReplacementMapper.class),
                (SubscriptionPlanMapper)org.springframework.test.util.ReflectionTestUtils.getField(original,"plans"),sql.getMapper(RechargeOrderMapper.class),
                (SubscriptionRecoveryStripeGateway)org.springframework.test.util.ReflectionTestUtils.getField(original,"stripe"),(PaymentRecoveryProperties)org.springframework.test.util.ReflectionTestUtils.getField(original,"config"),
                (com.studyagent.service.domain.billing.PaymentRecoveryAccessService)org.springframework.test.util.ReflectionTestUtils.getField(original,"access"),new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        for(String field:java.util.List.of("passes","quotaProvider","zonePricing","analytics","internalNotifications","emailSender","frontendUrl","contractMutations"))org.springframework.test.util.ReflectionTestUtils.setField(service,field,org.springframework.test.util.ReflectionTestUtils.getField(original,field));
        return service;
    }
    private static SubscriptionRecoveryStripeGateway.Snapshot unpaidSnapshot(){
        var snapshot=paidSnapshot("in_test","hkd",18900,false);snapshot.invoice().setStatus("open");snapshot.invoice().setAmountPaid(0L);snapshot.invoice().setAmountRemaining(18900L);snapshot.paymentIntent().setStatus("requires_payment_method");snapshot.paymentIntent().setAmountReceived(0L);var error=new com.stripe.model.StripeError();error.setDeclineCode("insufficient_funds");snapshot.paymentIntent().setLastPaymentError(error);snapshot.invoice().getStatusTransitions().setPaidAt(null);snapshot.charge().setStatus("failed");snapshot.charge().setPaid(false);snapshot.charge().setCaptured(false);snapshot.charge().setAmountCaptured(0L);return snapshot;
    }
    private static boolean reserveOne(SubscriptionPaymentRecoveryService service,String orderNo){
        var order=new com.studyagent.infra.entity.RechargeOrderEntity();order.setOrderNo(orderNo);order.setOrderType("subscription_replacement");order.setClerkUserId("test_user");order.setTargetPlanCode("pro_monthly");order.setCurrency("hkd");order.setPriceCents(18900);order.setStatus("pending");
        var params=com.stripe.param.checkout.SessionCreateParams.builder().setCustomer("cus_test").setMode(com.stripe.param.checkout.SessionCreateParams.Mode.SUBSCRIPTION).setCurrency("hkd").putMetadata("order_no",orderNo).build();
        try{service.reserveReplacement("test_user",1L,order,params,java.time.Instant.now().plusSeconds(1860));return true;}
        catch(com.studyagent.service.domain.billing.BillingDomainException pending){assertEquals("PAYMENT_PROCESSING",pending.getCode());return false;}
    }
    private record PaymentFixture(SubscriptionPaymentRecoveryService service,SubscriptionRecoveryStripeGateway stripe,com.studyagent.service.domain.quota.AddonGrantService addons,com.studyagent.service.domain.billing.BillingQuotaGateway quota){}
    private PaymentFixture paymentFixture(boolean annual)throws Exception{
        var sessions=new org.mybatis.spring.SqlSessionTemplate(factory);var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);var plan=new com.studyagent.infra.entity.SubscriptionPlanEntity();
        plan.setPlanCode(annual?"pro_yearly":"pro_monthly");plan.setTier("pro");plan.setBillingInterval(annual?"year":"month");plan.setAssignmentQuota(12L);plan.setDetectionQuota(20000L);plan.setHumanizerQuota(10000L);
        var plans=org.mockito.Mockito.mock(SubscriptionPlanMapper.class);org.mockito.Mockito.when(plans.selectList(org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(java.util.List.of(plan));org.mockito.Mockito.when(plans.selectOne(org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class))).thenReturn(plan);
        var quotaService=new com.studyagent.infra.service.PlanQuotaServiceImpl(plans,org.mockito.Mockito.mock(AiFeatureDefsMapper.class),sessions.getMapper(UserAiQuotaMapper.class),sessions.getMapper(QuotaLedgerMapper.class),sessions.getMapper(UserSubscriptionMapper.class));
        // resumeEligible does not consult the catalog. All grant/user/ledger access is real SQL.
        assertNull(com.stripe.Stripe.apiKey,"Local DB IT must not initialize Stripe SDK credentials");
        var addons=org.mockito.Mockito.spy(new com.studyagent.infra.service.AddonGrantServiceImpl(
                org.mockito.Mockito.mock(AddonPackageDefMapper.class),sessions.getMapper(UserAddonGrantMapper.class),
                sessions.getMapper(QuotaLedgerMapper.class),sessions.getMapper(UserSubscriptionMapper.class)));
        var quota=new BillingQuotaGatewayImpl(quotaService,addons);
        var service=new SubscriptionPaymentRecoveryService(sessions.getMapper(UserSubscriptionMapper.class),sessions.getMapper(SubscriptionPaymentRecoveryMapper.class),sessions.getMapper(SubscriptionRecoveryActionMapper.class),sessions.getMapper(SubscriptionRecoveryReplacementMapper.class),plans,sessions.getMapper(RechargeOrderMapper.class),stripe,new PaymentRecoveryProperties(),org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class),new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        org.springframework.test.util.ReflectionTestUtils.setField(service,"passes",sessions.getMapper(StudyPassMapper.class));
        ReflectionTestUtils.setField(service,"upgradeEvents",sessions.getMapper(StripeWebhookEventMapper.class));
        var provider=org.mockito.Mockito.mock(org.springframework.beans.factory.ObjectProvider.class);org.mockito.Mockito.when(provider.getIfAvailable()).thenReturn(quota);org.springframework.test.util.ReflectionTestUtils.setField(service,"quotaProvider",provider);
        var snapshot=paidSnapshot("in_test",annual?"usd":"hkd",annual?38388:18900,annual);
        var admission=new java.util.LinkedHashMap<String,Object>();admission.put("sourceKey",annual?"pro_trial_to_yearly":"pro_trial_to_monthly");admission.put("cancelMode","RENEW");admission.put("contractHash",RecoveryContractClassifier.classify(snapshot.subscription(),null,true,"price_admit",1L).contractHash());
        var saved=new java.util.LinkedHashMap<String,Object>();saved.put("price_id","price_admit");saved.put("quantity",1);saved.put("subscription_item_id","si_admit");saved.put("recovery_admission",admission);
        try(var session=factory.openSession(true)){
            var roots=session.getMapper(SubscriptionPaymentRecoveryMapper.class);var r=roots.selectById(1L);r.setPlanCode(plan.getPlanCode());r.setCurrency(annual?"usd":"hkd");r.setBillingInterval(annual?"year":"month");r.setFirstFailedAt(NOW);r.setDeadlineAt(NOW.plusDays(30));r.setAmountDueMinor(annual?38388L:18900L);r.setAmountRemainingMinor(r.getAmountDueMinor());r.setContractSnapshot(new com.google.gson.Gson().toJson(saved));roots.updateById(r);
            var users=session.getMapper(UserSubscriptionMapper.class);var u=users.selectByUser("test_user");u.setStripeCustomerId("cus_test");u.setStripeSubscriptionId("sub_test");u.setPaymentRecoveryId(1L);u.setPlanCode(annual?"pro_trial_to_yearly":"pro_trial_to_monthly");u.setTier("pro");u.setStatus("past_due");users.updateById(u);
        }
        return new PaymentFixture(service,stripe,addons,quota);
    }
    private static org.mockito.MockedStatic<com.studyagent.common.datetime.DateTimeFormats> addonBusinessClock(){
        // Deterministic local processing time at the supplied paid_at; no Stripe Test Clock reads.
        var clock=org.mockito.Mockito.mockStatic(com.studyagent.common.datetime.DateTimeFormats.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        clock.when(com.studyagent.common.datetime.DateTimeFormats::now).thenReturn(NOW.plusDays(28));
        return clock;
    }
    private static void insertPass(long id,String user,String status,LocalDateTime expires){
        try(var session=factory.openSession(true)){
            var pass=new com.studyagent.infra.entity.StudyPassEntity();pass.setId(id);pass.setClerkUserId(user);
            pass.setPassCode("study_pass_subscription_30d");pass.setStatus(status);pass.setStartedAt(NOW.minusDays(3));pass.setExpiresAt(expires);
            pass.setStripeSubscriptionId("sub_pass_"+id);pass.setStripeCheckoutSessionId("cs_pass_"+id);pass.setStripePaymentIntentId("pi_pass_"+id);
            pass.setStripePriceId("price_pass");pass.setPurchaseKey("pass_purchase_"+id);pass.setCancelAtPeriodEnd(false);
            pass.setRenewalPriceCents(99);pass.setRenewalCurrency("usd");pass.setBillingIntervalDays(30);pass.setLastPaidInvoiceId("in_pass_original_"+id);
            pass.setPricingZone("US");pass.setPriceVersion("v1");pass.setPricingCountry("US");pass.setCreatedAt(NOW.minusDays(3));pass.setUpdatedAt(NOW);
            assertEquals(1,session.getMapper(StudyPassMapper.class).insert(pass));
        }
    }
    private static void assertPass(long id,String status,LocalDateTime expires){
        try(var session=factory.openSession(true)){
            var pass=session.getMapper(StudyPassMapper.class).selectById(id);assertNotNull(pass);assertEquals(status,pass.getStatus());
            assertEquals(expires,pass.getExpiresAt(),"Pass supersession must preserve the original expiry");assertEquals(NOW.minusDays(3),pass.getStartedAt());
            assertEquals("sub_pass_"+id,pass.getStripeSubscriptionId());assertEquals("cs_pass_"+id,pass.getStripeCheckoutSessionId());
            assertEquals("pi_pass_"+id,pass.getStripePaymentIntentId());assertEquals("in_pass_original_"+id,pass.getLastPaidInvoiceId());
            assertEquals("pass_purchase_"+id,pass.getPurchaseKey());assertEquals("price_pass",pass.getStripePriceId());
            assertEquals("US",pass.getPricingZone());assertEquals("v1",pass.getPriceVersion());assertEquals("US",pass.getPricingCountry());
            assertEquals(99,pass.getRenewalPriceCents());assertEquals("usd",pass.getRenewalCurrency());assertEquals(30,pass.getBillingIntervalDays());
        }
    }
    private static void insertAddon(long id,String user,String status,String type,long remaining,LocalDateTime expires)throws Exception{
        try(var session=factory.openSession(true)){
            var grant=new com.studyagent.infra.entity.UserAddonGrantEntity();
            grant.setId(id);grant.setClerkUserId(user);grant.setFeatureCode("ai_detection");grant.setGrantType(type);
            grant.setAddonCode("detection_addon");grant.setStatus(status);grant.setInitialAmount(1000L);grant.setRemainingAmount(remaining);
            grant.setPurchasedAt(NOW.minusDays(20));grant.setExpiresAt(expires);grant.setPausedAt(NOW);grant.setVersion(0);
            grant.setCreatedAt(NOW.minusDays(20));grant.setUpdatedAt(NOW);
            session.getMapper(UserAddonGrantMapper.class).insert(grant);
        }
    }
    private static void assertAddon(long id,String status,long remaining,LocalDateTime expires,LocalDateTime paused,int version){
        try(var session=factory.openSession(true)){
            var grant=session.getMapper(UserAddonGrantMapper.class).selectById(id);assertNotNull(grant);
            assertEquals(status,grant.getStatus(),"status for grant "+id);assertEquals(remaining,grant.getRemainingAmount());
            assertEquals(expires,grant.getExpiresAt(),"Original expiration must be preserved for grant "+id);
            assertEquals(paused,grant.getPausedAt());assertEquals(version,grant.getVersion());
            assertEquals(1000L,grant.getInitialAmount());assertEquals(NOW.minusDays(20),grant.getPurchasedAt());
        }
    }
    private static SubscriptionRecoveryStripeGateway.Snapshot paidSnapshot(String invoiceId,String currency,long amount,boolean annual){
        var original=admissionSnapshot();var invoice=original.invoice();invoice.setId(invoiceId);invoice.setCustomer("cus_test");invoice.setSubscription("sub_test");invoice.setCurrency(currency);invoice.setAmountDue(amount);invoice.setAmountPaid(amount);invoice.setAmountRemaining(0L);invoice.setStatus("paid");invoice.setPaymentIntent("pi_"+invoiceId);invoice.setPaidOutOfBand(false);
        var transition=new com.stripe.model.Invoice.StatusTransitions();transition.setPaidAt(NOW.plusDays(28).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond());invoice.setStatusTransitions(transition);
        var sub=original.subscription();sub.setId("sub_test");sub.setCustomer("cus_test");sub.setCurrency(currency);
        var line=original.lines().get(0);line.setSubscription("sub_test");line.setCurrency(currency);line.getPrice().setCurrency(currency);line.getPrice().setUnitAmount(amount);line.getPrice().getRecurring().setInterval(annual?"year":"month");
        var pi=original.paymentIntent();pi.setId(invoice.getPaymentIntent());pi.setStatus("succeeded");pi.setCustomer("cus_test");pi.setCurrency(currency);pi.setAmountReceived(amount);pi.setLatestCharge("ch_"+invoiceId);pi.setLastPaymentError(null);
        var ch=original.charge();ch.setId(pi.getLatestCharge());ch.setCustomer("cus_test");ch.setInvoice(invoiceId);ch.setPaymentIntent(pi.getId());ch.setCurrency(currency);ch.setAmount(amount);ch.setAmountCaptured(amount);ch.setAmountRefunded(0L);ch.setPaid(true);ch.setCaptured(true);ch.setStatus("succeeded");ch.setRefunded(false);ch.setDisputed(false);
        return new SubscriptionRecoveryStripeGateway.Snapshot(invoice,sub,null,original.lines(),pi,ch,NOW.plusDays(28).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant());
    }
    private void insertPaidChild()throws Exception{
        try(var session=factory.openSession(true)){var mapper=session.getMapper(SubscriptionPaymentRecoveryMapper.class);var original=mapper.selectById(1L);original.setId(2L);original.setOwnerRecoveryId(1L);original.setStripeInvoiceId("in_child");original.setVersion(0);mapper.insert(original);}
    }
    private void paymentReads(SubscriptionRecoveryStripeGateway stripe,java.util.Map<String,SubscriptionRecoveryStripeGateway.Snapshot> payments,boolean synchronize){
        var latch=new CountDownLatch(synchronize?2:0);var reads=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(stripe.readInvoice(org.mockito.ArgumentMatchers.anyString())).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive(),"No remote read may run in the grant transaction");if(synchronize && reads.incrementAndGet()<=2){latch.countDown();assertTrue(latch.await(5,TimeUnit.SECONDS));}return payments.get(call.getArgument(0));});
        org.mockito.Mockito.when(stripe.listInvoices("sub_test")).thenAnswer(call->{assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());return payments.values().stream().map(SubscriptionRecoveryStripeGateway.Snapshot::invoice).toList();});
    }
    private static com.stripe.model.Event paidEvent(String invoice){return com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_paid_"+invoice+"\",\"type\":\"invoice.paid\",\"data\":{\"object\":{\"id\":\""+invoice+"\",\"object\":\"invoice\",\"subscription\":\"sub_test\"}}}",com.stripe.model.Event.class);}
    private static void concurrently(Callable<Boolean> first,Callable<Boolean> second)throws Exception{ExecutorService pool=Executors.newFixedThreadPool(2);try{var a=pool.submit(first);var b=pool.submit(second);assertTrue(a.get(10,TimeUnit.SECONDS));assertTrue(b.get(10,TimeUnit.SECONDS));}finally{pool.shutdownNow();}}
    private static long scalar(String sql)throws Exception{try(Connection c=ds.getConnection();Statement q=c.createStatement();ResultSet r=q.executeQuery(sql)){assertTrue(r.next());return r.getLong(1);}}
    // These fixtures wire the five SQL quota features. Simulation Lab has a separate ledger.
    private static final int PLAN_FEATURE_COUNT = 5;
    private static long expectedPaidQuota(String feature) {
        return switch (feature) {
            case "task_create" -> 12L;
            case "ai_detection" -> 20000L;
            case "humanizer" -> 10000L;
            case "note_infographic", "exam_prep_infographic" -> 0L;
            default -> throw new AssertionError("Unexpected paid quota feature: " + feature);
        };
    }
    private static void assertGranted(String source,int orderCount,int anchorCount,boolean annual)throws Exception{
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND source_type='subscription' AND source_id='sub_test' AND subscription_id='sub_test' AND idempotency_key='recovery:"+source+":addons'"));
        assertEquals(orderCount,scalar("SELECT COUNT(*) FROM recharge_orders"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset'"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='"+source+"'"));assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM user_ai_quotas"));assertEquals(anchorCount,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SHIFT_RENEWAL'"));
        try(var session=factory.openSession(true)){
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);assertEquals("PAID",root.getStatus());assertEquals("GRANTED",root.getGrantState());assertEquals(source,root.getEntitlementInvoiceId());assertEquals(NOW.plusDays(28),root.getEntitlementStartAt());assertEquals(annual?NOW.plusDays(28).plusYears(1):NOW.plusDays(28).plusMonths(1),root.getEntitlementEndAt());assertEquals(NOW.plusDays(28).plusMonths(1),root.getQuotaPeriodEndAt());
            var member=session.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");
            assertEquals("Asia/Shanghai",member.getCurrentPeriodTimeZone());assertEquals("Asia/Shanghai",member.getQuotaPeriodTimeZone());
            for(var anchor:session.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(1L))if("SHIFT_RENEWAL".equals(anchor.getActionType())){
                var payload=SubscriptionRecoveryStripeGateway.thaw(anchor.getPayloadJson());assertEquals(source,((java.util.Map<?,?>)payload.get("metadata")).get("payment_recovery_invoice_id"));assertEquals(root.getEntitlementEndAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond(),((Number)payload.get("trial_end")).longValue());
            }
            var order=session.getMapper(RechargeOrderMapper.class).selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.studyagent.infra.entity.RechargeOrderEntity>().eq(com.studyagent.infra.entity.RechargeOrderEntity::getStripeInvoiceId,source));assertNotNull(order);assertEquals("sub_test",order.getStripeSubscriptionId());assertEquals("completed",order.getStatus());
            var quotas=session.getMapper(UserAiQuotaMapper.class).selectList(null);for(var q:quotas){assertEquals(root.getQuotaPeriodEndAt(),q.getPlanPeriodEnd());assertEquals(expectedPaidQuota(q.getFeatureCode()),q.getPlanBalance());}
        }
    }
    @Test void invoiceAndRetrySlotAreUnique() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()) {
            assertThrows(SQLException.class,()->s.executeUpdate("INSERT INTO subscription_payment_recoveries SELECT 2,clerk_user_id,stripe_livemode,stripe_customer_id,stripe_subscription_id,stripe_invoice_id,owner_recovery_id,stripe_invoice_status,entitlement_invoice_id,plan_code,display_tier,billing_interval,interval_count,contract_snapshot,currency,amount_due_minor,amount_paid_minor,amount_remaining_minor,first_failed_at,deadline_at,status,latest_decline_code,latest_advice_code,failure_evidence,last_stripe_event_created_at,last_stripe_event_id,protection_state,paid_at,payment_evidence,entitlement_start_at,entitlement_end_at,quota_period_end_at,grant_state,anchor_sync_state,technical_invoice_ids,close_reason,refunded_amount_minor,refund_state,dispute_state,last_dispute_id,account_closed_at,review_state,review_reason,review_assignee,review_entered_at,review_due_at,review_last_progress_at,review_next_followup_at,next_reconcile_at,version,created_at,updated_at FROM subscription_payment_recoveries WHERE id=1"));
            insertAction(s,1,"retry-1",1);
            assertThrows(SQLException.class,()->insertAction(s,2,"other-key",1));
            assertThrows(SQLException.class,()->insertAction(s,3,"retry-1",2));
        }
    }
    @Test void activeReplacementOnlyReleasesAfterConfirmedTermination() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()) {
            insertReplacement(s,1,"order1");
            assertThrows(SQLException.class,()->insertReplacement(s,2,"order2"));
            s.executeUpdate("UPDATE subscription_payment_recovery_replacements SET state='EXPIRED',active_subscription_key=NULL,closed_at=NOW(3) WHERE id=1");
            insertReplacement(s,2,"order2");
        }
    }
    @Test void twoRealConnectionsCanOnlyClaimOnceAndStaleWorkerCannotComplete() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){insertAction(s,1,"retry-1",1);}
        ExecutorService pool=Executors.newFixedThreadPool(2);
        CountDownLatch ready=new CountDownLatch(2),go=new CountDownLatch(1);
        Callable<Integer> claim=()->{try(var session=factory.openSession(true)){
            ready.countDown(); assertTrue(go.await(5,TimeUnit.SECONDS));
            return session.getMapper(SubscriptionRecoveryActionMapper.class).claim(1,0,Thread.currentThread().getName(),NOW.plusSeconds(120),NOW);
        }};
        try {
            Future<Integer>a=pool.submit(claim),b=pool.submit(claim);assertTrue(ready.await(5,TimeUnit.SECONDS));go.countDown();
            assertEquals(1,a.get(5,TimeUnit.SECONDS)+b.get(5,TimeUnit.SECONDS));
            try(var session=factory.openSession(true)) {
                var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);
                assertEquals(0,mapper.complete(1,1,"lost-lease","SUCCEEDED","{}",NOW));
                var action=mapper.selectByKey("retry-1");
                assertEquals(1,mapper.complete(1,action.getVersion(),action.getLeaseToken(),"UNKNOWN","{}",NOW));
                assertEquals(0,mapper.claim(1,2,"new-worker",NOW.plusSeconds(120),NOW));
            }
        } finally {pool.shutdownNow();}
    }
    @Test void contractMutationReservationSurvivesUnknownResultsAndIsClaimedOnlyOnce() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){s.executeUpdate("INSERT INTO subscription_price_rollouts(id,contract_kind,clerk_user_id,stripe_subscription_id,status) VALUES(1,'subscription','test_user','sub_test','preview')");}
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionPriceRolloutMapper.class);assertEquals(1,mapper.claimContractMutation(1,"preview","apply",NOW));assertEquals(0,mapper.claimContractMutation(1,"preview","another",NOW));assertEquals(java.util.List.of(1L),mapper.selectContractMutations("sub_test"));
            try(Statement s=session.getConnection().createStatement()){s.executeUpdate("UPDATE subscription_price_rollouts SET status='recovery_write_unknown' WHERE id=1");}
            assertEquals(java.util.List.of(1L),mapper.selectContractMutationsForUpdate("sub_test"));assertEquals(0,mapper.claimContractMutation(1,"preview","later",NOW.plusDays(2)));assertTrue(mapper.selectContractMutations("sub_foreign").isEmpty());
        }
    }
    @Test void currentMutationReadSeesAnOccupationCommittedAfterTheEarlierSnapshot() throws Exception {
        try(var first=factory.openSession(false);var second=factory.openSession(true)){
            var connection=first.getConnection();connection.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);connection.setAutoCommit(false);var mapper=first.getMapper(SubscriptionPriceRolloutMapper.class);assertTrue(mapper.selectContractMutations("sub_test").isEmpty());
            try(Statement s=second.getConnection().createStatement()){s.executeUpdate("INSERT INTO subscription_price_rollouts(id,contract_kind,clerk_user_id,stripe_subscription_id,status) VALUES(1,'subscription','test_user','sub_test','recovery_mutating')");}
            first.clearCache();assertTrue(mapper.selectContractMutations("sub_test").isEmpty());try(Statement s=connection.createStatement()){s.executeQuery("SELECT id FROM user_subscriptions WHERE id=1 FOR UPDATE");}
            assertEquals(java.util.List.of(1L),mapper.selectContractMutationsForUpdate("sub_test"));connection.rollback();
        }
    }
    @Test void mailTransportReplayKeepsItsOriginalKeyAndCannotCrossTheProviderWindow() throws Exception {
        var now=com.studyagent.common.datetime.DateTimeFormats.now().withNano(0);var first=now.minusMinutes(10);
        try(Connection c=ds.getConnection();var insert=c.prepareStatement("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,action_key,target_id,scheduled_at,next_run_at,payload_json,status,first_dispatched_at,updated_at,provider_idempotency_key,transport_attempts) VALUES(1,1,'SEND_EMAIL','original-mail-key','in_test',?,?,'{}','UNKNOWN',?,?,'original-mail-key',1)")){
            insert.setTimestamp(1,Timestamp.valueOf(first));insert.setTimestamp(2,Timestamp.valueOf(first));insert.setTimestamp(3,Timestamp.valueOf(first));insert.setTimestamp(4,Timestamp.valueOf(now.minusMinutes(2)));insert.executeUpdate();
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);assertEquals(1,mapper.claimUnknownMail(1,0,"mail-owner",now.plusSeconds(120),now));
            assertEquals(0,mapper.claimUnknownMail(1,0,"another-owner",now.plusSeconds(120),now));assertEquals(1,mapper.markDispatched(1,1,"mail-owner",now,"{}"));
            var claimed=mapper.selectByKey("original-mail-key");assertEquals(first,claimed.getFirstDispatchedAt());assertEquals("original-mail-key",claimed.getProviderIdempotencyKey());assertEquals(2,claimed.getTransportAttempts());
            assertEquals(1,mapper.complete(1,1,"mail-owner","UNKNOWN","{}",now));assertEquals(0,mapper.claimUnknownMail(1,2,"too-soon",now.plusSeconds(120),now));
            assertEquals(0,mapper.claimUnknownMail(1,2,"too-late",first.plusHours(24).plusSeconds(120),first.plusHours(24)));
        }
    }
    @Test void supersededPassOwnershipMatchesOnlyPersistedPassTargets() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){
            s.executeUpdate("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,action_key,target_id,scheduled_at,next_run_at,payload_json) VALUES(1,1,'END_STUDY_PASS','end-pass-7','7',NOW(3),NOW(3),'{\"study_pass_id\":7,\"subscription_id\":\"sub_pass\",\"checkout_id\":\"cs_pass\"}')");
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);assertEquals(1,mapper.selectStudyPassTargets("sub_pass").size());assertEquals(1,mapper.selectStudyPassTargets("cs_pass").size());assertTrue(mapper.selectStudyPassTargets("sub_foreign").isEmpty());
        }
    }
    @Test void actionClaimAuditUsesRealTimeRatherThanTestClockBusinessTime() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){insertAction(s,1,"retry-1",1);}
        var real=com.studyagent.common.datetime.DateTimeFormats.now();
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);
            assertEquals(1,mapper.claim(1,0,"owner",real.plusSeconds(120),NOW.plusYears(1)));
            var action=mapper.selectByKey("retry-1");assertTrue(action.getUpdatedAt().isBefore(real.plusSeconds(10)));assertTrue(action.getUpdatedAt().isAfter(real.minusSeconds(10)));
        }
    }
    @Test void currentReadObservesAdmissionAfterAnEarlierRepeatableReadSnapshot() throws Exception {
        try(var first=factory.openSession(false);var second=factory.openSession(true)) {
            first.getConnection().setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            first.getConnection().setAutoCommit(false);
            var mapper=first.getMapper(SubscriptionPaymentRecoveryMapper.class);
            assertEquals("OPEN_AUTO",mapper.selectById(1L).getStatus());
            try(var statement=second.getConnection().createStatement()) {
                assertEquals(1,statement.executeUpdate("UPDATE subscription_payment_recoveries SET status='PAID' WHERE id=1"));
            }
            // MyBatis local cache is cleared as a real application transaction may issue other statements.
            first.clearCache();
            assertEquals("OPEN_AUTO",mapper.selectById(1L).getStatus());
            assertEquals("PAID",mapper.selectForUpdate(1L).getStatus());
            first.getConnection().rollback();
        }
    }
    @Test void successfulCasPersistsProviderIdentifiersAndRetainsPriorEvidence() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){insertAction(s,1,"retry-1",1);}
        try(var session=factory.openSession(true)) {
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);
            assertEquals(1,mapper.claim(1,0,"owner",NOW.plusSeconds(120),NOW));
            assertEquals(1,mapper.markDispatched(1,1,"owner",NOW,"{\"before_charge_id\":\"ch_before\"}"));
            assertEquals(1,mapper.complete(1,1,"owner","SUCCEEDED","{\"provider_request_id\":\"req_test\",\"payment_intent_id\":\"pi_test\",\"charge_id\":\"ch_test\",\"provider_message_id\":\"msg_test\"}",NOW));
            var action=mapper.selectByKey("retry-1");assertEquals("req_test",action.getProviderRequestId());
            assertEquals("pi_test",action.getPaymentIntentId());assertEquals("ch_test",action.getChargeId());assertEquals("msg_test",action.getProviderMessageId());
            assertTrue(action.getResultJson().contains("ch_before"));
        }
    }
    @Test void collectionReadCanBeReclaimedAfterItsLeaseAndBeyondTheWriteIdempotencyWindow() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){
            insertAction(s,1,"verify-collection",1);insertAction(s,2,"unknown-payment",2);
            s.executeUpdate("UPDATE subscription_payment_recovery_actions SET action_type='VERIFY_COLLECTION',retry_slot=NULL,status='UNKNOWN',first_dispatched_at=DATE_SUB('2026-11-11 10:00:00',INTERVAL 3 DAY) WHERE id=1");s.executeUpdate("UPDATE subscription_payment_recovery_actions SET status='UNKNOWN' WHERE id=2");
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);assertEquals(1,mapper.claimCollectionCheck(1,0,"reader",NOW.plusSeconds(120),NOW));assertEquals(0,mapper.claimCollectionCheck(1,0,"stale",NOW.plusSeconds(120),NOW));assertEquals(0,mapper.claimCollectionCheck(2,0,"not-a-read",NOW.plusSeconds(120),NOW));assertEquals(1,mapper.markDispatched(1,1,"reader",NOW,"{}"));assertEquals(1,mapper.complete(1,1,"reader","UNKNOWN","{}",NOW));assertEquals(1,mapper.claimCollectionCheck(1,2,"second-reader",NOW.plusSeconds(180),NOW.plusSeconds(60)));var read=mapper.selectByKey("verify-collection");assertEquals(NOW.minusDays(3),read.getFirstDispatchedAt());assertEquals("second-reader",read.getLeaseToken());
        }
    }
    @Test void failureAliasEnrichmentPreservesAnInflightWorkersLeaseAndProviderEvidence() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){
            insertAction(s,1,"failure-posthog",1);s.executeUpdate("UPDATE subscription_payment_recovery_actions SET action_type='CAPTURE_FAILURE',retry_slot=NULL WHERE id=1");
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);assertEquals(1,mapper.claim(1,0,"publisher",NOW.plusSeconds(120),NOW));assertEquals(1,mapper.markDispatched(1,1,"publisher",NOW,"{\"before_event\":\"evt_first\"}"));
            assertEquals(1,mapper.mergeFailureEvidence(1,"{\"failure_event_ids\":[\"evt_first\",\"evt_alias\"],\"failure_charge_ids\":[\"ch_failed\"]}"));var inflight=mapper.selectByKey("failure-posthog");assertEquals("DISPATCHING",inflight.getStatus());assertEquals("publisher",inflight.getLeaseToken());assertEquals(1,inflight.getVersion());
            assertEquals(1,mapper.complete(1,1,"publisher","UNKNOWN","{\"provider_request_id\":\"req_failure\"}",NOW));var completed=mapper.selectByKey("failure-posthog");assertTrue(completed.getResultJson().contains("evt_alias"));assertTrue(completed.getResultJson().contains("before_event"));assertEquals("req_failure",completed.getProviderRequestId());
        }
    }
    @Test void collectionRestoreKeepsItsSubscriptionBindingAcrossDispatchAndUnknownReadback() throws Exception {
        try(Connection c=ds.getConnection();Statement s=c.createStatement()){
            insertAction(s,1,"restore-owned",1);
            s.executeUpdate("UPDATE subscription_payment_recovery_actions SET action_type='RESTORE_ADVANCE',retry_slot=NULL,result_json=JSON_OBJECT('expected_subscription_id','sub_new','cause_action_id',99) WHERE id=1");
        }
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryActionMapper.class);assertTrue(mapper.selectCollectionRestores("sub_new").isEmpty());
            assertEquals(1,mapper.claim(1,0,"restore-owner",NOW.plusSeconds(120),NOW));assertEquals(java.util.List.of(1L),mapper.selectCollectionRestores("sub_new"));assertTrue(mapper.selectCollectionRestores("sub_other").isEmpty());
            assertEquals(1,mapper.markDispatched(1,1,"restore-owner",NOW,"{\"before_auto_advance\":false}"));
            assertEquals(1,mapper.complete(1,1,"restore-owner","UNKNOWN","{\"provider_request_id\":\"req_restore\"}",NOW));
            assertEquals(java.util.List.of(1L),mapper.selectCollectionRestoresForUpdate("sub_new"));var saved=mapper.selectByKey("restore-owned");assertTrue(saved.getResultJson().contains("sub_new"));assertTrue(saved.getResultJson().contains("cause_action_id"));assertTrue(saved.getResultJson().contains("before_auto_advance"));
        }
    }
    @Test void firstUserRowLockSerializesCompetingReservations() throws Exception {
        try(Connection first=ds.getConnection();Connection second=ds.getConnection()) {
            first.setAutoCommit(false);second.setAutoCommit(false);
            try(Statement a=first.createStatement();Statement b=second.createStatement()) {
                a.executeQuery("SELECT id FROM user_subscriptions WHERE clerk_user_id='test_user' FOR UPDATE");
                b.execute("SET SESSION innodb_lock_wait_timeout=1");
                assertThrows(SQLException.class,()->b.executeUpdate("UPDATE user_subscriptions SET version=version+1 WHERE id=1"));
                first.commit();
                assertEquals(1,b.executeUpdate("UPDATE user_subscriptions SET version=version+1 WHERE id=1"));second.commit();
            }
        }
    }
    @Test void migrationIsRepeatableAndLegacyPointerIsNull() throws Exception {
        migrate();
        try(Connection c=ds.getConnection();Statement s=c.createStatement();ResultSet rs=s.executeQuery("SELECT payment_recovery_id FROM user_subscriptions WHERE id=1")) {
            assertTrue(rs.next());assertNull(rs.getObject(1));
        }
    }
    private static void insertAction(Statement s,int id,String key,int slot)throws SQLException {
        s.executeUpdate("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,action_key,target_id,retry_slot,scheduled_at,next_run_at,payload_json) VALUES("+id+",1,'RETRY_PAY','"+key+"','in_test',"+slot+",'2026-11-11 10:00:00','2026-11-11 10:00:00','{}')");
    }
    private static void insertReplacement(Statement s,int id,String order)throws SQLException {
        s.executeUpdate("INSERT INTO subscription_payment_recovery_replacements(id,recovery_id,clerk_user_id,old_subscription_id,order_no,target_plan_code,state,active_subscription_key,paused_at,quote_snapshot) VALUES("+id+",1,'test_user','sub_test','"+order+"','pro_monthly','CREATING','sub_test',NOW(3),'{}')");
    }
    @Test void cancellationBeatsWorkerThatAlreadyReadTheInvoiceButDidNotClaimTheRetry() throws Exception {
        var fixture = paymentFixture(false);
        var snapshot = unpaidSnapshot();
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        ((PaymentRecoveryProperties)ReflectionTestUtils.getField(fixture.service(),"config")).setAutomaticPayEnabled(true);
        try (var connection = ds.getConnection(); var statement = connection.createStatement()) {
            openReplacementWindow(statement);
            insertAction(statement,1,"retry-at-d28",4);
            statement.executeUpdate("UPDATE subscription_payment_recovery_actions SET scheduled_at='2026-12-09 10:00:00',next_run_at='2026-12-09 10:00:00' WHERE id=1");
        }
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var first = new java.util.concurrent.atomic.AtomicBoolean(true);
        org.mockito.Mockito.doAnswer(call -> {
            if (first.getAndSet(false)) {
                started.countDown();
                assertTrue(release.await(10,TimeUnit.SECONDS));
                return unpaidSnapshot();
            }
            return snapshot;
        }).when(fixture.stripe()).readInvoice("in_test");
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            var action = (com.studyagent.infra.entity.SubscriptionRecoveryActionEntity)call.getArgument(0);
            assertEquals("SET_CANCEL_PREFERENCE",action.getActionType());
            snapshot.subscription().setCancelAtPeriodEnd(true);
            return new SubscriptionRecoveryStripeGateway.WriteResult("SUCCEEDED","req_cancel",null,snapshot.subscription());
        });
        var pool = Executors.newSingleThreadExecutor();
        try {
            var worker = pool.submit(() -> fixture.service().runDueAction(1L));
            assertTrue(started.await(10,TimeUnit.SECONDS));
            restart(fixture.service()).setCancellationPreference("test_user",1L,true);
            release.countDown();
            worker.get(10,TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE id=1 AND status='SKIPPED' AND skip_reason='USER_STOPPED_RENEWAL' AND first_dispatched_at IS NULL"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.times(1)).execute(org.mockito.ArgumentMatchers.any());
    }

    @Test void cancelDuringReplacementStopsOnlyUndispatchedRetriesEvenWhenReadFails() throws Exception {
        var fixture = s05OpenReplacementFixture();
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recovery_actions SET status='UNKNOWN',first_dispatched_at=NOW() WHERE id=1");
        org.mockito.Mockito.doThrow(new com.studyagent.service.domain.billing.PaymentRecoveryReadException(
                "in_test",503,"unavailable",null,null)).when(fixture.stripe()).readInvoice("in_test");
        for (int repeat = 0; repeat < 2; repeat++) {
            assertEquals("PAYMENT_PROCESSING",assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                    () -> fixture.service().setCancellationPreference("test_user",1L,true)).getCode());
        }
        assertEquals(3,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY' AND status='SKIPPED'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE id=1 AND status='UNKNOWN'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SET_CANCEL_PREFERENCE' AND status='READY'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND status='OPEN_MANUAL' AND amount_remaining_minor=3499"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE active_subscription_key='sub_test'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"declined","wrong_target","unchanged","unprotected"})
    void unconfirmedStopIsNeverReportedAsSuccess(String reason) throws Exception {
        var fixture = s05OpenReplacementFixture();
        var snapshot = unpaidSgdSnapshot();
        snapshot.subscription().setCancelAtPeriodEnd(false);
        snapshot.invoice().setAutoAdvance("unprotected".equals(reason));
        org.mockito.Mockito.when(fixture.stripe().readInvoice("in_test")).thenReturn(snapshot);
        var response = unpaidSgdSnapshot().subscription();
        response.setCancelAtPeriodEnd(!"unchanged".equals(reason));
        if ("wrong_target".equals(reason)) response.setId("sub_other");
        if ("unprotected".equals(reason)) snapshot.subscription().setCancelAtPeriodEnd(true);
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenReturn(
                new SubscriptionRecoveryStripeGateway.WriteResult("declined".equals(reason) ? "DECLINED" : "SUCCEEDED","req_stop",null,response));
        assertEquals("PAYMENT_PROCESSING",assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                () -> fixture.service().setCancellationPreference("test_user",1L,true)).getCode());
        assertEquals(4,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY' AND status='SKIPPED'"));
        if (!"unprotected".equals(reason)) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SET_CANCEL_PREFERENCE' AND status='UNKNOWN'"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE cancel_at_period_end=1"));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
    void stoppingRenewalKeepsManualPaymentAfterReplacementExpires(boolean lostReply) throws Exception {
        var fixture = s05OpenReplacementFixture();
        var snapshot = unpaidSgdSnapshot();
        snapshot.subscription().setCancelAtPeriodEnd(false);
        snapshot.subscription().setLatestInvoice("in_test");
        var end = snapshot.subscription().getCurrentPeriodEnd();
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recoveries SET contract_snapshot=JSON_SET(contract_snapshot,'$.period_end',?) WHERE id=1", end);
        db.update("UPDATE user_subscriptions SET current_period_end='2026-11-04 02:00:00',current_period_time_zone='UTC' WHERE payment_recovery_id=1");
        org.mockito.Mockito.when(fixture.stripe().readInvoice("in_test")).thenReturn(snapshot);
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
            com.studyagent.infra.entity.SubscriptionRecoveryActionEntity action = call.getArgument(0);
            assertEquals("SET_CANCEL_PREFERENCE",action.getActionType());
            assertEquals(4, scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY' AND status='SKIPPED'"));
            snapshot.subscription().setCancelAtPeriodEnd(true);
            snapshot.subscription().setCancelAt(end);
            if (lostReply) return new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,"timeout",null);
            return new SubscriptionRecoveryStripeGateway.WriteResult("SUCCEEDED","req_stop",null,snapshot.subscription());
        });
        if (lostReply) {
            assertEquals("PAYMENT_PROCESSING",assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                    () -> fixture.service().setCancellationPreference("test_user",1L,true)).getCode());
            long pending=scalar("SELECT id FROM subscription_payment_recovery_actions WHERE action_type='SET_CANCEL_PREFERENCE' AND status='UNKNOWN'");
            fixture.service().runDueAction(pending);
        } else fixture.service().setCancellationPreference("test_user",1L,true);
        fixture.service().setCancellationPreference("test_user",1L,true);
        snapshot.subscription().setCancelAtPeriodEnd(false); // stale pre-cancellation provider read
        fixture.service().reconcile(1L);
        for (long retry=1;retry<=4;retry++) fixture.service().runDueAction(retry);
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.times(1)).execute(org.mockito.ArgumentMatchers.any());
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE cancel_at_period_end=1 AND payment_recovery_id=1"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE status='OPEN_MANUAL' AND stripe_invoice_status='open' AND review_state='NONE'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE state='EXPIRED'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        var session = new SqlSessionTemplate(factory);
        var access = new PaymentRecoveryAccessServiceImpl(session.getMapper(UserSubscriptionMapper.class),
                session.getMapper(SubscriptionPaymentRecoveryMapper.class),session.getMapper(SubscriptionRecoveryActionMapper.class),
                session.getMapper(SubscriptionRecoveryReplacementMapper.class),java.time.Clock.fixed(snapshot.businessNow(),java.time.ZoneOffset.UTC));
        var summary = access.resolve("test_user","sub_test").summary();
        assertEquals("open", summary.invoiceStatus());
        assertTrue(summary.cancellationPending());
        assertNull(summary.paymentDeadlineAt());
        snapshot.subscription().setCancelAtPeriodEnd(true);
        fixture.service().reconcile(1L);
        var confirmed=access.resolve("test_user","sub_test").summary();
        assertFalse(confirmed.cancellationPending());
        assertEquals(LocalDateTime.of(2026,12,4,10,0),confirmed.paymentDeadlineAt());
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE current_period_end='2026-11-04 02:00:00'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='SET_CANCEL_PREFERENCE' AND result_json->>'$.payment_cancel_at'='"+end+"'"));
        assertTrue(summary.allowedActions().contains("pay_open_invoice"));
        assertNull(summary.nextRetryAt());
    }

    @Test void billClosesOnlyTheSameExpiredUnpaidReplacementPage() throws Exception {
        var fixture = s05OpenReplacementFixture();
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        var domain = org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(domain,"rechargeOrderMapper",sessions.getMapper(RechargeOrderMapper.class));
        java.util.function.Supplier<String> status = () -> domain.getBillingRecords("test_user",null,10).getItems().get(0).getStatus();
        db.update("UPDATE recharge_orders SET stripe_session_id='cs_s05_expired'");
        assertEquals("pending",status.get());
        fixture.service().reconcile(1L);
        assertEquals("replacement_expired",status.get());
        assertEquals(1, scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));
        db.update("UPDATE subscription_payment_recovery_replacements SET clerk_user_id='TEST_USER'");
        assertEquals("pending",status.get());
        db.update("UPDATE subscription_payment_recovery_replacements SET clerk_user_id='test_user'");
        db.update("UPDATE recharge_orders SET stripe_session_id='cs_S05_expired'");
        assertEquals("pending",status.get());
        db.update("UPDATE recharge_orders SET stripe_session_id='cs_s05_expired',stripe_payment_intent_id='pi_late'");
        assertEquals("pending",status.get());
        db.update("UPDATE recharge_orders SET stripe_payment_intent_id=NULL");
        db.update("INSERT INTO stripe_webhook_events(event_id,event_type,object_id) VALUES('evt_late','checkout.session.async_payment_succeeded','cs_other')");
        assertEquals("replacement_expired",status.get());
        db.update("UPDATE stripe_webhook_events SET object_id='cs_s05_expired' WHERE event_id='evt_late'");
        assertEquals("pending",status.get());
        db.update("UPDATE recharge_orders SET status='completed', paid_at=NOW()");
        assertEquals("completed",status.get());
    }

    @Test void unpaidOpenReplacementExpiresByReconciliationAndReleasesItsDatabaseSlot() throws Exception {
        var fixture=s05OpenReplacementFixture();
        try(var clock=org.mockito.Mockito.mockStatic(com.studyagent.common.datetime.DateTimeFormats.class,org.mockito.Mockito.CALLS_REAL_METHODS)){
            clock.when(com.studyagent.common.datetime.DateTimeFormats::now).thenReturn(NOW.plusHours(1));
            fixture.service().reconcile(1L);
        }
        try(var session=factory.openSession(true)){
            var replacements=session.getMapper(SubscriptionRecoveryReplacementMapper.class);
            var replacement=replacements.selectByOrder("s05_order");
            assertEquals("EXPIRED",replacement.getState());
            assertNull(replacement.getActiveSubscriptionKey());
            assertEquals("cs_s05_expired",replacement.getCheckoutSessionId());
            assertEquals(NOW.plusHours(1),replacement.getClosedAt());
            assertNull(replacements.selectActive("sub_test"));
            var order=session.getMapper(RechargeOrderMapper.class).selectOne(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<com.studyagent.infra.entity.RechargeOrderEntity>().eq(com.studyagent.infra.entity.RechargeOrderEntity::getOrderNo,"s05_order"));
            assertEquals("pending",order.getStatus());assertNull(order.getStripeSubscriptionId());assertNull(order.getStripeInvoiceId());
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);
            assertEquals("OPEN_AUTO",root.getStatus());assertEquals("ACTIVE",root.getProtectionState());
            assertEquals(3499L,root.getAmountDueMinor());assertEquals(0L,root.getAmountPaidMinor());assertEquals(3499L,root.getAmountRemainingMinor());
            assertEquals(LocalDateTime.of(2026,11,4,10,0),root.getFirstFailedAt());assertEquals(LocalDateTime.of(2026,12,4,10,0),root.getDeadlineAt());
            var retries=session.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(1L).stream().filter(a->"RETRY_PAY".equals(a.getActionType())).map(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity::getScheduledAt).sorted().toList();
            assertEquals(java.util.List.of(NOW,NOW.plusDays(7),NOW.plusDays(14),NOW.plusDays(21)),retries);
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM user_ai_quotas"));
        assertEquals(4,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='RETRY_PAY'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void lateExpiredEventAfterPollingPreservesPersistedCloseAndFutureRetry() throws Exception {
        var fixture=s05OpenReplacementFixture();
        var firstClose=NOW.plusHours(1);var d14=NOW.plusDays(7);
        var event=com.stripe.net.ApiResource.GSON.fromJson(new com.google.gson.Gson().toJson(java.util.Map.of(
                "id","evt_s05_late_expired","type","checkout.session.expired","data",java.util.Map.of("object",java.util.Map.of(
                        "id","cs_s05_expired","object","checkout.session","metadata",replacementMetadata("s05_order"))))),com.stripe.model.Event.class);
        try(var clock=org.mockito.Mockito.mockStatic(com.studyagent.common.datetime.DateTimeFormats.class,org.mockito.Mockito.CALLS_REAL_METHODS)){
            clock.when(com.studyagent.common.datetime.DateTimeFormats::now).thenReturn(firstClose);
            fixture.service().reconcile(1L);
            try(var session=factory.openSession(true)){
                var closed=session.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder("s05_order");
                assertEquals(firstClose,closed.getClosedAt());
                assertFalse(SubscriptionRecoveryPolicy.pauseCovers(d14.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),
                        closed.getPausedAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),
                        closed.getClosedAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant()));
            }
            // Polling has already closed this session. Its first webhook can arrive after D14.
            clock.when(com.studyagent.common.datetime.DateTimeFormats::now).thenReturn(d14.plusHours(1));
            assertTrue(fixture.service().tryProcessEvent(event));
            assertTrue(fixture.service().tryProcessEvent(event));
            fixture.service().reconcile(1L);
        }
        try(var session=factory.openSession(true)){
            var replacements=session.getMapper(SubscriptionRecoveryReplacementMapper.class);var closed=replacements.selectByOrder("s05_order");
            assertEquals(firstClose,closed.getClosedAt(),"a late first webhook must not extend the already closed pause");
            assertEquals("EXPIRED",closed.getState());assertNull(closed.getActiveSubscriptionKey());assertNull(replacements.selectActive("sub_test"));
            assertFalse(SubscriptionRecoveryPolicy.pauseCovers(d14.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),
                    closed.getPausedAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant(),
                    closed.getClosedAt().atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant()));
            var root=session.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);
            assertEquals("OPEN_AUTO",root.getStatus());assertEquals(NOW.minusDays(7),root.getFirstFailedAt());assertEquals(NOW.plusDays(23),root.getDeadlineAt());
            var retries=session.getMapper(SubscriptionRecoveryActionMapper.class).selectByRecovery(1L).stream().filter(a->"RETRY_PAY".equals(a.getActionType())).sorted(java.util.Comparator.comparing(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity::getRetrySlot)).toList();
            assertEquals(java.util.List.of(NOW,NOW.plusDays(7),NOW.plusDays(14),NOW.plusDays(21)),retries.stream().map(com.studyagent.infra.entity.SubscriptionRecoveryActionEntity::getScheduledAt).toList());
            assertTrue(retries.stream().allMatch(a->"READY".equals(a.getStatus())));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='pending'"));assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type='EXPIRE_CHECKOUT'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @Test void verifiedReplacementPaymentAfterExpiryStillSwitchesExactlyOnce() throws Exception {
        var fixture=paymentFixture(false);String orderNo="paid_after_expiry";prepareReplacement(fixture,orderNo);
        try(var session=factory.openSession(true)){
            var mapper=session.getMapper(SubscriptionRecoveryReplacementMapper.class);var replacement=mapper.selectByOrder(orderNo);
            replacement.setState("EXPIRED");replacement.setClosedAt(NOW.plusHours(1));replacement.setActiveSubscriptionKey(null);mapper.updateById(replacement);
        }
        replacementReads(fixture,replacementPayment(orderNo),false);
        assertTrue(fixture.service().tryProcessEvent(replacementCheckoutEvent(orderNo)));assertReplacementGranted(orderNo);
        assertTrue(fixture.service().tryProcessEvent(replacementCheckoutEvent(orderNo)));assertReplacementGranted(orderNo);
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"READY","UNKNOWN","DISPATCHING"})
    void paidOriginalAfterSwitchRetiresOnlyItsOwnInvoiceClose(String state) throws Exception {
        var fixture = s05OpenReplacementFixture();
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recovery_replacements SET state='PAID',active_subscription_key=NULL WHERE order_no='s05_order'");
        db.update("UPDATE subscription_payment_recoveries SET status='SWITCHED',close_reason='REPLACEMENT_PAID',account_closed_at=NOW() WHERE id=1");
        db.update("UPDATE user_subscriptions SET stripe_subscription_id='sub_new',payment_recovery_id=NULL,status='active' WHERE id=1");
        db.update("""
            INSERT INTO subscription_payment_recovery_actions
            (id,recovery_id,action_type,action_key,target_id,status,scheduled_at,next_run_at,payload_json)
            VALUES(5,1,'VOID_INVOICE','recovery:1:VOID_INVOICE:in_test','in_test',?,NOW()-INTERVAL 1 DAY,NOW()-INTERVAL 1 DAY,'{}')
            """, state);
        if ("DISPATCHING".equals(state)) db.update("UPDATE subscription_payment_recovery_actions SET lease_token='stale',lease_until=NOW()-INTERVAL 1 DAY WHERE id=5");
        var paid = paidSnapshot("in_test","sgd",3499,false);
        paid.subscription().setStatus("canceled");
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",paid),false);
        assertTrue(fixture.service().tryProcessEvent(paidEvent("in_test")));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE review_state='OPEN' AND review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' AND grant_state='HELD'"));
        org.mockito.Mockito.doThrow(new IllegalStateException("offline")).when(fixture.stripe()).readInvoice("in_test");
        fixture.service().runDueAction(5L);
        fixture.service().runDueAction(5L);
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE id=5 AND status='SKIPPED' AND skip_reason='SKIPPED_TERMINAL' AND transport_attempts=0 AND lease_token IS NULL AND lease_until IS NULL"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' AND amount_paid_minor=3499 AND status='SWITCHED'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_test' AND status='completed'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_test'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_new' AND status='active'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @Test void paidReplacementSuppressesQueuedExpiryAndExpiredLeaseInMysql() throws Exception {
        var fixture = s05OpenReplacementFixture();
        try (Connection c = ds.getConnection(); Statement sql = c.createStatement()) {
            sql.executeUpdate("UPDATE subscription_payment_recovery_replacements SET state='PAID',active_subscription_key=NULL WHERE order_no='s05_order'");
            sql.executeUpdate("UPDATE subscription_payment_recoveries SET review_state='OPEN',review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' WHERE id=1");
            sql.executeUpdate("""
                    INSERT INTO subscription_payment_recovery_actions
                    (id,recovery_id,action_type,action_key,target_id,scheduled_at,next_run_at,payload_json)
                    VALUES(5,1,'EXPIRE_CHECKOUT','recovery:1:expire:cs_s05_expired','cs_s05_expired',NOW()-INTERVAL 2 DAY,NOW()-INTERVAL 2 DAY,'{}')
                    """);
        }
        fixture.service().runDueAction(5L);
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE id=5 AND status='SKIPPED' AND skip_reason='SKIPPED_SUPERSEDED' AND transport_attempts=0"));
        try (Connection c = ds.getConnection(); Statement sql = c.createStatement()) {
            sql.executeUpdate("""
                    UPDATE subscription_payment_recovery_actions SET status='DISPATCHING',skip_reason=NULL,
                    lease_token='stale',lease_until=NOW()-INTERVAL 1 DAY,first_dispatched_at=NOW()-INTERVAL 2 DAY WHERE id=5
                    """);
        }
        fixture.service().runDueAction(5L);
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE id=5 AND status='SKIPPED' AND lease_token IS NULL AND lease_until IS NULL"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND review_reason='OLD_PAYMENT_AFTER_REPLACEMENT'"));
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).expireReplacement(org.mockito.Mockito.any(),org.mockito.Mockito.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"rejected","closing","unknown","generic","retry","priorPage","lookupFailed","receipt","otherUser","stale","priorRequest","paid"})
    void rejectedReplacementOnlyReleasesVerifiedEmptyFirstAttempt(String variant) throws Exception {
        var fixture = s05OpenReplacementFixture();
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recovery_replacements SET state='CREATING',checkout_session_id=NULL WHERE order_no='s05_order'");
        db.update("""
                INSERT INTO subscription_payment_recovery_actions
                (id,recovery_id,action_type,action_key,target_id,status,transport_attempts,first_dispatched_at,lease_token,
                 scheduled_at,next_run_at,payload_json,version)
                VALUES(12,1,'CREATE_CHECKOUT','recovery-replacement:s05_order:create','cus_test','DISPATCHING',1,NOW(),'worker',
                       NOW(),NOW(),JSON_OBJECT('customer','cus_test','mode','subscription','currency','sgd','metadata',
                         JSON_OBJECT('order_no','s05_order','purchase_type','subscription_replacement','old_subscription_id','sub_test',
                                     'recovery_id','1','clerk_user_id','test_user','plan_code','pro_monthly')),1)
                """);
        if ("closing".equals(variant)) db.update("UPDATE subscription_payment_recoveries SET status='CLOSING',close_reason='REMOTE_CANCELED' WHERE id=1");
        if ("retry".equals(variant)) db.update("UPDATE subscription_payment_recovery_actions SET transport_attempts=2 WHERE id=12");
        if ("receipt".equals(variant)) db.update("UPDATE recharge_orders SET stripe_payment_intent_id='pi_present' WHERE order_no='s05_order'");
        if ("otherUser".equals(variant)) db.update("UPDATE recharge_orders SET clerk_user_id='another' WHERE order_no='s05_order'");
        if ("paid".equals(variant)) db.update("UPDATE subscription_payment_recovery_replacements SET state='PAID',active_subscription_key=NULL WHERE order_no='s05_order'");
        if ("priorPage".equals(variant)) org.mockito.Mockito.when(fixture.stripe().findCheckout("cus_test","s05_order")).thenReturn(s05ExpiredSession());
        if ("lookupFailed".equals(variant)) org.mockito.Mockito.when(fixture.stripe().findCheckout("cus_test","s05_order")).thenThrow(new IllegalStateException("timeout"));
        if ("paid".equals(variant)) db.update("UPDATE subscription_payment_recoveries SET review_state='IN_PROGRESS',review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' WHERE id=1");
        if ("priorRequest".equals(variant)) db.update("UPDATE subscription_payment_recovery_actions SET provider_request_id='req_prior' WHERE id=12");
        var sessions = new SqlSessionTemplate(factory);
        var action = sessions.getMapper(SubscriptionRecoveryActionMapper.class).selectById(12L);
        var root = sessions.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);
        if ("stale".equals(variant)) action.setLeaseToken("old");
        var result = new SubscriptionRecoveryStripeGateway.WriteResult("unknown".equals(variant) ? "UNKNOWN" : "FAILED",
                "req_Test123", "generic".equals(variant) ? "invalid_request" : "checkout_rejected:none:currency", null);
        ReflectionTestUtils.invokeMethod(fixture.service(), "completeAction",action,root,result);
        ReflectionTestUtils.invokeMethod(fixture.service(), "completeAction",action,root,result);
        var saved = sessions.getMapper(SubscriptionRecoveryReplacementMapper.class).selectByOrder("s05_order");
        boolean released = "rejected".equals(variant) || "closing".equals(variant);
        assertEquals(released ? "CANCELED" : "paid".equals(variant) ? "PAID" : "CREATING", saved.getState());
        assertEquals(released || "paid".equals(variant), saved.getActiveSubscriptionKey()==null);
        assertEquals(released, saved.getClosedAt()!=null);
        assertEquals(released ? "failed" : "pending",db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='s05_order'",String.class));
        var after = sessions.getMapper(SubscriptionPaymentRecoveryMapper.class).selectById(1L);
        assertEquals(root.getStatus(),after.getStatus());
        if ("paid".equals(variant)) {
            assertEquals("OLD_PAYMENT_AFTER_REPLACEMENT",after.getReviewReason());
            assertEquals("IN_PROGRESS",after.getReviewState());
        }
        if (released) {
            assertEquals(root.getReviewState(),after.getReviewState());
            assertEquals("FAILED",sessions.getMapper(SubscriptionRecoveryActionMapper.class).selectById(12L).getStatus());
            assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions WHERE action_type IN ('VOID_INVOICE','CANCEL_SUBSCRIPTION')"));
        }
    }

    @Test void rejectedReplacementThroughGatewayAllowsFreshReservation() throws Exception {
        var fixture = paymentFixture(false);
        prepareReplacement(fixture, "order_denied");
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recovery_actions SET next_run_at='2026-11-01 00:00:00', scheduled_at='2026-11-01 00:00:00' WHERE action_type='CREATE_CHECKOUT'");
        var gateway = new SubscriptionRecoveryStripeGateway();
        org.mockito.Mockito.when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any()))
                .thenAnswer(call -> gateway.execute(call.getArgument(0)));
        var detail = new com.stripe.model.StripeError();
        detail.setType("invalid_request_error");
        detail.setParam("currency");
        var denied = new com.stripe.exception.InvalidRequestException("bad parameter","currency","req_Denied",null,400,null);
        denied.setStripeError(detail);
        try (var sessions = org.mockito.Mockito.mockStatic(com.stripe.model.checkout.Session.class)) {
            sessions.when(() -> com.stripe.model.checkout.Session.create(org.mockito.ArgumentMatchers.anyMap(),
                    org.mockito.ArgumentMatchers.any(com.stripe.net.RequestOptions.class))).thenThrow(denied);
            long id = scalar("SELECT id FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'");
            fixture.service().runDueAction(id);
            fixture.service().runDueAction(id);
            sessions.verify(() -> com.stripe.model.checkout.Session.create(org.mockito.ArgumentMatchers.anyMap(),
                    org.mockito.ArgumentMatchers.any(com.stripe.net.RequestOptions.class)),org.mockito.Mockito.times(1));
        }
        org.mockito.Mockito.verify(fixture.stripe()).findCheckout("cus_test","order_denied");
        assertEquals("checkout_rejected:none:currency",db.queryForObject("SELECT last_error FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'",String.class));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE order_no='order_denied' AND status='failed'"));
        assertTrue(reserveOne(fixture.service(),"order_new"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE active_subscription_key='sub_test' AND order_no='order_new'"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"root","session","order","contract","invoice","remoteCurrency","remoteCustomer","remoteSubscription"})
    void inconsistentCurrencyCannotReserveReplacement(String changed) throws Exception {
        var fixture=paymentFixture(false);
        var snapshot=unpaidSnapshot();
        if ("invoice".equals(changed)) snapshot.invoice().setCurrency("usd");
        if ("remoteCurrency".equals(changed)) snapshot.subscription().setCurrency("usd");
        if ("remoteCustomer".equals(changed)) snapshot.subscription().setCustomer("cus_other");
        if ("remoteSubscription".equals(changed)) snapshot.subscription().setId("sub_other");
        paymentReads(fixture.stripe(),java.util.Map.of("in_test",snapshot),false);
        try(Connection c=ds.getConnection();Statement statement=c.createStatement()){
            openReplacementWindow(statement);
            if ("contract".equals(changed)) statement.executeUpdate("UPDATE user_subscriptions SET currency='usd' WHERE id=1");
            if ("root".equals(changed)) statement.executeUpdate("UPDATE subscription_payment_recoveries SET currency='usd' WHERE id=1");
        }
        var order=new com.studyagent.infra.entity.RechargeOrderEntity();
        order.setOrderNo("inconsistent_currency"); order.setOrderType("subscription_replacement");order.setClerkUserId("test_user");
        order.setTargetPlanCode("pro_monthly");order.setCurrency("order".equals(changed)?"usd":"hkd");order.setPriceCents(18900);order.setStatus("pending");
        var params=com.stripe.param.checkout.SessionCreateParams.builder().setCustomer("cus_test")
                .setMode(com.stripe.param.checkout.SessionCreateParams.Mode.SUBSCRIPTION)
                .setCurrency("session".equals(changed)?"usd":"hkd").putMetadata("order_no",order.getOrderNo()).build();
        var error=assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                () -> fixture.service().reserveReplacement("test_user",1L,order,params,java.time.Instant.now().plusSeconds(1860)));
        assertEquals("PRICING_CURRENCY_UNAVAILABLE",error.getCode());
        assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"legacyUsd","contract","customer","order","remoteCurrency","otherPage","otherPlan","existingContract","closed"})
    void replacementDispatchRequiresMatchingFrozenContract(String changed) throws Exception {
        var fixture=paymentFixture(false);
        prepareReplacement(fixture,"order_stale");
        var db = new JdbcTemplate(ds);
        db.update("UPDATE subscription_payment_recovery_actions SET next_run_at='2026-11-01 00:00:00',scheduled_at='2026-11-01 00:00:00' WHERE action_type='CREATE_CHECKOUT'");
        if ("legacyUsd".equals(changed)) db.update("UPDATE subscription_payment_recovery_actions SET payload_json=JSON_SET(payload_json,'$.currency','usd') WHERE action_type='CREATE_CHECKOUT'");
        if ("contract".equals(changed)) db.update("UPDATE user_subscriptions SET currency='usd' WHERE id=1");
        if ("customer".equals(changed)) db.update("UPDATE user_subscriptions SET stripe_customer_id='cus_other' WHERE id=1");
        if ("order".equals(changed)) db.update("UPDATE recharge_orders SET currency='usd' WHERE order_no='order_stale'");
        if ("otherPage".equals(changed)) db.update("UPDATE subscription_payment_recovery_replacements SET checkout_session_id='cs_existing' WHERE order_no='order_stale'");
        if ("otherPlan".equals(changed)) db.update("UPDATE recharge_orders SET target_plan_code='basic_monthly' WHERE order_no='order_stale'");
        if ("existingContract".equals(changed)) db.update("UPDATE recharge_orders SET stripe_subscription_id='sub_existing' WHERE order_no='order_stale'");
        if ("closed".equals(changed)) db.update("UPDATE subscription_payment_recovery_replacements SET closed_at=NOW() WHERE order_no='order_stale'");
        if ("remoteCurrency".equals(changed)) {
            var changedSnapshot=unpaidSnapshot();changedSnapshot.subscription().setCurrency("usd");
            paymentReads(fixture.stripe(),java.util.Map.of("in_test",changedSnapshot),false);
        }
        org.mockito.Mockito.lenient().when(fixture.stripe().execute(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new SubscriptionRecoveryStripeGateway.WriteResult("UNKNOWN",null,"no_dispatch_expected",null));
        var id=scalar("SELECT id FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'");
        fixture.service().runDueAction(id);
        org.mockito.Mockito.verify(fixture.stripe(),org.mockito.Mockito.never()).execute(org.mockito.Mockito.any());
        assertEquals("REVIEW",db.queryForObject("SELECT status FROM subscription_payment_recovery_actions WHERE action_type='CREATE_CHECKOUT'",String.class));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE active_subscription_key='sub_test'"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"won","withdrawn","lost","late","older_pause","missing_pause","overlap_before","overlap_after","conflicting_win","unpaid_before","warning_needs_response",
            "warning_closed","unexpected","amount","currency","customer","invoice","wrong_pi","remote_period",
            "other_subscription","refunded","other_dispute","new_invoice","refund_before_win","manual","manual_wrong_session"})
    void currentDisputeMustOwnReceiptAndOnlyUndoItsOwnPause(String scenario) throws Exception {
        var f = paymentFixture(false);
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                UPDATE user_subscriptions SET tier='pro',plan_code='pro_monthly',status='active',
                    stripe_customer_id='cus_due',stripe_subscription_id='sub_due',payment_recovery_id=NULL,
                    current_period_time_zone='UTC',current_period_start='2026-12-14 16:12:20',
                    current_period_end='2027-01-14 16:12:20',cancel_at_period_end=1 WHERE id=1
                """);
        db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,clerk_user_id,status,currency,price_cents,
                    stripe_subscription_id,stripe_payment_intent_id,stripe_invoice_id,plan_code,paid_at)
                VALUES(11,'booked','subscription_upgrade','test_user','completed','hkd',18900,
                    'sub_due','pi_due','in_due','pro_monthly',NOW())
                """);
        db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id,invoice_id)
                VALUES('test_user','ai_detection','upgrade_grant','sub_due','invoice','in_due','in_due')
                """);
        boolean manual=scenario.startsWith("manual");
        if ("unpaid_before".equals(scenario)) db.update("UPDATE user_subscriptions SET status='unpaid' WHERE id=1");
        if (manual) {
            db.update("UPDATE recharge_orders SET stripe_invoice_id=NULL, stripe_session_id='cs_due', order_type='subscription_upgrade_manual', target_plan_code='pro_monthly', upgrade_effective_at='2026-12-14 16:12:20' WHERE id=11");
            db.update("UPDATE quota_ledger SET source_type='checkout_upgrade',source_id='booked',invoice_id=NULL WHERE subscription_id='sub_due'");
        }
        insertAddon(1,"test_user","active","addon",700,LocalDateTime.now().plusYears(1));
        db.update("UPDATE user_addon_grants SET paused_at=NULL WHERE id=1");
        f.quota().resumeEligibleAddons("test_user","sub_due","subscription:sub_due:resume-addons:in_due");
        if ("older_pause".equals(scenario)) insertAddon(2,"test_user","paused","addon",800,LocalDateTime.now().plusYears(1));
        if ("overlap_before".equals(scenario)) {
            insertAddon(2,"test_user","disputed","addon",800,LocalDateTime.now().plusYears(1));
            db.update("UPDATE user_addon_grants SET pre_dispute_status='active' WHERE id=2");
        }
        var grants = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(grants.getIfAvailable()).thenReturn(f.quota());
        var plan = new com.studyagent.infra.entity.SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly");plan.setTier("pro");plan.setBillingInterval("month");plan.setStripePriceId("price_b32");
        var plans=org.mockito.Mockito.mock(SubscriptionPlanMapper.class);
        org.mockito.Mockito.when(plans.selectOne(org.mockito.ArgumentMatchers.any())).thenReturn(plan);
        var webhook=org.mockito.Mockito.spy(new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),plans,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),grants,org.mockito.Mockito.mock(ObjectProvider.class),
                org.mockito.Mockito.mock(ObjectProvider.class),new DataSourceTransactionManager(ds),
                org.mockito.Mockito.mock(BillingPricingService.class),org.mockito.Mockito.mock(ZonePricingSelectionService.class)));
        ReflectionTestUtils.setField(webhook,"refundGateway",f.stripe());
        var sub=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_due","customer":"cus_due","status":"active","currency":"hkd","latest_invoice":"in_due",
                 "metadata":{"clerk_user_id":"test_user"},"cancel_at_period_end":true,
                 "current_period_start":1797264740,"current_period_end":1799943140,
                 "items":{"data":[{"id":"si_due","quantity":1,"price":{"id":"price_b32","recurring":{"interval":"month"}}}]}}
                """,com.stripe.model.Subscription.class);
        org.mockito.Mockito.doReturn(sub).when(webhook).retrieveStripeSubscription("sub_due");
        org.mockito.Mockito.doReturn(StripeBillingWebhookService.ResolvedSubscriptionPlan.legacy(plan)).when(webhook).resolveSubscriptionPlan(sub);
        var invoice=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"in_due","object":"invoice","subscription":"sub_due","customer":"cus_due","amount_paid":18900,
                 "currency":"hkd","billing_reason":"subscription_update","status":"paid","paid":true,"payment_intent":"pi_due"}
                """,com.stripe.model.Invoice.class);
        if (manual) { invoice.setAmountPaid(0L);invoice.setPaymentIntent(null); }
        org.mockito.Mockito.doReturn(invoice).when(webhook).retrieveStripeInvoice("in_due");
        org.mockito.Mockito.when(f.stripe().readInvoiceHeader("in_due")).thenReturn(invoice);
        var charge=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"ch_due","object":"charge","customer":"cus_due","currency":"hkd","invoice":"in_due","payment_intent":"pi_due",
                 "paid":true,"captured":true,"status":"succeeded","amount":18900,"amount_captured":18900,"amount_refunded":0}
                """,com.stripe.model.Charge.class);
        if (manual) {
            charge.setInvoice(null);
            var page=com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"cs_due","customer":"cus_due","currency":"hkd","status":"complete","payment_status":"paid",
                     "amount_total":18900,"payment_intent":"pi_due","metadata":{"purchase_type":"subscription_upgrade_manual",
                     "clerk_user_id":"test_user","upgrade_order_no":"booked","current_subscription_id":"sub_due"}}
                    """,com.stripe.model.checkout.Session.class);
            if ("manual_wrong_session".equals(scenario)) page.setPaymentIntent("pi_else");
            org.mockito.Mockito.when(f.stripe().readCheckout("cs_due")).thenReturn(page);
        }
        var dispute=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"dp_due","object":"dispute","charge":"ch_due","payment_intent":"pi_due","amount":18900,
                 "currency":"hkd","status":"needs_response"}
                """,com.stripe.model.Dispute.class);
        switch(scenario) {
            case "warning_needs_response","warning_closed","unexpected" -> dispute.setStatus(scenario);
            case "amount" -> dispute.setAmount(1L);
            case "currency" -> dispute.setCurrency("usd");
            case "customer" -> charge.setCustomer("cus_else");
            case "invoice" -> charge.setInvoice("in_else");
            case "wrong_pi" -> charge.setPaymentIntent("pi_else");
            case "remote_period" -> sub.setCurrentPeriodStart(1797265740L);
            case "other_subscription" -> sub.setId("sub_else");
            case "refunded" -> charge.setAmountRefunded(18900L);
        }
        org.mockito.Mockito.when(f.stripe().readCharge("ch_due")).thenReturn(charge);
        org.mockito.Mockito.when(f.stripe().readDispute("dp_due")).thenReturn(dispute);
        java.util.function.BiFunction<String,String,com.stripe.model.Event> event=(key,type)->com.stripe.net.ApiResource.GSON.fromJson(
                "{\"id\":\"evt_"+key+"\",\"type\":\"charge.dispute."+type+"\",\"data\":{\"object\":"+dispute.toJson()+"}}",com.stripe.model.Event.class);
        boolean accepted=java.util.Set.of("won","withdrawn","lost","late","older_pause","missing_pause","overlap_before","overlap_after","conflicting_win","other_dispute","new_invoice","refund_before_win","manual").contains(scenario);
        var created=event.apply("create","created");
        assertEquals(accepted,webhook.process(created));
        if (!accepted) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
            assertEquals("unpaid_before".equals(scenario)?"unpaid":"active",db.queryForObject("SELECT status FROM user_subscriptions WHERE id=1",String.class));
            assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='active'"));
            return;
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE status='unpaid'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE id=1 AND status='paused'"));
        assertTrue(webhook.process(event.apply("withdraw","funds_withdrawn")));
        if ("missing_pause".equals(scenario)) db.update("UPDATE quota_ledger SET biz_context=NULL WHERE idempotency_key='dispute:dp_due:pause-addons'");
        if ("new_invoice".equals(scenario)) {
            invoice.setId("in_another");
            var fresh=com.stripe.net.ApiResource.GSON.fromJson("{\"id\":\"evt_next\",\"type\":\"invoice.paid\",\"data\":{\"object\":"+invoice.toJson()+"}}",com.stripe.model.Event.class);
            assertFalse(webhook.process(fresh));
            assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='review_required'"));
            return;
        }
        if ("other_dispute".equals(scenario)) db.update("UPDATE recharge_orders SET failure_reason='charge.dispute.created:dp_other' WHERE id=11");
        if ("refund_before_win".equals(scenario)) org.mockito.Mockito.when(f.stripe().hasPaymentRefund("pi_due")).thenReturn(true);
        dispute.setStatus("lost".equals(scenario)?"lost":"won");
        if ("overlap_after".equals(scenario)) db.update("UPDATE user_addon_grants SET status='disputed',pre_dispute_status='paused' WHERE id=1");
        boolean restored=!java.util.Set.of("lost","other_dispute","refund_before_win","missing_pause","overlap_before","overlap_after","conflicting_win").contains(scenario);
        var closed=event.apply("close","closed");
        if ("conflicting_win".equals(scenario)) {
            dispute.setStatus("lost");
            closed=event.apply("invalid","funds_reinstated");
            dispute.setStatus("won");
        }
        assertEquals(restored,webhook.process(closed));
        if (restored) assertTrue(webhook.process(event.apply("again","funds_reinstated")));
        assertEquals(restored?"active":"unpaid",db.queryForObject("SELECT status FROM user_subscriptions WHERE id=1",String.class));
        assertEquals("overlap_after".equals(scenario)?"disputed":restored?"active":"paused",db.queryForObject("SELECT status FROM user_addon_grants WHERE id=1",String.class));
        if ("older_pause".equals(scenario)) assertEquals("paused",db.queryForObject("SELECT status FROM user_addon_grants WHERE id=2",String.class));
        assertEquals(restored?"completed":"disputed",db.queryForObject("SELECT status FROM recharge_orders WHERE id=11",String.class));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE cancel_at_period_end=1"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='upgrade_grant'"));
        assertEquals(restored?1:0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE idempotency_key='dispute:dp_due:resume-addons'"));
    }

    private PaymentFixture s05OpenReplacementFixture() throws Exception {
        var fixture=paymentFixture(false);paymentReads(fixture.stripe(),java.util.Map.of("in_test",unpaidSgdSnapshot()),false);
        try(Connection c=ds.getConnection();Statement q=c.createStatement()){
            q.executeUpdate("UPDATE subscription_payment_recoveries SET currency='sgd',amount_due_minor=3499,amount_paid_minor=0,amount_remaining_minor=3499,first_failed_at='2026-11-04 10:00:00',deadline_at='2026-12-04 10:00:00' WHERE id=1");
            q.executeUpdate("UPDATE user_subscriptions SET stripe_customer_id='cus_test',stripe_subscription_id='sub_test',payment_recovery_id=1,plan_code='pro_monthly',tier='pro',status='past_due',stripe_schedule_id=NULL WHERE id=1");
            q.executeUpdate("INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,target_plan_code,currency,price_cents,quoted_amount_cents,status) VALUES('s05_order','subscription_replacement','test_user','pro_monthly','sgd',3499,3499,'pending')");
            q.executeUpdate("INSERT INTO subscription_payment_recovery_replacements(recovery_id,clerk_user_id,old_subscription_id,order_no,target_plan_code,state,active_subscription_key,checkout_session_id,paused_at,expires_at,quote_snapshot,version) VALUES(1,'test_user','sub_test','s05_order','pro_monthly','OPEN','sub_test','cs_s05_expired','2026-11-11 09:50:00','2026-11-11 10:31:00','{\"line_items\":[{\"price\":\"price_admit\",\"quantity\":1}]}',0)");
            for(int slot=1;slot<=4;slot++){
                LocalDateTime at=NOW.plusDays(7L*(slot-1));
                q.executeUpdate("INSERT INTO subscription_payment_recovery_actions(id,recovery_id,action_type,action_key,target_id,retry_slot,scheduled_at,next_run_at,payload_json) VALUES("+slot+",1,'RETRY_PAY','s05-retry-"+slot+"','in_test',"+slot+",'"+at+"','"+at+"','{}')");
            }
        }
        org.mockito.Mockito.when(fixture.stripe().readCheckout("cs_s05_expired")).thenReturn(s05ExpiredSession());return fixture;
    }
    private static SubscriptionRecoveryStripeGateway.Snapshot unpaidSgdSnapshot(){
        var snapshot=admissionSnapshot();
        long t0=NOW.minusDays(7).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond();
        long t0End=NOW.minusDays(7).plusMonths(1).atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toEpochSecond();
        snapshot.invoice().setId("in_test");snapshot.invoice().setCustomer("cus_test");snapshot.invoice().setSubscription("sub_test");
        snapshot.invoice().setCurrency("sgd");snapshot.invoice().setAmountDue(3499L);snapshot.invoice().setAmountPaid(0L);snapshot.invoice().setAmountRemaining(3499L);
        snapshot.invoice().setTotal(3499L);snapshot.invoice().setSubtotal(3499L);snapshot.invoice().setStatus("open");snapshot.invoice().setAutoAdvance(false);
        snapshot.invoice().setCreated(t0);snapshot.invoice().setPaymentIntent("pi_test");
        snapshot.subscription().setId("sub_test");snapshot.subscription().setCustomer("cus_test");snapshot.subscription().setCurrency("sgd");
        snapshot.subscription().setCurrentPeriodStart(t0);snapshot.subscription().setCurrentPeriodEnd(t0End);
        var line=snapshot.lines().get(0);line.setSubscription("sub_test");line.setCurrency("sgd");line.getPrice().setCurrency("sgd");line.getPrice().setUnitAmount(3499L);line.getPeriod().setStart(t0);line.getPeriod().setEnd(t0End);
        snapshot.paymentIntent().setId("pi_test");snapshot.paymentIntent().setCurrency("sgd");snapshot.paymentIntent().setAmountReceived(0L);snapshot.paymentIntent().setLatestCharge("ch_test");
        snapshot.charge().setId("ch_test");snapshot.charge().setCurrency("sgd");snapshot.charge().setAmount(3499L);snapshot.charge().setAmountCaptured(0L);snapshot.charge().setInvoice("in_test");snapshot.charge().setPaymentIntent("pi_test");
        return new SubscriptionRecoveryStripeGateway.Snapshot(snapshot.invoice(),snapshot.subscription(),null,snapshot.lines(),snapshot.paymentIntent(),snapshot.charge(),NOW.atZone(com.studyagent.common.datetime.DateTimeFormats.APP_ZONE).toInstant());
    }
    private static com.stripe.model.checkout.Session s05ExpiredSession(){
        var session=new com.stripe.model.checkout.Session();session.setId("cs_s05_expired");session.setObject("checkout.session");session.setCustomer("cus_test");session.setStatus("expired");session.setPaymentStatus("unpaid");session.setMetadata(replacementMetadata("s05_order"));return session;
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"resume", "won", "lost", "cash_first", "cash_after",
            "partial", "unsettled", "concurrent", "ineligible", "missing_order", "different_customer", "conflict",
            "refund_in_flight", "dispute_in_flight", "remote_refunded", "ack_in_flight", "partial_full",
            "second_partial", "second_full", "second_dispute", "early_full", "early_legacy", "early_partial_full", "early_dispute", "early_consumed"})
    void frozenTaskReturn(String scenario) throws Exception {
        var sessions = new SqlSessionTemplate(factory);
        var db = new JdbcTemplate(ds);
        var manager = new DataSourceTransactionManager(ds);
        var tx = new TransactionTemplate(manager);
        var users = sessions.getMapper(UserSubscriptionMapper.class);
        var grants = sessions.getMapper(UserAddonGrantMapper.class);
        var ledgers = sessions.getMapper(QuotaLedgerMapper.class);
        var orders = sessions.getMapper(RechargeOrderMapper.class);
        var access = org.mockito.Mockito.mock(com.studyagent.service.domain.billing.PaymentRecoveryAccessService.class);
        org.mockito.Mockito.when(access.resolveForUpdate("test_user", "sub_test")).thenReturn(
                com.studyagent.service.domain.billing.PaymentRecoveryAccess.none());
        var stripe = org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        var scheduled = new com.studyagent.infra.service.DeferredAddonReturns(grants, orders, users, ledgers,
                sessions.getMapper(StripeWebhookEventMapper.class), access, stripe, manager);
        var addons = new com.studyagent.infra.service.AddonGrantServiceImpl(null, grants, ledgers, users);
        ReflectionTestUtils.setField(addons,"rechargeOrderMapper",orders);
        var quota = new com.studyagent.infra.service.QuotaDomainServiceImpl(null, null,
                sessions.getMapper(UserAiQuotaMapper.class), ledgers, grants,
                sessions.getMapper(QuotaLedgerAllocationMapper.class), null, addons, users);
        db.update("UPDATE user_subscriptions SET status='active',stripe_customer_id='cus_test',stripe_subscription_id='sub_test'");
        db.update("INSERT INTO user_ai_quotas(clerk_user_id,feature_code,free_balance,plan_balance,paid_balance,version) VALUES('test_user','task_create',0,4,0,0)");
        db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,clerk_user_id,status,feature_code,addon_code,package_code,
                    quota_amount,price_cents,currency,stripe_session_id,stripe_payment_intent_id,paid_at)
                VALUES(7,'RO_test','addon','test_user','completed','task_create','three','three',3,1200,'sgd','cs_orig','pi_orig',NOW())
                """);
        db.update("""
                INSERT INTO user_addon_grants(id,clerk_user_id,feature_code,grant_type,addon_code,status,source_order_id,
                    initial_amount,remaining_amount,stripe_session_id,stripe_payment_intent_id,purchased_at,expires_at)
                VALUES(9,'test_user','task_create','addon','three','active',7,3,1,'cs_orig','pi_orig',NOW(),DATE_ADD(NOW(),INTERVAL 30 DAY))
                """);
        db.update("INSERT INTO quota_ledger(id,clerk_user_id,feature_code,ledger_type,amount,source_type,source_id) VALUES(501,'test_user','task_create','consume',-2,'task','task1')");
        db.update("INSERT INTO quota_ledger_allocations(id,quota_ledger_id,pool_type,grant_id,amount,source_period_end) VALUES(60,501,'addon',9,2,DATE_SUB(NOW(),INTERVAL 1 DAY))");
        boolean disputed = "won".equals(scenario) || "lost".equals(scenario);
        if (disputed) {
            tx.executeWithoutResult(t -> addons.freezeForDispute("pi_orig","dp_orig"));
            db.update("UPDATE recharge_orders SET status='disputed',failure_reason='charge.dispute.created:dp_orig'");
            var dispute = new com.stripe.model.Dispute();
            dispute.setId("dp_orig"); dispute.setPaymentIntent("pi_orig"); dispute.setCharge("ch_orig");
            dispute.setStatus("lost".equals(scenario) ? "lost" : "under_review");
            org.mockito.Mockito.when(stripe.readDispute("dp_orig")).thenReturn(dispute);
        } else {
            tx.executeWithoutResult(t -> addons.pauseAllAt("test_user", "sub_test", "payment:pause",java.time.Instant.now()));
        }
        db.update("UPDATE user_addon_grants SET expires_at=DATE_SUB(NOW(),INTERVAL 1 DAY) WHERE id=9");
        tx.executeWithoutResult(t -> addons.expireEligible("test_user","task_create","balance_query"));
        if (scenario.startsWith("early_")) {
            boolean legacy = scenario.equals("early_legacy");
            if (legacy) db.update("UPDATE user_addon_grants SET source_order_id=NULL WHERE id=9");
            tx.executeWithoutResult(t -> addons.resumeEligibleAt("test_user","sub_test","payment:resume",java.time.Instant.now()));
            tx.executeWithoutResult(t -> quota.refund(501,"failed"));
            tx.executeWithoutResult(t -> quota.refund(501,"failed_again"));
            assertEquals(1,scalar("""
                    SELECT COUNT(*) FROM user_addon_grants WHERE migration_key='task-return:9:501:60'
                      AND status='active' AND remaining_amount=2 AND TIMESTAMPDIFF(DAY,purchased_at,expires_at)=30
                    """));
            assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='refund' AND amount=2"));
            long child = scalar("SELECT id FROM user_addon_grants WHERE status='active'");
            assertEquals(legacy ? null : 7L, grants.selectById(child).getSourceOrderId());
            if (scenario.equals("early_partial_full")) {
                tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","partial",800,1200));
                assertEquals(1,scalar("SELECT remaining_amount FROM user_addon_grants WHERE id="+child));
            } else if (scenario.equals("early_dispute")) {
                tx.executeWithoutResult(t -> addons.freezeForDispute("pi_orig","dp_orig"));
                assertEquals(2,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='disputed'"));
                db.update("UPDATE recharge_orders SET status='disputed',failure_reason='charge.dispute.created:dp_orig'");
                tx.executeWithoutResult(t -> addons.restoreAfterDispute("pi_orig","dp_orig"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='active' AND remaining_amount=2"));
            } else if (scenario.equals("early_consumed")) {
                db.update("UPDATE user_addon_grants SET status='depleted',remaining_amount=0 WHERE id=?",child);
                db.update("INSERT INTO quota_ledger(id,clerk_user_id,feature_code,ledger_type,amount,source_type,source_id) VALUES(701,'test_user','task_create','consume',-2,'task','task2')");
                db.update("INSERT INTO quota_ledger_allocations(id,quota_ledger_id,pool_type,grant_id,amount,source_period_end) VALUES(80,701,'compensation',?,2,DATE_ADD(NOW(),INTERVAL 30 DAY))",child);
            }
            insertAddon(82,"test_user","active","addon",8,NOW.plusYears(5));
            tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","refund2",1200,1200));
            if (scenario.equals("early_consumed")) tx.executeWithoutResult(t -> quota.refund(701,"second_failed"));
            assertEquals(2,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='refunded' AND remaining_amount=0"));
            assertEquals(0,scalar("SELECT quota_debt_amount FROM user_addon_grants WHERE id=9"));
            assertEquals(8,scalar("SELECT SUM(remaining_amount) FROM user_addon_grants WHERE status='active'"));
            assertEquals(4,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='task_create'"));
            return;
        }
        tx.executeWithoutResult(t -> quota.refund(501,"failed"));
        tx.executeWithoutResult(t -> quota.refund(501,"failed_again"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='return_held' AND remaining_amount=0 AND initial_amount=2 AND source_order_id=7 AND migration_key='task-return:9:501:60'"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='refund' AND amount=0"));
        scheduled.settleDue();
        if ("lost".equals(scenario)) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='return_review'"));
            return;
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='return_held'"));
        if ("cash_first".equals(scenario) || "partial_full".equals(scenario)) {
            if ("partial_full".equals(scenario))
                tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","refund0",800,1200));
            tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","refund1",1200,1200));
            assertEquals(0,scalar("SELECT quota_debt_amount FROM user_addon_grants WHERE id=9"));
            scheduled.settleDue();
            assertEquals(2,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='refunded' AND remaining_amount=0"));
            return;
        }
        if (disputed) {
            tx.executeWithoutResult(t -> addons.restoreAfterDispute("pi_orig","dp_orig"));
            db.update("UPDATE recharge_orders SET status='completed',failure_reason='dispute_won:dp_orig'");
            stripe.readDispute("dp_orig").setStatus("won");
        } else {
            tx.executeWithoutResult(t -> addons.resumeEligibleAt("test_user","sub_test","payment:resume",java.time.Instant.now()));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE id=9 AND status='expired'"));
        var page = new com.stripe.model.checkout.Session();
        page.setId("cs_orig");page.setCustomer("cus_test");page.setClientReferenceId("test_user");
        page.setPaymentIntent("pi_orig");page.setStatus("complete");page.setPaymentStatus("paid");
        page.setCurrency("sgd");page.setAmountTotal(1200L);page.setMode("payment");
        page.setMetadata(java.util.Map.of("clerk_user_id","test_user","purchase_type","addon","addon_code","three"));
        org.mockito.Mockito.when(stripe.readCheckout("cs_orig")).thenReturn(page);
        var payment = new com.stripe.model.PaymentIntent();
        payment.setId("pi_orig");payment.setCustomer("cus_test");payment.setCurrency("sgd");payment.setStatus("succeeded");
        payment.setAmountReceived(1200L);payment.setLatestCharge("ch_orig");
        org.mockito.Mockito.when(stripe.readUpgradePayment("pi_orig")).thenReturn(payment);
        var charge = new com.stripe.model.Charge();
        charge.setId("ch_orig");charge.setAmount(1200L);charge.setPaid(true);charge.setStatus("succeeded");
        charge.setAmountCaptured(1200L);charge.setCaptured(true);charge.setPaymentIntent("pi_orig");
        charge.setCurrency("sgd");charge.setCustomer("cus_test");charge.setDisputed(disputed);
        charge.setAmountRefunded(0L);charge.setRefunded(false);
        org.mockito.Mockito.when(stripe.readCharge("ch_orig")).thenReturn(charge);
        if ("conflict".equals(scenario)) charge.setRefunded(true);
        if ("different_customer".equals(scenario)) payment.setCustomer("cus_other");
        if ("missing_order".equals(scenario)) db.update("DELETE FROM recharge_orders");
        if ("ineligible".equals(scenario)) db.update("UPDATE user_subscriptions SET status='canceled'");
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        if (java.util.Set.of("partial","unsettled","remote_refunded").contains(scenario)) {
            boolean full = "remote_refunded".equals(scenario);
            var receipt = new com.stripe.model.Refund();
            receipt.setId("re_test");receipt.setCharge("ch_orig");receipt.setPaymentIntent("pi_orig");
            receipt.setAmount(full ? 1200L : 800L);receipt.setCurrency("sgd");
            receipt.setStatus("unsettled".equals(scenario) ? "pending" : "succeeded");
            receipts.add(receipt);charge.setRefunded(full);charge.setAmountRefunded(receipt.getAmount());
            if ("partial".equals(scenario)) {
                tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","partial",800,1200));
                db.update("UPDATE recharge_orders SET status='partially_refunded'");
            }
        }
        org.mockito.Mockito.when(stripe.listChargeRefunds("ch_orig")).thenAnswer(c -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if (scenario.endsWith("_in_flight")) {
                db.update("""
                        INSERT IGNORE INTO stripe_webhook_events(event_id,event_type,status,payload_json)
                        VALUES('evt_reversal',?,?,'{"data":{"object":{"id":"re_new","payment_intent":"pi_orig","status":"pending"}}}')
                        """,scenario.startsWith("dispute") ? "charge.dispute.created" : "refund.created",
                        scenario.startsWith("ack") ? "succeeded" : "received");
            }
            return receipts;
        });
        if ("concurrent".equals(scenario)) {
            var pool = Executors.newFixedThreadPool(2);
            try {
                var gate = new CountDownLatch(1);
                Callable<Void> scan = () -> {gate.await(); scheduled.settleDue();return null;};
                var a=pool.submit(scan);var b=pool.submit(scan);gate.countDown();
                a.get(8,TimeUnit.SECONDS);b.get(8,TimeUnit.SECONDS);
            } finally { pool.shutdownNow(); }
        } else scheduled.settleDue();
        scheduled.settleDue();
        int expected = switch (scenario) {
            case "resume","won","cash_after","concurrent","second_partial","second_full","second_dispute" -> 2;
            case "partial" -> 1;
            default -> 0;
        };
        assertEquals(expected,scalar("SELECT COALESCE(SUM(remaining_amount),0) FROM user_addon_grants WHERE status='active'"));
        assertEquals(expected > 0 ? 1 : 0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='compensation_grant'"));
        if (expected>0) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='active' AND TIMESTAMPDIFF(SECOND,purchased_at,expires_at)=2592000"));
            assertEquals(0,scalar("SELECT quota_debt_amount FROM user_addon_grants WHERE id=9"));
        }
        if (scenario.startsWith("second_")) {
            long child = scalar("SELECT id FROM user_addon_grants WHERE status='active'");
            db.update("UPDATE user_addon_grants SET status='depleted',remaining_amount=0 WHERE id=?",child);
            db.update("INSERT INTO quota_ledger(id,clerk_user_id,feature_code,ledger_type,amount,source_type,source_id) VALUES(701,'test_user','task_create','consume',-2,'task','task2')");
            db.update("INSERT INTO quota_ledger_allocations(id,quota_ledger_id,pool_type,grant_id,amount,source_period_end) VALUES(80,701,'addon',?,2,DATE_ADD(NOW(),INTERVAL 30 DAY))",child);
            if (scenario.equals("second_dispute")) {
                tx.executeWithoutResult(t -> addons.freezeForDispute("pi_orig","dp_second"));
                db.update("UPDATE recharge_orders SET status='disputed',failure_reason='charge.dispute.created:dp_second'");
            } else {
                tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","refund3",
                        scenario.equals("second_partial") ? 800 : 1200,1200));
            }
            tx.executeWithoutResult(t -> quota.refund(701,"second_failed"));
            tx.executeWithoutResult(t -> quota.refund(701,"second_failed_again"));
            assertEquals(0,scalar("SELECT quota_debt_amount FROM user_addon_grants WHERE id=9"));
            assertEquals(scenario.equals("second_partial") ? 1 : 0,
                    scalar("SELECT COALESCE(SUM(remaining_amount),0) FROM user_addon_grants WHERE status='active'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE idempotency_key='refund:701'"));
        }
        if ("cash_after".equals(scenario)) {
            insertAddon(82,"test_user","active","addon",8,NOW.plusYears(5));
            tx.executeWithoutResult(t -> addons.adjustForRefund("pi_orig","refund2",1200,1200));
            assertEquals(2,scalar("SELECT COUNT(*) FROM user_addon_grants WHERE status='refunded' AND remaining_amount=0"));
            assertEquals(8,scalar("SELECT remaining_amount FROM user_addon_grants WHERE id=82"));
        }
        assertEquals(4,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='task_create'"));
    }

    @AfterAll static void cleanup() throws Exception {
        if(ds==null)return;
        try {
            if(created)try(Connection c=ds.getConnection();Statement s=c.createStatement()) {
                s.execute("DROP TABLE IF EXISTS quota_ledger_allocations,billing_checkout_attempts,stripe_webhook_events,study_passes,study_pass_products,user_addon_grants,quota_ledger,user_ai_quotas,recharge_orders,subscription_payment_recovery_actions,subscription_payment_recovery_replacements,subscription_payment_recoveries,user_subscriptions,subscription_price_rollouts");
            }
        }finally{ds.close();}
    }

    @Test void staleMailPreparationCannotOverwriteAnotherWorkersClaimOrBackoff() throws Exception {
        var now=com.studyagent.common.datetime.DateTimeFormats.now().withNano(0);
        try(Connection c=ds.getConnection();var insert=c.prepareStatement("""
                INSERT INTO subscription_payment_recovery_actions
                    (id,recovery_id,action_type,action_key,target_id,scheduled_at,next_run_at,payload_json,status,provider_idempotency_key)
                VALUES(1,1,'SEND_EMAIL','prepare','in_test',?,?,'{}','READY','prepare')
                """)){
            insert.setTimestamp(1,Timestamp.valueOf(now));insert.setTimestamp(2,Timestamp.valueOf(now));insert.executeUpdate();
        }
        try(var one=factory.openSession(true);var two=factory.openSession(true)){
            var a=one.getMapper(SubscriptionRecoveryActionMapper.class);
            var b=two.getMapper(SubscriptionRecoveryActionMapper.class);
            var next=now.plusMinutes(5);
            assertEquals(1,a.recordMailPreparationFailure(1,0,1,"READY","MAIL_ADDRESS_UNAVAILABLE",next,now));
            assertEquals(0,b.recordMailPreparationFailure(1,0,1,"REVIEW","CLERK_USER_NOT_FOUND",now,now));
            assertEquals(0,b.claim(1,1,"early",next,now));
            assertEquals(0,b.recordMailPreparationFailure(1,1,2,"REVIEW","CLERK_USER_NOT_FOUND",now,now));
            assertEquals(1,b.claim(1,1,"winner",next.plusMinutes(1),next));
            assertEquals(0,a.recordMailPreparationFailure(1,1,2,"REVIEW","CLERK_USER_NOT_FOUND",next,next));
            var row=a.selectByKey("prepare");
            assertEquals("winner",row.getLeaseToken());
            assertEquals(1L,((Number)SubscriptionRecoveryStripeGateway.thaw(row.getResultJson()).get("email_prepare_failures")).longValue());
            assertEquals(0,row.getTransportAttempts());assertNull(row.getFirstDispatchedAt());
        }
    }

    @ParameterizedTest
    @CsvSource({"succeeded,refunded", "coupon,refunded", "timeout,refunded", "wrong_checkout,review_required",
            "late_charge,review_required", "rollback,review_required", "remote_first,refunded", "local_first,refunded", "pending,review_required", "failed,review_required",
            "canceled,review_required", "requires_action,review_required", "missing,review_required",
            "partial,review_required", "wrong_pi,review_required", "wrong_currency,review_required"})
    void renewedPeriodRefundNeedsConfirmedReceipt(String response, String expected) throws Exception {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var sessions = new SqlSessionTemplate(factory);
        var orders = sessions.getMapper(RechargeOrderMapper.class);
        var start = LocalDateTime.of(2027,1,1,0,0);
        db.update("""
                UPDATE user_subscriptions SET stripe_customer_id='cus_test',stripe_subscription_id='sub_test',
                  status='active',plan_code='basic_monthly',current_period_start=?,current_period_end=?,
                  current_period_time_zone='UTC',cancel_at_period_end=1,pending_upgrade_order_no='upgrade'
                WHERE id=1
                """, start, start.plusMonths(1));
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_session_id,stripe_subscription_id,
                  plan_code,target_plan_code,status,currency,price_cents,quoted_amount_cents,switch_attempts,biz_context)
                VALUES ('upgrade','subscription_upgrade_manual','test_user','cs_upgrade','sub_test',
                  'basic_monthly','pro_monthly','pending','sgd',3499,3499,0,
                  '{"snapshot_version":2,"old_period_start":"2026-12-01T00:00","old_period_end":"2027-01-01T00:00","old_period_time_zone":"UTC","current_net_paid_cents":2299}')
                """);
        if ("rollback".equals(response)) {
            db.update("UPDATE recharge_orders SET biz_context=NULL WHERE order_no='upgrade'");
            db.update("UPDATE user_subscriptions SET status='past_due' WHERE id=1");
        }
        if ("remote_first".equals(response))
            db.update("UPDATE user_subscriptions SET current_period_start=?,current_period_end=? WHERE id=1",start.minusMonths(1),start);
        var checkout = new com.stripe.model.checkout.Session();
        checkout.setId("cs_upgrade");
        checkout.setCurrency("sgd");
        checkout.setAmountTotal("coupon".equals(response) ? 2799L : 3499L);
        checkout.setPaymentStatus("paid");
        checkout.setPaymentIntent("pi_upgrade");
        checkout.setMetadata(java.util.Map.of("purchase_type","subscription_upgrade_manual","clerk_user_id","test_user",
                "upgrade_order_no","upgrade","current_subscription_id","sub_test"));
        var remote = new com.stripe.model.Subscription();
        remote.setId("sub_test");
        remote.setCustomer("cus_test");
        remote.setStatus("active");
        remote.setCurrentPeriodStart(start.toEpochSecond(java.time.ZoneOffset.UTC));
        remote.setCurrentPeriodEnd(start.plusMonths(1).toEpochSecond(java.time.ZoneOffset.UTC));
        remote.setCancelAtPeriodEnd(true);
        if ("local_first".equals(response)) {
            remote.setCurrentPeriodStart(start.minusMonths(1).toEpochSecond(java.time.ZoneOffset.UTC));
            remote.setCurrentPeriodEnd(start.toEpochSecond(java.time.ZoneOffset.UTC));
        }
        var webhook = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class), null, null, orders,
                org.mockito.Mockito.mock(AnalyticsService.class), null, org.mockito.Mockito.mock(ObjectProvider.class),
                null, tx, null, null) {
            @Override com.stripe.model.PaymentIntent retrieveStripePaymentIntent(String id) {
                var pi = new com.stripe.model.PaymentIntent();
                pi.setId(id);
                pi.setStatus("succeeded");
                pi.setAmountReceived(3499L);
                pi.setCurrency("sgd");
                pi.setLatestCharge("ch_upgrade");
                return pi;
            }
            @Override com.stripe.model.Charge retrieveStripeCharge(String id) {
                var ch = new com.stripe.model.Charge();
                ch.setId(id);
                ch.setPaymentIntent("pi_upgrade");
                ch.setPaid(true);
                ch.setAmount(3499L);
                ch.setAmountCaptured(3499L);
                ch.setCaptured(true);
                ch.setDisputed(false);
                ch.setCurrency("sgd");
                ch.setAmountRefunded(3499L);
                ch.setRefunded(true);
                return ch;
            }
            @Override com.stripe.model.checkout.Session retrieveStripeCheckoutSession(String id) {
                assertEquals("cs_upgrade",id);
                if ("wrong_checkout".equals(response)) {
                    var different = new com.stripe.model.checkout.Session();
                    different.setId(id);
                    different.setPaymentStatus("paid");
                    different.setPaymentIntent("pi_other");
                    return different;
                }
                return checkout;
            }
            @Override com.stripe.model.Subscription retrieveStripeSubscription(String id) {
                assertEquals("sub_test",id);
                return remote;
            }
            @Override com.stripe.model.Subscription updateStripeSubscription(com.stripe.model.Subscription sub,
                    com.stripe.param.SubscriptionUpdateParams params, com.stripe.net.RequestOptions opts) {
                throw new AssertionError("A stale quote cannot change the renewed contract");
            }
        };
        var receipt = new com.stripe.model.Refund();
        receipt.setId("re_upgrade");
        receipt.setPaymentIntent("wrong_pi".equals(response) ? "pi_other" : "pi_upgrade");
        receipt.setAmount("partial".equals(response) ? 100L : checkout.getAmountTotal());
        receipt.setCurrency("wrong_currency".equals(response) ? "usd" : "sgd");
        receipt.setStatus(switch (response) {
            case "wrong_pi","partial","wrong_currency","wrong_checkout","coupon","timeout","rollback","remote_first","local_first" -> "succeeded";
            case "late_charge" -> "pending";
            case "missing" -> null;
            default -> response;
        });
        try (var refunds = org.mockito.Mockito.mockStatic(com.stripe.model.Refund.class)) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            refunds.when(() -> com.stripe.model.Refund.create(org.mockito.Mockito.any(com.stripe.param.RefundCreateParams.class),
                    org.mockito.Mockito.any(com.stripe.net.RequestOptions.class))).thenAnswer(call -> {
                assertEquals("pi_upgrade",call.getArgument(0,com.stripe.param.RefundCreateParams.class).getPaymentIntent());
                assertEquals("manual-upgrade-refund:cs_upgrade",call.getArgument(1,com.stripe.net.RequestOptions.class).getIdempotencyKey());
                if (calls.incrementAndGet()==1 && "timeout".equals(response))
                    throw new com.stripe.exception.ApiConnectionException("lost refund response");
                return receipt;
            });
            var transaction = new TransactionTemplate(tx);
            Runnable paid = () -> ReflectionTestUtils.invokeMethod(webhook, "handleCheckoutCompleted",
                    "evt_upgrade", "checkout.session.completed", checkout,
                    (java.util.function.Consumer<com.stripe.model.Subscription>) ignored -> fail("Not a subscription sync"));
            transaction.executeWithoutResult(st -> {
                paid.run();
                if ("rollback".equals(response)) st.setRollbackOnly();
            });
            if ("rollback".equals(response)) {
                db.update("UPDATE user_subscriptions SET status='active' WHERE id=1");
                transaction.executeWithoutResult(st -> paid.run());
            }
            if ("timeout".equals(response) || "late_charge".equals(response)) {
                var charge = new com.stripe.model.Charge();
                charge.setId("ch_upgrade");
                charge.setPaymentIntent("pi_upgrade");
                charge.setAmount(3499L);
                charge.setAmountRefunded(3499L);
                transaction.executeWithoutResult(st -> ReflectionTestUtils.invokeMethod(webhook,"handleChargeRefunded","evt_refund",charge));
            }
            if ("remote_first".equals(response) || "local_first".equals(response)) {
                assertEquals(0,calls.get());
                assertEquals("switch_failed",db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='upgrade'",String.class));
                db.update("UPDATE user_subscriptions SET current_period_start=?,current_period_end=? WHERE id=1",start,start.plusMonths(1));
                remote.setCurrentPeriodStart(start.toEpochSecond(java.time.ZoneOffset.UTC));
                remote.setCurrentPeriodEnd(start.plusMonths(1).toEpochSecond(java.time.ZoneOffset.UTC));
            }
            if ("timeout".equals(response)) {
                assertEquals("switch_failed",db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='upgrade'",String.class));
                remote.setCurrentPeriodEnd(null);
            }
            webhook.retryManualUpgradeSwitch("upgrade");
            transaction.executeWithoutResult(st -> paid.run());
            assertEquals("wrong_checkout".equals(response) ? 0 : "timeout".equals(response) ? 2 : 1,calls.get());
        }
        assertEquals(expected,db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='upgrade'",String.class));
        if ("review_required".equals(expected) && !"wrong_checkout".equals(response) && !"rollback".equals(response)) {
            assertTrue(db.queryForObject("SELECT failure_reason FROM recharge_orders WHERE order_no='upgrade'",String.class).contains("re_upgrade"));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_payment_intent_id='pi_upgrade' AND paid_at IS NOT NULL"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE plan_code='basic_monthly' AND status='active' AND cancel_at_period_end=1 AND pending_upgrade_order_no IS NULL"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"pending","checkout_created","checkout_expired","paid","review_required","refunded","switch_failed"})
    void upgradeSchedulerOnlyOwnsConfirmedFailedSwitches(String state) {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_session_id,stripe_subscription_id,
                  status,price_cents,currency,switch_attempts,stripe_payment_intent_id,paid_at)
                VALUES ('upgrade','subscription_upgrade_manual','test_user','cs_upgrade','sub_test',?,3499,'sgd',1,'pi_upgrade',NOW())
                """, state);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var webhook = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class), null, null, sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class), null, org.mockito.Mockito.mock(ObjectProvider.class),
                null, tx, null, null) {
            @Override com.stripe.model.Subscription retrieveStripeSubscription(String id) {
                reads.incrementAndGet();
                assertTrue(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
                throw new IllegalStateException("subscription read timeout");
            }
        };
        webhook.retryManualUpgradeSwitch("upgrade");
        assertEquals("switch_failed".equals(state) ? 1 : 0,reads.get());
        assertEquals(state,db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='upgrade'",String.class));
    }
    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"retry_first","cancellation_first","review_first"})
    void upgradeRetrySerializesWithNewCancellationAndRereadsOrder(String race) throws Exception {
        var db = new JdbcTemplate(ds);
        var tx = new DataSourceTransactionManager(ds);
        var sessions = new SqlSessionTemplate(factory);
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_session_id,stripe_subscription_id,
                  status,price_cents,currency,switch_attempts,stripe_payment_intent_id,paid_at)
                VALUES ('upgrade','subscription_upgrade_manual','test_user','cs_upgrade','sub_test',
                  'switch_failed',3499,'sgd',1,'pi_upgrade',NOW())
                """);
        var waiting = new CountDownLatch(1);
        var users = observeLock(sessions.getMapper(UserSubscriptionMapper.class), UserSubscriptionMapper.class,
                "selectByUserForUpdate", waiting);
        var reads = new java.util.concurrent.atomic.AtomicInteger();
        var worker = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class), users,
                null, null, sessions.getMapper(RechargeOrderMapper.class), org.mockito.Mockito.mock(AnalyticsService.class),
                null, org.mockito.Mockito.mock(ObjectProvider.class), null, tx, null, null) {
            @Override com.stripe.model.Subscription retrieveStripeSubscription(String id) {
                reads.incrementAndGet();
                if ("retry_first".equals(race)) {
                    try (var other=ds.getConnection(); var statement=other.createStatement()) {
                        other.setAutoCommit(false);
                        var locked=assertThrows(SQLException.class, () -> statement.executeQuery(
                                "SELECT id FROM user_subscriptions WHERE id=1 FOR UPDATE NOWAIT"));
                        assertEquals(3572, locked.getErrorCode());
                        other.rollback();
                    } catch (SQLException e) { throw new AssertionError(e); }
                } else {
                    assertTrue(users.selectByUser("test_user").getCancelAtPeriodEnd());
                }
                throw new IllegalStateException("read interruption");
            }
        };
        if ("retry_first".equals(race)) {
            worker.retryManualUpgradeSwitch("upgrade");
            db.update("UPDATE user_subscriptions SET cancel_at_period_end=1 WHERE id=1");
        } else {
            var pool=Executors.newSingleThreadExecutor();
            try (var owner=ds.getConnection(); var statement=owner.createStatement()) {
                owner.setAutoCommit(false);
                statement.executeUpdate("UPDATE user_subscriptions SET cancel_at_period_end=1 WHERE id=1");
                var retry=pool.submit(() -> worker.retryManualUpgradeSwitch("upgrade"));
                assertTrue(waiting.await(5,TimeUnit.SECONDS));
                if ("review_first".equals(race))
                    statement.executeUpdate("UPDATE recharge_orders SET status='review_required' WHERE order_no='upgrade'");
                owner.commit();
                retry.get(6,TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals("review_first".equals(race) ? 0 : 1, reads.get());
        assertEquals("review_first".equals(race) ? "review_required" : "switch_failed",
                db.queryForObject("SELECT status FROM recharge_orders WHERE order_no='upgrade'",String.class));
        assertEquals(1,scalar("SELECT cancel_at_period_end FROM user_subscriptions WHERE id=1"));
    }

    @ParameterizedTest
    @CsvSource({"subscription_cycle,refund.updated","subscription_update,refund.updated",
            "subscription_update,charge.refunded","subscription_update,refund.failed",
            "subscription_update,missing","subscription_update,foreign","subscription_update,pending"})
    void detachedPaidRecoveryMustNotInterceptRenewalRefund(String reason, String type) throws Exception {
        String scenario = type;
        if (java.util.Set.of("missing","foreign","pending").contains(scenario)) type="refund.updated";
        var f = paymentFixture(false);
        var db = new JdbcTemplate(ds);
        var boundary = java.time.Instant.parse("2027-01-27T06:28:34Z");
        var start = LocalDateTime.ofInstant(boundary,java.time.ZoneOffset.UTC);
        long at = boundary.getEpochSecond(), end = at + 365L * 86400;
        db.update("""
                UPDATE subscription_payment_recoveries SET status='PAID',grant_state='GRANTED',review_state='NONE',
                entitlement_invoice_id='in_test',entitlement_start_at='2026-12-27 14:28:34',
                entitlement_end_at='2027-01-27 14:28:34',anchor_sync_state='CONFIRMED',protection_state='RELEASED' WHERE id=1
                """);
        db.update("""
                UPDATE user_subscriptions SET status='active',plan_code='pro_monthly',stripe_schedule_id='sched',
                pending_plan_code='basic_yearly',pending_effective_at=? WHERE id=1
                """, start);
        var plan = new com.studyagent.infra.entity.SubscriptionPlanEntity();
        plan.setPlanCode("basic_yearly"); plan.setBillingInterval("year"); plan.setCurrency("hkd");
        plan.setStripePriceId("price_year"); plan.setPriceCents(10999);
        var plans=(SubscriptionPlanMapper)ReflectionTestUtils.getField(f.service(),"plans");
        org.mockito.Mockito.doReturn(java.util.List.of(plan)).when(plans).selectList(
                org.mockito.ArgumentMatchers.any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
        var next = paidSnapshot("in_year","hkd",10999,true);
        var bill = next.invoice();
        bill.setBillingReason(reason); bill.setStartingBalance(0L); bill.setCreated(at);
        bill.getStatusTransitions().setPaidAt(at);
        var line=next.lines().get(0);
        line.getPrice().setId("price_year"); line.setAmount(10999L);
        line.getPeriod().setStart(at); line.getPeriod().setEnd(end);
        var sub=next.subscription();
        sub.setSchedule("sched"); sub.setStatus("active"); sub.setLatestInvoice("in_year");
        sub.setCurrentPeriodStart(at); sub.setCurrentPeriodEnd(end); sub.setPauseCollection(null);
        sub.getItems().getData().get(0).setPrice(line.getPrice());
        var schedule=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sched","customer":"cus_test","subscription":"sub_test","status":"active","end_behavior":"release",
                 "metadata":{"change_type":"downgrade","clerk_user_id":"test_user","pending_plan_code":"basic_yearly"},
                 "phases":[{"start_date":%d,"end_date":%d,"items":[{"price":"price_year","quantity":1}]}]}
                """.formatted(at,end),com.stripe.model.SubscriptionSchedule.class);
        var charge=next.charge();
        var snapshot=new SubscriptionRecoveryStripeGateway.Snapshot(bill,sub,schedule,next.lines(),next.paymentIntent(),charge,boundary);
        paymentReads(f.stripe(),java.util.Map.of("in_year",snapshot),false);
        assertFalse(f.service().tryProcessEvent(paidEvent("in_year")),"normal handler must receive the new period");
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE payment_recovery_id IS NULL"));
        // Persist the ordinary renewal handler's sale and grant after handoff.
        db.update("""
                UPDATE user_subscriptions SET plan_code='basic_yearly',pending_plan_code=NULL,pending_effective_at=NULL,
                current_period_start=?,current_period_end=?,current_period_time_zone='UTC' WHERE id=1
                """,start,start.plusYears(1));
        db.update("""
                INSERT INTO recharge_orders(order_no,clerk_user_id,order_type,status,paid_at,price_cents,currency,
                    stripe_payment_intent_id,stripe_invoice_id,stripe_subscription_id,plan_code)
                VALUES ('next_cycle','test_user','subscription_renewal','completed',?,10999,'hkd','pi_in_year','in_year','sub_test','basic_yearly')
                """,start);
        db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id,invoice_id,biz_context)
                VALUES ('test_user','task_create','plan_reset','sub_test','invoice','in_year','in_year','{}')
                """);
        boolean failed="refund.failed".equals(type);
        var refund=recoveryRefund("re_year",failed?"failed":"succeeded",10999L);
        refund.setCharge("ch_in_year"); refund.setPaymentIntent("pi_in_year"); refund.setObject("refund");
        charge.setAmountRefunded(failed?0L:10999L); charge.setRefunded(!failed);
        var list=new com.stripe.model.RefundCollection();
        list.setData(java.util.List.of(refund)); list.setHasMore(false); charge.setRefunds(list);
        org.mockito.Mockito.when(f.stripe().readCharge("ch_in_year")).thenReturn(charge);
        org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_in_year")).thenReturn(list.getData());
        org.mockito.Mockito.when(f.stripe().invoiceForPayment("pi_in_year","ch_in_year")).thenReturn(bill);
        var sessions=new SqlSessionTemplate(factory);
        var quotas=org.mockito.Mockito.mock(ObjectProvider.class);
        var quota=org.mockito.Mockito.mock(com.studyagent.service.domain.billing.BillingQuotaGateway.class);
        org.mockito.Mockito.when(quotas.getIfAvailable()).thenReturn(quota);
        var handler=org.mockito.Mockito.spy(new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),plans,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),quotas,org.mockito.Mockito.mock(ObjectProvider.class),null,
                new DataSourceTransactionManager(ds),null,null));
        ReflectionTestUtils.setField(handler,"paymentRecoveryService",f.service());
        ReflectionTestUtils.setField(handler,"refundGateway",f.stripe());
        org.mockito.Mockito.doReturn(sub).when(handler).retrieveStripeSubscription("sub_test");
        org.mockito.Mockito.doReturn(StripeBillingWebhookService.ResolvedSubscriptionPlan.legacy(plan)).when(handler).resolveSubscriptionPlan(sub);
        org.mockito.Mockito.doAnswer(call->{sub.setStatus("canceled");return sub;}).when(handler).cancelStripeSubscription(sub);
        var evt=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_next_refund","object":"event","api_version":"2025-12-15.clover","type":"%s","data":{"object":%s}}
                """.formatted(type,"charge.refunded".equals(type)?charge.toJson():refund.toJson()),com.stripe.model.Event.class);
        if ("missing".equals(scenario) || "foreign".equals(scenario)) {
            if ("missing".equals(scenario)) db.update("DELETE FROM recharge_orders WHERE order_no='next_cycle'");
            else db.update("UPDATE recharge_orders SET clerk_user_id='other' WHERE order_no='next_cycle'");
            assertThrows(IllegalStateException.class,()->handler.process(evt));
            assertEquals(1,scalar("SELECT COUNT(*) FROM stripe_webhook_events WHERE status='failed' AND next_retry_at IS NOT NULL"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE owner_recovery_id IS NOT NULL"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
            org.mockito.Mockito.verifyNoInteractions(quota);
            return;
        }
        if ("pending".equals(scenario)) {
            refund.setStatus("pending");
            var early=com.stripe.net.ApiResource.GSON.fromJson("""
                    {"id":"evt_admit","object":"event","api_version":"2025-12-15.clover","type":"charge.refunded","data":{"object":%s}}
                    """.formatted(charge.toJson()),com.stripe.model.Event.class);
            assertThrows(IllegalStateException.class,()->handler.process(early));
            org.mockito.Mockito.verifyNoInteractions(quota);
            refund.setStatus("succeeded");
        }
        assertEquals(!failed,handler.process(evt));
        if ("pending".equals(scenario)) {
            makeInboxDue();
            assertEquals(1,handler.retryDueEvents(1));
            assertEquals("succeeded",inboxRow().getStatus());
        }
        assertEquals(failed?"review_required":"succeeded",db.queryForObject("SELECT status FROM stripe_webhook_events WHERE event_id='evt_next_refund'",String.class));
        assertEquals(failed?"completed":"refunded",db.queryForObject("SELECT status FROM recharge_orders WHERE stripe_invoice_id='in_year'",String.class));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='GRANTED' AND review_state='NONE'"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE owner_recovery_id IS NOT NULL"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
        if (failed) org.mockito.Mockito.verifyNoInteractions(quota);
        else org.mockito.Mockito.verify(quota).clearPlanQuota("test_user","sub_test","basic_yearly","refund:ch_in_year:plan");
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"invoice.paid","invoice.payment_succeeded","invoice_payment.paid",
            "refund.updated","refund.failed","charge.refunded","resolved_review"})
    void laterReplacementCashNeedsItsOwnReviewWhileFirstInvoiceIsHeld(String type) throws Exception {
        boolean closed = "resolved_review".equals(type);
        if (closed) type = "invoice.paid";
        var f=paymentFixture(false);
        String order="held_first";
        prepareReplacement(f,order);
        var first=replacementPayment(order);
        replacementReads(f,first,false);
        var refund=recoveryRefund("re_first","pending",18900L);
        refund.setCharge("ch_in_replacement");
        refund.setPaymentIntent("pi_in_replacement");
        first.charge().setAmountRefunded(18900L);
        org.mockito.Mockito.when(f.stripe().listChargeRefunds(refund.getCharge())).thenReturn(java.util.List.of(refund));
        assertTrue(f.service().tryProcessEvent(replacementCheckoutEvent(order)));
        var db = new JdbcTemplate(ds);
        assertEquals(1,db.update("""
                UPDATE subscription_payment_recoveries SET review_state=?,review_assignee='operator'
                WHERE id=1 AND review_reason='REPLACEMENT_PAYMENT_FINANCIAL_HOLD'
                """,closed ? "CLOSED" : "IN_PROGRESS"));
        var later=paidSnapshot("in_later","hkd",18900,false);
        later.invoice().setSubscription("sub_replacement");
        later.subscription().setId("sub_replacement");
        later.lines().get(0).setSubscription("sub_replacement");
        later.invoice().getStatusTransitions().setPaidAt(first.subscription().getCurrentPeriodEnd());
        later.lines().get(0).getPeriod().setStart(first.subscription().getCurrentPeriodEnd());
        later.lines().get(0).getPeriod().setEnd(first.subscription().getCurrentPeriodEnd()+30*86400L);
        org.mockito.Mockito.doReturn(later).when(f.stripe()).readInvoice("in_later");
        org.mockito.Mockito.when(f.stripe().readInvoiceHeader("in_later")).thenReturn(later.invoice());
        org.mockito.Mockito.when(f.stripe().invoiceForPayment("pi_in_later","ch_in_later")).thenReturn(later.invoice());
        String object = switch(type) {
            case "invoice_payment.paid" -> """
                    {"id":"inpay_later","object":"invoice_payment","invoice":"in_later"}
                    """;
            case "charge.refunded" -> later.charge().toJson();
            case "refund.updated","refund.failed" -> """
                    {"id":"re_later","object":"refund","charge":"ch_in_later","payment_intent":"pi_in_later",
                    "status":"%s","amount":18900,"currency":"hkd"}
                    """.formatted("refund.failed".equals(type)?"failed":"succeeded");
            default -> later.invoice().toJson();
        };
        var evt=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_later","object":"event","api_version":"2025-12-15.clover","type":"%s","data":{"object":%s}}
                """.formatted(type,object),com.stripe.model.Event.class);
        var sessions=new SqlSessionTemplate(factory);
        var inbox=new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,
                new DataSourceTransactionManager(ds),null,null);
        ReflectionTestUtils.setField(inbox,"paymentRecoveryService",f.service());
        assertFalse(inbox.process(evt));
        assertFalse(inbox.process(evt));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM stripe_webhook_events WHERE event_id='evt_later' AND status='review_required'
                AND last_error LIKE '%in_later%' AND next_retry_at IS NULL AND attempt_count=1
                """));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM recharge_orders WHERE status='review_required' AND failure_reason='replacement_refund_pending'
                AND stripe_invoice_id='in_replacement' AND stripe_payment_intent_id='pi_in_replacement'
                """));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_replacements WHERE state='PROCESSING'"));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND review_state='%s'
                AND review_assignee='operator' AND review_reason='REPLACEMENT_PAYMENT_FINANCIAL_HOLD'
                """.formatted(closed ? "CLOSED" : "IN_PROGRESS")));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='sub_test'"));
        org.mockito.Mockito.verify(f.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @CsvSource({"refund.failed,failed,succeeded", "refund.updated,failed,succeeded",
            "charge.refund.updated,canceled,succeeded", "refund.updated,canceled,pending",
            "refund.failed,failed,other_failure"})
    void switchedFailureNeedsMatchingRefundBeforeRecordingOldCash(String type, String outcome, String initial) throws Exception {
        var both = settleBoth(false);
        var f = both.f();
        var charge = both.old().charge();
        charge.setAmountRefunded(18900L);
        charge.setRefunded(true);
        var receipt = recoveryRefund("re_old", "pending".equals(initial) ? "pending" : "succeeded", 18900L);
        var receipts = new java.util.ArrayList<com.stripe.model.Refund>();
        receipts.add(receipt);
        if ("other_failure".equals(initial)) receipts.add(recoveryRefund("re_other","failed",18900L));
        org.mockito.Mockito.when(f.stripe().listChargeRefunds("ch_in_test")).thenReturn(receipts);
        org.mockito.Mockito.when(f.stripe().invoiceForPayment("pi_in_test","ch_in_test")).thenReturn(both.old().invoice());
        var event = com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_admit","object":"event","api_version":"2025-12-15.clover","type":"%s",
                "data":{"object":{"object":"refund","id":"re_old","charge":"ch_in_test","payment_intent":"pi_in_test",
                "amount":18900,"currency":"hkd","status":"%s"}}}
                """.formatted(type,outcome),com.stripe.model.Event.class);
        var sessions = new SqlSessionTemplate(factory);
        var inbox = new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,
                new DataSourceTransactionManager(ds),null,null);
        ReflectionTestUtils.setField(inbox,"paymentRecoveryService",f.service());
        assertThrows(IllegalStateException.class,()->inbox.process(event));
        assertEquals("failed",inboxRow().getStatus());
        assertNotNull(inboxRow().getNextRetryAt());
        assertEquals(0,scalar("SELECT refunded_amount_minor FROM subscription_payment_recoveries WHERE id=1"));
        assertEquals(2,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
        receipt.setStatus(outcome);
        charge.setAmountRefunded(0L);
        charge.setRefunded(false);
        makeInboxDue();
        assertEquals(1,inbox.retryDueEvents(1));
        assertEquals("succeeded",inboxRow().getStatus());
        assertFalse(inbox.process(event));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND refund_state='FAILED'
                AND refunded_amount_minor=0 AND review_reason='OLD_PAYMENT_AFTER_REPLACEMENT' AND grant_state='HELD'
                """));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_test' AND status='review_required'"));
        assertDualCashKeptNewMembership(both.order());
        org.mockito.Mockito.verify(f.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @CsvSource({"in_test,before","in_child,before","in_test,already_granted","in_child,already_granted",
            "in_test,assigned","in_test,won_after_partial","in_child,protected_order","in_child,invoice_only","in_test,refund_first","in_test,full","in_child,returned"})
    void partialRecoveryRefundRetainsCashButNeverCreatesAnotherGrant(String invoice, String scenario) throws Exception {
        var f = paymentFixture(false);
        if ("in_child".equals(invoice)) insertPaidChild();
        var db = new JdbcTemplate(ds);
        var paid = paidSnapshot(invoice,"hkd",18900,false);
        paymentReads(f.stripe(),java.util.Map.of(invoice,paid),false);
        var charge = paid.charge();
        org.mockito.Mockito.when(f.stripe().readCharge(charge.getId())).thenReturn(charge);
        boolean granted = !"before".equals(scenario) && !"refund_first".equals(scenario);
        if (granted) {
            assertTrue(f.service().tryProcessEvent(paidEvent(invoice)));
            assertGranted(invoice,1,1,false);
            assertEquals(1,db.update("UPDATE user_ai_quotas SET plan_balance=1234 WHERE feature_code='ai_detection'"));
        }
        if ("assigned".equals(scenario)) db.update("""
                UPDATE subscription_payment_recoveries SET review_state='IN_PROGRESS',review_assignee='owner',
                    review_reason='MULTIPLE_OLD_INVOICES_PAID',review_entered_at='2026-12-12 12:00:00' WHERE id=1
                """);
        if ("protected_order".equals(scenario)) db.update("""
                UPDATE recharge_orders SET status='review_required',failure_reason='conflicting_receipt' WHERE stripe_invoice_id=?
                """,invoice);
        var first = recoveryRefund("re_first","succeeded",700L);
        first.setCharge(charge.getId()); first.setPaymentIntent(charge.getPaymentIntent());
        var list = new com.stripe.model.RefundCollection();
        list.setHasMore(false); list.setData(java.util.List.of(first));
        charge.setAmountRefunded(700L); charge.setRefunds(list);
        var refund = oldFinancialEvent("refund.updated",
                "\"id\":\"re_first\",\"status\":\"succeeded\",\"charge\":\""+charge.getId()+"\",\"invoice\":\""+invoice+"\"");
        var incoming = "before".equals(scenario) || "invoice_only".equals(scenario) ? paidEvent(invoice) : refund;
        assertTrue(f.service().tryProcessEvent(incoming));
        if ("won_after_partial".equals(scenario)) {
            db.update("UPDATE subscription_payment_recoveries SET grant_state='HELD',dispute_state='OPEN',last_dispute_id='dp_won' WHERE id=1");
            var dispute = new com.stripe.model.Dispute();
            dispute.setId("dp_won"); dispute.setCharge("ch_in_test"); dispute.setStatus("won");
            dispute.setAmount(18900L); dispute.setCurrency("hkd"); dispute.setPaymentIntent("pi_in_test");
            org.mockito.Mockito.when(f.stripe().readDispute("dp_won")).thenReturn(dispute);
            assertThrows(SubscriptionPaymentRecoveryService.FinancialReviewRequiredException.class,
                    () -> f.service().tryProcessEvent(oldFinancialEvent("charge.dispute.closed",
                    "\"id\":\"dp_won\",\"charge\":\"ch_in_test\",\"invoice\":\"in_test\","
                    + "\"status\":\"won\",\"amount\":18900,\"currency\":\"hkd\",\"payment_intent\":\"pi_in_test\"")));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE grant_state='HELD' AND refund_state='PARTIAL' AND review_state='OPEN'"));
            assertEquals(1234,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            return;
        }
        var opened = db.queryForObject("SELECT review_entered_at FROM subscription_payment_recoveries WHERE id=1",LocalDateTime.class);
        assertTrue(f.service().tryProcessEvent(incoming));
        assertTrue(f.service().tryProcessEvent(paidEvent(invoice)));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries WHERE refund_state='PARTIAL'
                AND refunded_amount_minor=700 AND JSON_EXTRACT(payment_evidence,'$.refund_receipts.succeeded.re_first')=700
                """));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND status='PAID' AND entitlement_invoice_id='"+invoice+"'"));
        if (granted) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='GRANTED' AND entitlement_end_at IS NOT NULL"));
            assertEquals(1234,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset'"));
            assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type IN ('plan_clear','addon_pause')"));
            assertEquals(NOW.plusDays(28).plusMonths(1),db.queryForObject("SELECT current_period_end FROM user_subscriptions WHERE id=1",LocalDateTime.class));
        } else {
            assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='HELD' AND entitlement_end_at IS NULL"));
        }
        if ("assigned".equals(scenario))
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND review_state='IN_PROGRESS' AND review_reason='MULTIPLE_OLD_INVOICES_PAID' AND review_assignee='owner'"));
        else assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND review_state='OPEN' AND review_reason='PAYMENT_REFUND_PARTIAL'"));
        assertNotNull(opened);
        assertEquals(opened,db.queryForObject("SELECT review_entered_at FROM subscription_payment_recoveries WHERE id=1",LocalDateTime.class));
        if ("protected_order".equals(scenario))
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required' AND failure_reason='conflicting_receipt'"));
        else assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='partially_refunded' AND stripe_invoice_id='"+invoice+"'"));
        if ("full".equals(scenario)) {
            var rest = recoveryRefund("re_rest","succeeded",18200L);
            list.setData(java.util.List.of(first,rest));
            charge.setAmountRefunded(18900L); charge.setRefunded(true);
            assertTrue(f.service().tryProcessEvent(refund));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE refund_state='FULL' AND refunded_amount_minor=18900 AND grant_state='HELD' AND status='CLOSING'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
        } else if ("returned".equals(scenario)) {
            first.setStatus("failed"); charge.setAmountRefunded(0L);
            assertTrue(f.service().tryProcessEvent(refund));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE refund_state='FAILED' AND refunded_amount_minor=0"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='review_required'"));
            assertEquals(1234,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
        }
        org.mockito.Mockito.verify(f.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void partialRefundOnSecondReceiptDoesNotReplaceAnAssignedReview() throws Exception {
        var f=paymentFixture(false);
        insertPaidChild();
        var original=paidSnapshot("in_test","hkd",18900,false);
        paymentReads(f.stripe(),java.util.Map.of("in_test",original),false);
        assertTrue(f.service().tryProcessEvent(paidEvent("in_test")));
        var db=new JdbcTemplate(ds);
        db.update("""
                UPDATE subscription_payment_recoveries SET review_state='IN_PROGRESS',review_assignee='owner',
                review_reason='MULTIPLE_OLD_INVOICES_PAID',review_entered_at='2026-12-12 12:00:00' WHERE id=1
                """);
        var other=paidSnapshot("in_child","hkd",18900,false);
        paymentReads(f.stripe(),java.util.Map.of("in_child",other),false);
        var charge=other.charge();
        var refund=recoveryRefund("re_other","succeeded",700L);
        refund.setCharge(charge.getId()); refund.setPaymentIntent(charge.getPaymentIntent());
        var list=new com.stripe.model.RefundCollection();
        list.setData(java.util.List.of(refund)); list.setHasMore(false);
        charge.setRefunds(list); charge.setAmountRefunded(700L);
        org.mockito.Mockito.when(f.stripe().readCharge(charge.getId())).thenReturn(charge);
        assertTrue(f.service().tryProcessEvent(oldFinancialEvent("refund.updated",
                "\"id\":\"re_other\",\"charge\":\"ch_in_child\",\"invoice\":\"in_child\"")));
        assertEquals(1,scalar("""
                SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND review_state='IN_PROGRESS'
                AND review_reason='MULTIPLE_OLD_INVOICES_PAID' AND review_assignee='owner'
                AND grant_state='GRANTED' AND entitlement_invoice_id='in_test'
                """));
        assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=2 AND refund_state='PARTIAL' AND refunded_amount_minor=700"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_child'"));
    }

    @ParameterizedTest
    @CsvSource({"checkout.session.completed,early","checkout.session.async_payment_succeeded,early",
            "checkout.session.completed,remote","checkout.session.async_payment_succeeded,remote",
            "invoice.paid,early","invoice.payment_succeeded,early","invoice.paid,window",
            "checkout.session.completed,window","checkout.session.completed,changed",
            "checkout.session.completed,clean","checkout.session.completed,issued",
            "checkout.session.completed,missing","checkout.session.completed,superseded",
            "checkout.session.completed,other","checkout.session.completed,timeout",
            "checkout.session.completed,zero","checkout.session.completed,zero_reversed","checkout.session.completed,zero_superseded",
            "checkout.session.completed,wrong_invoice","checkout.session.completed,wrong_customer",
            "checkout.session.completed,revoked","checkout.session.completed,missing_invoice",
            "checkout.session.completed,change_to_zero","checkout.session.completed,renewal"})
    @SuppressWarnings("unchecked")
    void recurringStudyInvoiceChecksRefundBeforeIssuingAccess(String type, String scenario) throws Exception {
        var db = new JdbcTemplate(ds);
        var sessions = new SqlSessionTemplate(factory);
        var users = sessions.getMapper(UserSubscriptionMapper.class);
        var orders = sessions.getMapper(RechargeOrderMapper.class);
        var events = sessions.getMapper(StripeWebhookEventMapper.class);
        boolean issued = "issued".equals(scenario);
        boolean zeroSuperseded = "zero_superseded".equals(scenario);
        boolean superseded = "superseded".equals(scenario) || zeroSuperseded;
        boolean clean = java.util.Set.of("clean","other","zero").contains(scenario);
        boolean revoked = "revoked".equals(scenario);
        boolean renewal = "renewal".equals(scenario);
        db.update("UPDATE user_subscriptions SET tier='free',status='canceled',stripe_customer_id='cus_study' WHERE id=1");
        db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,status,clerk_user_id,package_code,price_cents,currency,stripe_session_id)
                VALUES (101,'sp_1','study_pass','pending','test_user','study_pass_subscription_30d',99,'usd','cs_study')
                """);
        insertPass(42,"test_user",issued?"active":superseded?"superseded":"pending",NOW);
        db.update("""
                UPDATE study_passes SET order_id=101, stripe_subscription_id='sub_pass', stripe_checkout_session_id='cs_study',
                    purchase_key='study_1', stripe_payment_intent_id=NULL, last_paid_invoice_id=NULL WHERE id=42
                """);
        if (renewal) db.update("UPDATE study_passes SET status='active',last_paid_invoice_id='in_old',stripe_payment_intent_id='pi_old' WHERE id=42");
        if (issued || revoked) {
            db.update("UPDATE study_passes SET stripe_payment_intent_id='pi_study',last_paid_invoice_id='in_study',expires_at='2028-01-01' WHERE id=42");
            db.update("UPDATE recharge_orders SET status='partially_refunded',stripe_invoice_id='in_study',stripe_payment_intent_id='pi_study',stripe_subscription_id='sub_pass' WHERE id=101");
        }
        if (revoked) {
            db.update("UPDATE study_passes SET status='refunded',expires_at=NOW() WHERE id=42");
            db.update("UPDATE recharge_orders SET status='refunded' WHERE id=101");
        }
        var domain=org.mockito.Mockito.spy(new BillingDomainServiceImpl(null,null,null,sessions.getMapper(StudyPassMapper.class),
                users,orders,null,null,null,org.mockito.Mockito.mock(UserSubscriptionBootstrapService.class),null,null,null,null));
        ReflectionTestUtils.setField(domain,"studyPaymentEvents",events);
        var remote=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_pass","object":"subscription","status":"active","customer":"cus_study",
                 "metadata":{"purchase_type":"study_pass","clerk_user_id":"test_user","purchase_key":"study_1","pass_code":"study_pass_subscription_30d"}}
                """,com.stripe.model.Subscription.class);
        var bill=com.stripe.net.ApiResource.GSON.fromJson("""
                {"object":"invoice","id":"in_study","paid":true,"status":"paid","payment_intent":"pi_study",
                 "customer":"cus_study","amount_paid":99,"currency":"usd","subscription":"sub_pass","amount_remaining":0,
                 "status_transitions":{"paid_at":1800000000},"lines":{"data":[{"type":"subscription","currency":"usd",
                 "period":{"start":1800000000,"end":1802592000},"price":{"id":"price_pass","unit_amount":99,"currency":"usd",
                 "recurring":{"interval":"day","interval_count":30}}}]}}
                """,com.stripe.model.Invoice.class);
        if ("missing".equals(scenario)) bill.setPaymentIntent((String)null);
        if ("wrong_invoice".equals(scenario)) bill.setId("in_other");
        if ("wrong_customer".equals(scenario)) bill.setCustomer("cus_other");
        if (scenario.startsWith("zero")) {
            bill.setPaymentIntent((String)null); bill.setAmountPaid(0L); bill.setTotal(0L);
            if ("zero_reversed".equals(scenario))
                db.update("""
                        INSERT INTO stripe_webhook_events(event_id,event_type,status,payload_json)
                        VALUES ('evt_zero','charge.refunded','review_required','{"data":{"object":{"invoice":"in_study"}}}')
                        """);
        }
        org.mockito.Mockito.doReturn(remote).when(domain).retrieveStudySubscription("sub_pass");
        org.mockito.Mockito.doReturn(bill).when(domain).retrieveStudyInvoice("in_study");
        org.mockito.Mockito.doReturn(remote).when(domain).cancelStudyStripe("sub_pass",false);
        org.mockito.Mockito.doReturn(null).when(domain).refundConflictingStudyInvoice(bill,"sub_pass");
        var domains=org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(domains.getIfAvailable()).thenReturn(domain);
        var inbox=org.mockito.Mockito.spy(new StripeBillingWebhookService(events,users,null,null,orders,
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),
                domains,new DataSourceTransactionManager(ds),null,null));
        org.mockito.Mockito.doReturn(remote).when(inbox).retrieveStripeSubscription("sub_pass");
        var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        ReflectionTestUtils.setField(inbox,"refundGateway",stripe);
        org.mockito.Mockito.when(stripe.readInvoiceHeader("in_study")).thenReturn(bill);
        Runnable reversal=()->db.update("""
                INSERT INTO stripe_webhook_events(event_id,event_type,status,payload_json) VALUES
                ('evt_reverse','refund.updated','review_required',?)
                ""","{\"data\":{\"object\":{\"id\":\"re_old\",\"payment_intent\":\""+("other".equals(scenario)?"pi_else":"pi_study")+"\"}}}");
        if (java.util.Set.of("early","other","issued","superseded").contains(scenario)) reversal.run();
        var calls=new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.when(stripe.hasPaymentRefund("pi_study")).thenAnswer(call->{
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            if (calls.incrementAndGet()==1 && "window".equals(scenario)) reversal.run();
            if ("changed".equals(scenario)) bill.setPaymentIntent("pi_changed");
            if ("change_to_zero".equals(scenario)) {
                bill.setPaymentIntent((String)null); bill.setAmountPaid(0L); bill.setTotal(0L);
            }
            if ("timeout".equals(scenario)) throw new IllegalStateException("refund read unavailable");
            return "remote".equals(scenario) || renewal;
        });
        String object = type.startsWith("checkout") ? """
                {"object":"checkout.session","id":"cs_study","payment_status":"paid","invoice":"in_study",
                 "subscription":"sub_pass","metadata":{"purchase_type":"study_pass","pass_code":"study_pass_subscription_30d","clerk_user_id":"test_user"}}
                """ : bill.toJson().replace("\"payment_intent\": \"pi_study\"", "\"payment_intent\": null");
        if ("missing_invoice".equals(scenario)) object=object.replace("in_study","");
        var evt=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_admit","object":"event","api_version":"2025-12-15.clover","type":"%s","data":{"object":%s}}
                """.formatted(type,object),com.stripe.model.Event.class);
        if ("timeout".equals(scenario)) {
            assertThrows(IllegalStateException.class,()->inbox.process(evt));
            assertEquals("failed",inboxRow().getStatus());
            assertNotNull(inboxRow().getNextRetryAt());
        } else {
            if (zeroSuperseded) {
                assertTrue(inbox.process(evt));
                assertFalse(inbox.process(evt));
                assertEquals(1,scalar("SELECT COUNT(*) FROM study_passes WHERE status='superseded'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed' AND price_cents=0"));
                org.mockito.Mockito.verify(domain).cancelStudyStripe("sub_pass", false);
                org.mockito.Mockito.verify(domain,org.mockito.Mockito.never()).refundConflictingStudyInvoice(
                        org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
                return;
            }
            assertEquals(clean||issued||revoked,inbox.process(evt));
            assertEquals(clean||issued||revoked?"succeeded":"review_required",inboxRow().getStatus());
            assertFalse(inbox.process(evt));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders"));
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertEquals(clean||issued?1:0,scalar("SELECT COUNT(*) FROM study_passes WHERE status='active' AND last_paid_invoice_id='in_study'"));
        if (issued) assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='partially_refunded'"));
        if (revoked) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM study_passes WHERE status='refunded'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='refunded'"));
        }
        if (renewal) assertEquals(1,scalar("SELECT COUNT(*) FROM study_passes WHERE status='active' AND last_paid_invoice_id='in_old'"));
        if (superseded) org.mockito.Mockito.verify(domain,org.mockito.Mockito.never()).cancelStudyStripe("sub_pass",false);
        if (!clean && !issued) assertEquals(0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
        org.mockito.Mockito.verify(domain,org.mockito.Mockito.never()).refundConflictingStudyInvoice(org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"unresolved","legacy_missing","new","legacy","same_pi",
            "foreign_pi","history","history_pi","history_other_plan","old_period","unrelated","technical","header_change",
            "payment_event","payment_mismatch","old_grant","mismatched_customer","wrong_currency","header_empty",
            "legacy_currency","legacy_price","legacy_end","legacy_proration","legacy_discount","legacy_quantity",
            "line_item","line_currency","negative_line","clover_discount","clover_price","clover_proration",
            "clover_end","clover_start","clover_subscription","clover_zero_period","missing_latest","sub_quantity",
            "incomplete_items","missing_lines","wrong_product","clover_quantity","clover_currency",
            "clover_credit","legacy_credit","clover_foreign_credit","legacy_second_main","legacy_unknown_adjustment",
            "legacy_unsettled","legacy_open_clean","legacy_open_changed","legacy_remaining","payment_no_subscription",
            "payment_wrong_subscription","payment_no_subscription_refunded","payment_missing_pi",
            "annual_credit","annual_last_credit","annual_same_start_credit","annual_invalid_credit","annual_stale_credit","annual_refunded_credit"})
    @SuppressWarnings("unchecked")
    void paidUpdateNeverUsesAnOlderCheckoutAsGrantEvidence(String scenario) throws Exception {
        var db=new JdbcTemplate(ds);
        var sessions=new SqlSessionTemplate(factory);
        var users=sessions.getMapper(UserSubscriptionMapper.class);
        db.update("""
                UPDATE user_subscriptions SET tier='pro',plan_code='pro_monthly',status='active',
                    stripe_customer_id='cus_due',stripe_subscription_id='sub_due',current_period_time_zone='UTC',
                    current_period_start='2026-11-22 09:18:48',current_period_end='2026-12-22 09:18:48' WHERE id=1
                """);
        db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,clerk_user_id,status,currency,price_cents,
                    stripe_subscription_id,stripe_payment_intent_id,target_plan_code,paid_at,upgrade_effective_at)
                VALUES(10,'prior','subscription_upgrade_manual','test_user','completed','hkd',18900,
                    'sub_due','pi_prior','pro_monthly','2026-11-22 09:18:43','2026-11-22 09:18:48')
                """);
        db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,subscription_id,source_type,source_id)
                VALUES('test_user','ai_detection','upgrade_grant','sub_due','checkout_upgrade','prior')
                """);
        boolean historical=scenario.startsWith("history");
        if (historical) db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,clerk_user_id,status,currency,price_cents,
                    stripe_subscription_id,stripe_payment_intent_id,stripe_invoice_id,plan_code,paid_at)
                VALUES(11,'booked','subscription_upgrade','test_user','completed','hkd',18900,
                    'sub_due',?,'in_due',?,NOW())
                ""","history".equals(scenario)?null:"pi_due","history_other_plan".equals(scenario)?"plus_monthly":"pro_monthly");
        if ("foreign_pi".equals(scenario)) db.update("""
                INSERT INTO recharge_orders(id,order_no,order_type,clerk_user_id,status,stripe_payment_intent_id)
                VALUES(12,'other','legacy_recharge','someone_else','failed','pi_due')
                """);
        if ("unrelated".equals(scenario)) db.update("UPDATE recharge_orders SET stripe_subscription_id='sub_else' WHERE id=10");
        boolean annual=scenario.startsWith("annual_");
        var plan = new com.studyagent.infra.entity.SubscriptionPlanEntity();
        plan.setPlanCode("pro_monthly"); plan.setTier("pro"); plan.setBillingInterval("month");
        plan.setStripePriceId("price_b32"); plan.setDetectionQuota(100L);
        var plans = org.mockito.Mockito.mock(SubscriptionPlanMapper.class);
        org.mockito.Mockito.when(plans.selectOne(org.mockito.ArgumentMatchers.any())).thenReturn(plan);
        if (annual) {
            db.update("UPDATE user_subscriptions SET pending_plan_code='pro_yearly',pending_effective_at=? WHERE id=1",
                    LocalDateTime.ofEpochSecond("annual_stale_credit".equals(scenario)?1797264700L:1797264740L,0,java.time.ZoneOffset.UTC));
            plan.setPlanCode("pro_yearly"); plan.setBillingInterval("year");
            var old=new com.studyagent.infra.entity.SubscriptionPlanEntity();
            old.setPlanCode("pro_monthly"); old.setBillingInterval("month");
            org.mockito.Mockito.when(plans.selectOne(org.mockito.ArgumentMatchers.any())).thenReturn(plan,old,plan);
        }
        var quotaService = new com.studyagent.infra.service.PlanQuotaServiceImpl(plans, org.mockito.Mockito.mock(AiFeatureDefsMapper.class),
                sessions.getMapper(UserAiQuotaMapper.class), sessions.getMapper(QuotaLedgerMapper.class), users);
        var quota = new BillingQuotaGatewayImpl(quotaService,
                org.mockito.Mockito.mock(com.studyagent.service.domain.quota.AddonGrantService.class));
        var quotas = org.mockito.Mockito.mock(ObjectProvider.class);
        org.mockito.Mockito.when(quotas.getIfAvailable()).thenReturn(quota);
        var webhook = org.mockito.Mockito.spy(new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                users, plans, null, sessions.getMapper(RechargeOrderMapper.class), org.mockito.Mockito.mock(AnalyticsService.class),
                quotas, org.mockito.Mockito.mock(ObjectProvider.class), org.mockito.Mockito.mock(ObjectProvider.class),
                new DataSourceTransactionManager(ds), org.mockito.Mockito.mock(BillingPricingService.class),
                org.mockito.Mockito.mock(ZonePricingSelectionService.class)));
        var sub=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"sub_due","customer":"cus_due","status":"active","currency":"hkd","latest_invoice":"in_due",
                 "metadata":{"clerk_user_id":"test_user","manual_upgrade_order_no":"prior"},
                 "current_period_start":1797264740,"current_period_end":1799943140,
                 "items":{"data":[{"id":"si_due","quantity":1,"price":{"id":"price_b32","recurring":{"interval":"month"}}}]}}
                """,com.stripe.model.Subscription.class);
        org.mockito.Mockito.doReturn(sub).when(webhook).retrieveStripeSubscription("sub_due");
        boolean legacy=scenario.startsWith("legacy");
        boolean technical="technical".equals(scenario);
        long total=technical?0L:18900L;
        String raw="""
                {"id":"in_due","object":"invoice","customer":"cus_due","currency":"hkd","status":"paid","paid":true,
                 "billing_reason":"subscription_update","amount_paid":%d,"subtotal":%d,"total":%d,%s
                 "lines":{"data":[{"id":"il_due","object":"line_item","quantity":1,
                  "parent":{"subscription_item_details":{"subscription":"sub_due","subscription_item":"si_due","proration":false}},
                  "pricing":{"price_details":{"price":"price_b32"}},"period":{"start":%d,"end":1799943140}}]}}
                """.formatted(total,total,total,legacy?"\"subscription\":\"sub_due\",":"\"parent\":{\"subscription_details\":{\"subscription\":\"sub_due\"}},",
                        "old_period".equals(scenario)?1795339128L:1797264740L);
        if (legacy) {
            raw = raw.substring(0,raw.indexOf("\"parent\":")) + """
                    "type":"subscription","subscription":"sub_due","subscription_item":"si_due","proration":false,
                    "price":{"id":"price_b32"},"period":{"start":1797264740,"end":1799943140}}]}}
                    """;
            if (!"legacy_missing".equals(scenario))
                raw=raw.replace("\"lines\":","\"payment_intent\":\"pi_due\",\"lines\":");
        }
        raw=raw.replace("\"quantity\":1", "\"quantity\":1,\"amount\":18900,\"currency\":\"hkd\"");
        switch (scenario) {
            case "legacy_currency","clover_currency" -> raw=raw.replace("hkd","usd");
            case "legacy_price","clover_price" -> raw=raw.replace("price_b32","price_prior");
            case "legacy_end","clover_end" -> raw=raw.replace("1799943140","1799943139");
            case "clover_start" -> raw=raw.replace("1797264740","1797264741");
            case "legacy_proration","clover_proration" -> raw=raw.replace("\"proration\":false","\"proration\":true");
            case "legacy_quantity","clover_quantity" -> raw=raw.replace("\"quantity\":1","\"quantity\":2");
            case "line_item" -> raw=raw.replace("si_due","si_other");
            case "line_currency" -> raw=raw.replace("\"amount\":18900,\"currency\":\"hkd\"","\"amount\":18900,\"currency\":\"usd\"");
            case "negative_line" -> raw=raw.replace("\"amount\":18900","\"amount\":-18900");
            case "clover_subscription" -> raw=raw.replace("\"subscription\":\"sub_due\",\"subscription_item\"", "\"subscription\":\"sub_other\",\"subscription_item\"");
            case "clover_zero_period" -> {
                raw=raw.replace("1799943140","1797264740");
                sub.setCurrentPeriodEnd(1797264740L);
            }
            case "missing_latest" -> sub.setLatestInvoice((String)null);
            case "sub_quantity" -> sub.getItems().getData().get(0).setQuantity(2L);
            case "incomplete_items" -> sub.getItems().setHasMore(true);
            case "missing_lines" -> raw=raw.substring(0,raw.indexOf("\"lines\":"))+"\"lines\":{\"data\":[]}}";
            case "wrong_product" -> plan.setStripePriceId("price_unrelated");
            case "legacy_discount","clover_discount" -> raw=raw.replace("\"amount_paid\":18900","\"amount_paid\":15900")
                    .replace("\"total\":18900","\"total\":15900");
        }
        if (scenario.endsWith("_credit") || scenario.endsWith("_main") || scenario.endsWith("_adjustment")) {
            var sale=com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
            var lines=sale.getAsJsonObject("lines").getAsJsonArray("data");
            var principal=lines.get(0).deepCopy();
            var adjustment=lines.get(0).getAsJsonObject();
            adjustment.addProperty("amount",-1000L);
            adjustment.addProperty("id","il_adjustment");
            adjustment.getAsJsonObject("period").addProperty("start","annual_same_start_credit".equals(scenario)?1797264740L:1797264700L);
            var fields=legacy?adjustment:adjustment.getAsJsonObject("parent").getAsJsonObject("subscription_item_details");
            fields.addProperty("proration",!"legacy_second_main".equals(scenario));
            if ("legacy_unknown_adjustment".equals(scenario)) fields.remove("proration");
            if ("clover_foreign_credit".equals(scenario)) fields.addProperty("subscription","sub_else");
            if (annual) {
                sub.setCurrentPeriodEnd(1828800740L);
                sub.getItems().getData().get(0).getPrice().getRecurring().setInterval("year");
                principal.getAsJsonObject().getAsJsonObject("period").addProperty("end",1828800740L);
                if ("annual_invalid_credit".equals(scenario))
                    principal.getAsJsonObject().getAsJsonObject("pricing").getAsJsonObject("price_details").addProperty("price","price_else");
            }
            lines.add(principal);
            if ("annual_last_credit".equals(scenario)) lines.add(lines.remove(0));
            sale.addProperty("amount_paid",17900L); sale.addProperty("total",17900L);
            raw=sale.toString();
        }
        var live=com.stripe.model.StripeObject.deserializeStripeObject(raw,com.stripe.model.Invoice.class,null);
        live.setSubscription("sub_due");
        // An invoice_payment event requires an SDK retrieve. Retain the HTTP
        // response so Clover's line fields are available to getRawJsonObject().
        live.setLastResponse(new com.stripe.net.StripeResponse(200,com.stripe.net.HttpHeaders.of(java.util.Map.of()),raw));
        String pi=java.util.Set.of("unresolved","legacy_missing","technical").contains(scenario)?null:
                "same_pi".equals(scenario)?"pi_prior":"pi_due";
        live.setPaymentIntent(pi);
        org.mockito.Mockito.doReturn(live).when(webhook).retrieveStripeInvoice("in_due");
        var stripe=org.mockito.Mockito.mock(SubscriptionRecoveryStripeGateway.class);
        ReflectionTestUtils.setField(webhook,"refundGateway",stripe);
        var header=com.stripe.model.StripeObject.deserializeStripeObject(live.toJson(),com.stripe.model.Invoice.class,null);
        if (scenario.startsWith("payment_no_subscription")) {
            header.setSubscription((String)null); header.setLines(null);
        }
        if ("payment_wrong_subscription".equals(scenario)) header.setSubscription("sub_other");
        if ("payment_missing_pi".equals(scenario)) header.setPaymentIntent((String)null);
        if ("header_change".equals(scenario) || "legacy_open_changed".equals(scenario)) header.setPaymentIntent("pi_changed");
        if ("header_empty".equals(scenario)) header.setPaymentIntent((String)null);
        if ("mismatched_customer".equals(scenario)) live.setCustomer("cus_foreign");
        if ("wrong_currency".equals(scenario)) live.setCurrency("usd");
        if ("old_grant".equals(scenario)) sub.setLatestInvoice("in_next");
        org.mockito.Mockito.when(stripe.readInvoiceHeader("in_due")).thenReturn(header);
        org.mockito.Mockito.when(stripe.hasPaymentRefund("pi_due")).thenAnswer(call -> {
            assertFalse(org.springframework.transaction.support.TransactionSynchronizationManager.isActualTransactionActive());
            return java.util.Set.of("legacy_unsettled","legacy_remaining","payment_no_subscription_refunded","annual_refunded_credit").contains(scenario);
        });
        boolean late = scenario.startsWith("legacy_open") || "legacy_unsettled".equals(scenario) || "legacy_remaining".equals(scenario);
        if (late) {
            var stale = com.google.gson.JsonParser.parseString(raw).getAsJsonObject();
            stale.remove("payment_intent");
            if ("legacy_remaining".equals(scenario)) stale.addProperty("amount_remaining",18900);
            else { stale.addProperty("paid",false); stale.addProperty("status","open"); }
            raw = stale.toString();
        }
        String json="""
                {"id":"evt_first","object":"event","type":"invoice.paid","created":1797268340,
                "api_version":"2025-12-15.clover","data":{"object":%s}}
                """.formatted(raw);
        if (late) json=json.replace("invoice.paid","invoice.payment_succeeded").replace("2025-12-15.clover","2023-10-16");
        if (scenario.startsWith("payment_")) json="""
                {"id":"evt_first","object":"event","type":"invoice_payment.paid","created":1797268340,
                "api_version":"2025-12-15.clover","data":{"object":{"id":"inpay_due","object":"invoice_payment",
                "invoice":"in_due","payment":{"type":"payment_intent","payment_intent":"%s"}}}}
                """.formatted("payment_mismatch".equals(scenario)?"pi_prior":"pi_due");
        var event=com.stripe.net.ApiResource.GSON.fromJson(json,com.stripe.model.Event.class);
        boolean independent=java.util.Set.of("new","legacy","unrelated","payment_event","legacy_discount","clover_discount","legacy_credit","clover_credit","legacy_open_clean","annual_credit","annual_last_credit","annual_same_start_credit").contains(scenario);
        boolean accepted=independent||technical;
        assertEquals(accepted,webhook.process(event));
        if (late && !"legacy_open_changed".equals(scenario))
            org.mockito.Mockito.verify(stripe).hasPaymentRefund("pi_due");
        assertFalse(webhook.process(event));
        assertEquals(accepted?"succeeded":"review_required",db.queryForObject("SELECT status FROM stripe_webhook_events WHERE event_id='evt_first'",String.class));
        if (independent) {
            String grant=annual?"plan_reset":"upgrade_grant";
            assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='"+grant+"' AND invoice_id='in_due'"));
            if (annual) {
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE order_type='subscription_renewal' AND stripe_invoice_id='in_due'"));
                assertEquals(LocalDateTime.ofEpochSecond(1828800740L,0,java.time.ZoneOffset.UTC),
                        db.queryForObject("SELECT current_period_end FROM user_subscriptions WHERE id=1",LocalDateTime.class));
            }
            assertEquals(LocalDateTime.ofEpochSecond(1797264740L,0,java.time.ZoneOffset.UTC),
                    db.queryForObject("SELECT current_period_start FROM user_subscriptions WHERE id=1",LocalDateTime.class));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due' AND stripe_payment_intent_id='pi_due' AND status='completed'"));
            db.update("UPDATE user_ai_quotas SET plan_balance=7 WHERE feature_code='ai_detection'");
            assertTrue(webhook.process(com.stripe.net.ApiResource.GSON.fromJson(
                    json.replace("evt_first","evt_second").replace("invoice.paid","invoice.payment_succeeded"),com.stripe.model.Event.class)));
            assertEquals(7,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            if ("annual_same_start_credit".equals(scenario)) {
                // A different notification can contain only the first credit line of a paginated invoice.
                var partial = com.google.gson.JsonParser.parseString(json).getAsJsonObject();
                partial.addProperty("id","evt_paginated");
                var lines = partial.getAsJsonObject("data").getAsJsonObject("object").getAsJsonObject("lines");
                lines.getAsJsonArray("data").remove(1);
                lines.addProperty("has_more",true);
                assertTrue(webhook.process(com.stripe.net.ApiResource.GSON.fromJson(partial,com.stripe.model.Event.class)));
                assertEquals(7,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
            }
            if (annual) {
                assertEquals(LocalDateTime.ofEpochSecond(1797264740L,0,java.time.ZoneOffset.UTC),
                        db.queryForObject("SELECT current_period_start FROM user_subscriptions WHERE id=1",LocalDateTime.class));
                assertEquals(LocalDateTime.ofEpochSecond(1828800740L,0,java.time.ZoneOffset.UTC),
                        db.queryForObject("SELECT current_period_end FROM user_subscriptions WHERE id=1",LocalDateTime.class));
            }
            assertEquals(PLAN_FEATURE_COUNT,scalar("SELECT COUNT(*) FROM quota_ledger WHERE invoice_id='in_due'"));
        } else {
            assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger"));
            assertEquals(historical?1:0,scalar("SELECT COUNT(*) FROM recharge_orders WHERE stripe_invoice_id='in_due'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE current_period_end='2026-12-22 09:18:48'"));
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE id=10 AND status='completed' AND stripe_payment_intent_id='pi_prior' AND stripe_invoice_id IS NULL"));
    }

    @ParameterizedTest
    @CsvSource({"credit_note.created,before","credit_note.updated,before","credit_note.voided,before",
            "credit_note.created,granted","credit_note.updated,child","credit_note.voided,switched"})
    void creditNoteCannotSettleRecoveryOrBypassReview(String type,String scenario) throws Exception {
        boolean switched="switched".equals(scenario);
        var f=switched?settleBoth(false).f():paymentFixture(false);
        String invoice="child".equals(scenario)?"in_child":"in_test";
        if (!switched) {
            if ("child".equals(scenario)) insertPaidChild();
            var paid=paidSnapshot(invoice,"hkd",18900,false);
            paymentReads(f.stripe(),java.util.Map.of(invoice,paid),false);
            if ("granted".equals(scenario)) assertTrue(f.service().tryProcessEvent(paidEvent(invoice)));
        }
        var sessions=new SqlSessionTemplate(factory);
        var inbox=new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,
                new DataSourceTransactionManager(ds),null,null);
        ReflectionTestUtils.setField(inbox,"paymentRecoveryService",f.service());
        var db=new JdbcTemplate(ds);
        var before=db.queryForList("SELECT id,status,grant_state,refund_state,review_state,review_reason,version FROM subscription_payment_recoveries ORDER BY id");
        long ledger=scalar("SELECT COUNT(*) FROM quota_ledger");
        long actions=scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions");
        long orders=scalar("SELECT COUNT(*) FROM recharge_orders");
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_admit","object":"event","type":"%s","api_version":"2025-12-15.clover",
                 "data":{"object":{"id":"cn_test","object":"credit_note","invoice":"%s","customer":"cus_test","status":"%s"}}}
                """.formatted(type,invoice,type.endsWith("voided")?"void":"issued"),com.stripe.model.Event.class);
        boolean result=inbox.process(event);
        assertEquals(ledger,scalar("SELECT COUNT(*) FROM quota_ledger"));
        assertFalse(result);
        assertFalse(inbox.process(event));
        assertEquals("review_required",inboxRow().getStatus());
        assertEquals(1,inboxRow().getAttemptCount());
        assertEquals(before,db.queryForList("SELECT id,status,grant_state,refund_state,review_state,review_reason,version FROM subscription_payment_recoveries ORDER BY id"));
        assertEquals(actions,scalar("SELECT COUNT(*) FROM subscription_payment_recovery_actions"));
        assertEquals(orders,scalar("SELECT COUNT(*) FROM recharge_orders"));
        org.mockito.Mockito.verify(f.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"foreign_case","missing_invoice","refunded","active"})
    void creditNoteNeedsExactInvoiceWithoutChangingTerminalOrders(String scenario) throws Exception {
        var f=incompleteScheduleInboxFixture();
        stubRecovery(f);
        var db=new JdbcTemplate(ds);
        String status="refunded".equals(scenario)?"refunded":"completed";
        db.update("""
                INSERT INTO recharge_orders(order_no,order_type,clerk_user_id,stripe_invoice_id,status)
                VALUES ('reference','study_pass','test_user','in_credit',?)
                """,status);
        String invoice="missing_invoice".equals(scenario)?null:"foreign_case".equals(scenario)?"in_Credit":"in_credit";
        var event=com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"evt_admit","object":"event","type":"credit_note.updated","api_version":"2025-12-15.clover",
                 "data":{"object":{"id":"cn_test","object":"credit_note","invoice":%s,"status":"issued"}}}
                """.formatted(invoice==null?"null":"\""+invoice+"\""),com.stripe.model.Event.class);
        boolean active="active".equals(scenario);
        assertEquals(active,f.inbox().process(event));
        assertFalse(f.inbox().process(event));
        assertEquals(active?"review_required":status,db.queryForObject("SELECT status FROM recharge_orders",String.class));
        assertEquals(active?"succeeded":"review_required",inboxRow().getStatus());
        assertEquals(0,scalar("SELECT COUNT(*) FROM quota_ledger"));
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"warning","unknown","partial","other_charge","other_payment","other_dispute",
            "currency","customer","unverified_cash","wrong_plan","wrong_owner","wrong_order","won_first","different_winner",
            "review","order_hold","full","partial_return","newer_period","other_user","won_changed_price","won_bad_cash",
            "normal","under_review","lost","duplicate","child","secondary","switched","paid_warning",
            "won_paid_replay","won_new_charge","won_new_customer","won_paid_time","won_inbox",
            "won_wrong_receipt","same_order_review","terminal_lost","other_dp_active","malformed_currency",
            "unrelated_hold","foreign_dispute_order","foreign_plan","foreign_live_customer","foreign_local_invoice",
            "missing_status","missing_amount","missing_currency","missing_payment_intent","changed_status",
            "changed_payment_intent","changed_amount","changed_currency","unsupported","lost_other","warning_closed"})
    void recoveryDisputeRequiresItsOwnVerifiedPaidReceipt(String scenario) throws Exception {
        boolean switched="switched".equals(scenario);
        var both=switched?settleBoth(false):null;
        var f=switched?both.f():paymentFixture(false);
        var db=new JdbcTemplate(ds);
        boolean child="child".equals(scenario), secondary="secondary".equals(scenario);
        String id=child||secondary?"in_child":"in_test";
        if (child||secondary) insertPaidChild();
        var snap=switched?both.old():paidSnapshot(id,"hkd",18900,false);
        if (!switched) {
            if (secondary) {
                paymentReads(f.stripe(),java.util.Map.of("in_test",paidSnapshot("in_test","hkd",18900,false)),false);
                assertTrue(f.service().tryProcessEvent(paidEvent("in_test")));
            }
            paymentReads(f.stripe(),java.util.Map.of(id,snap),false);
            assertTrue(f.service().tryProcessEvent(paidEvent(id)));
        }
        db.update("UPDATE user_subscriptions SET cancel_at_period_end=1 WHERE id=1");
        db.update("UPDATE user_ai_quotas SET plan_balance=17 WHERE feature_code='ai_detection'");
        if ("normal".equals(scenario)) {
            insertAddon(71,"test_user","active","addon",700,NOW.plusYears(2));
            insertAddon(72,"test_user","paused","addon",800,NOW.plusYears(2));
        }
        long grants=scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset'");
        var charge=snap.charge();
        org.mockito.Mockito.when(f.stripe().readCharge(charge.getId())).thenReturn(charge);
        var d=new com.stripe.model.Dispute();
        d.setId("dp_B"); d.setStatus("needs_response"); d.setCharge(charge.getId());
        d.setPaymentIntent(charge.getPaymentIntent()); d.setAmount(18900L); d.setCurrency("hkd");
        org.mockito.Mockito.when(f.stripe().readDispute("dp_B")).thenReturn(d);
        var sessions=new SqlSessionTemplate(factory);
        var inbox=new StripeBillingWebhookService(sessions.getMapper(StripeWebhookEventMapper.class),
                sessions.getMapper(UserSubscriptionMapper.class),null,null,sessions.getMapper(RechargeOrderMapper.class),
                org.mockito.Mockito.mock(AnalyticsService.class),null,org.mockito.Mockito.mock(ObjectProvider.class),null,
                new DataSourceTransactionManager(ds),null,null);
        ReflectionTestUtils.setField(inbox,"paymentRecoveryService",f.service());
        java.util.function.BiFunction<String,String,com.stripe.model.Event> incoming=(eventId,type)->
                com.stripe.net.ApiResource.GSON.fromJson("""
                {"id":"%s","object":"event","type":"charge.dispute.%s","api_version":"2025-12-15.clover",
                 "data":{"object":{"id":"dp_B","object":"dispute","invoice":"%s","charge":"%s",
                 "payment_intent":"%s","amount":18900,"currency":"hkd","status":"%s"}}}
                """.formatted(eventId,type,id,charge.getId(),charge.getPaymentIntent(),d.getStatus()),com.stripe.model.Event.class);
        boolean after=java.util.Set.of("different_winner","review","order_hold","full","partial_return","newer_period",
                "won_changed_price","won_bad_cash","won_new_charge","won_new_customer","won_paid_time","won_inbox",
                "won_wrong_receipt","same_order_review","terminal_lost","other_dp_active","lost_other").contains(scenario);
        if (after) {
            assertTrue(inbox.process(incoming.apply("evt_open","created")));
            d.setStatus("won");
        }
        switch (scenario) {
            case "paid_warning" -> {
                charge.setDisputed(true);
                assertTrue(f.service().tryProcessEvent(paidEvent(id)));
                assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='GRANTED'"));
                return;
            }
            case "won_new_charge" -> {
                charge.setId("ch_other");
                d.setCharge("ch_other");
                snap.paymentIntent().setLatestCharge("ch_other");
                org.mockito.Mockito.when(f.stripe().readCharge("ch_other")).thenReturn(charge);
            }
            case "won_new_customer" -> snap.subscription().setCustomer("cus_foreign");
            case "won_paid_time" -> snap.invoice().getStatusTransitions().setPaidAt(123L);
            case "won_inbox" -> db.update("""
                    INSERT INTO stripe_webhook_events(event_id,event_type,status,payload_json)
                    VALUES ('evt_refund','refund.failed','received','{"data":{"object":{"payment_intent":"pi_in_test"}}}')
                    """);
            case "won_wrong_receipt" -> db.update("UPDATE recharge_orders SET failure_reason='recovery_dispute:dp_A'");
            case "same_order_review" -> db.update("UPDATE subscription_payment_recoveries SET review_state='IN_PROGRESS',review_assignee='operator'");
            case "terminal_lost" -> db.update("UPDATE subscription_payment_recoveries SET dispute_state='LOST'");
            case "other_dp_active" -> {
                d.setStatus("needs_response");
                db.update("UPDATE subscription_payment_recoveries SET last_dispute_id='dp_C'");
            }
            case "malformed_currency" -> d.setCurrency(null);
            case "lost_other" -> db.update("UPDATE subscription_payment_recoveries SET dispute_state='LOST',last_dispute_id='dp_A'");
            case "warning_closed" -> d.setStatus("warning_closed");
            case "unrelated_hold" -> db.update("UPDATE subscription_payment_recoveries SET grant_state='HELD' WHERE id=1");
            case "foreign_dispute_order" -> db.update("UPDATE recharge_orders SET status='disputed',failure_reason='recovery_dispute:dp_A'");
            case "foreign_plan" -> db.update("UPDATE recharge_orders SET plan_code='basic_monthly'");
            case "foreign_live_customer" -> snap.invoice().setCustomer("cus_other");
            case "foreign_local_invoice" -> db.update("UPDATE subscription_payment_recoveries SET stripe_customer_id='cus_other' WHERE id=1");
            case "warning" -> d.setStatus("warning_needs_response");
            case "unknown" -> d.setStatus("unrecognized");
            case "partial" -> d.setAmount(900L);
            case "currency" -> d.setCurrency("usd");
            case "other_charge" -> d.setCharge("ch_bad");
            case "other_payment" -> d.setPaymentIntent("pi_other");
            case "other_dispute" -> d.setId("dp_C");
            case "customer" -> charge.setCustomer("cus_else");
            case "unverified_cash","won_bad_cash" -> snap.paymentIntent().setAmountReceived(1234L);
            case "wrong_plan","won_changed_price" -> snap.lines().get(0).getPrice().setId("price_else");
            case "wrong_owner" -> db.update("UPDATE user_subscriptions SET stripe_customer_id='cus_else'");
            case "wrong_order" -> db.update("UPDATE recharge_orders SET stripe_payment_intent_id='pi_else'");
            case "other_user" -> db.update("UPDATE recharge_orders SET clerk_user_id='other_user'");
            case "won_first" -> d.setStatus("won");
            case "different_winner" -> db.update("UPDATE subscription_payment_recoveries SET last_dispute_id='dp_A' WHERE id=1");
            case "review" -> db.update("UPDATE subscription_payment_recoveries SET review_reason='OTHER_CASE',review_state='IN_PROGRESS',review_assignee='owner' WHERE id=1");
            case "order_hold" -> db.update("UPDATE recharge_orders SET status='review_required',failure_reason='independent'");
            case "full" -> db.update("UPDATE recharge_orders SET status='refunded'");
            case "partial_return" -> db.update("UPDATE subscription_payment_recoveries SET refund_state='PARTIAL',refunded_amount_minor=100");
            case "newer_period" -> db.update("UPDATE user_subscriptions SET current_period_start=DATE_ADD(current_period_start,INTERVAL 1 MONTH)");
            case "under_review" -> d.setStatus("under_review");
            case "lost" -> d.setStatus("lost");
        }
        var before=db.queryForList("SELECT id,grant_state,refund_state,dispute_state,last_dispute_id,review_reason,review_state,version FROM subscription_payment_recoveries ORDER BY id");
        var orders=db.queryForList("SELECT id,status,failure_reason FROM recharge_orders ORDER BY id");
        boolean valid=java.util.Set.of("normal","under_review","lost","duplicate","child","secondary","switched","won_paid_replay").contains(scenario);
        var first=incoming.apply("evt_admit",after || "won".equals(d.getStatus())?"closed":"created");
        if (scenario.startsWith("missing_") || scenario.startsWith("changed_") || "unsupported".equals(scenario)) {
            var json=com.google.gson.JsonParser.parseString(first.toJson()).getAsJsonObject();
            var sent=json.getAsJsonObject("data").getAsJsonObject("object");
            if (scenario.startsWith("missing_")) sent.remove(scenario.substring("missing_".length()));
            else switch (scenario) {
                case "changed_status" -> sent.addProperty("status","won");
                case "changed_amount" -> sent.addProperty("amount",300);
                case "changed_currency" -> sent.addProperty("currency","usd");
                case "changed_payment_intent" -> sent.addProperty("payment_intent","pi_else");
                case "unsupported" -> json.addProperty("type","charge.dispute.updated");
            }
            first=com.stripe.net.ApiResource.GSON.fromJson(json,com.stripe.model.Event.class);
        }
        assertEquals(valid,inbox.process(first));
        assertFalse(inbox.process(first));
        if (!valid) {
            assertEquals("review_required",inboxRow().getStatus());
            assertEquals(before,db.queryForList("SELECT id,grant_state,refund_state,dispute_state,last_dispute_id,review_reason,review_state,version FROM subscription_payment_recoveries ORDER BY id"));
            assertEquals(orders,db.queryForList("SELECT id,status,failure_reason FROM recharge_orders ORDER BY id"));
        } else if (secondary || switched) {
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE last_dispute_id='dp_B' AND dispute_state='OPEN'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE stripe_subscription_id='"+(switched?"sub_replacement":"sub_test")+"'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='"+(switched?"HELD":"GRANTED")+"'"));
        } else {
            assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='HELD'"));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='disputed'"));
            assertTrue(inbox.process(incoming.apply("evt_sibling","funds_withdrawn")));
            if ("won_paid_replay".equals(scenario)) {
                snap.subscription().setCancelAtPeriodEnd(true);
                assertTrue(f.service().tryProcessEvent(paidEvent(id)));
            }
            assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_pause'"));
            if (!"lost".equals(scenario)) {
                d.setStatus("won");
                assertTrue(inbox.process(incoming.apply("evt_win","closed")));
                assertTrue(inbox.process(incoming.apply("evt_restored","funds_reinstated")));
                assertEquals(1,scalar("SELECT COUNT(*) FROM subscription_payment_recoveries WHERE id=1 AND grant_state='GRANTED'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed'"));
                assertEquals(1,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='addon_resume' AND idempotency_key LIKE 'recovery:dispute-won:%'"));
                if ("normal".equals(scenario)) {
                    assertEquals("active",db.queryForObject("SELECT status FROM user_addon_grants WHERE id=71",String.class));
                    assertEquals("paused",db.queryForObject("SELECT status FROM user_addon_grants WHERE id=72",String.class));
                }
            }
        }
        assertEquals(1,scalar("SELECT COUNT(*) FROM user_subscriptions WHERE cancel_at_period_end=1"));
        assertEquals(17,scalar("SELECT plan_balance FROM user_ai_quotas WHERE feature_code='ai_detection'"));
        assertEquals(grants,scalar("SELECT COUNT(*) FROM quota_ledger WHERE ledger_type='plan_reset'"));
        org.mockito.Mockito.verify(f.stripe(),org.mockito.Mockito.never()).execute(org.mockito.ArgumentMatchers.any());
    }
    @ParameterizedTest
    @CsvSource({"charge.dispute.funds_withdrawn,true", "charge.dispute.funds_reinstated,true",
            "invoice_payment.paid,true", "payment_intent.succeeded,true", "checkout.session.completed,false",
            "checkout.session.async_payment_succeeded,true", "charge.refunded,true", "invoice.paid,true"})
    void initialRepurchaseChecksUnprocessedInbox(String type, boolean blocks) {
        var db = new JdbcTemplate(ds);
        var events = new SqlSessionTemplate(factory).getMapper(StripeWebhookEventMapper.class);
        String object = switch (type) {
            case "invoice_payment.paid" -> "{\"id\":\"inpay_1\",\"payment\":{\"payment_intent\":\"pi_old\"}}";
            case "invoice.paid" -> "{\"id\":\"in_old\"}";
            case "payment_intent.succeeded" -> "{\"id\":\"pi_old\"}";
            case "checkout.session.completed", "checkout.session.async_payment_succeeded" ->
                    "{\"id\":\"cs_old\",\"payment_status\":\"unpaid\"}";
            default -> "{\"id\":\"other_id\",\"payment_intent\":\"pi_old\"}";
        };
        db.update("INSERT INTO stripe_webhook_events(event_id,event_type,payload_json) VALUES('evt_old',?,?)",
                type, "{\"data\":{\"object\":" + object + "}}");
        assertEquals(blocks, events.hasInitialPaymentEvidence("cs_old","in_old","pi_old"));
        assertFalse(events.hasInitialPaymentEvidence("cs_other","in_other","pi_other"));
        db.update("UPDATE stripe_webhook_events SET payload_json=REPLACE(payload_json,'unpaid','paid')");
        assertTrue(events.hasInitialPaymentEvidence("cs_old","in_old","pi_old"));
        db.update("UPDATE stripe_webhook_events SET payload_json='invalid', object_id='in_old', event_type='invoice.paid'");
        assertTrue(events.hasInitialPaymentEvidence("cs_old","in_old","pi_old"));
    }

    @Test void initialRepurchaseReviewSurvivesRollbackAndCannotOverwritePayment() throws Exception {
        var db = new JdbcTemplate(ds);
        db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,stripe_session_id,failure_reason,biz_context)
                VALUES(1,'test_user','subscription_initial','failed','cs_old','async_failure','{"other":1}')
                """);
        var orders = new SqlSessionTemplate(factory).getMapper(RechargeOrderMapper.class);
        var manager = new DataSourceTransactionManager(ds);
        var domain = org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(domain,"transactionManager",manager);
        ReflectionTestUtils.setField(domain,"rechargeOrderMapper",orders);
        var tx = new TransactionTemplate(manager);
        var incomplete = new com.stripe.model.checkout.Session();
        incomplete.setStatus("complete");
        incomplete.setPaymentStatus("unpaid");
        org.mockito.Mockito.doReturn(incomplete, (Object) null).when(domain).retrieveStripeCheckoutSession("cs_old");
        for (int i=0; i<2; i++) {
            assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class, () ->
                    tx.executeWithoutResult(state -> {
                        var order = BillingDomainServiceImpl.membershipCheckoutOrders(orders,"test_user",true).get(0);
                        domain.inspectInitialCheckout(order, "cus_1");
                    }));
            assertEquals("IDENTITY", db.queryForObject(
                    "SELECT JSON_UNQUOTE(biz_context->'$.initial_payment_review') FROM recharge_orders",String.class));
            assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='failed' AND failure_reason='async_failure' AND biz_context->'$.other'=1"));
        }
        db.update("UPDATE recharge_orders SET paid_at=NOW(),status='completed',biz_context=NULL");
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"test_user","cs_old","failed","LOOKUP_FAILED"));
        assertEquals(1,scalar("SELECT COUNT(*) FROM recharge_orders WHERE status='completed' AND biz_context IS NULL"));
    }

    @Test void initialRepurchaseReleaseCommitsOnlyWithNewCheckoutAndRechecksInbox() throws Exception {
        var db = new JdbcTemplate(ds);
        db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,plan_code,status,stripe_session_id,failure_reason)
                VALUES(1,'test_user','subscription_initial','basic_monthly','failed','cs_old','async_failure')
                """);
        var mapper = new SqlSessionTemplate(factory);
        var orders = mapper.getMapper(RechargeOrderMapper.class);
        var manager = new DataSourceTransactionManager(ds);
        var domain = org.mockito.Mockito.mock(BillingDomainServiceImpl.class,org.mockito.Mockito.CALLS_REAL_METHODS);
        ReflectionTestUtils.setField(domain,"transactionManager",manager);
        ReflectionTestUtils.setField(domain,"rechargeOrderMapper",orders);
        ReflectionTestUtils.setField(domain,"studyPaymentEvents",mapper.getMapper(StripeWebhookEventMapper.class));
        var json = com.stripe.net.ApiResource.GSON;
        org.mockito.Mockito.doReturn(json.fromJson("""
                {"id":"cs_old","status":"complete","mode":"subscription","payment_status":"unpaid","customer":"cus_old",
                 "subscription":"sub_old","invoice":"in_old","client_reference_id":"test_user",
                 "metadata":{"clerk_user_id":"test_user","purchase_type":"subscription","plan_code":"basic_monthly"}}
                """,com.stripe.model.checkout.Session.class)).when(domain).retrieveStripeCheckoutSession("cs_old");
        org.mockito.Mockito.doReturn(json.fromJson("""
                {"id":"sub_old","status":"incomplete_expired","customer":"cus_old","latest_invoice":"in_old",
                 "metadata":{"clerk_user_id":"test_user","purchase_type":"subscription","plan_code":"basic_monthly"}}
                """,com.stripe.model.Subscription.class)).when(domain).retrieveStripeSubscription("sub_old");
        org.mockito.Mockito.doReturn(json.fromJson("""
                {"id":"in_old","status":"void","paid":false,"amount_paid":0,"billing_reason":"subscription_create",
                 "subscription":"sub_old","customer":"cus_old","payment_intent":"pi_old"}
                """,com.stripe.model.Invoice.class)).when(domain).retrieveStripeInvoice("in_old");
        org.mockito.Mockito.doReturn(InitialPaymentHistory.JSON.fromJson("""
                {"has_more":false,"data":[{"invoice":"in_old","status":"canceled",
                 "payment":{"type":"payment_intent","payment_intent":"pi_old"}}]}
                """,InitialPaymentHistory.class)).when(domain).initialPaymentHistory("in_old");
        org.mockito.Mockito.doReturn(json.fromJson("""
                {"id":"pi_old","invoice":"in_old","customer":"cus_old","status":"canceled","amount_received":0,"amount_capturable":0}
                """,com.stripe.model.PaymentIntent.class)).when(domain).retrieveStripePaymentIntent("pi_old");
        org.mockito.Mockito.doReturn(json.fromJson("""
                {"data":[],"has_more":false}
                """,com.stripe.model.ChargeCollection.class)).when(domain).initialPaymentCharges("pi_old");
        var tx = new TransactionTemplate(manager);
        tx.setIsolationLevel(Connection.TRANSACTION_READ_COMMITTED);
        Runnable release = () -> {
            mapper.getMapper(UserSubscriptionMapper.class).selectByUserForUpdate("test_user");
            var order = BillingDomainServiceImpl.membershipCheckoutOrders(orders,"test_user",true).get(0);
            assertNull(domain.inspectInitialCheckout(order,"cus_old"));
            assertEquals("checkout_expired",orders.selectById(1L).getStatus());
        };
        tx.executeWithoutResult(state -> { release.run(); state.setRollbackOnly(); });
        assertEquals("async_failure",orders.selectById(1L).getFailureReason());
        db.update("INSERT INTO stripe_webhook_events(event_id,event_type,object_id) VALUES('evt_late','invoice.paid','in_old')");
        assertThrows(com.studyagent.service.domain.billing.BillingDomainException.class,
                () -> tx.executeWithoutResult(state -> release.run()));
        assertEquals("failed",orders.selectById(1L).getStatus());
        assertTrue(orders.selectById(1L).getBizContext().contains("LOCAL_CONFLICT"));
        db.update("DELETE FROM stripe_webhook_events WHERE event_id='evt_late'");
        tx.executeWithoutResult(state -> {
            release.run();
            db.update("""
                    INSERT INTO recharge_orders(id,clerk_user_id,order_type,plan_code,status,stripe_session_id)
                    VALUES(2,'test_user','subscription_initial','plus_monthly','pending','cs_new')
                    """);
        });
        var remaining = BillingDomainServiceImpl.membershipCheckoutOrders(orders,"test_user",false);
        assertEquals(1, remaining.size());
        assertEquals("cs_new", remaining.get(0).getStripeSessionId());
        assertEquals("initial_payment_verified_failed",orders.selectById(1L).getFailureReason());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.NullSource
    @org.junit.jupiter.params.provider.ValueSource(strings={"", "  "})
    void initialRepurchaseMissingSessionReviewRequiresUnchangedOrder(String session) {
        var db = new JdbcTemplate(ds);
        db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_type,status,stripe_session_id,failure_reason)
                VALUES(1,'test_user','subscription_initial','failed',?,'original_failure')
                """,session);
        var orders = new SqlSessionTemplate(factory).getMapper(RechargeOrderMapper.class);
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"test_user",session,"pending","MISSING_SESSION"));
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"other_user",session,"failed","MISSING_SESSION"));
        db.update("UPDATE recharge_orders SET stripe_session_id='cs_fixed'");
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"test_user",session,"failed","MISSING_SESSION"));
        db.update("UPDATE recharge_orders SET stripe_session_id=?,paid_at=NOW()",session);
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"test_user",session,"failed","MISSING_SESSION"));
        db.update("UPDATE recharge_orders SET paid_at=NULL");
        assertEquals(1,orders.flagInitialCheckoutReview(1L,"test_user",session,"failed","MISSING_SESSION"));
        assertEquals(0,orders.flagInitialCheckoutReview(1L,"test_user",session,"failed","LOOKUP_FAILED"));
        assertEquals("MISSING_SESSION",db.queryForObject("SELECT biz_context->>'$.initial_payment_review' FROM recharge_orders",String.class));
        assertEquals("original_failure",orders.selectById(1L).getFailureReason());
    }

    @ParameterizedTest
    @CsvSource({
        "missing_old,invoice.paid","prior_dispute,invoice.paid","control,invoice.paid",
        "missing_old,invoice.payment_succeeded","prior_dispute,invoice.payment_succeeded","control,invoice.payment_succeeded",
        "missing_old,invoice_payment.paid","prior_dispute,invoice_payment.paid","control,invoice_payment.paid",
        "failed_old,invoice_payment.paid","overlap_old,invoice_payment.paid","stale_old,invoice_payment.paid",
        "other,invoice.paid","expanded,invoice.paid","during,invoice.paid","warning,invoice.paid",
        "partial,invoice.paid","lost,invoice.paid","won,invoice.paid","win_after,invoice_payment.paid",
        "foreign,invoice.paid","refund_win,invoice.paid","remote_only,invoice.paid","lost_conflict,invoice.paid",
        "win_after_failed,invoice_payment.paid","inactive_old,invoice_payment.paid","reason_old,invoice_payment.paid",
        "cash_old,invoice_payment.paid","booked_old,invoice_payment.paid","same_old,invoice_payment.paid",
        "legacy_old,invoice_payment.paid","waiting_old,invoice_payment.paid",
        "price_old,invoice_payment.paid","zero_old,invoice_payment.paid",
        "win_after_initial,invoice_payment.paid","wrong_pi,invoice_payment.paid","pass_win,invoice.paid","expanded_payment,invoice_payment.paid",
        "preconsumed,invoice.paid","preconsumed,invoice.payment_succeeded","preconsumed,invoice_payment.paid",
        "projection_old,invoice.paid","projection_old,invoice.payment_succeeded","projection_old,invoice_payment.paid","pastdue_old,invoice.paid",
        "annual_projection,invoice_payment.paid","annual_booked,invoice_payment.paid","annual_late,invoice_payment.paid",
        "projection_initial,customer.subscription.created","projection_open,customer.subscription.updated",
        "projection_partial,customer.subscription.updated","projection_draft,customer.subscription.updated",
        "projection_zero,customer.subscription.updated","projection_credit,customer.subscription.updated",
        "projection_missing,customer.subscription.updated",
        "projection_stop_open,customer.subscription.updated","projection_stop_partial,customer.subscription.updated"
    })
    void renewalOrdering(String scenario,String type) throws Exception {
        var fixture = new StripeBillingWebhookServiceTest();
        try (var scope = org.mockito.MockitoAnnotations.openMocks(fixture)) {
            fixture.verifyRenewalOrdering(scenario,type,ds,new SqlSessionTemplate(factory));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"all_refund","all_dispute","some_refund","some_dispute",
            "prior_refund","prior_dispute","normal_refund","normal_dispute","all_duplicate_payment","all_cleared_before",
            "all_invalid_receipt","all_extended_contract","all_later_clear"})
    void b57RefreshReversal(String scenario) throws Exception {
        var fixture = new StripeBillingWebhookServiceTest();
        try (var scope = org.mockito.MockitoAnnotations.openMocks(fixture)) {
            fixture.verifyRenewalOrdering("b57_"+scenario,"invoice.paid",ds,new SqlSessionTemplate(factory));
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings={"refund","dispute","new_order","new_contract"})
    void b56UpgradeFailure(String scenario) throws Exception {
        var fixture = new StripeBillingWebhookServiceTest();
        try (var scope = org.mockito.MockitoAnnotations.openMocks(fixture)) {
            fixture.verifyRenewalOrdering("b56_"+scenario,"invoice.paid",ds,new SqlSessionTemplate(factory));
        }
    }

    @Test
    void yearlyRefreshProofSurvivesTheNextAllowanceMonthButNotAnUpgrade() throws Exception {
        var db = new JdbcTemplate(ds);
        var sql = new SqlSessionTemplate(factory);
        var orders = sql.getMapper(RechargeOrderMapper.class);
        var start = LocalDateTime.parse("2027-01-12T12:00");
        var end = start.plusYears(1);
        var quotaEnd = start.plusMonths(1);
        var utc = java.time.ZoneOffset.UTC;
        db.update("""
                UPDATE user_subscriptions SET stripe_subscription_id='sub_year', plan_code='basic_yearly',
                current_period_start=?,current_period_end=?,current_period_time_zone='UTC' WHERE id=1
                """,start,end);
        db.update("""
                INSERT INTO recharge_orders (clerk_user_id,order_type,status,stripe_subscription_id,
                    stripe_invoice_id,stripe_payment_intent_id,plan_code,biz_context)
                VALUES ('test_user','subscription_renewal','completed','sub_year','in_year','pi_year',
                    'basic_yearly',JSON_OBJECT('existing',1))
                """);
        String grant = """
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id,
                    source_type,source_id,biz_context)
                VALUES ('test_user',?,'plan_refresh',10,'sub_year','subscription','sub_year',
                    JSON_OBJECT('plan_code','basic_yearly','quota_period_start',?,'quota_period_end',?))
                """;
        for (String feature : java.util.List.of("task_create","ai_detection","humanizer",
                "note_infographic","exam_prep_infographic"))
            db.update(grant,feature,start.toString(),quotaEnd.toString());
        var member = sql.getMapper(UserSubscriptionMapper.class).selectByUser("test_user");
        new TransactionTemplate(new DataSourceTransactionManager(ds)).executeWithoutResult(tx ->
            assertTrue(RefreshGrantReceipt.bind(orders,"test_user","sub_year","in_year","pi_year",
                    "basic_yearly",start.toInstant(utc),quotaEnd.toInstant(utc),end.toInstant(utc))));
        var order = orders.selectList(null).get(0);
        assertEquals(1,scalar("SELECT biz_context->>'$.existing' FROM recharge_orders"));
        db.update(grant,"ai_detection",quotaEnd.toString(),quotaEnd.plusMonths(1).toString());
        assertTrue(RefreshGrantReceipt.owns(orders,order,member));
        db.update("""
                INSERT INTO quota_ledger(clerk_user_id,feature_code,ledger_type,amount,subscription_id)
                VALUES ('test_user','ai_detection','upgrade_grant',10,'sub_year')
                """);
        assertFalse(RefreshGrantReceipt.owns(orders,order,member));
    }
}
