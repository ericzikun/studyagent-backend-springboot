package com.studyagent.infra.mq;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.studyagent.service.application.verla.VerlaInboxService;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.concurrent.*;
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
}
