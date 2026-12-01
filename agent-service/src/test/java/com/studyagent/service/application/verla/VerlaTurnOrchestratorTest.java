package com.studyagent.service.application.verla;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.studyagent.common.analytics.AnalyticsEvents;
import com.studyagent.common.analytics.AnalyticsService;
import com.studyagent.common.api.ApiCode;
import com.studyagent.common.exception.BusinessException;
import com.studyagent.common.exception.CommercialBlockData;
import com.studyagent.common.exception.InsufficientQuotaData;
import com.studyagent.common.exception.InsufficientQuotaException;
import com.studyagent.common.verla.enums.VerlaSessionKind;
import com.studyagent.service.application.MqOutboxService;
import com.studyagent.service.application.verla.entitlement.EffectiveEntitlements;
import com.studyagent.service.application.verla.entitlement.EntitlementService;
import com.studyagent.service.application.verla.dto.SendMessageCommand;
import com.studyagent.service.application.verla.notification.AssignmentCompletionNotificationEvent;
import com.studyagent.service.application.verla.quota.VerlaQuotaConsumeResult;
import com.studyagent.service.application.verla.quota.VerlaQuotaContext;
import com.studyagent.service.application.verla.quota.VerlaQuotaService;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.mq.MqOutboxRepository;
import com.studyagent.service.domain.verla.FollowupEditUsage;
import com.studyagent.service.domain.verla.VerlaArtifactEditProposal;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.VerlaTurn;
import com.studyagent.service.domain.verla.repo.VerlaArtifactEditProposalRepository;
import com.studyagent.service.domain.verla.repo.VerlaConversationRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.repo.VerlaTurnRepository;
import com.studyagent.service.domain.verla.state.ConversationStateMachine;
import com.studyagent.service.domain.verla.state.ConversationStatus;
import com.studyagent.service.domain.verla.state.SessionStateMachine;
import com.studyagent.service.domain.verla.state.SessionStatus;
import com.studyagent.service.domain.verla.state.TurnStateMachine;
import com.studyagent.service.domain.verla.state.TurnStatus;
import com.studyagent.service.application.verla.dto.PlanConfirmResult;
import com.studyagent.service.application.verla.dto.SendMessageResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerlaTurnOrchestratorTest {

    private static final String AGENT_WORKFORCE_COMPLETED_TEXT = "Verla agent team task finished";

    @Test
    void onAgentCompleted_does_not_persist_large_finalResult_as_message_text() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        String finalResult = "x".repeat(66_000);
        Map<String, Object> payload = Map.of(
                "finalResult", finalResult,
                "artifactPaths", List.of("assignment_output.md"),
                "runId", "run_test");

        orchestrator.onAgentCompleted(357L, payload);

        assertEquals(2, messageRepository.savedMessages.size());
        VerlaMessage workforceStatus = messageRepository.savedMessages.get(0);
        assertEquals("agent_workforce", workforceStatus.getRole());
        assertEquals(AGENT_WORKFORCE_COMPLETED_TEXT, workforceStatus.getTextContent());
        VerlaMessage savedMessage = messageRepository.savedMessages.get(1);
        assertNotNull(savedMessage);
        assertEquals("Assignment output is ready. Open the generated artifact to view the full result.",
                savedMessage.getTextContent());
        assertFalse(savedMessage.getBlocksJson().contains(finalResult));
        assertTrue(savedMessage.getBlocksJson().contains("\"finalResultTruncated\":true"));
        assertEquals(SessionStatus.SUCCEEDED.name(), sessionRepository.saved.getStatus());
        assertEquals(TurnStatus.COMPLETED.name(), turnRepository.saved.getStatus());
        assertEquals(153L, conversationRepository.incrementedConversationId);
    }

    @Test
    void onAgentCompleted_persists_message_role_from_payload() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAgentCompleted(357L, Map.of(
                "role", "system",
                "finalResult", "Done"));

        assertEquals(2, messageRepository.savedMessages.size());
        assertEquals("agent_workforce", messageRepository.savedMessages.get(0).getRole());
        assertEquals(AGENT_WORKFORCE_COMPLETED_TEXT, messageRepository.savedMessages.get(0).getTextContent());
        assertEquals("system", messageRepository.savedMessages.get(1).getRole());
        assertEquals("Done", messageRepository.savedMessages.get(1).getTextContent());
    }

    @Test
    void onAgentCompleted_does_not_duplicate_workforce_status_on_replay() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        Map<String, Object> payload = Map.of("finalResult", "Done");
        orchestrator.onAgentCompleted(357L, payload);
        orchestrator.onAgentCompleted(357L, payload);

        assertEquals(2, messageRepository.savedMessages.size());
        assertEquals(1, messageRepository.savedMessages.stream()
                .filter(message -> "agent_workforce".equals(message.getRole()))
                .count());
        assertEquals(AGENT_WORKFORCE_COMPLETED_TEXT, messageRepository.savedMessages.get(0).getTextContent());
    }

    @Test
    void onAgentFailed_persists_message_role_from_payload() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAgentFailed(357L, Map.of(
                "role", "system",
                "errorMessage", "Run failed"));

        assertNotNull(messageRepository.saved);
        assertEquals("system", messageRepository.saved.getRole());
        assertEquals("Run failed", messageRepository.saved.getTextContent());
        assertEquals(SessionStatus.FAILED.name(), sessionRepository.saved.getStatus());
        assertEquals(TurnStatus.FAILED.name(), turnRepository.saved.getStatus());
    }

    @Test
    void onAgentFailed_preserves_agentWorkforce_role_from_payload() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAgentFailed(357L, Map.of(
                "role", "agent_workforce",
                "errorMessage", "Run failed"));

        assertNotNull(messageRepository.saved);
        assertEquals("agent_workforce", messageRepository.saved.getRole());
        assertEquals("Run failed", messageRepository.saved.getTextContent());
    }

    @Test
    void onAssignmentCompleted_captures_generation_success_with_conversation_user() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        AnalyticsService analyticsService = Mockito.mock(AnalyticsService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                analyticsService);

        sessionRepository.session = VerlaSession.builder()
                .id(357L)
                .conversationId(153L)
                .turnId(153L)
                .status(SessionStatus.RUNNING.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(153L)
                .conversationId(153L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        conversationRepository.conversation = VerlaConversation.builder()
                .id(153L)
                .userId("user_153")
                .build();

        orchestrator.onAssignmentCompleted(357L, Map.of("finalResult", "Done"));

        Mockito.verify(analyticsService).capture(
                "user_153",
                AnalyticsEvents.ASSIGNMENT_GENERATION_SUCCEEDED,
                Map.of("conversation_id", 153L, "task_type", "assignment"));
    }

    @Test
    void confirmLatestPlan_when_assignment_rejected_triggers_new_plan_intent() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(
                mqOutboxRepository,
                event -> { },
                objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository,
                messageRepository,
                new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(99L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .primaryIntent("ASSIGNMENT")
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(7L)
                .conversationId(99L)
                .userMessageId(8L)
                .planSessionId(9L)
                .status(TurnStatus.DISPATCHING.name())
                .resolvedIntent("ASSIGNMENT")
                .build();

        PlanConfirmResult result = orchestrator.confirmLatestPlan(
                "user_1",
                99L,
                false,
                "No, let’s keep chatting.");

        assertTrue(result.isSuccess());
        assertEquals("planning", result.getNextStage());
        assertNull(result.getRedirectUrl());
        assertNull(result.getMessageResult().getSkipPlanReason());
        assertNull(result.getMessageResult().getAgentSessionId());
        assertEquals(1001L, result.getMessageResult().getPlanSessionId());
        assertEquals("ASSIGNMENT", conversationRepository.conversation.getPrimaryIntent());
        assertEquals(TurnStatus.COMPLETED.name(), turnRepository.savedTurns.get(0).getStatus());
        assertEquals(TurnStatus.PLANNING.name(), turnRepository.saved.getStatus());
        assertEquals(1, messageRepository.savedMessages.size());
        assertEquals("user", messageRepository.savedMessages.get(0).getRole());
        assertEquals("No, let’s keep chatting.", messageRepository.savedMessages.get(0).getTextContent());
        assertEquals(0, conversationRepository.incrementVersionCount);
        assertEquals(SessionStatus.DISPATCHING.name(), sessionRepository.saved.getStatus());
        MqOutbox planCommand = mqOutboxRepository.findSavedByAction("cmd.plan.intent");
        assertNotNull(planCommand);
        assertEquals("cmd.plan.intent", planCommand.getAction());
        assertEquals("cmd.plan.intent", planCommand.getRoutingKey());
        assertTrue(planCommand.getPayload().contains("No, let’s keep chatting."));
        assertTrue(planCommand.getPayload().contains("\"planConfirmRejected\":true"));
        assertFalse(planCommand.getPayload().contains("cmd.assignment.deep_understanding"));
    }

    @Test
    void startAssignmentClarifyFromLatestPlan_allowsClarifyWithoutQuotaPrecheck() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(
                mqOutboxRepository,
                event -> { },
                objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository,
                messageRepository,
                new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(99L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(7L)
                .conversationId(99L)
                .userMessageId(8L)
                .planSessionId(9L)
                .status(TurnStatus.DISPATCHING.name())
                .resolvedIntent("ASSIGNMENT")
                .build();

        var result = orchestrator.startAssignmentClarifyFromLatestPlan("user_1", 99L);

        assertEquals(1001L, result.getAgentSessionId());
        MqOutbox clarifyCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.init");
        assertNotNull(clarifyCommand);
        Mockito.verify(quotaService, Mockito.never()).assertSufficientForAssignmentRun(Mockito.eq("user_1"), Mockito.any());
    }

    @Test
    void onUserMessage_forceAssignment_skipsQuotaPrecheckBeforeClarify() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(
                mqOutboxRepository,
                event -> { },
                objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository,
                messageRepository,
                new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                mockEntitlementService(),
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();

        var result = orchestrator.onUserMessage(SendMessageCommand.builder()
                .conversationId(74L)
                .userId("user_1")
                .text("Help me finish this assignment.")
                .forceIntent("ASSIGNMENT")
                .build());

        assertEquals("forced_capability", result.getSkipPlanReason());
        assertEquals(1001L, result.getAgentSessionId());
        MqOutbox clarifyCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.init");
        assertNotNull(clarifyCommand);
        Mockito.verify(quotaService, Mockito.never()).assertSufficientForAssignmentRun(Mockito.eq("user_1"), Mockito.any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void assignment_first_submit_retry_reuses_the_user_message_and_turn(boolean explicitAssignment) {
        FakeSessionRepository sessions = new FakeSessionRepository();
        FakeTurnRepository turns = new FakeTurnRepository();
        FakeMessageRepository messages = new FakeMessageRepository();
        FakeConversationRepository conversations = new FakeConversationRepository();
        FakeMqOutboxRepository outbox = new FakeMqOutboxRepository();
        ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                new VerlaConversationService(conversations, messages, new ConversationStateMachine(), json),
                conversations, turns, sessions, messages, new NoopAttachmentRepository(),
                new NoopArtifactRepository(), null, new TurnStateMachine(), new SessionStateMachine(),
                new MqOutboxService(outbox, event -> {}, json), json,
                new NoopQuotaService(), mockEntitlementService(), null, event -> {}, mockAnalyticsService());

        conversations.conversation = VerlaConversation.builder().id(74L).userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue()).build();
        SendMessageCommand command = SendMessageCommand.builder()
                .conversationId(74L).userId("user_1").text("Use the attached file.")
                .forceIntent(explicitAssignment ? "ASSIGNMENT" : null)
                .clientMessageId("assignment-first-submit-78a4225b-5530-4335-a7c3-c90720dee3ce")
                .attachmentsJson("[{\"objectId\":\"att_file\"}]")
                .build();

        SendMessageResult accepted = orchestrator.onUserMessage(command);
        SendMessageResult retried = orchestrator.onUserMessage(command);

        assertEquals(accepted.getUserMessageId(), retried.getUserMessageId());
        assertEquals(accepted.getTurnId(), retried.getTurnId());
        assertEquals(accepted.getAgentSessionId(), retried.getAgentSessionId());
        assertEquals(accepted.getPlanSessionId(), retried.getPlanSessionId());
        assertEquals(1, messages.savedMessages.size());
        assertEquals(command.getAttachmentsJson(), messages.savedMessages.get(0).getAttachmentsJson());
    }

    @Test
    void finalizeAssignmentClarify_rejectsUnsupportedPptBeforeQuotaConsume() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doThrow(new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED))
                .when(entitlementService)
                .assertAssignmentOutputAllowed(Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        assertThrows(BusinessException.class,
                () -> orchestrator.finalizeAssignmentClarify(
                        "free_user",
                        74L,
                        null,
                        "form-ppt",
                        "Unsupported PPT request",
                        Map.of(),
                        List.of(),
                        Map.of("deliverable_count", Map.of("markdown", 0, "ppt", 1, "code", 0)),
                        List.of(),
                        null));
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
    }

    @Test
    void finalizeAssignmentClarify_mergesInferredDeliverableCountBeforeEntitlementGate() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doAnswer(invocation -> {
                    Map<?, ?> form = invocation.getArgument(1);
                    Map<?, ?> deliverableCount = (Map<?, ?>) form.get("deliverable_count");
                    assertNotNull(deliverableCount);
                    assertEquals(1, ((Number) deliverableCount.get("ppt")).intValue());
                    throw new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED);
                })
                .when(entitlementService)
                .assertAssignmentOutputAllowed(Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();
        sessionRepository.sessionsByTurn = List.of(VerlaSession.builder()
                .id(880L)
                .turnId(700L)
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .status(SessionStatus.SUCCEEDED.name())
                .resultJson(objectMapper.writeValueAsString(Map.of(
                        "requirementForm", Map.of(
                                "subject", "Marketing",
                                "deliverable_count", Map.of("markdown", 1, "ppt", 1, "code", 0)))))
                .build());

        assertThrows(BusinessException.class,
                () -> orchestrator.finalizeAssignmentClarify(
                        "free_user",
                        74L,
                        null,
                        "form-inferred-ppt",
                        "PPT inferred from request",
                        Map.of("subject", "Marketing"),
                        List.of(),
                        Map.of("subject", "Marketing", "academic_level", "University"),
                        List.of(),
                        null));
        assertNull(messageRepository.saved);
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
    }

    @Test
    void finalizeAssignmentClarify_quotaShortageWinsOverOutputTypeAndFileLimit() {
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        Mockito.doThrow(new InsufficientQuotaException("insufficient", InsufficientQuotaData.builder()
                        .clerkUserId("free_user")
                        .purchaseProductId("assignment")
                        .blockedAction("assignment_generate")
                        .build()))
                .when(quotaService).assertSufficientForAssignmentRun("free_user", 700L);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                new VerlaConversationService(conversationRepository, messageRepository,
                        new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper()),
                conversationRepository,
                turnRepository,
                new FakeSessionRepository(),
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper),
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());
        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        InsufficientQuotaException ex = assertThrows(InsufficientQuotaException.class,
                () -> orchestrator.finalizeAssignmentClarify(
                        "free_user", 74L, null, "form-quota", "Quota first",
                        Map.of(), List.of(),
                        Map.of("deliverable_count", Map.of("markdown", 0, "ppt", 1, "code", 0)),
                        List.of(), null));

        assertEquals("assignment_generate", ex.getData().getBlockedAction());
        Mockito.verifyNoInteractions(entitlementService);
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
        assertTrue(messageRepository.savedMessages.isEmpty());
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
    }

    @Test
    void finalizeAssignmentClarify_outputTypeWinsOverFileLimit() {
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        EffectiveEntitlements entitlements = new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing"));
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user")).thenReturn(entitlements);
        Mockito.doThrow(new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED))
                .when(entitlementService).assertAssignmentOutputAllowed(
                        Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        Mockito.doThrow(BusinessException.withData(ApiCode.FILE_LIMIT_REACHED, CommercialBlockData.builder()
                        .blockedAction("assignment_generate")
                        .build()))
                .when(entitlementService).assertAssignmentFileLimit(Mockito.any(), Mockito.any());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                new VerlaConversationService(conversationRepository, messageRepository,
                        new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper()),
                conversationRepository,
                turnRepository,
                new FakeSessionRepository(),
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper),
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());
        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orchestrator.finalizeAssignmentClarify(
                        "free_user", 74L, null, "form-output", "Output type first",
                        Map.of(), List.of(),
                        Map.of("deliverable_count", Map.of("markdown", 0, "ppt", 1, "code", 0)),
                        List.of(), null));

        assertEquals(ApiCode.OUTPUT_TYPE_NOT_ALLOWED.getCode(), ex.getCode());
        Mockito.verify(quotaService).assertSufficientForAssignmentRun("free_user", 700L);
        Mockito.verify(entitlementService, Mockito.never()).assertAssignmentFileLimit(Mockito.any(), Mockito.any());
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
        assertTrue(messageRepository.savedMessages.isEmpty());
    }

    @Test
    void finalizeAssignmentClarify_fileLimitBlocksAtFinalizeWithPurchasePayload() {
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        EffectiveEntitlements entitlements = new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing"));
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user")).thenReturn(entitlements);
        Mockito.doThrow(BusinessException.withData(ApiCode.FILE_LIMIT_REACHED, CommercialBlockData.builder()
                        .reasonCode("file_limit_reached")
                        .purchaseProductId("assignment")
                        .blockedAction("assignment_generate")
                        .maxFiles(3)
                        .activeFiles(4L)
                        .build()))
                .when(entitlementService).assertAssignmentFileLimit(entitlements, 74L);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                new VerlaConversationService(conversationRepository, messageRepository,
                        new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper()),
                conversationRepository,
                turnRepository,
                new FakeSessionRepository(),
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper),
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());
        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        BusinessException ex = assertThrows(BusinessException.class,
                () -> orchestrator.finalizeAssignmentClarify(
                        "free_user", 74L, null, "form-files", "Too many files",
                        Map.of(), List.of(),
                        Map.of("deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0)),
                        List.of(), null));

        assertEquals(ApiCode.FILE_LIMIT_REACHED.getCode(), ex.getCode());
        CommercialBlockData data = assertInstanceOf(CommercialBlockData.class, ex.getData());
        assertEquals("assignment", data.getPurchaseProductId());
        assertEquals("assignment_generate", data.getBlockedAction());
        assertEquals(3, data.getMaxFiles());
        assertEquals(4L, data.getActiveFiles());
        Mockito.verify(entitlementService).assertAssignmentOutputAllowed(Mockito.eq(entitlements), Mockito.anyMap());
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
        assertTrue(messageRepository.savedMessages.isEmpty());
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
    }

    @Test
    void finalizeAssignmentClarify_trustsDeliverableCountAndIgnoresPresentationProse() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doAnswer(invocation -> {
            Map<String, Object> requirementForm = invocation.getArgument(1);
            Object deliverableCountRaw = requirementForm.get("deliverable_count");
            Map<String, Object> deliverableCount = deliverableCountRaw instanceof Map<?, ?> rawMap
                    ? rawMap.entrySet().stream()
                    .filter(entry -> entry.getKey() != null)
                    .collect(Collectors.toMap(
                            entry -> String.valueOf(entry.getKey()),
                            Map.Entry::getValue))
                    : Map.of();
            Number ppt = deliverableCount.get("ppt") instanceof Number number ? number : Integer.valueOf(0);
            Number code = deliverableCount.get("code") instanceof Number number ? number : Integer.valueOf(0);
            if (ppt.intValue() > 0 || code.intValue() > 0) {
                throw new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED);
            }
            return null;
        }).when(entitlementService).assertAssignmentOutputAllowed(
                Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        orchestrator.finalizeAssignmentClarify(
                "free_user",
                74L,
                null,
                "form-writing",
                "Presentation deck analysis as a written report",
                Map.of("output_format", "Discuss the presentation deck in prose"),
                List.of(Map.of(
                        "question", "Should this be slides?",
                        "answer", "No, write a report only")),
                Map.of(
                        "task_title", "Presentation deck analysis report",
                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0)),
                List.of(),
                null);

        assertNotNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
        Mockito.verify(quotaService).consumeForAssignmentRun(Mockito.any());
    }

    @Test
    void finalizeAssignmentClarify_duplicateOrUnstableFormIdReturnsExistingResultWithoutSideEffects() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(),
                new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.RUNNING_AGENT.name())
                .planSessionId(55L)
                .agentSessionId(1001L)
                .build();
        messageRepository.existingClarifySubmission = VerlaMessage.builder()
                .id(777L)
                .conversationId(74L)
                .turnId(700L)
                .role("user")
                .textContent("already submitted")
                .blocksJson("{\"phase\":\"assignment_clarify\",\"formId\":\"form-dup\"}")
                .createdAt(LocalDateTime.now())
                .build();

        SendMessageResult result = orchestrator.finalizeAssignmentClarify(
                "free_user",
                74L,
                null,
                "form-dup",
                "Duplicate submission",
                Map.of("subject", "Economics"),
                List.of(),
                Map.of("subject", "Economics"),
                List.of(),
                null);

        assertEquals(777L, result.getUserMessageId());
        assertEquals(700L, result.getTurnId());
        assertTrue(messageRepository.savedMessages.isEmpty());
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
        Mockito.verifyNoInteractions(quotaService);

        // formId 在前端不同加载路径下可能不一致：按 turn 兜底仍应命中已有提交。
        messageRepository.existingClarifySubmission = null;
        messageRepository.existingTurnFinalize = VerlaMessage.builder()
                .id(888L)
                .conversationId(74L)
                .turnId(700L)
                .role("user")
                .textContent("submitted with another form id")
                .blocksJson("{\"phase\":\"assignment_clarify\",\"formId\":\"form-vs-live\","
                        + "\"requirementForm\":{}}")
                .createdAt(LocalDateTime.now())
                .build();

        SendMessageResult fallback = orchestrator.finalizeAssignmentClarify(
                "free_user",
                74L,
                null,
                "form-vc-history",
                "Different form id",
                Map.of("subject", "Economics"),
                List.of(),
                Map.of("subject", "Economics"),
                List.of(),
                null);

        assertEquals(888L, fallback.getUserMessageId());
        assertTrue(messageRepository.savedMessages.isEmpty());
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.clarify"));
        Mockito.verifyNoInteractions(quotaService);
    }

    @Test
    void onAssignmentClarifyFormReady_persistsStableFormIdForFrontend() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(),
                new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                Mockito.mock(VerlaQuotaService.class),
                Mockito.mock(EntitlementService.class),
                null,
                event -> {},
                mockAnalyticsService());

        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(1001L)
                .conversationId(74L)
                .turnId(700L)
                .kind("ASSIGNMENT")
                .status(SessionStatus.DISPATCHING.name())
                .build();

        orchestrator.onAssignmentClarifyFormReady(1001L, Map.of(
                "content", "form ready",
                "appendAsk", Map.of("questions", List.of())));

        assertNotNull(messageRepository.saved);
        assertTrue(messageRepository.saved.getBlocksJson().contains("\"formId\":\"form-1001\""));
        assertEquals(SessionStatus.SUCCEEDED.name(), sessionRepository.saved.getStatus());
    }

    @Test
    void startAssignmentRunFromFinalClarify_skipsEntitlementRecheckAfterFinalizeGate() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doThrow(new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED))
                .when(entitlementService)
                .assertAssignmentOutputAllowed(Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 0, "ppt", 1, "code", 0)))))
                        .build());

        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        assertNotNull(mqOutboxRepository.findSavedByAction("cmd.assignment.run"));
        Mockito.verify(entitlementService, Mockito.never())
                .assertAssignmentOutputAllowed(Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        Mockito.verify(entitlementService, Mockito.never()).assertAssignmentFileLimit(Mockito.any(), Mockito.any());
        Mockito.verify(quotaService, Mockito.never()).consumeForAssignmentRun(Mockito.any());
        Mockito.verify(quotaService).inheritAssignmentQuotaLedger(Mockito.any(), Mockito.eq(700L));
    }

    @Test
    void startAssignmentRunFromFinalClarify_trustsDeliverableCountAndIgnoresPresentationProse() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doAnswer(invocation -> {
            Map<String, Object> requirementForm = invocation.getArgument(1);
            Object deliverableCountRaw = requirementForm.get("deliverable_count");
            Map<String, Object> deliverableCount = deliverableCountRaw instanceof Map<?, ?> rawMap
                    ? rawMap.entrySet().stream()
                    .filter(entry -> entry.getKey() != null)
                    .collect(Collectors.toMap(
                            entry -> String.valueOf(entry.getKey()),
                            Map.Entry::getValue))
                    : Map.of();
            Number ppt = deliverableCount.get("ppt") instanceof Number number ? number : Integer.valueOf(0);
            if (ppt.intValue() > 0) {
                throw new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED);
            }
            return null;
        }).when(entitlementService).assertAssignmentOutputAllowed(Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                        "task_title", "Build a presentation deck for the client pitch"))))
                        .build());

        // Run trusts the structured deliverable_count (ppt:0) and ignores the "presentation deck"
        // prose, so generation is dispatched instead of being blocked by a phantom ppt output type.
        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        assertNotNull(mqOutboxRepository.findSavedByAction("cmd.assignment.run"));
    }

    @Test
    void startAssignmentRunFromFinalClarify_passesAllowedOutputTypesToPythonPayload() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                        "output_language", "日本語"))))
                        .build());

        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        MqOutbox runCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.run");
        Map<String, Object> envelope = objectMapper.readValue(runCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        assertEquals(List.of("writing"), payload.get("allowedOutputTypes"));
        assertEquals("日本語", ((Map<?, ?>) payload.get("requirementForm")).get("output_language"));
        assertEquals("english", payload.get("outputLanguage"));
    }

    @Test
    void startAssignmentRunFromFinalClarify_lockedDeliverableLanguageOverridesPredictedLanguage() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        // DU 预测交付语言 English；用户在同一表单里锁定为 日本語，提交值必须覆盖预测值。
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                        "output_language", "日本語",
                                        "deliverable_language", "English"))))
                        .build());
        messageRepository.existingTurnFinalize = VerlaMessage.builder()
                .id(902L)
                .turnId(700L)
                .role("user")
                .blocksJson(objectMapper.writeValueAsString(Map.of(
                        "phase", "assignment_clarify",
                        "requirementForm", Map.of(
                                "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                "output_language", "日本語",
                                "deliverable_language", "日本語"))))
                .build();

        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        MqOutbox runCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.run");
        Map<String, Object> envelope = objectMapper.readValue(runCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        Map<String, Object> requirementForm = (Map<String, Object>) payload.get("requirementForm");
        assertEquals("日本語", requirementForm.get("deliverable_language"));
        assertFalse(requirementForm.containsKey("deliverableLanguage"));
        assertEquals("日本語", requirementForm.get("output_language"));
        assertEquals("english", payload.get("outputLanguage"));
        assertEquals(List.of("writing"), payload.get("allowedOutputTypes"));
    }

    @Test
    void startAssignmentRunFromFinalClarify_acceptsLegacyCamelCaseDeliverableLanguageLock() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                        "deliverable_language", "English"))))
                        .build());
        // 旧/混合客户端用 camelCase 回传锁定值：Java 读旧字段、按协议写回 snake_case。
        messageRepository.existingTurnFinalize = VerlaMessage.builder()
                .id(902L)
                .turnId(700L)
                .role("user")
                .blocksJson(objectMapper.writeValueAsString(Map.of(
                        "requirementForm", Map.of(
                                "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                "deliverableLanguage", "Spanish"))))
                .build();

        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        MqOutbox runCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.run");
        Map<String, Object> envelope = objectMapper.readValue(runCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        Map<String, Object> requirementForm = (Map<String, Object>) payload.get("requirementForm");
        assertEquals("Spanish", requirementForm.get("deliverable_language"));
        assertFalse(requirementForm.containsKey("deliverableLanguage"));
        assertEquals("english", payload.get("outputLanguage"));
    }

    @Test
    void startAssignmentRunFromFinalClarify_legacyPayloadWithoutDeliverableLanguageKeepsOutputLanguageOnly() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.COMPLETED.name())
                .build();
        // 旧客户端：既有 payload 只有 output_language，Java 不得凭空补 deliverable_language。
        sessionRepository.sessionsByTurn = List.of(
                VerlaSession.builder()
                        .id(800L)
                        .turnId(700L)
                        .kind(VerlaSessionKind.ASSIGNMENT.name())
                        .resultJson(objectMapper.writeValueAsString(Map.of(
                                "isReadyForGeneration", true,
                                "requirementForm", Map.of(
                                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                        "output_language", "日本語"))))
                        .build());

        orchestrator.startAssignmentRunFromFinalClarify("free_user", 74L);

        MqOutbox runCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.run");
        Map<String, Object> envelope = objectMapper.readValue(runCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        Map<String, Object> requirementForm = (Map<String, Object>) payload.get("requirementForm");
        assertFalse(requirementForm.containsKey("deliverable_language"));
        assertEquals("日本語", requirementForm.get("output_language"));
        assertEquals("english", payload.get("outputLanguage"));
    }

    @Test
    void finalizeAssignmentClarify_passesAllowedOutputTypesToPythonPayload() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();

        orchestrator.finalizeAssignmentClarify(
                "free_user",
                74L,
                null,
                "form-writing",
                "Writing request",
                Map.of("topic", "AI ethics"),
                List.of(Map.of(
                        "question", "Reference file",
                        "answer", "Use the attached rubric",
                        "attachments", List.of(Map.of(
                                "objectId", "obj-rubric",
                                "name", "rubric.pdf")))),
                Map.of("deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0)),
                List.of("obj-rubric"),
                null);

        MqOutbox clarifyCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.clarify");
        Map<String, Object> envelope = objectMapper.readValue(clarifyCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        assertEquals(List.of("writing"), payload.get("allowedOutputTypes"));

        VerlaMessage savedUserMessage = messageRepository.savedMessages.stream()
                .filter(message -> "user".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        Map<String, Object> blocks = objectMapper.readValue(savedUserMessage.getBlocksJson(), Map.class);
        assertEquals("form-writing", blocks.get("formId"));
        assertEquals("Writing request", blocks.get("title"));
        assertEquals(Map.of("topic", "AI ethics"), blocks.get("reservedFields"));
        List<Map<String, Object>> answers = (List<Map<String, Object>>) blocks.get("appendAskAnswers");
        assertEquals("Use the attached rubric", answers.get(0).get("answer"));
        List<Map<String, Object>> attachments = (List<Map<String, Object>>) answers.get(0).get("attachments");
        assertEquals("rubric.pdf", attachments.get(0).get("name"));
    }

    @Test
    void finalizeAssignmentClarify_passesSubmittedDeliverableLanguageToClarifyPayload() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.PLANNING.name())
                .build();
        // 用户在 DU 表单里把交付语言锁定为 日本語，提交值必须随 clarify 命令到 Python 合并。
        Map<String, Object> submittedForm = Map.of(
                "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                "output_language", "日本語",
                "deliverable_language", "日本語");

        orchestrator.finalizeAssignmentClarify(
                "free_user",
                74L,
                null,
                "form-writing",
                "Writing request",
                Map.of("topic", "AI ethics"),
                List.of(),
                submittedForm,
                List.of(),
                null);

        MqOutbox clarifyCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.clarify");
        Map<String, Object> envelope = objectMapper.readValue(clarifyCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        Map<String, Object> payloadForm = (Map<String, Object>) payload.get("requirementForm");
        assertEquals("日本語", payloadForm.get("deliverable_language"));
        assertEquals("english", payload.get("outputLanguage"));

        VerlaMessage savedUserMessage = messageRepository.savedMessages.stream()
                .filter(message -> "user".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        Map<String, Object> blocks = objectMapper.readValue(savedUserMessage.getBlocksJson(), Map.class);
        assertEquals("日本語",
                ((Map<?, ?>) blocks.get("requirementForm")).get("deliverable_language"));
    }

    @Test
    void onUserMessage_forceAssignment_initPayloadKeepsOutputLanguageWithoutDeliverableLanguage()
            throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                mockEntitlementService(),
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();

        orchestrator.onUserMessage(SendMessageCommand.builder()
                .conversationId(74L)
                .userId("user_1")
                .text("Help me finish this assignment.")
                .forceIntent("ASSIGNMENT")
                .build());

        MqOutbox initCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.init");
        assertNotNull(initCommand);
        // 首轮语言仍只走既有 outputLanguage；交付语言字段只在 DU/提交阶段出现。
        assertTrue(initCommand.getPayload().contains("\"outputLanguage\":\"english\""));
        assertFalse(initCommand.getPayload().contains("deliverable_language"));
    }

    @Test
    void onAssignmentClarifyCompleted_marksRunFailedAndPersistsDiagnosticsWhenAutoRunSetupFails() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        Mockito.doThrow(new IllegalStateException("quota ledger bind failed"))
                .when(quotaService).inheritAssignmentQuotaLedger(Mockito.any(), Mockito.eq(700L));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                new FakeArtifactEditProposalRepository(),
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(800L)
                .conversationId(74L)
                .turnId(700L)
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .status(SessionStatus.RUNNING.name())
                .build();

        // 权益已在 finalize 入口判定，auto-run 阶段不再拦截；这里用 ledger 继承失败触发 setup 失败。
        orchestrator.onAssignmentClarifyCompleted(800L, Map.of(
                "isReadyForGeneration", true,
                "requirementForm", Map.of(
                        "deliverable_count", Map.of("markdown", 1, "ppt", 1, "code", 0),
                        "task_title", "Write a short report")));

        assertEquals(SessionStatus.FAILED.name(), sessionRepository.saved.getStatus());
        assertEquals(TurnStatus.FAILED.name(), turnRepository.saved.getStatus());
        assertNull(mqOutboxRepository.findSavedByAction("cmd.assignment.run"));
        VerlaMessage failureMessage = messageRepository.savedMessages.get(messageRepository.savedMessages.size() - 1);
        assertEquals("assistant", failureMessage.getRole());
        Map<String, Object> failureBlock = objectMapper.readValue(failureMessage.getBlocksJson(), Map.class);
        assertEquals("ASSIGNMENT_FAILED", failureBlock.get("eventType"));
        assertEquals("failed", failureBlock.get("runStatus"));
        Map<String, Object> diagnostics = (Map<String, Object>) failureBlock.get("diagnostics");
        assertNotNull(diagnostics);
        // Run trusts the structured deliverable_count verbatim — normalized == raw, no inference applied.
        assertEquals(Map.of("markdown", 1, "ppt", 1, "code", 0), diagnostics.get("rawDeliverableCount"));
        assertEquals(Map.of("markdown", 1, "ppt", 1, "code", 0), diagnostics.get("normalizedDeliverableCount"));
        assertEquals(List.of(), diagnostics.get("inferredOutputTypes"));
        assertEquals(List.of("ppt", "writing"), diagnostics.get("requestedOutputTypes"));
    }

    @Test
    void onAssignmentClarifyCompleted_autoRunCarriesLockedDeliverableLanguage() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                new FakeArtifactEditProposalRepository(),
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> { },
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(800L)
                .conversationId(74L)
                .turnId(700L)
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .status(SessionStatus.RUNNING.name())
                .build();
        // 自动开跑（前端不点“开始生成”）：锁定值同样要盖掉 clarify 结果里的预测值。
        messageRepository.existingTurnFinalize = VerlaMessage.builder()
                .id(902L)
                .turnId(700L)
                .role("user")
                .blocksJson(objectMapper.writeValueAsString(Map.of(
                        "requirementForm", Map.of(
                                "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                                "deliverable_language", "日本語"))))
                .build();

        orchestrator.onAssignmentClarifyCompleted(800L, Map.of(
                "isReadyForGeneration", true,
                "requirementForm", Map.of(
                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                        "deliverable_language", "English")));

        MqOutbox runCommand = mqOutboxRepository.findSavedByAction("cmd.assignment.run");
        assertNotNull(runCommand);
        Map<String, Object> envelope = objectMapper.readValue(runCommand.getPayload(), Map.class);
        Map<String, Object> payload = (Map<String, Object>) envelope.get("payload");
        Map<String, Object> requirementForm = (Map<String, Object>) payload.get("requirementForm");
        assertEquals("日本語", requirementForm.get("deliverable_language"));
        assertEquals("english", payload.get("outputLanguage"));
    }

    @Test
    void onAssignmentClarifyCompleted_doesNotInferPptFromEmbeddedFormJsonInRequirementUnderstanding()
            throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        VerlaQuotaService quotaService = Mockito.mock(VerlaQuotaService.class);
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.getEffectiveEntitlements("free_user"))
                .thenReturn(new EffectiveEntitlements("free", "free", 3, 3, Set.of("writing")));
        // Mirror the real entitlement gate: reject only when a ppt/code deliverable is actually requested.
        Mockito.doAnswer(invocation -> {
            Map<String, Object> requirementForm = invocation.getArgument(1);
            Object deliverableCountRaw = requirementForm.get("deliverable_count");
            Map<String, Object> deliverableCount = deliverableCountRaw instanceof Map<?, ?> rawMap
                    ? rawMap.entrySet().stream()
                    .filter(entry -> entry.getKey() != null)
                    .collect(Collectors.toMap(
                            entry -> String.valueOf(entry.getKey()),
                            Map.Entry::getValue))
                    : Map.of();
            Number ppt = deliverableCount.get("ppt") instanceof Number number ? number : Integer.valueOf(0);
            Number code = deliverableCount.get("code") instanceof Number number ? number : Integer.valueOf(0);
            if (ppt.intValue() > 0 || code.intValue() > 0) {
                throw new BusinessException(ApiCode.OUTPUT_TYPE_NOT_ALLOWED);
            }
            return null;
        }).when(entitlementService).assertAssignmentOutputAllowed(
                Mockito.any(EffectiveEntitlements.class), Mockito.anyMap());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                new FakeArtifactEditProposalRepository(),
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                quotaService,
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("free_user")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(700L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedIntent("ASSIGNMENT")
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(800L)
                .conversationId(74L)
                .turnId(700L)
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .status(SessionStatus.RUNNING.name())
                .build();

        // requirementUnderstanding is free-form text that embeds the serialized requirement_form,
        // whose deliverable_count keys ("ppt": 0, "code": 0) must NOT be mistaken for an intent to
        // produce slides/code. The structured deliverable_count is the authoritative source.
        String requirementUnderstanding = "This undergraduate Biology lab report compares fermentation "
                + "efficiency, presented in 2000 words double-spaced. "
                + "deliverable_count: {\"ppt\": 0, \"code\": 0, \"markdown\": 1}. "
                + "Report structure: Abstract, Introduction, Methods, Results, Discussion.";

        orchestrator.onAssignmentClarifyCompleted(800L, Map.of(
                "isReadyForGeneration", true,
                "requirementForm", Map.of(
                        "deliverable_count", Map.of("markdown", 1, "ppt", 0, "code", 0),
                        "task_title", "Fermentation lab report"),
                "requirementUnderstanding", requirementUnderstanding));

        // The run command must be dispatched: the embedded JSON keys must not floor ppt/code to 1.
        assertNotNull(mqOutboxRepository.findSavedByAction("cmd.assignment.run"));
        assertNotEquals(SessionStatus.FAILED.name(), sessionRepository.saved.getStatus());
    }

    @Test
    void startAssignmentChat_rejectsWhenFollowupLimitReached() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.doThrow(new BusinessException(ApiCode.FOLLOWUP_EDIT_LIMIT_REACHED))
                .when(entitlementService)
                .reserveFollowupEdit(Mockito.eq("user_1"), Mockito.eq(74L), Mockito.anyLong(), Mockito.anyList());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();

        assertThrows(BusinessException.class,
                () -> orchestrator.startAssignmentChat("user_1", 74L, "edit this", List.of("art_1")));
    }

    @Test
    void retryAssignmentChat_reusesSameUsageRowForSameUserMessageId() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeMqOutboxRepository mqOutboxRepository = new FakeMqOutboxRepository();
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
        MqOutboxService mqOutboxService = new MqOutboxService(mqOutboxRepository, event -> { }, objectMapper);
        VerlaConversationService conversationService = new VerlaConversationService(
                conversationRepository, messageRepository, new ConversationStateMachine(), new com.fasterxml.jackson.databind.ObjectMapper());
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        Mockito.when(entitlementService.reserveFollowupEdit("user_1", 74L, 901L, List.of("art_1")))
                .thenReturn(FollowupEditUsage.builder().userMessageId(901L).build());
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                conversationService,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                mqOutboxService,
                objectMapper,
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("user_1")
                .status(ConversationStatus.ACTIVE.getDbValue())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .userMessageId(901L)
                .resolvedSlotsJson("{\"artifactUids\":[\"art_1\"]}")
                .status(TurnStatus.COMPLETED.name())
                .build();
        messageRepository.saved = VerlaMessage.builder()
                .id(901L)
                .conversationId(74L)
                .textContent("edit this")
                .build();

        orchestrator.retryAssignmentChat("user_1", 74L, 801L);

        Mockito.verify(entitlementService).reserveFollowupEdit("user_1", 74L, 901L, List.of("art_1"));
        Mockito.verify(entitlementService).bindFollowupEditSession(901L, 1001L);
    }

    @Test
    void onAssignmentChatFailed_releasesReservedFollowupUsage() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAssignmentChatFailed(700L, Map.of("errorMessage", "failed"));

        Mockito.verify(entitlementService).releaseFollowupEdit(700L, "assignment_chat_failed");
    }

    @Test
    void onAssignmentChatCompleted_marksUsageCompleted() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAssignmentChatCompleted(700L, Map.of("finalText", "done"));

        Mockito.verify(entitlementService).markFollowupEditCompleted(700L);
    }

    @Test
    void onAssignmentChatCompleted_doesNotDuplicateAssistantMessageForRetriedTurn() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                null,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        orchestrator.onAssignmentChatCompleted(700L, Map.of("finalText", "done once"));

        turnRepository.turn.setStatus(TurnStatus.RUNNING_AGENT.name());
        sessionRepository.session = VerlaSession.builder()
                .id(701L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        orchestrator.onAssignmentChatCompleted(701L, Map.of("finalText", "done twice"));

        List<VerlaMessage> assistantMessages = messageRepository.savedMessages.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .filter(message -> "ASSIGNMENT_CHAT".equals(message.getScene()))
                .filter(message -> Long.valueOf(801L).equals(message.getTurnId()))
                .toList();
        assertEquals(1, assistantMessages.size());
        assertEquals("done once", assistantMessages.get(0).getTextContent());
    }

    @Test
    @SuppressWarnings("unchecked")
    void onAssignmentChatCompleted_persistsProposalSnapshotInAssistantBlocks() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                proposalRepository,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                objectMapper,
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        proposalRepository.proposal = VerlaArtifactEditProposal.builder()
                .proposalId("ep_74_801")
                .conversationId(74L)
                .turnId(801L)
                .state(VerlaArtifactEditProposal.STATE_REVIEWING)
                .targetsJson("""
                        [
                          {
                            "artifactUid": "art_doc",
                            "kind": "document",
                            "title": "Essay",
                            "editMode": "review"
                          }
                        ]
                        """)
                .changesJson("""
                        {
                          "art_doc": [
                            {
                              "id": "h1",
                              "anchor": "BODY",
                              "originalText": "old",
                              "proposedText": "new"
                            }
                          ]
                        }
                        """)
                .build();

        orchestrator.onAssignmentChatCompleted(700L, Map.of(
                "finalText", "I prepared review suggestions.",
                "perFile", List.of(Map.of(
                        "artifactUid", "art_doc",
                        "status", "review_ready"))));

        VerlaMessage assistant = messageRepository.savedMessages.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        Map<String, Object> blocks =
                objectMapper.readValue(assistant.getBlocksJson(), Map.class);
        Map<String, Object> proposal =
                (Map<String, Object>) blocks.get("artifactEditProposal");
        List<Map<String, Object>> targets =
                (List<Map<String, Object>>) proposal.get("targets");
        List<Map<String, Object>> changes =
                (List<Map<String, Object>>) targets.get(0).get("changes");

        assertEquals("ASSIGNMENT_CHAT_COMPLETED", blocks.get("eventType"));
        assertEquals("I prepared review suggestions.", blocks.get("finalText"));
        assertEquals("ep_74_801", proposal.get("proposalId"));
        assertEquals(74, proposal.get("conversationId"));
        assertEquals("reviewing", proposal.get("state"));
        assertEquals("review", targets.get(0).get("editMode"));
        assertEquals("h1", changes.get(0).get("id"));
        assertEquals("new", changes.get(0).get("proposedText"));
        assertNotNull(blocks.get("perFile"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void onAssignmentChatCompleted_truncatesOversizedHunkTextKeepingIdentity() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        EntitlementService entitlementService = Mockito.mock(EntitlementService.class);
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                proposalRepository,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                objectMapper,
                new NoopQuotaService(),
                entitlementService,
                null,
                event -> {},
                mockAnalyticsService());

        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
        // Two hunk bodies of 300k chars each push the blocks past the 512KB budget.
        String bigOriginal = "o".repeat(300_000);
        String bigProposed = "p".repeat(300_000);
        proposalRepository.proposal = VerlaArtifactEditProposal.builder()
                .proposalId("ep_74_801")
                .conversationId(74L)
                .turnId(801L)
                .state(VerlaArtifactEditProposal.STATE_REVIEWING)
                .targetsJson("""
                        [
                          {
                            "artifactUid": "art_doc",
                            "kind": "document",
                            "editMode": "review"
                          }
                        ]
                        """)
                .changesJson(objectMapper.writeValueAsString(Map.of(
                        "art_doc", List.of(Map.of(
                                "id", "h1",
                                "anchor", "BODY",
                                "originalText", bigOriginal,
                                "proposedText", bigProposed)))))
                .build();

        orchestrator.onAssignmentChatCompleted(700L, Map.of(
                "finalText", "I prepared review suggestions."));

        VerlaMessage assistant = messageRepository.savedMessages.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        // Persisted blocksJson stays under the byte budget after truncation.
        assertTrue(assistant.getBlocksJson().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                <= 512 * 1024);

        Map<String, Object> blocks =
                objectMapper.readValue(assistant.getBlocksJson(), Map.class);
        Map<String, Object> proposal =
                (Map<String, Object>) blocks.get("artifactEditProposal");
        List<Map<String, Object>> targets =
                (List<Map<String, Object>>) proposal.get("targets");
        Map<String, Object> hunk =
                ((List<Map<String, Object>>) targets.get(0).get("changes")).get(0);

        // Hunk identity preserved — commit semantics key off these, must not change.
        assertEquals("h1", hunk.get("id"));
        assertEquals("BODY", hunk.get("anchor"));
        // Text bodies truncated to the cap with marker + length flags.
        assertEquals(Boolean.TRUE, blocks.get("blocksTruncated"));
        assertEquals(Boolean.TRUE, hunk.get("originalTextTruncated"));
        assertEquals(300_000, hunk.get("originalTextLength"));
        assertEquals(8000, ((String) hunk.get("originalText")).indexOf("\n\n[Truncated"));
        assertTrue(((String) hunk.get("originalText")).endsWith("full change.]"));
        assertEquals(Boolean.TRUE, hunk.get("proposedTextTruncated"));
        assertEquals(8000, ((String) hunk.get("proposedText")).indexOf("\n\n[Truncated"));
    }

    // task 4.1 (overwrite case): code overwrite 轮持久化 editMode=overwrite + result 状态。
    @Test
    @SuppressWarnings("unchecked")
    void onAssignmentChatCompleted_persistsOverwriteResultInAssistantBlocks() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = assignmentChatOrchestrator(
                sessionRepository, turnRepository, messageRepository, proposalRepository, objectMapper);

        seedAssignmentChatTurn(sessionRepository, turnRepository);
        proposalRepository.proposal = VerlaArtifactEditProposal.builder()
                .proposalId("ep_74_801")
                .conversationId(74L)
                .turnId(801L)
                .state(VerlaArtifactEditProposal.STATE_REVIEWING)
                .targetsJson("""
                        [
                          {
                            "artifactUid": "art_code",
                            "kind": "code",
                            "editMode": "overwrite",
                            "result": { "artifactUid": "art_code", "kind": "code", "status": "overwritten" }
                          }
                        ]
                        """)
                .changesJson("{}")
                .build();

        orchestrator.onAssignmentChatCompleted(700L, Map.of(
                "finalText", "Rewrote the file.",
                "perFile", List.of(Map.of(
                        "artifactUid", "art_code",
                        "status", "overwritten"))));

        Map<String, Object> blocks = onlyAssistantBlocks(messageRepository, objectMapper);
        Map<String, Object> target = ((List<Map<String, Object>>)
                ((Map<String, Object>) blocks.get("artifactEditProposal")).get("targets")).get(0);
        assertEquals("overwrite", target.get("editMode"));
        assertEquals("overwritten",
                ((Map<String, Object>) target.get("result")).get("status"));
        assertNull(target.get("changes"));
    }

    // task 4.1 (plain-text case): 纯文本回复轮只落 finalText，不含任何提案 block。
    @Test
    void onAssignmentChatCompleted_persistsPlainTextReplyWithoutProposalBlock() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = assignmentChatOrchestrator(
                sessionRepository, turnRepository, messageRepository, proposalRepository, objectMapper);

        seedAssignmentChatTurn(sessionRepository, turnRepository);
        // No proposal for this turn → read-only reply.
        proposalRepository.proposal = null;

        orchestrator.onAssignmentChatCompleted(700L, Map.of(
                "finalText", "Here is my answer."));

        VerlaMessage assistant = messageRepository.savedMessages.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        assertEquals("Here is my answer.", assistant.getTextContent());
        Map<String, Object> blocks = onlyAssistantBlocks(messageRepository, objectMapper);
        assertNull(blocks.get("artifactEditProposal"));
        assertNull(blocks.get("targets"));
    }

    // task 4.3: 失败轮不把未完成 review 提案当作已完成 assistant 内容持久化。
    @Test
    void onAssignmentChatFailed_doesNotPersistProposalAsCompletedContent() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = assignmentChatOrchestrator(
                sessionRepository, turnRepository, messageRepository, proposalRepository, objectMapper);

        seedAssignmentChatTurn(sessionRepository, turnRepository);
        // A review proposal exists for the turn, but the turn FAILS before commit.
        proposalRepository.proposal = VerlaArtifactEditProposal.builder()
                .proposalId("ep_74_801")
                .conversationId(74L)
                .turnId(801L)
                .state(VerlaArtifactEditProposal.STATE_REVIEWING)
                .targetsJson("[{\"artifactUid\":\"art_doc\",\"editMode\":\"review\"}]")
                .changesJson("{\"art_doc\":[{\"id\":\"h1\",\"originalText\":\"old\",\"proposedText\":\"new\"}]}")
                .build();

        orchestrator.onAssignmentChatFailed(700L, Map.of("errorMessage", "model error"));

        // No persisted message may carry the review proposal as completed assistant content.
        boolean anyProposalPersisted = messageRepository.savedMessages.stream()
                .anyMatch(message -> message.getBlocksJson() != null
                        && message.getBlocksJson().contains("artifactEditProposal"));
        assertFalse(anyProposalPersisted);
    }

    // task 4.5: 落库 blocks 的结构与实时 SSE proposal_ready/final 同构（同名键、同 hunk 身份字段）。
    @Test
    @SuppressWarnings("unchecked")
    void onAssignmentChatCompleted_blocksAreIsomorphicToRealtimeContract() throws Exception {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeArtifactEditProposalRepository proposalRepository = new FakeArtifactEditProposalRepository();
        ObjectMapper objectMapper = new ObjectMapper();
        VerlaTurnOrchestrator orchestrator = assignmentChatOrchestrator(
                sessionRepository, turnRepository, messageRepository, proposalRepository, objectMapper);

        seedAssignmentChatTurn(sessionRepository, turnRepository);
        proposalRepository.proposal = VerlaArtifactEditProposal.builder()
                .proposalId("ep_74_801")
                .conversationId(74L)
                .turnId(801L)
                .state(VerlaArtifactEditProposal.STATE_REVIEWING)
                .targetsJson("[{\"artifactUid\":\"art_doc\",\"kind\":\"document\",\"editMode\":\"review\"}]")
                .changesJson("{\"art_doc\":[{\"id\":\"h1\",\"anchor\":\"BODY\","
                        + "\"originalText\":\"old\",\"proposedText\":\"new\"}]}")
                .build();

        orchestrator.onAssignmentChatCompleted(700L, Map.of("finalText", "ok"));

        Map<String, Object> blocks = onlyAssistantBlocks(messageRepository, objectMapper);
        // top-level keys mirror the Python `final` payload (+ Java-stamped eventType).
        assertEquals("ASSIGNMENT_CHAT_COMPLETED", blocks.get("eventType"));
        assertEquals("ok", blocks.get("finalText"));
        Map<String, Object> proposal = (Map<String, Object>) blocks.get("artifactEditProposal");
        Map<String, Object> target =
                ((List<Map<String, Object>>) proposal.get("targets")).get(0);
        // target keys mirror Python proposal_ready ready_targets[] (review shape).
        assertEquals("art_doc", target.get("artifactUid"));
        assertEquals("review", target.get("editMode"));
        Map<String, Object> hunk =
                ((List<Map<String, Object>>) target.get("changes")).get(0);
        // hunk identity fields are preserved verbatim (commit semantics depend on them).
        assertEquals("h1", hunk.get("id"));
        assertEquals("BODY", hunk.get("anchor"));
        assertEquals("old", hunk.get("originalText"));
        assertEquals("new", hunk.get("proposedText"));
    }

    @Test
    void onAssignmentCompleted_publishesEmailNotificationEventOnlyOnFirstCompletion() {
        FakeSessionRepository sessionRepository = new FakeSessionRepository();
        FakeTurnRepository turnRepository = new FakeTurnRepository();
        FakeMessageRepository messageRepository = new FakeMessageRepository();
        FakeConversationRepository conversationRepository = new FakeConversationRepository();
        List<Object> publishedEvents = new ArrayList<>();
        VerlaTurnOrchestrator orchestrator = new VerlaTurnOrchestrator(
                null,
                conversationRepository,
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                new FakeArtifactEditProposalRepository(),
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                new ObjectMapper(),
                new NoopQuotaService(),
                mockEntitlementService(),
                null,
                publishedEvents::add,
                mockAnalyticsService());

        conversationRepository.conversation = VerlaConversation.builder()
                .id(74L)
                .userId("user_1")
                .title("Biology report")
                .build();
        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();

        orchestrator.onAssignmentCompleted(700L, Map.of("finalResult", "done"));
        orchestrator.onAssignmentCompleted(700L, Map.of("finalResult", "duplicate"));

        List<AssignmentCompletionNotificationEvent> notifications = publishedEvents.stream()
                .filter(AssignmentCompletionNotificationEvent.class::isInstance)
                .map(AssignmentCompletionNotificationEvent.class::cast)
                .toList();
        assertEquals(1, notifications.size());
        AssignmentCompletionNotificationEvent event = notifications.get(0);
        assertEquals(74L, event.conversationId());
        assertEquals(801L, event.turnId());
        assertEquals(700L, event.sessionId());
        assertEquals("user_1", event.clerkUserId());
        assertEquals("Biology report", event.title());
    }

    private VerlaTurnOrchestrator assignmentChatOrchestrator(
            FakeSessionRepository sessionRepository,
            FakeTurnRepository turnRepository,
            FakeMessageRepository messageRepository,
            FakeArtifactEditProposalRepository proposalRepository,
            ObjectMapper objectMapper) {
        return new VerlaTurnOrchestrator(
                null,
                new FakeConversationRepository(),
                turnRepository,
                sessionRepository,
                messageRepository,
                new NoopAttachmentRepository(),
                new NoopArtifactRepository(),
                proposalRepository,
                new TurnStateMachine(),
                new SessionStateMachine(),
                null,
                objectMapper,
                new NoopQuotaService(),
                Mockito.mock(EntitlementService.class),
                null,
                event -> {},
                mockAnalyticsService());
    }

    /** Seeds a RUNNING assignment-chat session(700)/turn(801) on conversation 74. */
    private void seedAssignmentChatTurn(
            FakeSessionRepository sessionRepository, FakeTurnRepository turnRepository) {
        sessionRepository.session = VerlaSession.builder()
                .id(700L)
                .conversationId(74L)
                .turnId(801L)
                .status(SessionStatus.RUNNING.name())
                .kind(VerlaSessionKind.ASSIGNMENT_CHAT.name())
                .build();
        turnRepository.turn = VerlaTurn.builder()
                .id(801L)
                .conversationId(74L)
                .status(TurnStatus.RUNNING_AGENT.name())
                .build();
    }

    private static Map<String, Object> onlyAssistantBlocks(
            FakeMessageRepository messageRepository, ObjectMapper objectMapper) throws Exception {
        VerlaMessage assistant = messageRepository.savedMessages.stream()
                .filter(message -> "assistant".equals(message.getRole()))
                .findFirst()
                .orElseThrow();
        return objectMapper.readValue(assistant.getBlocksJson(), Map.class);
    }

    private static final class FakeSessionRepository implements VerlaSessionRepository {
        VerlaSession session;
        VerlaSession saved;
        List<VerlaSession> sessionsByTurn = List.of();

        @Override
        public VerlaSession save(VerlaSession session) {
            if (session.getId() == null) {
                session.setId(1001L);
            }
            this.saved = session;
            this.session = session;
            return session;
        }

        @Override
        public VerlaSession findById(Long id) {
            return session;
        }

        @Override
        public VerlaSession findByIdForUpdate(Long id) {
            return session;
        }

        @Override
        public List<VerlaSession> findByTurn(Long turnId) {
            if (!sessionsByTurn.isEmpty()) {
                return sessionsByTurn;
            }
            return session == null ? List.of() : List.of(session);
        }

        @Override
        public List<VerlaSession> findCompletedSiblings(Long turnId, Long excludeSessionId) {
            return List.of();
        }

        @Override
        public VerlaSession findByCorrelationId(String correlationId) {
            return null;
        }

        @Override
        public boolean bindQuotaLedger(Long sessionId, Long ledgerId, Long amount) {
            return true;
        }

        @Override
        public int countActiveAssignmentRuns() {
            return 0;
        }

        @Override
        public int countActiveCapabilityRuns(String action) {
            return 0;
        }

        @Override
        public List<VerlaSession> findByIds(List<Long> sessionIds) {
            return List.of();
        }

        @Override
        public Map<Long, List<VerlaSession>> findByTurnIds(List<Long> turnIds) {
            return Map.of();
        }
    }

    private static AnalyticsService mockAnalyticsService() {
        return Mockito.mock(AnalyticsService.class);
    }

    private static EntitlementService mockEntitlementService() {
        return Mockito.mock(EntitlementService.class);
    }

    private static final class FakeTurnRepository implements VerlaTurnRepository {
        VerlaTurn turn;
        VerlaTurn saved;
        List<VerlaTurn> savedTurns = new ArrayList<>();
        long nextId = 100L;

        @Override
        public VerlaTurn save(VerlaTurn turn) {
            if (turn.getId() == null) {
                turn.setId(nextId++);
            }
            this.saved = turn;
            this.savedTurns.add(turn);
            this.turn = turn;
            return turn;
        }

        @Override
        public VerlaTurn findById(Long id) {
            return turn;
        }

        @Override
        public VerlaTurn findByIdForUpdate(Long id) {
            return turn;
        }

        @Override
        public List<VerlaTurn> findRecentByConversation(Long conversationId, int limit) {
            if (turn != null && turn.getConversationId().equals(conversationId)) {
                return List.of(turn);
            }
            return List.of();
        }

        @Override
        public List<VerlaTurn> findByIds(List<Long> turnIds) {
            return List.of();
        }

        @Override
        public Map<Long, List<VerlaTurn>> findRecentByConversationIds(List<Long> conversationIds) {
            return Map.of();
        }
    }

    private static final class FakeMessageRepository implements VerlaMessageRepository {
        VerlaMessage saved;
        VerlaMessage existingClarifySubmission;
        VerlaMessage existingTurnFinalize;
        List<VerlaMessage> savedMessages = new ArrayList<>();
        long nextId = 200L;

        @Override
        public VerlaMessage save(VerlaMessage message) {
            if (message.getId() == null) {
                message.setId(nextId++);
            }
            this.saved = message;
            for (int i = 0; i < savedMessages.size(); i++) {
                if (message.getId().equals(savedMessages.get(i).getId())) {
                    savedMessages.set(i, message);
                    return message;
                }
            }
            savedMessages.add(message);
            return message;
        }

        @Override
        public VerlaMessage findById(Long id) {
            if (saved != null && id.equals(saved.getId())) {
                return saved;
            }
            return savedMessages.stream()
                    .filter(message -> id.equals(message.getId()))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public VerlaMessage findAssignmentFirstSubmit(Long conversationId, String submitId) {
            return savedMessages.stream()
                    .filter(message -> conversationId.equals(message.getConversationId())
                            && message.getMetaJson() != null && message.getMetaJson().contains(submitId))
                    .findFirst().orElse(null);
        }

        @Override
        public List<VerlaMessage> findByCursor(Long conversationId, Long cursor, int limit) {
            return List.of();
        }

        @Override
        public List<VerlaMessage> findFileChatByCursor(Long conversationId, String objectId, Long cursor, int limit) {
            return List.of();
        }

        @Override
        public List<VerlaMessage> findAssignmentChatByCursor(Long conversationId, Long cursor, int limit) {
            return List.of();
        }

        @Override
        public VerlaMessage findByTurnRoleScene(Long turnId, String role, String scene) {
            return savedMessages.stream()
                    .filter(message -> turnId.equals(message.getTurnId()))
                    .filter(message -> role.equals(message.getRole()))
                    .filter(message -> scene.equals(message.getScene()))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public VerlaMessage findUserClarifyByTurnAndFormIdForUpdate(Long turnId, String formId) {
            return existingClarifySubmission;
        }

        @Override
        public VerlaMessage findUserFinalizeByTurnForUpdate(Long turnId) {
            return existingTurnFinalize;
        }
    }

    private static final class NoopArtifactRepository
            implements com.studyagent.service.domain.verla.repo.VerlaArtifactRepository {
        @Override
        public com.studyagent.service.domain.verla.VerlaArtifact findById(Long id) {
            return null;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaArtifact findByUid(String artifactUid) {
            return null;
        }

        @Override
        public List<com.studyagent.service.domain.verla.VerlaArtifact> findByConversation(Long conversationId) {
            return List.of();
        }

        @Override
        public List<com.studyagent.service.domain.verla.VerlaArtifact> findBySession(Long sessionId) {
            return List.of();
        }

        @Override
        public List<com.studyagent.service.domain.verla.VerlaArtifact> findByUids(List<String> artifactUids) {
            return List.of();
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaArtifact upsertByUid(
                com.studyagent.service.domain.verla.VerlaArtifact artifact) {
            return artifact;
        }
    }

    private static final class FakeArtifactEditProposalRepository
            implements VerlaArtifactEditProposalRepository {
        VerlaArtifactEditProposal proposal;

        @Override
        public VerlaArtifactEditProposal upsertByProposalId(VerlaArtifactEditProposal proposal) {
            this.proposal = proposal;
            return proposal;
        }

        @Override
        public VerlaArtifactEditProposal findByProposalId(String proposalId) {
            if (proposal != null && proposalId.equals(proposal.getProposalId())) {
                return proposal;
            }
            return null;
        }

        @Override
        public List<VerlaArtifactEditProposal> findActiveByConversation(Long conversationId) {
            return proposal == null ? List.of() : List.of(proposal);
        }

        @Override
        public VerlaArtifactEditProposal findLatestByTurnId(Long turnId) {
            if (proposal != null && turnId.equals(proposal.getTurnId())) {
                return proposal;
            }
            return null;
        }

        @Override
        public int markState(String proposalId, String newState) {
            return 0;
        }

        @Override
        public int supersedeActiveExcept(Long conversationId, String keepProposalId) {
            return 0;
        }
    }

    private static final class FakeConversationRepository implements VerlaConversationRepository {
        VerlaConversation conversation;
        Long incrementedConversationId;
        int incrementVersionCount;

        @Override
        public VerlaConversation save(VerlaConversation conversation) {
            this.conversation = conversation;
            return conversation;
        }

        @Override
        public VerlaConversation findById(Long id) {
            if (conversation != null && conversation.getId().equals(id)) {
                return conversation;
            }
            return null;
        }

        @Override
        public List<VerlaConversation> findByUserFilteredPaged(
                String userId, String segmentQueryKey, String conversationStatusDb, int page, int size) {
            return List.of();
        }

        @Override
        public long countByUserFiltered(String userId, String segmentQueryKey, String conversationStatusDb) {
            return 0;
        }

        @Override
        public int touchOnNewTurn(Long id, Long turnId) {
            return 0;
        }

        @Override
        public int incrementVersion(Long id) {
            this.incrementedConversationId = id;
            this.incrementVersionCount += 1;
            return 1;
        }

        @Override
        public int updateTitle(Long id, String title) {
            return 0;
        }
    }

    private static final class NoopAttachmentRepository implements com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository {
        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment save(com.studyagent.service.domain.verla.VerlaAttachment attachment) {
            return attachment;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment findById(Long id) {
            return null;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment findByObjectId(String objectId) {
            return null;
        }

        @Override
        public java.util.List<com.studyagent.service.domain.verla.VerlaAttachment> findByObjectIds(java.util.List<String> objectIds) {
            return java.util.List.of();
        }

        @Override
        public java.util.List<com.studyagent.service.domain.verla.VerlaAttachment> listByConversation(Long conversationId, int limit) {
            return java.util.List.of();
        }

        @Override
        public java.util.List<com.studyagent.service.domain.verla.VerlaAttachment> listByTurn(Long turnId) {
            return java.util.List.of();
        }

        @Override
        public long countActiveUserUploadsForConversation(Long conversationId, java.time.LocalDateTime pendingCutoff) {
            return 0;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment softDeleteUserUpload(String clerkUserId, String objectId) {
            return null;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment updateParseProgress(com.studyagent.service.domain.verla.VerlaAttachment patch) {
            return patch;
        }

        @Override
        public com.studyagent.service.domain.verla.VerlaAttachment updateByObjectIdSelective(com.studyagent.service.domain.verla.VerlaAttachment patch) {
            return patch;
        }

        @Override
        public int markStaleUploadedAgentOutputsFailed(LocalDateTime cutoff, int batchSize, String reason) {
            return 0;
        }
    }

    private static final class NoopQuotaService implements VerlaQuotaService {
        @Override
        public VerlaQuotaConsumeResult consumeForAssignmentRun(VerlaQuotaContext ctx) {
            return null;
        }

        @Override
        public VerlaQuotaConsumeResult consumeForDetection(VerlaQuotaContext ctx, String text) {
            return null;
        }

        @Override
        public VerlaQuotaConsumeResult consumeForHumanizer(VerlaQuotaContext ctx, String text) {
            return null;
        }

        @Override
        public void refundBySessionId(Long sessionId, String reason) {
        }

        @Override
        public boolean isQuotaExempt(String clerkUserId) {
            return false;
        }

        @Override
        public boolean isCommercialExempt(String clerkUserId) {
            return false;
        }

        @Override
        public com.studyagent.service.application.verla.quota.NoteInfographicReservation reserveForNoteInfographic(VerlaQuotaContext ctx) {
            return com.studyagent.service.application.verla.quota.NoteInfographicReservation.exempt();
        }

        @Override
        public com.studyagent.service.application.verla.quota.NoteInfographicReservation reserveForNoteInfographic(VerlaQuotaContext ctx, boolean throwIfInsufficient) {
            return com.studyagent.service.application.verla.quota.NoteInfographicReservation.exempt();
        }

        @Override
        public void assertSufficientForAssignmentRun(String clerkUserId, Long turnId) {
        }

        @Override
        public void inheritAssignmentQuotaLedger(Long targetSessionId, Long turnId) {
        }

        @Override
        public Long recordSimulationUsage(String clerkUserId, Long sessionId, String title) {
            return null;
        }
    }

    private static final class FakeMqOutboxRepository implements MqOutboxRepository {
        MqOutbox saved;
        List<MqOutbox> savedMessages = new ArrayList<>();

        @Override
        public MqOutbox save(MqOutbox mqOutbox) {
            this.saved = mqOutbox;
            this.savedMessages.add(mqOutbox);
            return mqOutbox;
        }

        MqOutbox findSavedByAction(String action) {
            return savedMessages.stream()
                    .filter(message -> action.equals(message.getAction()))
                    .findFirst()
                    .orElse(null);
        }

        @Override
        public MqOutbox findById(Long id) {
            return saved;
        }

        @Override
        public MqOutbox findByEventId(String eventId) {
            return saved;
        }

        @Override
        public List<MqOutbox> findPendingMessages(int limit, LocalDateTime currentTime) {
            return saved == null ? List.of() : List.of(saved);
        }

        @Override
        public List<MqOutbox> claimPendingMessages(
                int limit,
                String workerId,
                LocalDateTime currentTime,
                LocalDateTime leaseUntil) {
            return findPendingMessages(limit, currentTime);
        }

        @Override
        public MqOutbox claimMessage(
                Long id,
                String workerId,
                LocalDateTime currentTime,
                LocalDateTime leaseUntil) {
            return saved != null && saved.getId() != null && saved.getId().equals(id) ? saved : null;
        }

        @Override
        public void markAsSent(Long id) {
        }

        @Override
        public void markAsSent(Long id, String workerId) {
        }

        @Override
        public void markForRetry(Long id, String errorMessage, LocalDateTime nextRetryAt) {
        }

        @Override
        public void markForRetry(Long id, String workerId, String errorMessage, LocalDateTime nextRetryAt) {
        }

        @Override
        public void markAsFailed(Long id, String errorMessage) {
        }

        @Override
        public void markAsFailed(Long id, String workerId, String errorMessage) {
        }

        @Override
        public void releaseClaim(Long id, String workerId) {
        }

        @Override
        public int countDeferredAssignmentRunAhead(Long id, LocalDateTime createdAt) {
            return 0;
        }

        @Override
        public int countDeferredCapabilityRunAhead(Long id, String action, LocalDateTime createdAt) {
            return 0;
        }

        @Override
        public Integer findLatestStatusBySessionIdAndActions(Long sessionId, List<String> actions) {
            return null;
        }
    }
}
