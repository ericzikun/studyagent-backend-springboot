package com.studyagent.infra.service.billing;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.OptimisticLockerInnerInterceptor;
import com.studyagent.infra.entity.UserSubscriptionEntity;
import com.studyagent.infra.mapper.QuotaLedgerMapper;
import com.studyagent.infra.mapper.UserAddonGrantMapper;
import com.studyagent.infra.mapper.UserSubscriptionMapper;
import com.studyagent.infra.service.AddonGrantServiceImpl;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AddonDisputeBindingTest {
    private final CheckoutOrderTestStore store = new CheckoutOrderTestStore();
    private final TransactionTemplate tx = new TransactionTemplate(new DataSourceTransactionManager(store.dataSource));
    private final UserSubscriptionEntity member = new UserSubscriptionEntity();
    private AddonGrantServiceImpl service;

    @BeforeEach
    void seed() {
        var config = new MybatisConfiguration();
        config.setEnvironment(new Environment("disputes", new SpringManagedTransactionFactory(), store.dataSource));
        var locking = new MybatisPlusInterceptor();
        locking.addInnerInterceptor(new OptimisticLockerInnerInterceptor());
        config.addInterceptor(locking);
        config.addMapper(UserAddonGrantMapper.class);
        config.addMapper(QuotaLedgerMapper.class);
        var sessions = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
        var users = mock(UserSubscriptionMapper.class);
        member.setClerkUserId("owner");
        member.setStatus("active");
        when(users.selectByUserForUpdate("owner")).thenReturn(member);
        service = new AddonGrantServiceImpl(null, sessions.getMapper(UserAddonGrantMapper.class),
                sessions.getMapper(QuotaLedgerMapper.class), users);
        ReflectionTestUtils.setField(service, "rechargeOrderMapper", store.orders);
        store.db.execute("""
                CREATE TABLE user_addon_grants(
                  id BIGINT AUTO_INCREMENT PRIMARY KEY, clerk_user_id VARCHAR(64),feature_code VARCHAR(64),
                  grant_type VARCHAR(32), addon_code VARCHAR(64),status VARCHAR(32), initial_amount BIGINT,
                  remaining_amount BIGINT, reversed_amount BIGINT DEFAULT 0, quota_debt_amount BIGINT DEFAULT 0,
                  pre_dispute_status VARCHAR(32), stripe_session_id VARCHAR(64),stripe_payment_intent_id VARCHAR(64),
                  source_order_id BIGINT, migration_key VARCHAR(128),purchased_at TIMESTAMP,expires_at TIMESTAMP,
                  paused_at TIMESTAMP,version INT DEFAULT 0,created_at TIMESTAMP,updated_at TIMESTAMP)
                """);
        store.db.execute("""
                CREATE TABLE quota_ledger(
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,ledger_no VARCHAR(128),clerk_user_id VARCHAR(64),
                  feature_code VARCHAR(64),ledger_type VARCHAR(64),amount BIGINT,source_type VARCHAR(64),
                  source_id VARCHAR(128),idempotency_key VARCHAR(128) UNIQUE,subscription_id VARCHAR(128),
                  invoice_id VARCHAR(128),free_balance_after BIGINT,plan_balance_after BIGINT,
                  addon_balance_after BIGINT,paid_balance_after BIGINT,biz_context VARCHAR(2048),created_at TIMESTAMP)
                """);
        store.db.update("""
                INSERT INTO recharge_orders(id,clerk_user_id,order_no,order_type,status,feature_code,package_code,
                  addon_code,quota_amount,stripe_session_id,stripe_payment_intent_id,paid_at)
                VALUES (7,'owner','RO_original','addon','completed','task_create','three','three',3,'cs_old','pi_old',NOW())
                """);
        store.db.update("""
                INSERT INTO user_addon_grants(id,clerk_user_id,grant_type,feature_code,addon_code,status,source_order_id,
                  initial_amount,remaining_amount,stripe_session_id,stripe_payment_intent_id,expires_at)
                VALUES (9,'owner','addon','task_create','three','active',7,3,2,'cs_old','pi_old',DATEADD(DAY,30,NOW()))
                """);
    }

    private void freeze() {
        tx.executeWithoutResult(s -> service.freezeForDispute("pi_old", "dp_1"));
    }

    private void restore() {
        tx.executeWithoutResult(s -> service.restoreAfterDispute("pi_old", "dp_1"));
    }

    private void frozenOrder() {
        store.db.update("UPDATE recharge_orders SET status='disputed',failure_reason='charge.dispute.created:dp_1'");
    }

    private String status() {
        return store.db.queryForObject("SELECT status FROM user_addon_grants WHERE id=9", String.class);
    }

    private int ledgerCount() {
        return store.db.queryForObject("SELECT COUNT(*) FROM quota_ledger", Integer.class);
    }

    private void review(Runnable operation) {
        var error = assertThrows(RuntimeException.class, operation::run);
        assertEquals("DisputeReviewRequiredException", error.getClass().getSimpleName(), error::toString);
    }

    @ParameterizedTest
    @ValueSource(strings = {"owner", "type", "source", "legacy", "session", "sku", "amount", "feature", "refunded",
            "reversed", "debt", "duplicateOrder", "duplicateGrant", "wrongState", "noOrder", "unpaid"})
    void conflictNeverFreezesOrRecordsSuccess(String scenario) {
        String mutation = switch (scenario) {
            case "owner" -> "UPDATE user_addon_grants SET clerk_user_id='other'";
            case "type" -> "UPDATE user_addon_grants SET grant_type='compensation'";
            case "source" -> "UPDATE user_addon_grants SET source_order_id=8";
            case "legacy" -> "UPDATE user_addon_grants SET source_order_id=NULL";
            case "session" -> "UPDATE user_addon_grants SET stripe_session_id='cs_other'";
            case "sku" -> "UPDATE recharge_orders SET addon_code='different'";
            case "amount" -> "UPDATE recharge_orders SET quota_amount=4";
            case "feature" -> "UPDATE recharge_orders SET feature_code='other'";
            case "refunded" -> "UPDATE recharge_orders SET status='refunded'";
            case "reversed" -> "UPDATE user_addon_grants SET reversed_amount=1";
            case "debt" -> "UPDATE user_addon_grants SET quota_debt_amount=1";
            case "duplicateOrder" -> "INSERT INTO recharge_orders(id,stripe_payment_intent_id) VALUES (8,'pi_old')";
            case "duplicateGrant" -> "INSERT INTO user_addon_grants(id,stripe_payment_intent_id) VALUES (10,'pi_old')";
            case "wrongState" -> "UPDATE recharge_orders SET status='review_required'";
            case "noOrder" -> "DELETE FROM recharge_orders";
            default -> "UPDATE recharge_orders SET paid_at=NULL";
        };
        store.db.update(mutation);
        review(this::freeze);
        assertEquals("active",status());
        assertEquals(0,ledgerCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"missingFreeze","otherDispute","otherGrant","otherOwner","reversed","wrongOrder","badSource"})
    void restoreNeedsTheSameFrozenGrant(String scenario) {
        freeze();
        frozenOrder();
        store.db.update(switch (scenario) {
            case "missingFreeze" -> "DELETE FROM quota_ledger";
            case "otherDispute" -> "UPDATE recharge_orders SET failure_reason='charge.dispute.created:dp_2'";
            case "otherGrant" -> "UPDATE user_addon_grants SET id=19";
            case "otherOwner" -> "UPDATE quota_ledger SET clerk_user_id='other'";
            case "reversed" -> "UPDATE user_addon_grants SET reversed_amount=1";
            case "wrongOrder" -> "UPDATE recharge_orders SET order_no='RO_other'";
            default -> "UPDATE quota_ledger SET source_id='dp_other'";
        });
        review(this::restore);
        assertEquals("disputed",store.db.queryForObject("SELECT status FROM user_addon_grants",String.class));
        assertEquals("missingFreeze".equals(scenario) ? 0 : 1,ledgerCount());
    }

    @ParameterizedTest
    @ValueSource(strings = {"active", "paused", "depleted", "expired", "canceled"})
    void sameDisputeRestoresNoMoreThanAllowed(String previous) {
        if ("canceled".equals(previous)) member.setStatus("canceled");
        else store.db.update("UPDATE user_addon_grants SET status=?", previous);
        if ("depleted".equals(previous)) store.db.update("UPDATE user_addon_grants SET remaining_amount=0");
        if ("expired".equals(previous)) store.db.update("UPDATE user_addon_grants SET expires_at=DATEADD(DAY,-1,NOW())");
        freeze();
        frozenOrder();
        restore();
        assertEquals("canceled".equals(previous) ? "paused" : previous, status());
        assertNull(store.db.queryForObject("SELECT pre_dispute_status FROM user_addon_grants",String.class));
        assertEquals(2,ledgerCount());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
            "depleted,active,1,active", "depleted,canceled,1,paused", "depleted,active,0,depleted",
            "paused,active,1,paused", "depleted,active,1,expired"
    })
    void winningDisputeUsesBalanceAfterFailedTaskCredit(String previous, String membership, long returned,
                                                        String expected) {
        member.setStatus(membership);
        store.db.update("UPDATE user_addon_grants SET status=?,remaining_amount=0", previous);
        freeze();
        frozenOrder();
        // A failed task credits this same grant without releasing the dispute.
        store.db.update("UPDATE user_addon_grants SET remaining_amount=? WHERE id=9 AND status='disputed'", returned);
        if ("expired".equals(expected)) {
            store.db.update("UPDATE user_addon_grants SET expires_at=DATEADD(DAY,-1,NOW()) WHERE id=9");
        }
        assertEquals("disputed", status());
        restore();
        assertEquals(expected, status());
        assertEquals(returned, store.db.queryForObject("SELECT remaining_amount FROM user_addon_grants WHERE id=9", Long.class));
        assertEquals("active".equals(expected) ? returned : 0L, store.db.queryForObject(
                "SELECT addon_balance_after FROM quota_ledger WHERE ledger_type='addon_dispute_restore'", Long.class));
        assertEquals(2, ledgerCount());
    }

    @Test
    void concurrentDuplicateEventsWriteOneLedgerPerTransition() throws Exception {
        var pool = Executors.newFixedThreadPool(2);
        try {
            for (Runnable step : List.<Runnable>of(this::freeze, this::restore)) {
                var start = new CountDownLatch(1);
                var first = pool.submit(() -> {start.await(); step.run(); return null;});
                var second = pool.submit(() -> {start.await(); step.run(); return null;});
                start.countDown();
                first.get(5,TimeUnit.SECONDS); second.get(5,TimeUnit.SECONDS);
                frozenOrder();
            }
        } finally { pool.shutdownNow(); }
        assertEquals(2,ledgerCount());
        assertEquals("active",status());
    }
}
