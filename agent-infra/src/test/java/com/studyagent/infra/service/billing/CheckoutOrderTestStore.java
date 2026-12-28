package com.studyagent.infra.service.billing;

import com.studyagent.infra.mapper.RechargeOrderMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Isolated order storage for Checkout/receipt races. Only the Stripe boundary is simulated for sessions. */
final class CheckoutOrderTestStore {
    final DriverManagerDataSource dataSource;
    final JdbcTemplate db;
    final RechargeOrderMapper orders;

    void createAttemptsTable() throws java.io.IOException {
        var migration = java.nio.file.Path.of("sql/116_billing_checkout_attempts.sql");
        if (!java.nio.file.Files.isRegularFile(migration)) migration = java.nio.file.Path.of("..").resolve(migration);
        db.execute(java.nio.file.Files.readString(migration).split(" ENGINE=")[0]);
    }

    CheckoutOrderTestStore() {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + java.util.UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(dataSource);
        db.execute("""
                CREATE TABLE recharge_orders(
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, order_no VARCHAR(64), clerk_user_id VARCHAR(64),
                    order_type VARCHAR(64), plan_code VARCHAR(64), status VARCHAR(64), currency VARCHAR(8),
                    price_cents INT, stripe_session_id VARCHAR(64), stripe_subscription_id VARCHAR(64),
                    stripe_invoice_id VARCHAR(64) UNIQUE, stripe_payment_intent_id VARCHAR(64),
                    target_plan_code VARCHAR(64), paid_at TIMESTAMP, updated_at TIMESTAMP, created_at TIMESTAMP,
                    feature_code VARCHAR(64), package_code VARCHAR(64), addon_code VARCHAR(64), quota_amount BIGINT,
                    validity_months_snapshot INT, quoted_amount_cents INT, upgrade_charge_type VARCHAR(64),
                    failure_reason VARCHAR(255), upgrade_effective_at TIMESTAMP, switch_attempts INT, biz_context VARCHAR(8192))
                """);
        var config = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        config.setEnvironment(new org.apache.ibatis.mapping.Environment("orders",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), dataSource));
        config.addMapper(RechargeOrderMapper.class);
        var factory = new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(config);
        orders = new org.mybatis.spring.SqlSessionTemplate(factory).getMapper(RechargeOrderMapper.class);
    }
}
