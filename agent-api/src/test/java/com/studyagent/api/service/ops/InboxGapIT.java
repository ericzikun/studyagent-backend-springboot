package com.studyagent.api.service.ops;

import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.service.application.VerlaSharedState;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.core.io.FileSystemResource;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "DISPATCH_IT_PORT", matches = "[0-9]+")
@EnabledIfSystemProperty(named = "verla.redis.live.enabled", matches = "true")
class InboxGapIT {
    private final String schema = "gap_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate admin = new JdbcTemplate(source(""));
    private final JdbcTemplate db = new JdbcTemplate(source(schema));
    private final RobotNotifyService robot = mock(RobotNotifyService.class);
    private final OpsAlertProperties ops = new OpsAlertProperties();
    private LettuceConnectionFactory factory;
    private StringRedisTemplate redis;

    private DriverManagerDataSource source(String name) {
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("DISPATCH_IT_PORT")
                + "/" + name + "?useSSL=false&allowPublicKeyRetrieval=true",
                System.getenv().getOrDefault("DISPATCH_IT_USER", "root"), System.getenv().getOrDefault("DISPATCH_IT_PASSWORD", ""));
    }

    @BeforeEach
    void setup() {
        admin.execute("CREATE DATABASE " + schema);
        db.execute("CREATE TABLE verla_sessions(id BIGINT PRIMARY KEY,feature_code VARCHAR(50),kind VARCHAR(50))");
        db.execute("CREATE TABLE verla_event_cursor(session_id BIGINT PRIMARY KEY,next_expected_seq BIGINT,updated_at DATETIME)");
        db.execute("CREATE TABLE verla_event_inbox(session_id BIGINT,event_seq BIGINT,status VARCHAR(16),received_at DATETIME,"
                + "UNIQUE KEY uk_session_seq(session_id,event_seq),KEY idx_session_status(session_id,status,event_seq))");
        new ResourceDatabasePopulator(new FileSystemResource("../sql/115_verla_inbox_gap.sql")).execute(db.getDataSource());
        db.update("INSERT INTO verla_sessions VALUES(7,'AI_DETECTION','ASSIGNMENT')");
        db.update("INSERT INTO verla_event_cursor VALUES(7,2,NOW()-INTERVAL 1 HOUR)");
        db.update("INSERT INTO verla_event_inbox WITH RECURSIVE seq(n) AS (SELECT 3 UNION ALL SELECT n+1 FROM seq WHERE n<53)"
                + " SELECT 7,n,'READY',NOW()-INTERVAL 9 MINUTE FROM seq");
        factory = new LettuceConnectionFactory("127.0.0.1", Integer.getInteger("verla.redis.live.port"));
        factory.afterPropertiesSet();
        redis = new StringRedisTemplate(factory);
        ops.setEnv("test");
        ops.setDryRun(false);
        ops.setEnabled(true);
    }

    @AfterEach
    void close() {
        if (factory != null) factory.destroy();
        admin.execute("DROP DATABASE IF EXISTS " + schema);
    }

    private DispatchAlerts instance() {
        var alerts = new DispatchAlerts(db, new VerlaSharedState(redis, schema), ops, robot, Runnable::run);
        alerts.gapThreshold = 10;
        alerts.gapRepeat = 60;
        return alerts;
    }

    @Test
    void concurrentAlertsRepeatAndResolveWithoutChangingInbox() throws Exception {
        var a = instance();
        var b = instance();
        a.scanGaps();
        verifyNoInteractions(robot);
        db.update("UPDATE verla_event_inbox SET received_at=NOW()-INTERVAL 10 MINUTE");
        CompletableFuture.allOf(CompletableFuture.runAsync(a::scanGaps),
                CompletableFuture.runAsync(b::scanGaps)).get(10, TimeUnit.SECONDS);
        a.scanGaps();
        String key = "verla:" + schema + ":inbox:gap:test:7:2";
        assertTrue(redis.getExpire(key) > 3500);
        verify(robot).dispatch(eq(RobotNotifyRouteKind.OPS), anyString(), eq("dispatch"), eq("warning"),
                contains("[test]"), contains("AI_DETECTION Session 7，缺少序号 2，READY 3～53 共 51 条"), anyMap());
        assertEquals(51, db.queryForObject("SELECT COUNT(*) FROM verla_event_inbox WHERE status='READY'", Integer.class));
        assertEquals(2, db.queryForObject("SELECT next_expected_seq FROM verla_event_cursor", Integer.class));
        redis.expire(key, Duration.ZERO);
        b.scanGaps();
        verify(robot, times(2)).dispatch(any(), anyString(), anyString(), anyString(), anyString(), anyString(), anyMap());
        redis.delete(key);
        db.update("INSERT INTO verla_event_inbox VALUES(7,2,'READY',NOW())");
        a.scanGaps();
        db.update("UPDATE verla_event_inbox SET status='PROCESSED' WHERE event_seq=2");
        a.scanGaps();
        verifyNoMoreInteractions(robot);
    }

    @Test
    void excludeOnlyExactGapAndRestartClockWhenCursorAdvances() {
        var a = instance();
        a.excludedGaps = Set.of("test:7:2","other:7:4","test:8:4");
        db.update("UPDATE verla_event_inbox SET received_at=NOW()-INTERVAL 1 HOUR");
        db.update("INSERT INTO verla_event_inbox VALUES (8,9,'READY',NOW()-INTERVAL 1 HOUR),(7,NULL,'READY',NOW())");
        a.scanGaps();
        db.update("UPDATE verla_event_cursor SET next_expected_seq=4,updated_at=NOW()");
        db.update("DELETE FROM verla_event_inbox WHERE event_seq<=4");
        a.scanGaps();
        verifyNoInteractions(robot);
        db.update("UPDATE verla_event_cursor SET updated_at=NOW()-INTERVAL 10 MINUTE");
        a.scanGaps();
        verify(robot).dispatch(any(), anyString(), anyString(), anyString(), anyString(), contains("缺少序号 4"), anyMap());
        verifyNoMoreInteractions(robot);
    }
}
