package com.studyagent.api.service.robot;

import com.studyagent.infra.service.billing.RenewalCancellationAlerts;
import com.studyagent.infra.service.billing.RenewalCancellationAlerts.*;
import com.studyagent.infra.service.notify.RobotWebhookConfigLoader;
import com.studyagent.service.application.NotifyApplicationService;
import com.studyagent.service.application.dto.NotifyDispatchResult;
import com.studyagent.service.application.request.NotifyDispatchRequest;
import com.studyagent.service.config.NotifyConfig;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RenewalCancellationAlertJobTest {
    private final NotifyConfig config = new NotifyConfig();
    private final NotifyApplicationService sender = mock(NotifyApplicationService.class);
    private final RobotWebhookConfigLoader routes = mock(RobotWebhookConfigLoader.class);
    private final RenewalCancellationAlerts alerts = mock(RenewalCancellationAlerts.class);
    private final RenewalCancellationAlertJob job = new RenewalCancellationAlertJob(alerts, routes, config, sender);
    private final Notice notice = new Notice(1, Kind.FIRST, "user_a","sub_a","in_a",10, 1800000000L);

    @Test void redCardMentionsBothOwnersOnExistingPaymentRouteWithoutInventingACharge() {
        config.getRobotTarget().setAssignment("payment");
        config.setApiToken("test-token");
        config.setDefaultEnv("test");
        when(routes.hasTarget("payment")).thenReturn(true);
        when(routes.getEndpoint("payment")).thenReturn(new RobotWebhookConfigLoader.RobotEndpoint(
                "fake",null,"ou_business","ou_engineer"));
        when(sender.dispatch(any(),eq("test-token"))).thenReturn(NotifyDispatchResult.builder()
                .code(4003).build(),NotifyDispatchResult.builder().code(0).data(
                        NotifyDispatchResult.NotifyDispatchData.builder().status("sent").build()).build());
        assertFalse(job.send(notice));
        assertTrue(job.send(notice));
        var captor = ArgumentCaptor.forClass(NotifyDispatchRequest.class);
        verify(sender,times(2)).dispatch(captor.capture(),eq("test-token"));
        var request = captor.getValue();
        assertEquals("payment",request.getTarget());
        assertEquals("error",request.getLevel());
        assertTrue(request.getTitle().contains("待核实"));
        assertTrue(request.getContent().contains("<at id=ou_business></at>"));
        assertTrue(request.getContent().contains("<at id=ou_engineer></at>"));
        assertFalse(request.getContent().contains("仍然开启"));
        assertTrue(request.getContent().contains("in_a"));
    }

    @Test void paymentGroupWithoutOwnerIdsStillReceivesEveryStage() {
        config.getRobotTarget().setAssignment("assignment");
        config.setApiToken("test-token");
        when(routes.hasTarget("assignment")).thenReturn(true);
        when(routes.getEndpoint("assignment")).thenReturn(new RobotWebhookConfigLoader.RobotEndpoint("fake", null));
        when(sender.dispatch(any(), eq("test-token"))).thenReturn(NotifyDispatchResult.builder().code(0)
                .data(NotifyDispatchResult.NotifyDispatchData.builder().status("sent").build()).build());
        job.check();
        verify(alerts).scan(anyLong(), any());
        for (Kind kind : Kind.values()) {
            assertTrue(job.send(new Notice(1, kind, "user_a", "sub_a", "in_a", 10, null)));
        }
        var captor = ArgumentCaptor.forClass(NotifyDispatchRequest.class);
        verify(sender, times(Kind.values().length)).dispatch(captor.capture(), eq("test-token"));
        for (var message : captor.getAllValues()) {
            assertEquals("assignment", message.getTarget());
            assertTrue(message.getContent().contains("in_a"));
            assertFalse(message.getContent().contains("<at"));
            assertFalse(message.getContent().contains("@"));
        }
    }

    @Test void incompleteOrUnsafeIdsSendGroupOnly() {
        when(routes.hasTarget("default")).thenReturn(true);
        String[] invalidIds = {null, "", "all", "ALL", "<at id=all></at>", "other@example.com", "ou_tech"};
        for (String invalid : invalidIds) {
            when(routes.getEndpoint("default")).thenReturn(
                    new RobotWebhookConfigLoader.RobotEndpoint("fake", null, invalid, "ou_tech"));
            job.send(notice);
        }
        var captor = ArgumentCaptor.forClass(NotifyDispatchRequest.class);
        verify(sender, times(invalidIds.length)).dispatch(captor.capture(), any());
        for (var message : captor.getAllValues()) assertFalse(message.getContent().contains("<at"));
    }

    @Test void missingPaymentRouteDoesNotFallBackToAnyOtherGroup() {
        config.getRobotTarget().setAssignment("assignment");
        when(routes.hasTarget("default")).thenReturn(true);
        job.check();
        assertFalse(job.send(notice));
        verifyNoInteractions(alerts, sender);
    }
}
