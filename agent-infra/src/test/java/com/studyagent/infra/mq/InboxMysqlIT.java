package com.studyagent.infra.mq;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.studyagent.service.application.verla.VerlaInboxService;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;
import com.studyagent.service.application.verla.sse.VerlaSsePublisher;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

@org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "DISPATCH_IT_PORT", matches = "[0-9]+")
class InboxMysqlIT extends InboxFixture {
    @Test
    void lateCancellationDoesNotCancelNewActiveSession() throws Exception {
        var event = prepare(1, "AI_HUMANIZER_CANCELLED");
        db.update("UPDATE verla_turns SET active_session_id=2,agent_session_id=2 WHERE id=1");
        db.update("INSERT INTO verla_dispatch_occupancy(session_id,pool_code) VALUES(2,'humanizer')");
        a.getBean(VerlaInboxService.class).ingest(event);
        assertEquals(1, count("verla_turns WHERE status='RUNNING_AGENT'"));
        assertEquals(1, count("verla_sessions WHERE status='CANCELLED'"));
        assertEquals(1, count("verla_dispatch_occupancy WHERE session_id=2"));
    }

    @Test
    void terminalEventsAndBothDuplicateKeys() throws Exception {
        int id = 0;
        for (String type : new String[]{"AI_DETECTION_FAILED","AI_HUMANIZER_FAILED",
                "AGENT_FAILED","AGENT_CANCELLED","AI_DETECTION_CANCELLED","AI_HUMANIZER_CANCELLED"}) {
            var event = prepare(++id, type);
            if (type.equals("AGENT_CANCELLED")) {
                db.update("UPDATE verla_sessions SET status='CANCELLING' WHERE id=?",id);
                db.update("UPDATE verla_turns SET status='CANCELLING' WHERE id=?",id);
            }
            var inbox = a.getBean(VerlaInboxService.class);
            inbox.ingest(event);
            inbox.ingest(event);
            event.setEventSeq(2L);
            inbox.ingest(event);
            event.setMessageId("other"+id);
            event.setEventSeq(1L);
            inbox.ingest(event);
            check(id, type.endsWith("FAILED") ? "FAILED" : "CANCELLED");
            assertEquals(id, count("verla_event_inbox"));
            assertEquals(1, count("verla_sse_cursor WHERE last_seq="+id));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false,true})
    void concurrentDuplicateWaitsForFirstCommitOrRollback(boolean rollback) throws Exception {
        b = DispatchMysqlIT.start(schema, false, true);
        var event = prepare(1, "AI_DETECTION_FAILED");
        var worker = Executors.newSingleThreadExecutor();
        try {
            var result = new TransactionTemplate(a.getBean(DataSourceTransactionManager.class)).execute(status -> {
                a.getBean(VerlaInboxService.class).ingest(event);
                var future = worker.submit(() -> b.getBean(VerlaInboxService.class).ingest(event));
                awaitLockWait();
                if (rollback) status.setRollbackOnly();
                return future;
            });
            result.get(10, TimeUnit.SECONDS);
            check(1, "FAILED");
            assertEquals(1, count("verla_sse_cursor WHERE last_seq=1"));
            assertEquals(1, count("verla_event_inbox"));
        } finally {
            worker.shutdownNow();
        }
    }

    @Test
    void readyBacklogDrainsOnlyWhenMissingEventArrives() throws Exception {
        var inbox = a.getBean(VerlaInboxService.class);
        var event = prepare(1, "AGENT_STARTED");
        inbox.ingest(event);
        for (long seq=3; seq<=53; seq++) {
            event.setEventSeq(seq);
            event.setMessageId("msg-"+seq);
            if (seq == 53) event.setEventType("AI_DETECTION_FAILED");
            inbox.ingest(event);
        }
        assertEquals(51, count("verla_event_inbox WHERE status='READY' AND delivery_seq IS NULL"));
        assertEquals(1, count("verla_event_cursor WHERE next_expected_seq=2"));
        assertEquals(1, count("verla_dispatch_occupancy"));
        assertEquals(0, count("refunds"));
        event.setEventSeq(2L);
        event.setMessageId("msg-2");
        event.setEventType("AGENT_STARTED");
        inbox.ingest(event);
        assertEquals(53, count("verla_event_inbox WHERE status='PROCESSED' AND delivery_seq=event_seq"));
        assertEquals(1, count("verla_event_cursor WHERE next_expected_seq=54"));
        assertEquals(0, count("verla_dispatch_occupancy"));
        assertEquals(1, count("refunds"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ASSIGNMENT","AI_DETECTION","AI_HUMANIZER","SIMULATION"})
    void olderTurnsSettleIndependentlyOfLatestResult(String business) throws Exception {
        var inbox = a.getBean(VerlaInboxService.class);
        var old = prepare(1, business+"_COMPLETED");
        var failure = prepare(2, business+"_FAILED");
        var cancel = prepare(3, business+"_CANCELLED");
        var latest = prepare(4, business+"_COMPLETED");
        db.update("UPDATE verla_sessions SET feature_code=?", business);
        if (business.equals("SIMULATION")) {
            db.update("UPDATE verla_sessions SET kind='SIMULATION'");
            db.update("DELETE FROM verla_dispatch_occupancy");
        } else if (business.equals("ASSIGNMENT")) {
            db.update("UPDATE verla_dispatch_occupancy SET pool_code='assignment'");
        }
        db.update("UPDATE verla_sessions SET status='CANCELLING' WHERE id=3");
        db.update("UPDATE verla_turns SET status='CANCELLING' WHERE id=3");
        latest.setPayload(java.util.Map.of("artifactId","new"));
        old.setPayload(java.util.Map.of("artifactId","old"));
        for (var event : java.util.List.of(latest, cancel, failure, old, failure, cancel, latest)) {
            inbox.ingest(event);
        }
        assertEquals(1, count("verla_sessions WHERE id=4 AND status='SUCCEEDED' AND result_json LIKE '%new%'"));
        assertEquals(1, count("verla_sessions WHERE id=1 AND status='SUCCEEDED' AND result_json LIKE '%old%'"));
        assertEquals(2, count("verla_turns WHERE status='COMPLETED'"));
        check(2, "FAILED");
        check(3, "CANCELLED");
        assertEquals(2, count("refunds"));
        assertEquals(0, count("verla_dispatch_occupancy"));
    }

    @Test
    void lateQuizFrameKeepsItsOriginalAttemptAndDeliveryOrder() throws Exception {
        var older = prepare(1, "NOTE_EXTRAS_COMMIT");
        var newer = prepare(2, "NOTE_EXTRAS_COMMIT");
        for (var event : java.util.List.of(newer, older)) {
            String id = "attempt-" + event.getSession().getSessionId();
            event.setPayload(java.util.Map.of("attemptId", id, "quizAttemptJson", "{\"attemptId\":\"" + id + "\"}"));
            a.getBean(VerlaInboxService.class).ingest(event);
        }
        var sse = a.getBean(VerlaSsePublisher.class);
        verify(sse).publish(eq(1L), argThat(p -> p.getId() == 1 && p.getSessionId() == 2
                && "attempt-2".equals(p.getPayload().get("attemptId"))));
        verify(sse).publish(eq(1L), argThat(p -> p.getId() == 2 && p.getSessionId() == 1
                && "attempt-1".equals(p.getPayload().get("attemptId"))));
        assertEquals(1, count("verla_event_inbox WHERE delivery_seq=2 AND session_id=1 "
                + "AND JSON_UNQUOTE(JSON_EXTRACT(payload_json,'$.payload.attemptId'))='attempt-1'"));
    }
}
