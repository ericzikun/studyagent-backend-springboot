package com.studyagent.service.application.verla;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.enums.VerlaAgentEventType;
import com.studyagent.service.application.verla.dto.AssignmentRuntimeSnapshotView;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.mq.MqOutboxRepository;
import com.studyagent.service.domain.verla.VerlaArtifact;
import com.studyagent.service.domain.verla.VerlaArtifactEditProposal;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.VerlaWorkforceTaskOutput;
import com.studyagent.service.domain.verla.repo.VerlaArtifactEditProposalRepository;
import com.studyagent.service.domain.verla.repo.VerlaArtifactRepository;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import com.studyagent.service.domain.verla.WorkforceTaskProgressSnapshot;
import com.studyagent.service.domain.verla.VerlaWorkforceTask;
import com.studyagent.service.domain.verla.repo.VerlaWorkforceTaskOutputRepository;
import com.studyagent.service.domain.verla.repo.VerlaWorkforceTaskRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class AssignmentRuntimeSnapshotServiceTest {

    private FakeMessageRepository messageRepository;
    private FakeArtifactRepository artifactRepository;
    private FakeArtifactEditProposalRepository editProposalRepository;
    private FakeEventInboxRepository eventInboxRepository;
    private FakeWorkforceTaskOutputRepository taskOutputRepository;
    private FakeWorkforceTaskRepository workforceTaskRepository;
    private FakeMqOutboxRepository mqOutboxRepository;
    private AssignmentRuntimeSnapshotService service;

    @BeforeEach
    void setUp() {
        messageRepository = new FakeMessageRepository();
        artifactRepository = new FakeArtifactRepository();
        editProposalRepository = new FakeArtifactEditProposalRepository();
        eventInboxRepository = new FakeEventInboxRepository();
        taskOutputRepository = new FakeWorkforceTaskOutputRepository();
        workforceTaskRepository = new FakeWorkforceTaskRepository();
        mqOutboxRepository = new FakeMqOutboxRepository();
        AssignmentRuntimeProgressEstimator progressEstimator =
                new AssignmentRuntimeProgressEstimator(
                        new ObjectMapper(),
                        eventInboxRepository,
                        workforceTaskRepository);
        service = new AssignmentRuntimeSnapshotService(
                messageRepository,
                artifactRepository,
                eventInboxRepository,
                progressEstimator,
                workforceTaskRepository,
                taskOutputRepository,
                editProposalRepository,
                mqOutboxRepository,
                new ObjectMapper());
    }

    @Test
    void resumeCursorUsesDeliveryOrderWhenPrimaryKeysAreReversed() {
        var last = event(100L, 42L, VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY, "{}");
        last.setDeliverySeq(103L);
        var first = event(101L, 42L, VerlaAgentEventType.ASSIGNMENT_INIT_COMPLETED, "{}");
        first.setDeliverySeq(102L);
        eventInboxRepository.add(42L, first);
        eventInboxRepository.add(42L, last);
        assertEquals(103L, service.getSnapshot(42L).resumeAfterEventId());
    }

    @Test
    void getSnapshot_returnsSingleFormReadyStateAndChronologicalMessages() {
        messageRepository.messagesByConversation.put(42L, List.of(
                message(20L, 42L, "assistant", "need details"),
                message(10L, 42L, "user", "history essay")));
        eventInboxRepository.add(42L, event(
                1200L,
                42L,
                VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY,
                "{\"payload\":{\"formId\":\"form_1\",\"requirementForm\":{\"subject\":\"History\",\"rubric\":\"hidden\"},\"appendAsk\":{\"questions\":[{\"id\":\"q1\",\"prompt\":\"Use sources?\"}]}}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(42L);

        assertEquals(42L, snapshot.conversationId());
        assertEquals(1200L, snapshot.resumeAfterEventId());
        assertEquals(VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY.name(), snapshot.stateEventType());
        assertEquals(List.of(10L, 20L), snapshot.payload().messages().stream().map(VerlaMessage::getId).toList());
        assertEquals("form_1", snapshot.payload().stateEventPayload().get("formId"));
        assertEquals(
                Map.of("subject", "History"),
                snapshot.payload().stateEventPayload().get("requirementForm"));
    }

    @Test
    void getSnapshot_returnsStateEventPayloadForDeepUnderstandingCompleted() {
        eventInboxRepository.add(84L, event(
                1367L,
                84L,
                VerlaAgentEventType.ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED,
                """
                        {"payload":{
                          "ready":true,
                          "summary":"[Mock] Deep understanding ready",
                          "nextActions":["deep_understanding","generation"],
                          "userUnderstood":false,
                          "mockAutoPreview":true,
                          "isReadyForGeneration":false,
                          "requirementForm":{}
                        }}
                        """));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(84L);

        assertEquals(1367L, snapshot.resumeAfterEventId());
        assertEquals(VerlaAgentEventType.ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED.name(),
                snapshot.stateEventType());
        assertEquals(true, snapshot.payload().stateEventPayload().get("ready"));
        assertEquals(false, snapshot.payload().stateEventPayload().get("isReadyForGeneration"));
        assertEquals("[Mock] Deep understanding ready",
                snapshot.payload().stateEventPayload().get("summary"));
    }

    @Test
    void getSnapshot_rewritesStaleDispatchQueuedWhenOutboxAlreadySent() {
        eventInboxRepository.add(91L, event(
                1600L,
                91L,
                501L,
                VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCH_QUEUED,
                "{\"payload\":{\"queuePosition\":2,\"maxConcurrency\":2,\"activeCount\":3,\"reason\":\"dispatch_gate\"}}"));
        mqOutboxRepository.statusBySession.put(501L, MqOutbox.STATUS_SENT);

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(91L);

        assertEquals(VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED.name(), snapshot.stateEventType());
        assertEquals("Starting assignment workflow", snapshot.payload().stateEventPayload().get("label"));
        assertEquals("Starting assignment workflow", snapshot.payload().progress().get("label"));
        assertNull(snapshot.payload().progress().get("queuePosition"));
    }

    @Test
    void getSnapshot_preservesClarifyCompletedAsStateEventType() {
        eventInboxRepository.add(86L, event(
                1500L,
                86L,
                VerlaAgentEventType.ASSIGNMENT_CLARIFY_STARTED,
                "{\"payload\":{\"summary\":\"started\"}}"));
        eventInboxRepository.add(86L, event(
                1501L,
                86L,
                VerlaAgentEventType.ASSIGNMENT_CLARIFY_COMPLETED,
                """
                        {"payload":{
                          "summary":"[Mock] Assignment requirements finalized",
                          "isReadyForGeneration":true,
                          "appendAskAnswers":[]
                        }}
                        """));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(86L);

        assertEquals(1501L, snapshot.resumeAfterEventId());
        assertEquals(VerlaAgentEventType.ASSIGNMENT_CLARIFY_COMPLETED.name(),
                snapshot.stateEventType());
        assertEquals(true, snapshot.payload().stateEventPayload().get("isReadyForGeneration"));
        assertEquals("[Mock] Assignment requirements finalized",
                snapshot.payload().stateEventPayload().get("summary"));
    }

    @Test
    void getSnapshot_ignoresNodeUpdatesForStateAndFoldsLatestAgentNodes() {
        eventInboxRepository.add(7L, event(
                100L,
                7L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"task-1\",\"taskName\":\"Research\",\"status\":\"running\",\"content\":\"Working\"}}}"));
        eventInboxRepository.add(7L, event(
                101L,
                7L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_FAILED,
                "{\"payload\":{\"error\":\"failed\"}}"));
        eventInboxRepository.add(7L, event(
                102L,
                7L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"task-1\",\"status\":\"failed\",\"content\":\"Task execution failed.\"}}}"));
        artifactRepository.artifactsByConversation.put(7L, List.of(
                VerlaArtifact.builder()
                        .id(1L)
                        .artifactUid("artifact_1")
                        .conversationId(7L)
                        .status("FAILED")
                        .build()));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(7L);

        assertEquals(102L, snapshot.resumeAfterEventId());
        assertEquals(VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_FAILED.name(), snapshot.stateEventType());
        assertEquals(1, snapshot.payload().agentNodes().size());
        Map<String, Object> node = snapshot.payload().agentNodes().get(0);
        assertEquals("task-1", node.get("id"));
        assertEquals("Research", node.get("taskName"));
        assertEquals("failed", node.get("status"));
        assertEquals("Task execution failed.", node.get("content"));
        assertEquals(1, snapshot.payload().artifacts().size());
    }

    @Test
    void getSnapshot_recoversStateEventOutsideRecentWindow() {
        long conversationId = 94L;
        eventInboxRepository.add(conversationId, event(
                1000L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED,
                "{\"payload\":{\"maxConcurrency\":2,\"activeCount\":1}}"));
        for (int i = 0; i < 105; i++) {
            eventInboxRepository.add(conversationId, event(
                    2000L + i,
                    conversationId,
                    VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                    "{\"payload\":{\"node\":{\"id\":\"task-1\",\"taskName\":\"Research\",\"status\":\"running\"}}}"));
        }

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(conversationId);

        assertEquals(2104L, snapshot.resumeAfterEventId());
        assertEquals(VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED.name(), snapshot.stateEventType());
        assertEquals(2, snapshot.payload().stateEventPayload().get("maxConcurrency"));
    }

    @Test
    void getSnapshot_prefersRunStateEventOverLateInitCompleted() {
        long conversationId = 96L;
        eventInboxRepository.add(conversationId, event(
                6000L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED,
                "{\"payload\":{\"maxConcurrency\":2}}"));
        eventInboxRepository.add(conversationId, event(
                6001L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED,
                "{\"payload\":{}}"));
        // Async init completion arriving after the run started must not override the run phase.
        eventInboxRepository.add(conversationId, event(
                6002L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_INIT_COMPLETED,
                "{\"payload\":{\"ready\":true}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(conversationId);

        assertEquals(
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED.name(),
                snapshot.stateEventType());
    }

    @Test
    void getSnapshot_prefersTerminalStateEventOverLateInitCompleted() {
        long conversationId = 97L;
        eventInboxRepository.add(conversationId, event(
                6100L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED,
                "{\"payload\":{\"summary\":\"done\"}}"));
        eventInboxRepository.add(conversationId, event(
                6101L,
                conversationId,
                VerlaAgentEventType.ASSIGNMENT_INIT_COMPLETED,
                "{\"payload\":{\"ready\":true}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(conversationId);

        assertEquals(
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED.name(),
                snapshot.stateEventType());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getSnapshot_restoresAllPlannedNodesAndAuthoritativeProgress() {
        long conversationId = 95L;
        long sessionId = 95L;
        eventInboxRepository.add(conversationId, event(
                5000L,
                conversationId,
                sessionId,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"task-1.3\",\"taskName\":\"Task 3\",\"status\":\"completed\"}}}"));
        eventInboxRepository.add(conversationId, event(
                5001L,
                conversationId,
                sessionId,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"task-1.4\",\"taskName\":\"Task 4\",\"status\":\"running\"}}}"));

        String planSteps = "["
                + "{\"id\":\"step-1-1\",\"title\":\"T1\",\"status\":\"completed\"},"
                + "{\"id\":\"step-1-2\",\"title\":\"T2\",\"status\":\"completed\"},"
                + "{\"id\":\"step-1-3\",\"title\":\"T3\",\"status\":\"completed\"},"
                + "{\"id\":\"step-1-4\",\"title\":\"T4\",\"status\":\"completed\"},"
                + "{\"id\":\"step-1-5\",\"title\":\"T5\",\"status\":\"completed\"},"
                + "{\"id\":\"step-1-6\",\"title\":\"T6\",\"status\":\"completed\"}]";
        workforceTaskRepository.tasksBySession.put(sessionId, List.of(
                VerlaWorkforceTask.builder()
                        .sessionId(sessionId)
                        .nodeId("assignment-plan")
                        .nodeKind("plan")
                        .taskName("Make plan")
                        .status("completed")
                        .planTaskCount(6)
                        .planStepsJson(planSteps)
                        .build(),
                workforceTask(sessionId, "task-1.1", "1.1", "completed"),
                workforceTask(sessionId, "task-1.2", "1.2", "completed"),
                workforceTask(sessionId, "task-1.3", "1.3", "completed"),
                workforceTask(sessionId, "task-1.4", "1.4", "running")));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(conversationId);

        List<Map<String, Object>> nodes = snapshot.payload().agentNodes();
        assertEquals(
                List.of("assignment-plan", "task-1.1", "task-1.2", "task-1.3", "task-1.4"),
                nodes.stream().map(node -> String.valueOf(node.get("id"))).toList());
        List<Map<String, Object>> steps =
                (List<Map<String, Object>>) nodes.get(0).get("steps");
        assertEquals("completed", steps.get(0).get("status"));
        assertEquals("running", steps.get(3).get("status"));
        assertEquals("pending", steps.get(4).get("status"));
        assertEquals(6, snapshot.payload().progress().get("totalTaskCount"));
        assertEquals(3, snapshot.payload().progress().get("completedTaskCount"));
        assertEquals(29.2,
                ((Number) snapshot.payload().progress().get("completePercent")).doubleValue(),
                0.001);
    }

    private static VerlaWorkforceTask workforceTask(
            long sessionId, String nodeId, String camelTaskId, String status) {
        return VerlaWorkforceTask.builder()
                .sessionId(sessionId)
                .nodeId(nodeId)
                .camelTaskId(camelTaskId)
                .nodeKind("task")
                .taskName(nodeId)
                .status(status)
                .build();
    }

    @SuppressWarnings("unchecked")
    @Test
    void getSnapshot_embedsPersistedNodeDetailsInAgentNodes() {
        eventInboxRepository.add(17L, event(
                300L,
                17L,
                88L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"task-1\",\"taskName\":\"Draft\",\"status\":\"completed\",\"content\":\"Card text\"}}}"));
        taskOutputRepository.outputsBySession.put(88L, List.of(
                VerlaWorkforceTaskOutput.builder()
                        .sessionId(88L)
                        .nodeId("task-1")
                        .resultText("Recovered detail transcript")
                        .detailItemsJson("[{\"type\":\"search\",\"detailed\":[{\"name\":\"Google Search\"}]}]")
                        .build()));
        workforceTaskRepository.tasksBySession.put(88L, List.of(
                VerlaWorkforceTask.builder()
                        .sessionId(88L)
                        .nodeId("task-1")
                        .processingTimeMs(12_345)
                        .build()));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(17L);

        Map<String, Object> node = snapshot.payload().agentNodes().get(0);
        assertEquals("Card text", node.get("content"));
        Map<String, Object> detailed = (Map<String, Object>) node.get("detailed");
        assertEquals("Recovered detail transcript", detailed.get("content"));
        assertEquals(12_345, detailed.get("durationMs"));
        List<Map<String, Object>> detailItems = (List<Map<String, Object>>) detailed.get("detailItems");
        assertEquals("search", detailItems.get(0).get("type"));
    }

    @Test
    void getSnapshot_computesProgressWhenLatestNodeEventOmitsExplicitEta() {
        LocalDateTime startedAt = LocalDateTime.now().minusSeconds(30);
        eventInboxRepository.add(90L, event(
                2000L,
                90L,
                90L,
                startedAt,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED,
                """
                        {"payload":{
                          "stage":"assignment_run",
                          "progress":{"label":"Planning assignment","estimatedRemainingSeconds":960}
                        }}
                        """));
        eventInboxRepository.add(90L, event(
                2001L,
                90L,
                90L,
                startedAt,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"assignment-plan\",\"title\":\"Make plan\",\"status\":\"RUNNING\"}}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(90L);

        assertEquals(2001L, snapshot.resumeAfterEventId());
        assertEquals("Make plan", snapshot.payload().progress().get("label"));
        assertNull(snapshot.payload().progress().get("estimatedRemainingSeconds"));
    }

    @Test
    void getSnapshot_normalizesEquivalentEtaPayloadFields() {
        workforceTaskRepository.snapshotBySession.put(91L, new WorkforceTaskProgressSnapshot(3, 1, 1, null, null));
        eventInboxRepository.add(91L, event(
                2100L,
                91L,
                91L,
                null,
                VerlaAgentEventType.AGENT_PROGRESS,
                "{\"payload\":{\"label\":\"Drafting\",\"estRemainingTimeSeconds\":\"645\"}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(91L);

        assertEquals("Drafting", snapshot.payload().progress().get("label"));
        assertEquals(645, snapshot.payload().progress().get("estimatedRemainingSeconds"));
    }

    @Test
    void getSnapshot_clearsPositiveProgressEtaOnTerminalEvent() {
        eventInboxRepository.add(92L, event(
                2200L,
                92L,
                VerlaAgentEventType.AGENT_PROGRESS,
                "{\"payload\":{\"progress\":{\"label\":\"QA\",\"estimatedRemainingSeconds\":120}}}"));
        eventInboxRepository.add(92L, event(
                2201L,
                92L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED,
                "{\"payload\":{\"summary\":\"done\"}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(92L);

        assertEquals("Assignment ready", snapshot.payload().progress().get("label"));
        assertEquals(0, snapshot.payload().progress().get("estimatedRemainingSeconds"));
    }

    @Test
    void getSnapshot_computesProgressWhenEtaFieldsAreMissing() {
        eventInboxRepository.add(93L, event(
                2300L,
                93L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED,
                "{\"payload\":{\"stage\":\"assignment_run\"}}"));
        eventInboxRepository.add(93L, event(
                2301L,
                93L,
                VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED,
                "{\"payload\":{\"node\":{\"id\":\"assignment-plan\",\"title\":\"Make plan\",\"status\":\"RUNNING\"}}}"));

        AssignmentRuntimeSnapshotView snapshot = service.getSnapshot(93L);

        assertEquals("Make plan", snapshot.payload().progress().get("label"));
        assertNull(snapshot.payload().progress().get("estimatedRemainingSeconds"));
    }

    private static VerlaMessage message(Long id, Long conversationId, String role, String text) {
        return VerlaMessage.builder()
                .id(id)
                .conversationId(conversationId)
                .role(role)
                .textContent(text)
                .build();
    }

    private static VerlaEventInbox event(
            Long id,
            Long conversationId,
            VerlaAgentEventType eventType,
            String payloadJson) {
        return event(id, conversationId, null, null, eventType, payloadJson);
    }

    private static VerlaEventInbox event(
            Long id,
            Long conversationId,
            Long sessionId,
            VerlaAgentEventType eventType,
            String payloadJson) {
        return event(id, conversationId, sessionId, null, eventType, payloadJson);
    }

    private static VerlaEventInbox event(
            Long id,
            Long conversationId,
            Long sessionId,
            LocalDateTime receivedAt,
            VerlaAgentEventType eventType,
            String payloadJson) {
        return VerlaEventInbox.builder()
                .id(id)
                .deliverySeq(id)
                .conversationId(conversationId)
                .sessionId(sessionId)
                .eventType(eventType.name())
                .payloadJson(payloadJson)
                .receivedAt(receivedAt)
                .status(VerlaEventInbox.STATUS_PROCESSED)
                .build();
    }

    private static class FakeMessageRepository implements VerlaMessageRepository {
        private final Map<Long, List<VerlaMessage>> messagesByConversation = new HashMap<>();

        @Override
        public VerlaMessage save(VerlaMessage message) {
            return message;
        }

        @Override
        public VerlaMessage findById(Long id) {
            return null;
        }

        @Override
        public List<VerlaMessage> findByCursor(Long conversationId, Long cursor, int limit) {
            return messagesByConversation.getOrDefault(conversationId, List.of())
                    .stream()
                    .limit(limit)
                    .toList();
        }

        @Override
        public List<VerlaMessage> findFileChatByCursor(Long conversationId, String objectId, Long cursor, int limit) {
            return List.of();
        }
    }

    private static class FakeArtifactRepository implements VerlaArtifactRepository {
        private final Map<Long, List<VerlaArtifact>> artifactsByConversation = new HashMap<>();

        @Override
        public VerlaArtifact findById(Long id) {
            return null;
        }

        @Override
        public VerlaArtifact findByUid(String artifactUid) {
            return null;
        }

        @Override
        public List<VerlaArtifact> findByConversation(Long conversationId) {
            return artifactsByConversation.getOrDefault(conversationId, List.of());
        }

        @Override
        public List<VerlaArtifact> findBySession(Long sessionId) {
            return List.of();
        }

        @Override
        public List<VerlaArtifact> findByUids(List<String> artifactUids) {
            return List.of();
        }

        @Override
        public VerlaArtifact upsertByUid(VerlaArtifact artifact) {
            return artifact;
        }
    }

    private static class FakeArtifactEditProposalRepository implements VerlaArtifactEditProposalRepository {
        @Override
        public VerlaArtifactEditProposal upsertByProposalId(VerlaArtifactEditProposal proposal) {
            return proposal;
        }

        @Override
        public VerlaArtifactEditProposal findByProposalId(String proposalId) {
            return null;
        }

        @Override
        public List<VerlaArtifactEditProposal> findActiveByConversation(Long conversationId) {
            return List.of();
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

    private static class FakeEventInboxRepository implements VerlaEventInboxRepository {
        @Override
        public long assignDelivery(Long cid, List<VerlaEventInbox> rows) { throw new UnsupportedOperationException(); }

        @Override
        public Long latestDelivery(Long cid) { throw new UnsupportedOperationException(); }

        @Override
        public List<VerlaEventInbox> findRecentDeliveries(Long cid, int limit) {
            return eventsByConversation.getOrDefault(cid, List.of()).stream()
                    .sorted((a, b) -> Long.compare(b.getDeliverySeq(), a.getDeliverySeq()))
                    .limit(limit).toList();
        }

        private final Map<Long, List<VerlaEventInbox>> eventsByConversation = new HashMap<>();

        void add(Long conversationId, VerlaEventInbox event) {
            eventsByConversation.computeIfAbsent(conversationId, key -> new ArrayList<>()).add(event);
        }

        @Override
        public boolean tryInsert(VerlaEventInbox row) {
            return false;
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
            return eventsByConversation.getOrDefault(conversationId, List.of())
                    .stream()
                    .sorted((a, b) -> Long.compare(b.getId(), a.getId()))
                    .limit(limit)
                    .toList();
        }

        @Override
        public Map<Long, List<VerlaEventInbox>> findRecentProcessedByConversationIds(
                List<Long> conversationIds, int limitPerConversation) {
            return com.studyagent.service.application.verla.support.VerlaRepositoryTestDoubles
                    .batchRecentProcessedEvents(conversationIds, limitPerConversation,
                            id -> findRecentProcessedByConversation(id, limitPerConversation));
        }

        @Override
        public VerlaEventInbox findLatestProcessedBySession(Long sessionId) {
            return null;
        }

        @Override
        public VerlaEventInbox findLatestProcessedByConversationAndEventTypes(
                Long conversationId, List<String> eventTypes) {
            return eventsByConversation.getOrDefault(conversationId, List.of())
                    .stream()
                    .filter(event -> eventTypes.contains(event.getEventType()))
                    .max((a, b) -> Long.compare(a.getId(), b.getId()))
                    .orElse(null);
        }
    }

    private static class FakeWorkforceTaskRepository implements VerlaWorkforceTaskRepository {
        private final Map<Long, WorkforceTaskProgressSnapshot> snapshotBySession = new HashMap<>();
        private final Map<Long, List<VerlaWorkforceTask>> tasksBySession = new HashMap<>();

        @Override
        public Optional<VerlaWorkforceTask> findBySessionAndNode(Long sessionId, String nodeId) {
            return Optional.empty();
        }

        @Override
        public List<VerlaWorkforceTask> listBySession(Long sessionId) {
            return tasksBySession.getOrDefault(sessionId, List.of());
        }

        @Override
        public List<VerlaWorkforceTask> listByConversation(Long conversationId) {
            return List.of();
        }

        @Override
        public WorkforceTaskProgressSnapshot aggregateProgressBySession(Long sessionId) {
            return snapshotBySession.getOrDefault(sessionId, WorkforceTaskProgressSnapshot.empty());
        }

        @Override
        public VerlaWorkforceTask upsertBySessionNode(VerlaWorkforceTask patch) {
            return patch;
        }
    }

    private static class FakeWorkforceTaskOutputRepository implements VerlaWorkforceTaskOutputRepository {
        private final Map<Long, List<VerlaWorkforceTaskOutput>> outputsBySession = new HashMap<>();

        @Override
        public Optional<VerlaWorkforceTaskOutput> findBySessionAndNode(Long sessionId, String nodeId) {
            return outputsBySession.getOrDefault(sessionId, List.of())
                    .stream()
                    .filter(output -> nodeId.equals(output.getNodeId()))
                    .findFirst();
        }

        @Override
        public List<VerlaWorkforceTaskOutput> listBySession(Long sessionId) {
            return outputsBySession.getOrDefault(sessionId, List.of());
        }

        @Override
        public VerlaWorkforceTaskOutput upsertBySessionNode(VerlaWorkforceTaskOutput patch) {
            return patch;
        }
    }

    private static class FakeMqOutboxRepository implements MqOutboxRepository {
        private final Map<Long, Integer> statusBySession = new HashMap<>();

        @Override
        public MqOutbox save(MqOutbox mqOutbox) {
            return mqOutbox;
        }

        @Override
        public MqOutbox findById(Long id) {
            return null;
        }

        @Override
        public MqOutbox findByEventId(String eventId) {
            return null;
        }

        @Override
        public List<MqOutbox> findPendingMessages(int limit, LocalDateTime currentTime) {
            return List.of();
        }

        @Override
        public List<MqOutbox> claimPendingMessages(
                int limit, String workerId, LocalDateTime currentTime, LocalDateTime leaseUntil) {
            return List.of();
        }

        @Override
        public MqOutbox claimMessage(
                Long id, String workerId, LocalDateTime currentTime, LocalDateTime leaseUntil) {
            return null;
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
            return statusBySession.get(sessionId);
        }
    }
}
