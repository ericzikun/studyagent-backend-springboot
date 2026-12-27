package com.studyagent.infra.service.billing;

import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RenewalCancellationTasksTest {
    private final BillingDomainServiceImpl billing = mock(BillingDomainServiceImpl.class);
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private RenewalCancellationTasks tasks;
    private ObjectProvider<BillingDomainServiceImpl> provider;

    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE renewal_cancellation_tasks (
                    invoice_id VARCHAR(255) PRIMARY KEY, subscription_id VARCHAR(255) NOT NULL,
                    clerk_user_id VARCHAR(255) NOT NULL, next_run_at TIMESTAMP,
                    attempts INT NOT NULL DEFAULT 0, last_error VARCHAR(160))
                """);
        var manager = new DataSourceTransactionManager(ds);
        transaction = new TransactionTemplate(manager);
        provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(billing);
        var factory = new ProxyFactory(new RenewalCancellationTasks(jdbc, provider));
        factory.addAdvice(new TransactionInterceptor(manager, new AnnotationTransactionAttributeSource()));
        tasks = (RenewalCancellationTasks) factory.getProxy();
    }

    @Test
    void survivesOuterRollbackAndRestartAndConsumesOnlyOnce() {
        transaction.executeWithoutResult(tx -> {
            tasks.remember("user", "sub", "in");
            tasks.remember("user", "sub", "in");
            tasks.finished("user", "sub", "in");
            tx.setRollbackOnly();
        });
        assertEquals(1, jdbc.update("UPDATE renewal_cancellation_tasks SET next_run_at=CURRENT_TIMESTAMP"));
        var restarted = new RenewalCancellationTasks(jdbc, provider);
        restarted.reconcile();
        restarted.reconcile();
        verify(billing, only()).reconcileRenewalCancellation(new RenewalCancellationTasks.Task("user", "sub", "in", 0));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM renewal_cancellation_tasks", Integer.class));
    }

    @Test
    void failedChecksAreRetriedThenRetainedForReview() {
        tasks.remember("user", "sub", "in");
        doThrow(new IllegalStateException("inconclusive")).when(billing).reconcileRenewalCancellation(any());
        for (int i = 0; i < 10; ++i) {
            jdbc.update("UPDATE renewal_cancellation_tasks SET next_run_at=CURRENT_TIMESTAMP");
            tasks.reconcile();
            tasks.reconcile();
        }
        verify(billing, times(10)).reconcileRenewalCancellation(any());
        assertEquals(1, jdbc.queryForObject("""
                SELECT COUNT(*) FROM renewal_cancellation_tasks
                WHERE attempts=10 AND next_run_at IS NULL AND last_error='IllegalStateException'
                """, Integer.class));
    }
}
