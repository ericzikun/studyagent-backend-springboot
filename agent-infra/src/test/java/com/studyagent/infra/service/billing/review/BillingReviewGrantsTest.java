package com.studyagent.infra.service.billing.review;

import com.studyagent.service.application.billing.review.BillingReviewAccessService.Environment;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class BillingReviewGrantsTest {
    @Test void reviewConcurrencyIsBoundedAndFailureReleasesSlots() throws Exception {
        var started = new java.util.concurrent.CountDownLatch(2);
        var finish = new java.util.concurrent.CountDownLatch(1);
        var calls = new java.util.concurrent.atomic.AtomicInteger();
        var source = new org.springframework.jdbc.datasource.AbstractDataSource() {
            @Override public java.sql.Connection getConnection(String u,String p) throws java.sql.SQLException {
                return getConnection();
            }
            @Override public java.sql.Connection getConnection() throws java.sql.SQLException {
                if (calls.incrementAndGet() <= 2) {
                    started.countDown();
                    try { finish.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                throw new java.sql.SQLException("fixture");
            }
        };
        var original = new JdbcTemplate(source);
        ReviewGrants grants = new ReviewGrants(original);
        Runnable query = () -> org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, () ->
                grants.activeRoles(Environment.TEST,"issuer","sub","actor"));
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            var one = pool.submit(query);
            var two = pool.submit(query);
            assertThat(started.await(3, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            query.run();
            assertThat(calls.get()).isEqualTo(2);
            finish.countDown();
            one.get();
            two.get();
            query.run();
            assertThat(calls.get()).isEqualTo(3);
            assertThat(original.getQueryTimeout()).isEqualTo(-1);
        } finally {
            finish.countDown();
            pool.shutdownNow();
        }
    }

    @Test void bindingScopeRevocationExpiryAndAccountDisableTakeEffectOnNextRead() throws Exception {
        Path migration = Path.of("../sql/118_billing_review_role_grants.sql");
        assertThat(migration).isRegularFile();
        var db = new JdbcTemplate(new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1"));
        db.execute("CREATE TABLE user_profiles (clerk_user_id VARCHAR(128) PRIMARY KEY, is_active BOOLEAN)");
        db.execute(Files.readString(migration).replace(" CHARACTER SET ascii COLLATE ascii_bin","")
                .replace(" ENGINE=InnoDB",""));
        db.update("INSERT INTO user_profiles VALUES ('actor',true)");
        String insert = "INSERT INTO billing_review_role_grants " +
                "(environment, access_issuer, access_subject, clerk_user_id, role_code, valid_from_epoch, valid_until_epoch, granted_by) " +
                "VALUES ('TEST','issuer','sub','actor',?,?,?,'operator')";
        db.update(insert,"FINANCE",1L,null);
        db.update(insert,"TECHNICAL",1L,2L);
        db.update(insert,"REVIEW",4102444800L,null);
        ReviewGrants grants = new ReviewGrants(db);
        assertThat(grants.activeRoles(Environment.TEST,"issuer","sub","actor")).containsExactly("FINANCE");
        assertThat(grants.activeRoles(Environment.LIVE,"issuer","sub","actor")).isEmpty();
        assertThat(grants.activeRoles(Environment.TEST,"issuer","Sub","actor")).isEmpty();
        assertThat(grants.activeRoles(Environment.TEST,"other","sub","actor")).isEmpty();
        assertThat(grants.activeRoles(Environment.TEST,"issuer","sub","other")).isEmpty();
        db.update("UPDATE user_profiles SET is_active=false");
        assertThat(grants.activeRoles(Environment.TEST,"issuer","sub","actor")).isEmpty();
        db.update("UPDATE user_profiles SET is_active=true");
        db.update("UPDATE billing_review_role_grants SET revoked_at_epoch=1");
        assertThat(grants.activeRoles(Environment.TEST,"issuer","sub","actor")).isEmpty();
    }
}
