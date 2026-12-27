package com.studyagent.infra.mq;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.infra.entity.mq.MqOutboxEntity;
import com.studyagent.infra.entity.verla.VerlaSessionEntity;
import com.studyagent.infra.entity.verla.VerlaTurnEntity;
import com.studyagent.infra.mapper.mq.MqOutboxMapper;
import com.studyagent.infra.mapper.verla.VerlaSessionMapper;
import com.studyagent.infra.mapper.verla.VerlaTurnMapper;
import com.studyagent.infra.repository.mq.MqOutboxRepositoryImpl;
import com.studyagent.infra.repository.verla.VerlaSessionRepositoryImpl;
import com.studyagent.infra.repository.verla.VerlaTurnRepositoryImpl;
import com.studyagent.infra.verla.dispatch.AssignmentRunDispatchGateImpl;
import com.studyagent.infra.verla.dispatch.CapabilityRunDispatchGateImpl;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.application.demo.DemoNoteService;
import com.studyagent.service.application.demo.note.NoteBlogAudioPrefetchService;
import com.studyagent.service.application.verla.handler.NoteEventHandler;
import com.studyagent.service.application.verla.HumanizerDetectionMatchService;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.VerlaTurnOrchestrator;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.repo.*;
import com.studyagent.service.domain.verla.state.SessionStateMachine;
import com.studyagent.service.domain.verla.state.TurnStateMachine;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static com.studyagent.infra.mq.OutboxDispatchTransactions.Admission.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** DISPATCH_IT_PORT must point to disposable loopback MySQL. Each test owns a fresh schema. */
@EnabledIfEnvironmentVariable(named="DISPATCH_IT_PORT", matches="[0-9]+")
class DispatchMysqlIT {
    private static final String RUN = "cmd.assignment.run";
    private final String schema = "dispatch_it_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate admin = new JdbcTemplate(source(""));
    private AnnotationConfigApplicationContext ctx;
    private JdbcTemplate db;
    private OutboxDispatchTransactions tx;
    private VerlaTurnOrchestrator orchestrator;

    @EnableTransactionManagement(proxyTargetClass = true)
    static class Config {
        OutboxDispatchTransactions.Exhausted last;
        @TransactionalEventListener
        public void alert(OutboxDispatchTransactions.Exhausted event) { last = event; }
    }

    static DriverManagerDataSource source(String schema) {
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("DISPATCH_IT_PORT")
                + "/" + schema + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
                System.getenv().getOrDefault("DISPATCH_IT_USER", "root"), System.getenv().getOrDefault("DISPATCH_IT_PASSWORD", ""));
    }

    private static AnnotationConfigApplicationContext start(String schema, boolean initialize) throws Exception {
        return start(schema, initialize, false);
    }

    static AnnotationConfigApplicationContext start(String schema, boolean initialize, boolean inbox) throws Exception {
        var ds = source(schema);
        var jdbc = new JdbcTemplate(ds);
        var config = new MybatisConfiguration();
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setConfiguration(config);
        factory.setDataSource(ds);
        var mappers = List.of(MqOutboxMapper.class, VerlaSessionMapper.class, VerlaTurnMapper.class,
                com.studyagent.infra.mapper.verla.VerlaEventInboxMapper.class,
                com.studyagent.infra.mapper.verla.VerlaEventCursorMapper.class);
        mappers.forEach(config::addMapper);
        var template = new SqlSessionTemplate(factory.getObject());
        var context = new AnnotationConfigApplicationContext();
        var beans = context.getBeanFactory();
        for (var type : mappers) beans.registerSingleton(type.getSimpleName(), template.getMapper(type));
        if (initialize) {
            for (var entity : List.of(MqOutboxEntity.class, VerlaSessionEntity.class, VerlaTurnEntity.class)) {
                var info = TableInfoHelper.getTableInfo(entity);
                var ddl = new StringBuilder("CREATE TABLE " + info.getTableName() + "(id bigint auto_increment primary key");
                for (var field : info.getFieldList()) {
                    var type = field.getPropertyType();
                    String column = field.getColumn();
                    ddl.append(", ").append(column).append(type == LocalDateTime.class ? " datetime"
                            : type != String.class ? " bigint" : column.equals("payload") ? " longtext" : " varchar(255)");
                }
                jdbc.execute(ddl + ") engine=InnoDB");
            }
            jdbc.execute("ALTER TABLE mq_outbox ADD INDEX idx_session(session_id), ADD INDEX idx_claim(status,next_retry_at,lease_until,id)");
            new ResourceDatabasePopulator(new FileSystemResource("../sql/114_verla_dispatch.sql")).execute(ds);
            jdbc.execute("INSERT INTO verla_dispatch_pool VALUES ('assignment',1),('detection',2),('humanizer',2)");
        }
        beans.registerSingleton("db", jdbc);
        beans.registerSingleton("transactionManager", new DataSourceTransactionManager(ds));
        beans.registerSingleton("json", new ObjectMapper().findAndRegisterModules());
        var conversations = mock(VerlaConversationRepository.class);
        when(conversations.findById(1L)).thenReturn(VerlaConversation.builder().id(1L).userId("u").build());
        beans.registerSingleton("conv", conversations);
        for (var type : List.of(VerlaMessageRepository.class, VerlaAttachmentRepository.class, VerlaArtifactRepository.class,
                VerlaArtifactEditProposalRepository.class, VerlaConversationService.class, VerlaQuotaService.class,
                EntitlementService.class, HumanizerDetectionMatchService.class, AnalyticsService.class,
                DemoNoteService.class, NoteBlogAudioPrefetchService.class)) {
            beans.registerSingleton(type.getSimpleName(), mock(type));
        }
        context.getEnvironment().getPropertySources().addFirst(new org.springframework.core.env.MapPropertySource("limits",
                java.util.Map.of("verla.assignment-run.max-concurrency","1", "verla.ai-detection-run.max-concurrency","2",
                        "verla.ai-humanizer-run.max-concurrency","2")));
        context.register(Config.class, VerlaSessionRepositoryImpl.class, VerlaTurnRepositoryImpl.class,
                MqOutboxRepositoryImpl.class, SessionStateMachine.class, TurnStateMachine.class, MqOutboxService.class,
                VerlaTurnOrchestrator.class, AssignmentRunDispatchGateImpl.class, CapabilityRunDispatchGateImpl.class,
                NoteEventHandler.class, OutboxDispatchTransactions.class);
        if (inbox) InboxFixture.configure(context, ds, initialize);
        context.refresh();
        return context;
    }

    @BeforeEach
    void setup() throws Exception {
        admin.execute("CREATE DATABASE " + schema);
        ctx = start(schema, true);
        tx = ctx.getBean(OutboxDispatchTransactions.class);
        db = ctx.getBean(JdbcTemplate.class);
        orchestrator = ctx.getBean(VerlaTurnOrchestrator.class);
    }

    @AfterEach
    void cleanup() {
        if (ctx != null) ctx.close();
        admin.execute("DROP DATABASE IF EXISTS " + schema);
    }

    private void add(int id, String action) {
        db.update("INSERT INTO verla_turns(id,conversation_id,status) VALUES (?,1,'DISPATCHING')", id);
        db.update("INSERT INTO verla_sessions(id,conversation_id,turn_id,kind,status,correlation_id) "
                + "VALUES (?,1,?,'ASSIGNMENT','DISPATCHING',?)",id,id,"sess"+id);
        db.update("INSERT INTO mq_outbox(id,session_id,conversation_id,turn_id,status,action,routing_key,event_id,"
                + "payload,retry_count,max_retries,created_at) VALUES(?,?,1,?,0,?,?,?,'{}',0,2,now())",
                id,id,id,action,action,"event"+id);
    }

    private int count(String from) {
        return db.queryForObject("SELECT count(*) FROM " + from, Integer.class);
    }

    @Test
    void expiredLeaseFencesBothOutcomesAndUnknownSurvivesReclaim() {
        add(1, RUN);
        var beforeSend = tx.claim(1,60);
        assertNull(tx.claim(1,60));
        db.update("UPDATE mq_outbox SET lease_until=now()");
        var first = tx.claim(1,60);
        assertEquals(SKIP, tx.admit(beforeSend));
        assertEquals(FIRST, tx.admit(first));
        db.update("UPDATE mq_outbox SET lease_until=now()");
        assertFalse(tx.sent(first));
        var next = tx.claim(1,60);
        assertNotEquals(first.getWorkerId(), next.getWorkerId());
        assertEquals(first.getEventId(),next.getEventId());
        assertEquals(UNCERTAIN, tx.admit(next));
        tx.failed(first,"stale",false);
        assertFalse(tx.sent(first));
        assertEquals(1,count("mq_outbox where status=3 and retry_count=0"));
        tx.failed(next,"no route",true);
        assertNull(ctx.getBean(Config.class).last);
        assertNull(tx.claim(1,60));
        db.update("UPDATE mq_outbox SET next_retry_at=now()");
        var last = tx.claim(1,60);
        assertEquals(UNCERTAIN, tx.admit(last));
        tx.failed(last,"no route",true);
        assertEquals(1,count("verla_dispatch_occupancy"));
        assertTrue(ctx.getBean(Config.class).last.occupied());
        verifyNoInteractions(ctx.getBean(VerlaQuotaService.class));
        orchestrator.onAgentCancelled(1L);
        assertEquals(0,count("verla_dispatch_occupancy"));
    }

    @Test
    void returnedOnlyExhaustionFailsAndRefundsOnce() {
        add(1,RUN);
        for (int attempt=0; attempt<2; attempt++) {
            db.update("UPDATE mq_outbox SET next_retry_at=now()");
            var row = tx.claim(1,60);
            assertEquals(FIRST,tx.admit(row));
            tx.failed(row,"no route",false);
            tx.failed(row,"duplicate",false);
        }
        assertEquals(1,count("verla_sessions where status='FAILED'"));
        assertEquals(1,count("verla_turns where status='FAILED'"));
        assertEquals(1,count("mq_outbox where status=2 and retry_count=2"));
        assertEquals(0,count("verla_dispatch_occupancy"));
        assertFalse(ctx.getBean(Config.class).last.uncertain());
        verify(ctx.getBean(VerlaQuotaService.class)).refundBySessionId(1L,"agent_failed");
    }

    @Test
    void cancelUnpublishedWritingTasksRefundsOnceWithoutPython() {
        add(1, "cmd.detection.run");
        add(2, "cmd.humanizer.run");
        db.update("UPDATE verla_turns SET status='RUNNING_AGENT', active_session_id=id");
        db.update("UPDATE verla_sessions SET feature_code=IF(id=1,'AI_DETECTION','AI_HUMANIZER')");
        var claimed = tx.claim(2, 60);
        for (long id = 1; id <= 2; id++) {
            orchestrator.cancelAssignmentRun(id);
            orchestrator.cancelAssignmentRun(id);
            verify(ctx.getBean(VerlaQuotaService.class)).refundBySessionId(id, "agent_cancelled");
        }
        assertEquals(2, count("verla_sessions where status='CANCELLED'"));
        assertEquals(2, count("verla_turns where status='CANCELLED'"));
        assertEquals(2, count("mq_outbox"));
        assertEquals(2, count("mq_outbox where status=2"));
        assertNull(tx.claim(1, 60));
        assertEquals(SKIP, tx.admit(claimed));
        assertEquals(0, count("verla_dispatch_occupancy"));
    }

    @Test
    void cancellationBeforeAndAfterPublishBoundary() {
        add(1,RUN);
        var claimed = tx.claim(1,60);
        orchestrator.cancelAssignmentRun(1L);
        assertEquals(SKIP,tx.admit(claimed));
        assertEquals(1,count("verla_sessions where status='CANCELLED'"));
        assertEquals(1,count("mq_outbox"));
        add(2,RUN);
        var publishing = tx.claim(2,60);
        assertEquals(FIRST,tx.admit(publishing));
        orchestrator.cancelAssignmentRun(2L);
        orchestrator.cancelAssignmentRun(2L);
        assertEquals(1,count("verla_sessions where status='CANCELLING'"));
        assertEquals(1,count("verla_dispatch_occupancy"));
        assertEquals(1,count("mq_outbox where action='cmd.agent.control.cancel'"));
        assertTrue(tx.sent(publishing));
        orchestrator.onAgentCancelled(2L);
        orchestrator.cancelAssignmentRun(2L);
        assertEquals(0,count("verla_dispatch_occupancy"));
        assertEquals(2,count("verla_sessions where status='CANCELLED'"));
    }

    @Test
    void completionRacingCancelSettlesOnceAndLateFailuresCannotReleaseAnotherSlot() {
        add(1, RUN);
        assertEquals(FIRST, tx.admit(tx.claim(1, 60)));
        orchestrator.cancelAssignmentRun(1L);
        assertFalse(orchestrator.onAgentCompleted(1L, java.util.Map.of()));
        assertEquals(1, count("verla_turns where status='CANCELLED'"));
        assertEquals(1, count("verla_sessions where status='CANCELLED'"));
        add(3, RUN);
        assertEquals(FIRST, tx.admit(tx.claim(3, 60)));
        orchestrator.onAgentFailed(1L, java.util.Map.of());
        orchestrator.onAgentCancelled(1L);
        assertEquals(1, count("verla_dispatch_occupancy where session_id=3"));
        var quota = ctx.getBean(VerlaQuotaService.class);
        verify(quota).refundBySessionId(1L, "agent_cancelled");
        verifyNoMoreInteractions(quota);
    }

    @Test
    void undeliveredNoteCommandsRespectMode() {
        var notes = ctx.getBean(DemoNoteService.class);
        var quota = ctx.getBean(VerlaQuotaService.class);
        var payloads = List.of("{}", "{\"mode\":\"exam_prep\"}", "{\"mode\":\"infographic_only\"}",
                "{\"mode\":\"extras_only\",\"feature\":\"podcast\"}", "{\"mode\":\"quiz_grade\",\"attemptId\":\"a1\"}");
        for (int id = 1; id <= payloads.size(); id++) {
            add(id, "cmd.note.generate");
            db.update("UPDATE verla_sessions SET kind='NOTE' WHERE id=?", id);
            db.update("UPDATE verla_turns SET status='CREATED' WHERE id=?", id);
            db.update("UPDATE mq_outbox SET payload=?,max_retries=1 WHERE id=?",
                    "{\"payload\":" + payloads.get(id - 1) + "}", id);
            var row = tx.claim(id, 60);
            assertEquals(FIRST, tx.admit(row));
            tx.failed(row, "no route", false);
            tx.failed(row, "duplicate", false);
        }
        assertEquals(payloads.size(), count("verla_sessions where status='FAILED'"));
        assertEquals(payloads.size(), count("verla_turns where status='FAILED'"));
        verify(notes, times(2)).markFailed(1L, "MQ_UNDELIVERED");
        verify(notes).markUndeliveredInfographic(1L);
        verify(notes).markQuizAttemptFailed(1L, "a1", "MQ_UNDELIVERED");
        verifyNoMoreInteractions(notes);
        verify(quota).refundBySessionId(3L, "agent_failed");
    }

    @Test
    void pendingQuizCancellationTargetsOnlyItsAttempt() {
        add(1, "cmd.note.generate");
        db.update("UPDATE verla_sessions SET kind='NOTE'");
        db.update("UPDATE verla_turns SET status='CREATED'");
        db.update("UPDATE mq_outbox SET payload=?", "{\"payload\":{\"mode\":\"quiz_grade\",\"attemptId\":\"a1\"}}");
        orchestrator.cancelAssignmentRun(1L);
        var notes = ctx.getBean(DemoNoteService.class);
        verify(notes).markQuizAttemptFailed(1L, "a1", "cancelled");
        verifyNoMoreInteractions(notes);
        assertEquals(1, count("verla_turns where status='CANCELLED'"));
        assertEquals(1, count("mq_outbox where status=2"));
        assertTrue(tx.candidates(100).isEmpty());
    }

    @Test
    void successfulCapabilityReleasesOnlyItsPoolAndIgnoresLateFailure() {
        add(1, "cmd.detection.run");
        add(2, "cmd.humanizer.run");
        db.update("UPDATE verla_turns SET status='RUNNING_AGENT'");
        for (int id = 1; id <= 2; id++) {
            var claimed = tx.claim(id, 60);
            assertEquals(FIRST, tx.admit(claimed));
            assertTrue(tx.sent(claimed));
        }
        assertTrue(orchestrator.onAgentCompleted(1L, java.util.Map.of()));
        orchestrator.onAgentFailed(1L, java.util.Map.of());
        assertEquals(1, count("verla_sessions where status='SUCCEEDED'"));
        assertEquals(0, count("verla_dispatch_occupancy where pool_code='detection'"));
        assertEquals(1, count("verla_dispatch_occupancy where pool_code='humanizer'"));
        verifyNoInteractions(ctx.getBean(VerlaQuotaService.class));
    }

    @Test
    void shrinkBlocksOnlyNewAdmissionsUntilBelowLimit() {
        db.update("UPDATE verla_dispatch_pool SET max_concurrency=2 WHERE pool_code='assignment'");
        for (int id = 1; id <= 3; id++) add(id, RUN);
        assertEquals(FIRST, tx.admit(tx.claim(1, 60)));
        assertEquals(FIRST, tx.admit(tx.claim(2, 60)));
        db.update("UPDATE verla_dispatch_pool SET max_concurrency=1 WHERE pool_code='assignment'");
        assertEquals(DEFERRED, tx.admit(tx.claim(3, 60)));
        orchestrator.onAgentFailed(1L, java.util.Map.of());
        assertEquals(DEFERRED, tx.admit(tx.claim(3, 60)));
        orchestrator.onAgentFailed(2L, java.util.Map.of());
        assertEquals(FIRST, tx.admit(tx.claim(3, 60)));
    }

    @Test
    void capacityAwareScanAndRollback() {
        for (int id=1; id<=100; id++) add(id,RUN);
        add(101,"cmd.detection.run");
        add(102,"cmd.humanizer.run");
        add(103,"cmd.agent.control.cancel");
        add(104,"cmd.note.generate");
        add(105,"EXECUTE_TASK");
        db.execute("UPDATE mq_outbox SET session_id=NULL WHERE id=105");
        assertEquals(java.util.Set.of(1L,101L,102L,103L,104L,105L), java.util.Set.copyOf(tx.candidates(100)));
        var initial = tx.claim(1,60);
        assertEquals(FIRST,tx.admit(initial));
        assertEquals(DEFERRED,tx.admit(tx.claim(2,60)));
        assertEquals(1,count("mq_outbox where id=2 and status=0 and worker_id is null and retry_count=0"));
        assertEquals(java.util.Set.of(101L,102L,103L,104L,105L), java.util.Set.copyOf(tx.candidates(100)));
        db.execute("UPDATE mq_outbox SET lease_until=now() WHERE id=1");
        assertTrue(tx.candidates(100).contains(1L));
        var retry = tx.claim(1,60);
        assertEquals(UNCERTAIN,tx.admit(retry));
        assertTrue(tx.sent(retry));
        var legacy = tx.claim(105,60);
        assertEquals(FIRST,tx.admit(legacy));
        assertTrue(tx.sent(legacy));
        var manager = ctx.getBean(DataSourceTransactionManager.class);
        new TransactionTemplate(manager).executeWithoutResult(status -> {
            orchestrator.onAgentFailed(1L, java.util.Map.of());
            assertEquals(0,count("verla_dispatch_occupancy"));
            status.setRollbackOnly();
        });
        assertEquals(1,count("verla_dispatch_occupancy"));
        orchestrator.onAgentFailed(1L,java.util.Map.of());
        assertEquals(0,count("verla_dispatch_occupancy"));
        assertTrue(tx.candidates(100).contains(2L));
    }

    @Test
    void twoProcessesRaceForLastPlace() throws Exception {
        add(1,RUN);
        add(2,"cmd.agent.control.retry");
        add(3,"cmd.note.generate");
        db.execute("CREATE TABLE barrier (id int primary key)");
        var a = worker("1");
        var b = worker("2");
        try {
            for (var process : List.of(a,b)) {
                assertTrue(process.waitFor(60,TimeUnit.SECONDS));
                assertEquals(0,process.exitValue());
            }
        } finally {
            a.destroyForcibly();
            b.destroyForcibly();
        }
        assertEquals(1,count("verla_dispatch_occupancy"));
        assertEquals(1,count("mq_outbox where status=0 and retry_count=0"));
        assertEquals(1,count("mq_outbox where status=3 and delivery_uncertain=1"));
        assertEquals(1,count("mq_outbox where id=3 and status=1"));
        db.execute("UPDATE mq_outbox SET lease_until=now() where status=3");
        long winner = db.queryForObject("select session_id from verla_dispatch_occupancy",Long.class);
        assertEquals(UNCERTAIN,tx.admit(tx.claim(winner,60)));
        assertEquals(1,count("verla_dispatch_occupancy"));
    }

    private Process worker(String id) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                "-cp",System.getProperty("surefire.test.class.path",System.getProperty("java.class.path")),
                DispatchMysqlIT.class.getName(),schema,id).inheritIO().start();
    }

    public static void main(String[] args) throws Exception {
        try (var ctx = start(args[0],false)) {
            var db = ctx.getBean(JdbcTemplate.class);
            var tx = ctx.getBean(OutboxDispatchTransactions.class);
            var row = tx.claim(Long.parseLong(args[1]),60);
            db.update("insert into barrier values(?)",args[1]);
            for (int i=0; i<500; i++) {
                if (db.queryForObject("select count(*) from barrier",Integer.class)==2) {
                    var same = tx.claim(3, 60);
                    if (same != null) {
                        assertEquals(FIRST, tx.admit(same));
                        assertTrue(tx.sent(same));
                    }
                    assertTrue(List.of(FIRST,DEFERRED).contains(tx.admit(row)));
                    return;
                }
                Thread.sleep(20);
            }
            fail("worker timeout");
        }
    }
}
