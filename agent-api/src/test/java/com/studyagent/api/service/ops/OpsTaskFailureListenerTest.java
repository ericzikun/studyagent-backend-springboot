package com.studyagent.api.service.ops;

import com.studyagent.service.application.verla.notification.OpsTaskFailureEvent;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class OpsTaskFailureListenerTest {

    private final OpsAlertService service = mock(OpsAlertService.class);
    private final OpsTaskFailureEvent event =
            new OpsTaskFailureEvent(123L, 10L, 20L, "ASSIGNMENT_AGENT_FLOW_FAILED", Map.of());

    @Test
    void submitsToExecutor() {
        Executor direct = Runnable::run;
        OpsTaskFailureListener listener = new OpsTaskFailureListener(service, direct);

        listener.onFailure(event);

        verify(service).handle(event);
    }

    @Test
    void rejectedExecutorDoesNotThrow() {
        Executor rejecting = command -> {
            throw new RejectedExecutionException("queue full");
        };
        OpsTaskFailureListener listener = new OpsTaskFailureListener(service, rejecting);

        listener.onFailure(event);

        verify(service, never()).handle(event);
    }
}
