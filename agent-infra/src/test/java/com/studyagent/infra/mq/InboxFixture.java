package com.studyagent.infra.mq;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.envelope.VerlaEventEnvelope;
import com.studyagent.infra.mq.verla.VerlaEventListener;
import com.studyagent.infra.repository.verla.VerlaEventCursorRepositoryImpl;
import com.studyagent.infra.repository.verla.VerlaEventInboxRepositoryImpl;
import com.studyagent.service.application.verla.AssignmentRuntimeProgressEstimator;
import com.studyagent.service.application.verla.VerlaInboxService;
import com.studyagent.service.application.verla.handler.VerlaAgentLifecycleEventHandler;
import com.studyagent.service.application.verla.handler.VerlaEventHandlerDispatcher;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.*;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import javax.sql.DataSource;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

abstract class InboxFixture {
    final String schema = "inbox_it_" + UUID.randomUUID().toString().replace("-", "");
    final JdbcTemplate admin = new JdbcTemplate(DispatchMysqlIT.source(""));
    AnnotationConfigApplicationContext a, b;
    JdbcTemplate db;

    static void configure(AnnotationConfigApplicationContext ctx, DataSource ds, boolean initialize) throws Exception {
        if (initialize) {
            String ddl = java.nio.file.Files.readString(java.nio.file.Path.of("../sql/026_V2_verla_schema.sql"));
            // Only the event tables, never the production USE statement.
            String tables = ddl.substring(ddl.indexOf("CREATE TABLE IF NOT EXISTS verla_event_inbox"),
                    ddl.indexOf("CREATE TABLE IF NOT EXISTS shedlock"));
            new ResourceDatabasePopulator(new org.springframework.core.io.ByteArrayResource(
                    tables.getBytes(java.nio.charset.StandardCharsets.UTF_8)),
                    new FileSystemResource("../sql/113_verla_sse_delivery.sql")).execute(ds);
            new JdbcTemplate(ds).execute("CREATE TABLE refunds(session_id BIGINT, reason VARCHAR(64))");
        }
        var beans = ctx.getBeanFactory();
        beans.registerSingleton("meters", new SimpleMeterRegistry());
        var progress = mock(AssignmentRuntimeProgressEstimator.class);
        when(progress.enrichAssignmentRunPayload(any(), any(), any(), any()))
                .thenAnswer(org.mockito.AdditionalAnswers.returnsSecondArg());
        beans.registerSingleton("progress", progress);
        beans.registerSingleton("sse", mock(com.studyagent.service.application.verla.sse.VerlaSsePublisher.class));
        var jdbc = beans.getBean(JdbcTemplate.class);
        // Record each call transactionally without a uniqueness constraint masking duplicate refunds.
        doAnswer(call -> jdbc.update("INSERT INTO refunds VALUES (?,?)", call.getArgument(0, Long.class),
                call.getArgument(1, String.class))).when(beans.getBean(VerlaQuotaService.class))
                .refundBySessionId(anyLong(), anyString());
        ctx.register(VerlaEventInboxRepositoryImpl.class, VerlaEventCursorRepositoryImpl.class,
                VerlaAgentLifecycleEventHandler.class, VerlaEventHandlerDispatcher.class,
                VerlaInboxService.class, VerlaEventListener.class);
    }

    @BeforeEach
    void setup() throws Exception {
        admin.execute("CREATE DATABASE " + schema);
        a = DispatchMysqlIT.start(schema, true, true);
        db = a.getBean(JdbcTemplate.class);
    }

    @AfterEach
    void close() {
        if (b != null) b.close();
        if (a != null) a.close();
        admin.execute("DROP DATABASE IF EXISTS " + schema);
    }

    VerlaEventEnvelope prepare(int id, String type) throws Exception {
        String feature = type.startsWith("AI_HUMANIZER") ? "AI_HUMANIZER" : "AI_DETECTION";
        db.update("INSERT INTO verla_turns(id,conversation_id,status,active_session_id,agent_session_id) "
                + "VALUES (?,1,'RUNNING_AGENT',?,?)", id,id,id);
        db.update("INSERT INTO verla_sessions(id,conversation_id,turn_id,kind,status,feature_code,correlation_id) "
                + "VALUES (?,1,?,'ASSIGNMENT','RUNNING',?,?)", id,id,feature,"sess"+id);
        db.update("INSERT INTO verla_dispatch_occupancy(session_id,pool_code) VALUES (?,?)",
                id, feature.equals("AI_HUMANIZER") ? "humanizer" : "detection");
        return a.getBean(ObjectMapper.class).readValue("""
                {"messageId":"msg%d","correlationId":"sess%d","eventType":"%s","eventSeq":1,
                 "conversation":{"conversationId":1},"turn":{"turnId":%d},"session":{"sessionId":%d},"payload":{}}
                """.formatted(id,id,type,id,id), VerlaEventEnvelope.class);
    }

    int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    void check(int id, String status) {
        assertEquals(1, count("verla_sessions WHERE id="+id+" AND status='"+status+"'"));
        assertEquals(1, count("verla_turns WHERE id="+id+" AND status='"+status+"'"));
        assertEquals(1, count("verla_event_inbox WHERE session_id="+id+" AND status='PROCESSED' AND delivery_seq IS NOT NULL"));
        assertEquals(1, count("verla_event_cursor WHERE session_id="+id+" AND next_expected_seq=2 AND last_processed_seq=1"));
        assertEquals(0, count("verla_dispatch_occupancy WHERE session_id="+id));
        assertEquals(1, count("refunds WHERE session_id="+id));
        assertEquals(1, count("refunds WHERE session_id="+id+" AND reason='agent_"+status.toLowerCase()+"'"));
    }

    void awaitLockWait() {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < until) {
            if (admin.queryForObject("SELECT COUNT(*) FROM performance_schema.data_locks WHERE "
                    + "OBJECT_SCHEMA=? AND LOCK_STATUS='WAITING'", Integer.class, schema) > 0) return;
            java.util.concurrent.locks.LockSupport.parkNanos(20_000_000);
        }
        fail("no MySQL lock wait observed");
    }
}
