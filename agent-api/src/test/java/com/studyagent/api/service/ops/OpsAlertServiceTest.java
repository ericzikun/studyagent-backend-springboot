package com.studyagent.api.service.ops;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.api.config.OpsAlertProperties;
import com.studyagent.api.service.robot.RobotNotifyRouteKind;
import com.studyagent.api.service.robot.RobotNotifyService;
import com.studyagent.service.application.verla.notification.OpsTaskFailureEvent;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class OpsAlertServiceTest {

    @Mock
    VerlaSessionRepository sessionRepository;
    @Mock
    VerlaConversationRepository conversationRepository;
    @Mock
    RobotNotifyService robotNotifyService;

    OpsAlertProperties properties;
    OpsAlertService service;

    @BeforeEach
    void setUp() {
        properties = new OpsAlertProperties();
        properties.setEnabled(true);
        properties.setDryRun(false);
        properties.setEnv("test");
        properties.setMaxPerMinute(100);
        service = new OpsAlertService(
                sessionRepository,
                conversationRepository,
                robotNotifyService,
                properties,
                new OpsAlertClassifier(),
                new OpsAlertFormatter("https://verla.io", new ObjectMapper()),
                new OpsAlertRateLimiter(properties, org.mockito.Mockito.mock(com.studyagent.service.application.VerlaSharedState.class)));
    }

    @Test
    void sendsOpsAlertForRunFailure() {
        VerlaSession session = session("ASSIGNMENT", "ASSIGNMENT", "FAILED");
        when(sessionRepository.findById(123L)).thenReturn(session);
        when(conversationRepository.findById(10L))
                .thenReturn(VerlaConversation.builder().id(10L).userId("user_1").build());

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "ASSIGNMENT_AGENT_FLOW_FAILED", Map.of("errorMessage", "boom")));

        verify(robotNotifyService).dispatch(
                eq(RobotNotifyRouteKind.OPS),
                eq("RUN_FAILED:123"),
                eq("notify.ops.run.failed"),
                eq("error"),
                anyString(),
                anyString(),
                anyMap());
    }

    @Test
    void doesNotSendWhenSessionIsNotFailed() {
        when(sessionRepository.findById(123L)).thenReturn(session("ASSIGNMENT", "ASSIGNMENT", "SUCCEEDED"));

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "ASSIGNMENT_AGENT_FLOW_FAILED", Map.of()));

        verifyNoInteractions(robotNotifyService);
    }

    @Test
    void doesNotSendWhenDisabled() {
        properties.setEnabled(false);

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "ASSIGNMENT_AGENT_FLOW_FAILED", Map.of()));

        verifyNoInteractions(robotNotifyService);
    }

    @Test
    void doesNotSendWhenDryRun() {
        properties.setDryRun(true);
        VerlaSession session = session("ASSIGNMENT", "ASSIGNMENT", "FAILED");
        when(sessionRepository.findById(123L)).thenReturn(session);
        when(conversationRepository.findById(10L))
                .thenReturn(VerlaConversation.builder().id(10L).userId("user_1").build());

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "ASSIGNMENT_AGENT_FLOW_FAILED", Map.of()));

        verify(robotNotifyService, never()).dispatch(
                eq(RobotNotifyRouteKind.OPS), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyMap());
    }

    @Test
    void doesNotSendPreRunWhenExcluded() {
        properties.setIncludePreRun(false);
        when(sessionRepository.findById(123L)).thenReturn(session("ASSIGNMENT", "ASSIGNMENT", "FAILED"));

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "ASSIGNMENT_INIT_FAILED", Map.of()));

        verifyNoInteractions(robotNotifyService);
    }

    @Test
    void doesNotSendChatAgentFailed() {
        when(sessionRepository.findById(123L)).thenReturn(session("ASSIGNMENT_CHAT", "ASSIGNMENT", "FAILED"));

        service.handle(new OpsTaskFailureEvent(
                123L, 10L, 20L, "AGENT_FAILED", Map.of()));

        verifyNoInteractions(robotNotifyService);
    }

    private static VerlaSession session(String kind, String featureCode, String status) {
        return VerlaSession.builder()
                .id(123L)
                .conversationId(10L)
                .turnId(20L)
                .kind(kind)
                .featureCode(featureCode)
                .status(status)
                .quotaLedgerId(99L)
                .startedAt(LocalDateTime.now().minusMinutes(3))
                .endedAt(LocalDateTime.now())
                .build();
    }
}
