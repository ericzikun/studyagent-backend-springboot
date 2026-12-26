package com.studyagent.api.controller.demo;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.dto.demo.note.NoteGenerateRequest;
import com.studyagent.api.dto.demo.note.NoteQuizSubmitRequest;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.infra.entity.demo.note.DemoNoteConversationEntity;
import com.studyagent.infra.entity.demo.note.DemoNoteMessageEntity;
import com.studyagent.infra.entity.mq.MqOutboxEntity;
import com.studyagent.infra.entity.verla.VerlaSessionEntity;
import com.studyagent.infra.entity.verla.VerlaTurnEntity;
import com.studyagent.infra.mapper.demo.note.DemoNoteConversationMapper;
import com.studyagent.infra.mapper.demo.note.DemoNoteMessageMapper;
import com.studyagent.infra.mapper.mq.MqOutboxMapper;
import com.studyagent.infra.mapper.verla.VerlaSessionMapper;
import com.studyagent.infra.mapper.verla.VerlaTurnMapper;
import com.studyagent.infra.repository.demo.note.DemoNoteRepositoryImpl;
import com.studyagent.infra.repository.mq.MqOutboxRepositoryImpl;
import com.studyagent.infra.repository.verla.VerlaSessionRepositoryImpl;
import com.studyagent.infra.repository.verla.VerlaTurnRepositoryImpl;
import com.studyagent.common.verla.envelope.VerlaEventEnvelope;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.application.verla.handler.NoteEventHandler;
import com.studyagent.service.application.demo.note.NoteBlogAudioPrefetchService;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.application.demo.*;
import com.studyagent.service.application.demo.note.NoteBlogTtsService;
import com.studyagent.service.application.verla.VerlaConversationService;
import com.studyagent.service.application.verla.VerlaEditorPdfExportService;
import com.studyagent.service.application.verla.quota.VerlaQuotaServiceImpl;
import com.studyagent.service.application.verla.quota.VerlaQuotaWordCounter;
import com.studyagent.infra.mq.OutboxDispatchScheduler;
import com.studyagent.infra.mq.OutboxImmediateDispatcher;
import com.studyagent.service.domain.quota.ConsumeResult;
import com.studyagent.service.domain.quota.QuotaDomainService;
import com.studyagent.service.domain.quota.QuotaVipAccessService;
import com.studyagent.service.domain.user.UserRepository;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.state.SessionStateMachine;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** NOTE_IT_PORT points to disposable loopback MySQL. Creates a unique schema per test. */
@EnabledIfEnvironmentVariable(named = "NOTE_IT_PORT", matches = "[0-9]+")
class NoteSubmissionMysqlIT {
    private static final String QUIZ = "{\"questions\":[{\"id\":\"q\",\"type\":\"short_answer\",\"question\":\"Q\"}]}";
    private final String schema = "note_it_" + UUID.randomUUID().toString().replace("-", "");
    private final JdbcTemplate admin = new JdbcTemplate(dataSource(""));
    private AnnotationConfigApplicationContext context;
    private JdbcTemplate db;
    private DemoNoteController api;

    private static DriverManagerDataSource dataSource(String name) {
        return new DriverManagerDataSource("jdbc:mysql://127.0.0.1:" + System.getenv("NOTE_IT_PORT") + "/" + name
                + "?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
                System.getenv().getOrDefault("NOTE_IT_USER", "root"), System.getenv().getOrDefault("NOTE_IT_PASSWORD", ""));
    }

    @EnableTransactionManagement(proxyTargetClass = true)
    static class Transactions {}

    private static AnnotationConfigApplicationContext start(String schema) throws Exception {
        var ctx = new AnnotationConfigApplicationContext();
        var ds = dataSource(schema);
        var jdbc = new JdbcTemplate(ds);
        var config = new MybatisConfiguration();
        var factory = new MybatisSqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(config);
        var mappers = List.of(DemoNoteConversationMapper.class, DemoNoteMessageMapper.class,
                VerlaTurnMapper.class, VerlaSessionMapper.class, MqOutboxMapper.class);
        mappers.forEach(config::addMapper);
        var session = new SqlSessionTemplate(factory.getObject());
        var beans = ctx.getBeanFactory();
        for (var mapper : mappers) {
            beans.registerSingleton(mapper.getSimpleName(), session.getMapper(mapper));
        }
        beans.registerSingleton("jdbc", jdbc);
        beans.registerSingleton("transactionManager", new DataSourceTransactionManager(ds));
        var scheduler = mock(OutboxDispatchScheduler.class);
        var visible = new java.util.concurrent.atomic.AtomicInteger();
        beans.registerSingleton("visible", visible);
        doAnswer(invocation -> {
            // A different connection must already see the row when immediate dispatch starts.
            var observer = new JdbcTemplate(dataSource(schema));
            visible.addAndGet(observer.queryForObject("select count(*) from mq_outbox where id=?",
                    Integer.class, (Long) invocation.getArgument(0)));
            return null;
        }).when(scheduler).dispatchMessageById(anyLong());
        beans.registerSingleton("scheduler", scheduler);
        var conversations = mock(VerlaConversationRepository.class);
        when(conversations.findById(11L)).thenReturn(VerlaConversation.builder().id(11L).userId("u").build());
        beans.registerSingleton("conversations", conversations);
        // Exercise the real reservation and session binding with a transactional ledger stand-in.
        var quota = mock(QuotaDomainService.class);
        when(quota.canConsume(eq("u"), anyString(), eq(1L))).thenReturn(true);
        when(quota.consume(eq("u"), anyString(), eq(1L), any(), any(), any(), any())).thenAnswer(call -> {
            jdbc.update("insert into ledger(feature) values (?)", (String) call.getArgument(1));
            return new ConsumeResult(jdbc.queryForObject("select last_insert_id()", Long.class));
        });
        doAnswer(call -> jdbc.update("UPDATE ledger SET refunded=1 WHERE id=? AND refunded=0",
                call.getArgument(0, Long.class))).when(quota).refund(anyLong(), anyString());
        beans.registerSingleton("quota", quota);
        for (var type : List.of(VerlaConversationService.class, AnalyticsService.class, VerlaAttachmentRepository.class,
                NoteBlogAudioPrefetchService.class, QuotaVipAccessService.class, UserRepository.class, NoteAccessService.class,
                VerlaEditorPdfExportService.class, NoteBlogTtsService.class)) {
            beans.registerSingleton(type.getSimpleName(), mock(type));
        }
        beans.registerSingleton("objectMapper", new ObjectMapper().findAndRegisterModules());
        ctx.register(Transactions.class, OutboxImmediateDispatcher.class, SessionStateMachine.class, VerlaQuotaWordCounter.class,
                DemoNoteRepositoryImpl.class, VerlaTurnRepositoryImpl.class, VerlaSessionRepositoryImpl.class,
                MqOutboxRepositoryImpl.class, MqOutboxService.class, VerlaQuotaServiceImpl.class,
                NoteEventHandler.class, DemoNoteService.class, NoteVerlaCommandDispatcher.class, NoteSubmissionService.class, DemoNoteController.class);
        ctx.refresh();
        return ctx;
    }

    @BeforeEach
    void setup() throws Exception {
        admin.execute("create database " + schema);
        context = start(schema);
        db = context.getBean(JdbcTemplate.class);
        api = context.getBean(DemoNoteController.class);
        for (var entity : List.of(DemoNoteConversationEntity.class, DemoNoteMessageEntity.class,
                VerlaTurnEntity.class, VerlaSessionEntity.class, MqOutboxEntity.class)) {
            var info = TableInfoHelper.getTableInfo(entity);
            StringBuilder ddl = new StringBuilder("create table " + info.getTableName() + "(id bigint auto_increment primary key");
            for (var field : info.getFieldList()) {
                var type = field.getPropertyType();
                ddl.append(", ").append(field.getColumn()).append(type == LocalDateTime.class ? " datetime(6)"
                        : type == String.class ? " longtext" : " bigint");
            }
            db.execute(ddl + ") engine=InnoDB");
        }
        db.execute("create table ledger(id bigint auto_increment primary key, feature varchar(80), refunded int default 0) engine=InnoDB");
        db.update("insert into demo_note_conversation(id,clerk_user_id,verla_conversation_id,status,note_md,quiz_json,note_version) "
                + "values(1,'u',11,'completed','old',?,3)", QUIZ);
        db.update("update demo_note_conversation set attachment_object_id='previous', attachment_filename='old.pdf'");
        db.update("insert into demo_note_message(conversation_id,seq,role,content_md) values(1,1,'user','old')");
    }

    @AfterEach
    void close() {
        if (context != null) context.close();
        admin.execute("drop database if exists " + schema);
    }

    private int count(String table) {
        return db.queryForObject("select count(*) from " + table, Integer.class);
    }

    private void commands(int expected) {
        for (String table : List.of("verla_turns", "verla_sessions", "mq_outbox",
                "mq_outbox o join verla_sessions s on s.id=o.session_id join verla_turns t on t.id=s.turn_id and t.id=o.turn_id")) {
            assertEquals(expected, count(table), table);
        }
    }

    private static void submit(DemoNoteController api, Object answer) {
        var request = new NoteQuizSubmitRequest();
        request.setAnswers(Map.of("q", answer));
        api.submitQuiz("u", "1", request);
    }

    private static NoteGenerateRequest first() {
        var request = new NoteGenerateRequest();
        request.setText("new source");
        request.setMessage("new message");
        request.setFeatures(List.of("exam_prep", "infographic"));
        return request;
    }

    @Test
    void rollbackBeforeOutboxPreservesAttemptSourceHistoryAndReservation() {
        db.execute("create trigger refuse before insert on mq_outbox for each row signal sqlstate '45000' set message_text='outbox fault'");
        var follow = new NoteGenerateRequest();
        follow.setMessage("follow up");
        for (Runnable action : List.<Runnable>of(() -> submit(api, "text"), () -> api.generate("u", 1L, first()),
                () -> api.generate("u", 1L, follow))) {
            var error = assertThrows(RuntimeException.class, action::run);
            assertTrue(error.toString().contains("outbox fault"), error.toString());
            commands(0);
            assertEquals(0, count("ledger"));
            assertEquals(1, count("demo_note_conversation where note_md='old' and note_version=3 and status='completed' and quiz_attempt_json is null"));
            assertEquals(1, count("demo_note_message"));
            assertEquals(1, count("demo_note_message where content_md='old'"));
            verifyNoInteractions(context.getBean(OutboxDispatchScheduler.class));
            verifyNoInteractions(context.getBean(AnalyticsService.class));
        }
    }

    @Test
    void invalidReferenceLeavesPreviousNoteUntouched() {
        var request = first();
        request.setExamReferences(Map.of("sample", Map.of("objectId", "missing")));
        assertThrows(BusinessException.class, () -> api.generate("u", 1L, request));
        commands(0);
        assertEquals(0, count("ledger"));
        assertEquals(1, count("demo_note_conversation where note_md='old' and note_version=3"));
        assertEquals(1, count("demo_note_message where content_md='old'"));
    }

    @Test
    void gradingReplayAndRedo() {
        submit(api, "answer");
        submit(api, "changed");
        commands(1);
        assertEquals(1, count("mq_outbox o join demo_note_conversation n on "
                + "json_extract(o.payload,'$.payload.attemptId')=json_extract(n.quiz_attempt_json,'$.attemptId')"));
        api.clearQuizAttempt("u", "1");
        db.update("update demo_note_conversation set quiz_json=?", "{\"questions\":[{\"id\":\"q\",\"type\":\"single_choice\",\"question\":\"Q\",\"options\":[\"A\",\"B\"],\"answerIndex\":1}]}");
        submit(api, 1);
        submit(api, 0);
        commands(1);
        api.clearQuizAttempt("u", "1");
        submit(api, 0);
        commands(2);
        assertEquals(2, context.getBean(java.util.concurrent.atomic.AtomicInteger.class).get());
    }

    @Test
    void firstTurnAndIndependentFollowUps() {
        api.generate("u", 1L, first());
        commands(1);
        assertEquals(1, count("verla_sessions s join ledger l on l.id=s.quota_ledger_id where l.feature='exam_prep_infographic'"));
        assertEquals(1, count("demo_note_conversation where note_md is null and attachment_object_id is null and attachment_filename is null and note_version=0 and input_text='new source'"));
        assertThrows(BusinessException.class, () -> api.generate("u", 1L, first()));
        db.update("update demo_note_conversation set status='completed', infographic_status='READY', note_md='new'");
        var follow = new NoteGenerateRequest();
        follow.setMessage("follow up");
        api.generate("u", 1L, follow);
        api.generate("u", 1L, follow);
        commands(3);
        assertEquals(1, count("ledger"));
        assertEquals(3, count("demo_note_message"));
        assertEquals(3, context.getBean(java.util.concurrent.atomic.AtomicInteger.class).get());
    }

    @Test
    void intentionalQuizAppendsRemainIndependent() {
        api.appendQuiz("u", "1", Map.of("requestId", "one"));
        api.appendQuiz("u", "1", Map.of("requestId", "two"));
        commands(2);
        assertEquals(0, count("ledger"));
    }

    @Test
    void twoJvmsCompeteForSameAttemptAndInfographic() throws Exception {
        db.execute("create table barrier (phase int, worker int, primary key(phase,worker))");
        var a = worker("1");
        var b = worker("2");
        try {
            for (var process : List.of(a, b)) {
                assertTrue(process.waitFor(60, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue());
            }
        } finally {
            a.destroyForcibly();
            b.destroyForcibly();
        }
        commands(2);
        assertEquals(1, count("mq_outbox where json_extract(payload,'$.payload.mode')='quiz_grade'"));
        assertEquals(1, count("ledger"));
        assertEquals(1, count("verla_sessions s join ledger l on l.id=s.quota_ledger_id where l.feature='note_infographic'"));
        assertEquals(1, count("demo_note_conversation where infographic_status='GENERATING'"));
        db.update("update demo_note_conversation set infographic_status='FAILED'");
        api.retryInfographic("u", "1", Map.of());
        commands(3);
    }

    private Process worker(String id) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")),
                NoteSubmissionMysqlIT.class.getName(), schema, id).inheritIO().start();
    }

    private static void await(JdbcTemplate db, int phase, String worker) throws Exception {
        db.update("insert into barrier values(?,?)", phase, worker);
        for (int i = 0; i < 500; i++) {
            if (db.queryForObject("select count(*) from barrier where phase=?", Integer.class, phase) == 2) return;
            Thread.sleep(20);
        }
        fail("worker barrier timeout");
    }

    public static void main(String[] args) throws Exception {
        try (var ctx = start(args[0])) {
            var db = ctx.getBean(JdbcTemplate.class);
            var api = ctx.getBean(DemoNoteController.class);
            await(db, 1, args[1]);
            submit(api, args[1]);
            var stale = ctx.getBean(DemoNoteService.class).getOwned("u", 1L);
            await(db, 2, args[1]);
            var dispatcher = ctx.getBean(NoteVerlaCommandDispatcher.class);
            try {
                if ("1".equals(args[1])) dispatcher.dispatchInfographicRetry(stale, "req1");
                else dispatcher.dispatchExtraGeneration(stale, "infographic", "req2");
            } catch (BusinessException ex) {
                assertTrue(ex.getMessage().contains("正在生成"), ex.getMessage());
            }
        }
    }

    private void event(long session, String type, Map<String, Object> payload) {
        context.getBean(NoteEventHandler.class).handle(
                VerlaEventInbox.builder().sessionId(session).conversationId(11L).eventType(type).build(),
                VerlaEventEnvelope.builder().eventType(type).payload(payload).build());
    }

    private String snapshot() {
        return api.snapshot("u", "1").getData().getQuizAttemptJson();
    }

    private void lateGrade(long session, String oldId) {
        event(session, "NOTE_EXTRAS_COMMIT", Map.of("attemptId", oldId, "quizAttemptJson",
                "{\"attemptId\":\"" + oldId + "\",\"status\":\"GRADED\"}"));
        event(session, "NOTE_EXTRAS_COMMIT", Map.of("quizAttemptJson", "{\"status\":\"GRADED\"}"));
        event(session, "NOTE_FAILED", Map.of("mode", "quiz_grade", "attemptId", oldId));
        event(session, "NOTE_CANCELLED", Map.of("mode", "quiz_grade", "attemptId", oldId));
        event(session, "NOTE_CANCELLED", Map.of("mode", "quiz_grade"));
    }

    @Test
    void previousGraderCannotOverwriteRedoOrSnapshot() throws Exception {
        submit(api, "A");
        var mapper = context.getBean(ObjectMapper.class);
        String oldId = mapper.readTree(snapshot()).get("attemptId").asText();
        api.clearQuizAttempt("u", "1");
        lateGrade(1, oldId);
        assertNull(snapshot());
        submit(api, "B");
        String current = snapshot();
        String id = mapper.readTree(current).get("attemptId").asText();
        assertNotEquals(oldId, id);
        lateGrade(1, oldId);
        assertEquals(current, snapshot());
        String result = mapper.writeValueAsString(Map.of("attemptId", id, "status", "GRADED", "score", 92));
        try (var other = start(schema)) {
            var second = other.getBean(DemoNoteService.class);
            var writer = java.util.concurrent.CompletableFuture.runAsync(() ->
                    second.applyQuizAttemptResult(11L, result, id));
            lateGrade(1, oldId);
            writer.get(10, TimeUnit.SECONDS);
        }
        lateGrade(1, oldId);
        assertEquals(mapper.readTree(result), mapper.readTree(snapshot()));
        assertEquals(0, count("ledger"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"note_infographic","exam_prep_infographic"})
    void insufficientImageQuotaAllowsFirstNoteButRejectsRetry(String feature) {
        var quota = context.getBean(QuotaDomainService.class);
        when(quota.canConsume("u", feature, 1L)).thenReturn(false);
        when(quota.getUserQuota("u", feature)).thenReturn(new com.studyagent.service.domain.quota.QuotaBalance(
                feature, feature, "image", 0, 0, null, 0, null, 0, List.of(), 0, 0));
        var req = first();
        if (feature.equals("note_infographic")) req.setFeatures(List.of("infographic"));
        api.generate("u", 1L, req);
        assertEquals(1, count("demo_note_conversation WHERE infographic_status='QUOTA_EXHAUSTED'"));
        db.update("UPDATE demo_note_conversation SET status='completed', note_md='text'");
        assertThrows(com.studyagent.common.exception.InsufficientQuotaException.class,
                () -> api.retryInfographic("u", "1", Map.of()));
        commands(1);
        assertEquals(0, count("ledger"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"note_infographic","exam_prep_infographic"})
    void imageRetryUsesOwnLedgerAndDelivery(String feature) {
        db.update("UPDATE demo_note_conversation SET features=?, infographic_url='old', infographic_status='FAILED'",
                feature.equals("note_infographic") ? "infographic" : "exam_prep,infographic");
        api.retryInfographic("u", "1", Map.of("requestId", "img-a"));
        assertEquals(1, count("demo_note_conversation WHERE infographic_url IS NULL"));
        event(1, "NOTE_INFOGRAPHIC_STATUS", Map.of("status", "FAILED"));
        event(1, "NOTE_FAILED", Map.of());
        assertEquals(1, count("ledger WHERE refunded=1 AND feature='"+feature+"'"));
        db.update("UPDATE demo_note_conversation SET status='completed'");
        api.retryInfographic("u", "1", Map.of("requestId", "img-b"));
        event(2, "NOTE_INFOGRAPHIC_STATUS", Map.of("status","READY","url","new"));
        event(1, "NOTE_FAILED", Map.of());
        assertEquals(1, count("demo_note_conversation WHERE infographic_url='new' AND infographic_status='READY'"));
        assertEquals(1, count("verla_sessions s JOIN ledger l ON l.id=s.quota_ledger_id WHERE s.id=2 AND l.refunded=0 AND l.feature='"+feature+"'"));
        assertEquals(1, count("ledger WHERE refunded=0"));
    }
}
