package com.studyagent.service.application.verla;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.enums.VerlaAgentEventType;
import com.studyagent.service.domain.verla.VerlaClarifyForm;
import com.studyagent.service.domain.verla.VerlaConversation;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.VerlaSession;
import com.studyagent.service.domain.verla.VerlaTurn;
import com.studyagent.service.domain.verla.repo.VerlaClarifyFormRepository;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import com.studyagent.service.domain.verla.repo.VerlaSessionRepository;
import com.studyagent.service.domain.verla.repo.VerlaTurnRepository;
import com.studyagent.service.domain.verla.state.IntentLifecycle;
import com.studyagent.service.domain.verla.state.SessionStatus;
import com.studyagent.service.domain.verla.state.TurnStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class VerlaConversationDashboardStatusServiceTest {

    private FakeTurnRepository turnRepository;
    private FakeSessionRepository sessionRepository;
    private FakeClarifyFormRepository clarifyFormRepository;
    private FakeEventInboxRepository eventInboxRepository;
    private VerlaConversationDashboardStatusService service;

    @BeforeEach
    void setUp() {
        turnRepository = new FakeTurnRepository();
        sessionRepository = new FakeSessionRepository();
        clarifyFormRepository = new FakeClarifyFormRepository();
        eventInboxRepository = new FakeEventInboxRepository();
        service = new VerlaConversationDashboardStatusService(
                turnRepository,
                sessionRepository,
                clarifyFormRepository,
                eventInboxRepository,
                new ObjectMapper());
    }

    @Test
    void resolve_returnsNeedsChoiceForUnconfirmedIntent() {
        VerlaConversation conversation = conversation(1L, null)
                .intentLifecycle(IntentLifecycle.AWAITING_USER_CONFIRMATION.getDbValue())
                .build();

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_NEEDS_CHOICE,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsNeedsChoiceForAwaitingClarifyTurn() {
        VerlaConversation conversation = conversation(2L, 20L).build();
        turnRepository.byId.put(20L, turn(20L, 2L, TurnStatus.AWAITING_CLARIFY, null));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_NEEDS_CHOICE,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsProgressingForRunningSession() {
        VerlaConversation conversation = conversation(3L, 30L).build();
        turnRepository.byId.put(30L, turn(30L, 3L, TurnStatus.RUNNING_AGENT, 300L));
        sessionRepository.byId.put(300L, session(300L, 30L, SessionStatus.RUNNING));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_PROGRESSING,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsCompletedForCompletedTurn() {
        VerlaConversation conversation = conversation(4L, 40L).build();
        turnRepository.byId.put(40L, turn(40L, 4L, TurnStatus.COMPLETED, 400L));
        sessionRepository.byId.put(400L, session(400L, 40L, SessionStatus.SUCCEEDED));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsFailedWhenActiveSessionFailed() {
        VerlaConversation conversation = conversation(5L, 50L).build();
        turnRepository.byId.put(50L, turn(50L, 5L, TurnStatus.RUNNING_AGENT, 500L));
        sessionRepository.byId.put(500L, session(500L, 50L, SessionStatus.FAILED));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_FAILED,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsCompletedOnlyForFinalFlowCompletedEvent() {
        VerlaConversation conversation = conversation(8L, 80L).build();
        turnRepository.byId.put(80L, turn(80L, 8L, TurnStatus.RUNNING_AGENT, 800L));
        sessionRepository.byId.put(800L, session(800L, 80L, SessionStatus.RUNNING));
        eventInboxRepository.add(8L, event(
                1L,
                8L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED,
                "{}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_doesNotTreatIntermediateCompletedEventAsFinalCompleted() {
        VerlaConversation conversation = conversation(9L, 90L).build();
        turnRepository.byId.put(90L, turn(90L, 9L, TurnStatus.RUNNING_AGENT, 900L));
        sessionRepository.byId.put(900L, session(900L, 90L, SessionStatus.SUCCEEDED));
        eventInboxRepository.add(9L, event(
                1L,
                9L,
                VerlaAgentEventType.ASSIGNMENT_INIT_COMPLETED,
                "{\"payload\":{\"ready\":false,\"isReadyForGeneration\":false}}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_PROGRESSING,
                service.resolve(conversation));
    }

    @Test
    void resolve_doesNotTreatSucceededSessionWithoutFinalTurnOrEventAsCompleted() {
        VerlaConversation conversation = conversation(12L, 120L).build();
        turnRepository.byId.put(120L, turn(120L, 12L, TurnStatus.RUNNING_AGENT, 1200L));
        sessionRepository.byId.put(1200L, session(1200L, 120L, SessionStatus.SUCCEEDED));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_PROGRESSING,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsNeedsChoiceForReadyIntermediateEvent() {
        VerlaConversation conversation = conversation(10L, 100L).build();
        turnRepository.byId.put(100L, turn(100L, 10L, TurnStatus.RUNNING_AGENT, 1000L));
        sessionRepository.byId.put(1000L, session(1000L, 100L, SessionStatus.SUCCEEDED));
        eventInboxRepository.add(10L, event(
                1L,
                10L,
                VerlaAgentEventType.ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED,
                "{\"payload\":{\"ready\":true}}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_NEEDS_CHOICE,
                service.resolve(conversation));
    }

    @Test
    void resolve_usesLatestEffectiveEventOverOlderClarifyFormReady() {
        VerlaConversation conversation = conversation(11L, 110L).build();
        turnRepository.byId.put(110L, turn(110L, 11L, TurnStatus.RUNNING_AGENT, 1100L));
        sessionRepository.byId.put(1100L, session(1100L, 110L, SessionStatus.RUNNING));
        eventInboxRepository.add(11L, event(
                1L,
                11L,
                VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY,
                "{}"));
        eventInboxRepository.add(11L, event(
                2L,
                11L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED,
                "{}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_PROGRESSING,
                service.resolve(conversation));
    }

    @Test
    void resolve_ignoresFileChatFailureForConversationDashboardStatus() {
        VerlaConversation conversation = conversation(13L, 131L).build();
        VerlaTurn assignmentTurn = VerlaTurn.builder()
                .id(130L)
                .conversationId(13L)
                .status(TurnStatus.COMPLETED.name())
                .activeSessionId(1300L)
                .resolvedIntent("ASSIGNMENT")
                .build();
        VerlaTurn fileChatTurn = VerlaTurn.builder()
                .id(131L)
                .conversationId(13L)
                .status(TurnStatus.FAILED.name())
                .activeSessionId(1310L)
                .resolvedIntent("FILE_CHAT")
                .build();
        turnRepository.byId.put(130L, assignmentTurn);
        turnRepository.byId.put(131L, fileChatTurn);
        turnRepository.byConversation.put(13L, List.of(fileChatTurn, assignmentTurn));
        sessionRepository.byId.put(1300L, session(1300L, 130L, SessionStatus.SUCCEEDED));
        sessionRepository.byId.put(1310L, session(1310L, 131L, SessionStatus.FAILED));
        eventInboxRepository.add(13L, event(
                2L,
                13L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED,
                "{}"));
        eventInboxRepository.add(13L, event(
                3L,
                13L,
                VerlaAgentEventType.FILE_CHAT_FAILED,
                "{}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsCompletedWhenLatestTurnFinishedDespiteIntermediateAgentArtifactEvent() {
        VerlaConversation conversation = conversation(14L, 140L).build();
        turnRepository.byId.put(140L, turn(140L, 14L, TurnStatus.COMPLETED, 1400L));
        sessionRepository.byId.put(1400L, session(1400L, 140L, SessionStatus.SUCCEEDED));
        eventInboxRepository.add(14L, event(
                2L,
                14L,
                VerlaAgentEventType.AGENT_ARTIFACT_UPDATED,
                "{}"));
        eventInboxRepository.add(14L, event(
                1L,
                14L,
                VerlaAgentEventType.AGENT_COMPLETED,
                "{}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_returnsProgressingWhenLatestTurnStillRunningDespiteOlderCompletedEvent() {
        VerlaConversation conversation = conversation(15L, 150L).build();
        turnRepository.byId.put(150L, turn(150L, 15L, TurnStatus.RUNNING_AGENT, 1500L));
        sessionRepository.byId.put(1500L, session(1500L, 150L, SessionStatus.RUNNING));
        eventInboxRepository.add(15L, event(
                2L,
                15L,
                VerlaAgentEventType.AGENT_ARTIFACT_UPDATED,
                "{}"));
        eventInboxRepository.add(15L, event(
                1L,
                15L,
                VerlaAgentEventType.AGENT_COMPLETED,
                "{}"));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_PROGRESSING,
                service.resolve(conversation));
    }

    @Test
    void resolveAll_returnsStatusesByConversationId() {
        VerlaConversation completed = conversation(6L, 60L).build();
        VerlaConversation needsChoice = conversation(7L, 70L).build();
        turnRepository.byId.put(60L, turn(60L, 6L, TurnStatus.COMPLETED, null));
        turnRepository.byId.put(70L, turn(70L, 7L, TurnStatus.AWAITING_CLARIFY, null));

        Map<Long, String> result = service.resolveAll(List.of(completed, needsChoice));

        assertEquals(VerlaConversationDashboardStatusService.STATUS_COMPLETED, result.get(6L));
        assertEquals(VerlaConversationDashboardStatusService.STATUS_NEEDS_CHOICE, result.get(7L));
    }

    @Test
    void resolve_noteConversationIsCompletedOnceAnySessionSucceeded() {
        // 笔记的 verla_turns 永远是 CREATED（NoteEventHandler 刻意不推进 turn 状态机），
        // 所以状态只能看 session —— 线上 vc_rtkD0 显示「进行中」就是这个原因。
        VerlaConversation conversation = conversation(50L, 500L)
                .primaryIntent("NOTE_MAKER")
                .build();
        VerlaTurn first = turn(500L, 50L, TurnStatus.CREATED, 5000L);
        turnRepository.byId.put(500L, first);
        turnRepository.byConversation.put(50L, List.of(first));
        sessionRepository.byId.put(5000L, session(5000L, 500L, SessionStatus.SUCCEEDED));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_noteConversationKeepsCompletedWhileFollowUpRuns() {
        // 首轮已完成：后续对话（哪怕正在跑）不该把卡片改回「进行中」
        VerlaConversation conversation = conversation(51L, 512L)
                .primaryIntent("NOTE_MAKER")
                .build();
        VerlaTurn first = turn(511L, 51L, TurnStatus.CREATED, 5110L);
        VerlaTurn followUp = turn(512L, 51L, TurnStatus.CREATED, 5120L);
        turnRepository.byId.put(511L, first);
        turnRepository.byId.put(512L, followUp);
        turnRepository.byConversation.put(51L, List.of(first, followUp));
        sessionRepository.byId.put(5110L, session(5110L, 511L, SessionStatus.SUCCEEDED));
        sessionRepository.byId.put(5120L, session(5120L, 512L, SessionStatus.RUNNING));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_COMPLETED,
                service.resolve(conversation));
    }

    @Test
    void resolve_noteConversationFailsWhenOnlyFailures() {
        VerlaConversation conversation = conversation(52L, 520L)
                .primaryIntent("NOTE_MAKER")
                .build();
        VerlaTurn first = turn(520L, 52L, TurnStatus.CREATED, 5200L);
        turnRepository.byId.put(520L, first);
        turnRepository.byConversation.put(52L, List.of(first));
        sessionRepository.byId.put(5200L, session(5200L, 520L, SessionStatus.FAILED));

        assertEquals(
                VerlaConversationDashboardStatusService.STATUS_FAILED,
                service.resolve(conversation));
    }

    private static VerlaConversation.VerlaConversationBuilder conversation(Long id, Long lastTurnId) {
        return VerlaConversation.builder()
                .id(id)
                .status("active")
                .intentLifecycle(IntentLifecycle.COMMITTED.getDbValue())
                .lastTurnId(lastTurnId);
    }

    private static VerlaTurn turn(Long id, Long conversationId, TurnStatus status, Long activeSessionId) {
        return VerlaTurn.builder()
                .id(id)
                .conversationId(conversationId)
                .status(status.name())
                .activeSessionId(activeSessionId)
                .build();
    }

    private static VerlaSession session(Long id, Long turnId, SessionStatus status) {
        return VerlaSession.builder()
                .id(id)
                .turnId(turnId)
                .status(status.name())
                .build();
    }

    private static VerlaEventInbox event(
            Long id,
            Long conversationId,
            VerlaAgentEventType eventType,
            String payloadJson) {
        return VerlaEventInbox.builder()
                .id(id)
                .conversationId(conversationId)
                .eventType(eventType.name())
                .payloadJson(payloadJson)
                .status(VerlaEventInbox.STATUS_PROCESSED)
                .build();
    }

    private static class FakeEventInboxRepository implements VerlaEventInboxRepository {
        @Override
        public long assignDelivery(Long cid, List<VerlaEventInbox> rows) { throw new UnsupportedOperationException(); }

        @Override
        public Long latestDelivery(Long cid) { throw new UnsupportedOperationException(); }

        @Override
        public List<VerlaEventInbox> findRecentDeliveries(Long cid, int limit) {
            throw new UnsupportedOperationException();
        }

        final Map<Long, List<VerlaEventInbox>> byConversation = new HashMap<>();

        void add(Long conversationId, VerlaEventInbox event) {
            byConversation.computeIfAbsent(conversationId, k -> new ArrayList<>()).add(event);
        }

        @Override
        public boolean tryInsert(VerlaEventInbox row) {
            add(row.getConversationId(), row);
            return true;
        }

        @Override
        public VerlaEventInbox findByMessageId(String messageId) {
            return null;
        }

        @Override
        public VerlaEventInbox findReady(Long sessionId, Long expectedSeq) {
            return null;
        }

        @Override
        public int markProcessed(Long id) {
            return 0;
        }

        @Override
        public int markSkipped(Long id, String reason) {
            return 0;
        }

        @Override
        public int markFailed(Long id, String reason) {
            return 0;
        }

        @Override
        public List<Long> findStuckSessions(int limit) {
            return List.of();
        }

        @Override
        public List<VerlaEventInbox> findReplayByConversation(Long conversationId, Long afterId, int limit) {
            return List.of();
        }

        @Override
        public List<VerlaEventInbox> findRecentProcessedByConversation(Long conversationId, int limit) {
            return byConversation.getOrDefault(conversationId, List.of()).stream()
                    .filter(event -> VerlaEventInbox.STATUS_PROCESSED.equals(event.getStatus()))
                    .sorted((a, b) -> Long.compare(b.getId(), a.getId()))
                    .limit(limit)
                    .toList();
        }

        @Override
        public Map<Long, List<VerlaEventInbox>> findRecentProcessedByConversationIds(
                List<Long> conversationIds, int limitPerConversation) {
            Map<Long, List<VerlaEventInbox>> result = new LinkedHashMap<>();
            if (conversationIds == null) {
                return result;
            }
            for (Long conversationId : conversationIds) {
                result.put(conversationId, findRecentProcessedByConversation(conversationId, limitPerConversation));
            }
            return result;
        }

        @Override
        public VerlaEventInbox findLatestProcessedBySession(Long sessionId) {
            return null;
        }

        @Override
        public VerlaEventInbox findLatestProcessedByConversationAndEventTypes(
                Long conversationId, List<String> eventTypes) {
            return null;
        }
    }

    private static class FakeTurnRepository implements VerlaTurnRepository {
        final Map<Long, VerlaTurn> byId = new HashMap<>();
        final Map<Long, List<VerlaTurn>> byConversation = new HashMap<>();

        @Override
        public VerlaTurn save(VerlaTurn turn) {
            byId.put(turn.getId(), turn);
            return turn;
        }

        @Override
        public VerlaTurn findById(Long id) {
            return byId.get(id);
        }

        @Override
        public VerlaTurn findByIdForUpdate(Long id) {
            return byId.get(id);
        }

        @Override
        public List<VerlaTurn> findRecentByConversation(Long conversationId, int limit) {
            return byConversation.getOrDefault(conversationId, List.of()).stream()
                    .limit(limit)
                    .toList();
        }

        @Override
        public List<VerlaTurn> findByIds(List<Long> turnIds) {
            if (turnIds == null) {
                return List.of();
            }
            return turnIds.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
        }

        @Override
        public Map<Long, List<VerlaTurn>> findRecentByConversationIds(List<Long> conversationIds) {
            Map<Long, List<VerlaTurn>> result = new LinkedHashMap<>();
            if (conversationIds == null) {
                return result;
            }
            for (Long conversationId : conversationIds) {
                result.put(conversationId, findRecentByConversation(conversationId, 20));
            }
            return result;
        }
    }

    private static class FakeSessionRepository implements VerlaSessionRepository {
        final Map<Long, VerlaSession> byId = new HashMap<>();
        final Map<Long, List<VerlaSession>> byTurn = new HashMap<>();

        @Override
        public VerlaSession save(VerlaSession session) {
            byId.put(session.getId(), session);
            return session;
        }

        @Override
        public VerlaSession findById(Long id) {
            return byId.get(id);
        }

        @Override
        public VerlaSession findByIdForUpdate(Long id) {
            return byId.get(id);
        }

        @Override
        public List<VerlaSession> findByTurn(Long turnId) {
            return byTurn.getOrDefault(turnId, List.of());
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
            if (sessionIds == null) {
                return List.of();
            }
            return sessionIds.stream().map(byId::get).filter(java.util.Objects::nonNull).toList();
        }

        @Override
        public Map<Long, List<VerlaSession>> findByTurnIds(List<Long> turnIds) {
            Map<Long, List<VerlaSession>> result = new LinkedHashMap<>();
            if (turnIds == null) {
                return result;
            }
            for (Long turnId : turnIds) {
                result.put(turnId, findByTurn(turnId));
            }
            return result;
        }
    }

    private static class FakeClarifyFormRepository implements VerlaClarifyFormRepository {
        final Map<Long, List<VerlaClarifyForm>> openByConversation = new HashMap<>();

        @Override
        public VerlaClarifyForm upsertByFormId(VerlaClarifyForm form) {
            return form;
        }

        @Override
        public VerlaClarifyForm findByFormId(String formId) {
            return null;
        }

        @Override
        public VerlaClarifyForm findById(Long id) {
            return null;
        }

        @Override
        public List<VerlaClarifyForm> findOpenByConversation(Long conversationId) {
            return new ArrayList<>(openByConversation.getOrDefault(conversationId, List.of()));
        }

        @Override
        public Map<Long, List<VerlaClarifyForm>> findOpenByConversationIds(List<Long> conversationIds) {
            Map<Long, List<VerlaClarifyForm>> result = new LinkedHashMap<>();
            if (conversationIds == null) {
                return result;
            }
            for (Long conversationId : conversationIds) {
                result.put(conversationId, findOpenByConversation(conversationId));
            }
            return result;
        }

        @Override
        public int markSubmitted(String formId, Long submittedResponseId) {
            return 0;
        }

        @Override
        public int markStatus(String formId, String newStatus) {
            return 0;
        }
    }
}
