package com.studyagent.service.application.verla;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.enums.VerlaAgentEventType;
import com.studyagent.common.verla.enums.VerlaCommandAction;
import com.studyagent.common.verla.envelope.VerlaEventEnvelope;
import com.studyagent.service.application.verla.dto.AssignmentRuntimeSnapshotPayloadView;
import com.studyagent.service.application.verla.dto.AssignmentRuntimeSnapshotView;
import com.studyagent.service.domain.mq.MqOutbox;
import com.studyagent.service.domain.mq.MqOutboxRepository;
import com.studyagent.service.domain.verla.VerlaArtifact;
import com.studyagent.service.domain.verla.VerlaArtifactEditProposal;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.VerlaMessage;
import com.studyagent.service.domain.verla.VerlaWorkforceTask;
import com.studyagent.service.domain.verla.VerlaWorkforceTaskOutput;
import com.studyagent.service.domain.verla.repo.VerlaArtifactEditProposalRepository;
import com.studyagent.service.domain.verla.repo.VerlaArtifactRepository;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import com.studyagent.service.domain.verla.repo.VerlaMessageRepository;
import com.studyagent.service.domain.verla.repo.VerlaWorkforceTaskOutputRepository;
import com.studyagent.service.domain.verla.repo.VerlaWorkforceTaskRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Builds the Assignment runtime recovery snapshot from existing Verla tables.
 *
 * This service is intentionally read-only and does not persist frontend concepts
 * such as activeTurn, phase, or phaseStatus. Runtime progress is folded from
 * backend event payloads so refresh/reopen can recover the same ETA shown by SSE.
 */
@Service
@RequiredArgsConstructor
public class AssignmentRuntimeSnapshotService {

    private static final int MESSAGE_LIMIT = 100;
    private static final int EVENT_SCAN_LIMIT = 100;
    private static final String PLAN_NODE_ID = "assignment-plan";
    private static final Pattern TASK_NODE_ID_PATTERN =
            Pattern.compile("^task-(\\d+)(?:\\.(\\d+))?$");
    private static final Pattern PLAN_STEP_ID_PATTERN =
            Pattern.compile("^step-(\\d+)(?:-(\\d+))?$");

    private static final List<String> GATED_ASSIGNMENT_RUN_ACTIONS = List.of(
            VerlaCommandAction.CMD_ASSIGNMENT_RUN.getCode(),
            VerlaCommandAction.CMD_AGENT_RETRY.getCode());

    /**
     * State-event precedence: terminal > run > setup (clarify/init/deep understanding).
     * A late INIT_COMPLETED must never override an already-started or finished run.
     */
    private static final Set<String> TERMINAL_STATE_EVENT_NAMES = Set.of(
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_FAILED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_CANCELLED.name());
    private static final Set<String> RUN_STATE_EVENT_NAMES = Set.of(
            VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED.name(),
            VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCH_QUEUED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED.name());

    private static final List<String> TERMINAL_STATE_EVENT_TYPES =
            rawStateEventTypes(TERMINAL_STATE_EVENT_NAMES);
    private static final List<String> RUN_STATE_EVENT_TYPES =
            rawStateEventTypes(RUN_STATE_EVENT_NAMES);
    private static final List<String> SETUP_STATE_EVENT_TYPES = Arrays.stream(VerlaAgentEventType.values())
            .filter(type -> {
                String resolved = mapStateEventType(type);
                return resolved != null
                        && !TERMINAL_STATE_EVENT_NAMES.contains(resolved)
                        && !RUN_STATE_EVENT_NAMES.contains(resolved);
            })
            .map(Enum::name)
            .toList();

    private static List<String> rawStateEventTypes(Set<String> resolvedNames) {
        return Arrays.stream(VerlaAgentEventType.values())
                .filter(type -> {
                    String resolved = mapStateEventType(type);
                    return resolved != null && resolvedNames.contains(resolved);
                })
                .map(Enum::name)
                .toList();
    }

    private final VerlaMessageRepository messageRepository;
    private final VerlaArtifactRepository artifactRepository;
    private final VerlaEventInboxRepository eventInboxRepository;
    private final AssignmentRuntimeProgressEstimator progressEstimator;
    private final VerlaWorkforceTaskRepository taskRepository;
    private final VerlaWorkforceTaskOutputRepository taskOutputRepository;
    private final VerlaArtifactEditProposalRepository editProposalRepository;
    private final MqOutboxRepository mqOutboxRepository;
    private final ObjectMapper objectMapper;

    /**
     * Returns a single current-state snapshot for refresh/reopen recovery.
     */
    public AssignmentRuntimeSnapshotView getSnapshot(Long conversationId) {
        List<VerlaEventInbox> recentEvents =
                eventInboxRepository.findRecentProcessedByConversation(conversationId, EVENT_SCAN_LIMIT);
        Long resumeAfterEventId = recentEvents == null || recentEvents.isEmpty()
                ? 0L
                : recentEvents.get(0).getId();

        List<VerlaMessage> messages = chronologicalMessages(
                messageRepository.findByCursor(conversationId, null, MESSAGE_LIMIT));
        List<VerlaArtifact> artifacts = artifactRepository.findByConversation(conversationId);
        ResolvedStateEvent stateEvent = resolveStateEvent(conversationId, recentEvents);
        Long sessionId = resolveCurrentSessionId(recentEvents);
        List<VerlaWorkforceTask> sessionTasks = sessionId == null
                ? List.of()
                : taskRepository.listBySession(sessionId);
        List<Map<String, Object>> agentNodes = withPersistedNodeDetails(
                buildAgentNodes(recentEvents, sessionTasks),
                sessionId);
        Map<String, Object> progress =
                resolveSnapshotProgress(recentEvents, stateEvent, sessionTasks);
        progress = applyAuthoritativeTaskProgress(progress, sessionTasks);

        return AssignmentRuntimeSnapshotView.builder()
                .conversationId(conversationId)
                .resumeAfterEventId(resumeAfterEventId)
                .stateEventType(stateEvent == null ? null : stateEvent.stateEventType())
                .payload(AssignmentRuntimeSnapshotPayloadView.builder()
                        .messages(messages)
                        .stateEventPayload(stateEvent == null ? null : stateEvent.payload())
                        .progress(progress)
                        .agentNodes(agentNodes)
                        .artifacts(artifacts == null ? List.of() : artifacts)
                        .artifactEditProposal(resolveActiveEditProposal(conversationId))
                        .build())
                .build();
    }

    /**
     * 当前 conversation 下最新一条活跃（GENERATING / REVIEWING）的 Edit Proposal，供刷新恢复
     * 蒙层 / 内联 diff（设计 §4.8）。无活跃提案返回 null。
     */
    private Map<String, Object> resolveActiveEditProposal(Long conversationId) {
        List<VerlaArtifactEditProposal> active = editProposalRepository.findActiveByConversation(conversationId);
        if (active == null || active.isEmpty()) {
            return null;
        }
        VerlaArtifactEditProposal p = active.get(0);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", VerlaArtifactEditProposal.STATE_GENERATING.equals(p.getState())
                ? "generating" : "reviewing");
        out.put("proposalId", p.getProposalId());
        out.put("targets", mergeTargetsWithChanges(p));
        return out;
    }

    /** targets_json（含 editMode/baseVersionNo）与 changes_json（review hunks）合并回 targets[].changes。 */
    private List<Map<String, Object>> mergeTargetsWithChanges(VerlaArtifactEditProposal p) {
        List<Map<String, Object>> targets = readJsonList(p.getTargetsJson());
        Map<String, Object> changesByUid = readJsonMap(p.getChangesJson());
        for (Map<String, Object> t : targets) {
            Object uid = t.get("artifactUid");
            if (uid != null && changesByUid.containsKey(String.valueOf(uid)) && t.get("changes") == null) {
                t.put("changes", changesByUid.get(String.valueOf(uid)));
            }
        }
        return targets;
    }

    private List<Map<String, Object>> readJsonList(String json) {
        if (json == null || json.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    private Map<String, Object> readJsonMap(String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return objectMapper.readValue(json, new TypeReference<Map<String, Object>>() {});
        } catch (Exception e) {
            return Map.of();
        }
    }

    /**
     * Merges event-folded nodes with workforce task rows so a reopened page restores
     * every planned card, even when early node events fell out of the recent window.
     */
    private List<Map<String, Object>> buildAgentNodes(
            List<VerlaEventInbox> recentEvents,
            List<VerlaWorkforceTask> sessionTasks) {
        List<Map<String, Object>> eventNodes = progressEstimator.foldAgentNodes(recentEvents);
        if (sessionTasks == null || sessionTasks.isEmpty()) {
            return eventNodes == null ? List.of() : eventNodes;
        }

        Map<String, Map<String, Object>> nodesById = new LinkedHashMap<>();
        if (eventNodes != null) {
            for (Map<String, Object> node : eventNodes) {
                String nodeId = node == null ? null : stringValue(node.get("id"));
                if (nodeId != null) {
                    nodesById.put(nodeId, node);
                }
            }
        }

        VerlaWorkforceTask planTask = null;
        List<VerlaWorkforceTask> taskRows = new ArrayList<>();
        List<VerlaWorkforceTask> otherRows = new ArrayList<>();
        for (VerlaWorkforceTask task : sessionTasks) {
            String nodeId = task == null ? null : stringValue(task.getNodeId());
            if (nodeId == null) {
                continue;
            }
            if (PLAN_NODE_ID.equals(nodeId)) {
                planTask = task;
            } else if (isTaskNodeRow(task)) {
                taskRows.add(task);
            } else {
                otherRows.add(task);
            }
        }

        if (planTask != null) {
            Map<String, Object> planNode = nodesById.get(PLAN_NODE_ID);
            Map<String, Object> nextPlanNode = planNode == null
                    ? nodeFromWorkforceTask(planTask)
                    : new LinkedHashMap<>(planNode);
            List<Map<String, Object>> steps = parsePlanSteps(planTask.getPlanStepsJson());
            if (!steps.isEmpty()) {
                nextPlanNode.put("steps", reconcilePlanStepStatuses(steps, taskRows));
            }
            nodesById.put(PLAN_NODE_ID, nextPlanNode);
        }
        for (VerlaWorkforceTask task : taskRows) {
            nodesById.putIfAbsent(task.getNodeId(), nodeFromWorkforceTask(task));
        }
        for (VerlaWorkforceTask task : otherRows) {
            nodesById.putIfAbsent(task.getNodeId(), nodeFromWorkforceTask(task));
        }

        List<Map<String, Object>> ordered = new ArrayList<>(nodesById.values());
        ordered.sort(Comparator
                .comparingInt((Map<String, Object> node) -> nodeOrderGroup(node))
                .thenComparingLong(node -> nodeSortIndex(node)));
        return ordered;
    }

    private Map<String, Object> nodeFromWorkforceTask(VerlaWorkforceTask task) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("id", task.getNodeId());
        if (task.getTaskName() != null) {
            node.put("taskName", task.getTaskName());
        }
        if (task.getTaskAgent() != null) {
            node.put("taskAgent", task.getTaskAgent());
        }
        if (task.getNodeKind() != null && !task.getNodeKind().isBlank()) {
            node.put("nodeType", task.getNodeKind());
        }
        if (task.getStatus() != null) {
            node.put("status", task.getStatus());
        }
        if (task.getContent() != null && !task.getContent().isBlank()) {
            node.put("content", task.getContent());
        }
        List<Map<String, Object>> steps = parsePlanSteps(task.getPlanStepsJson());
        if (!steps.isEmpty()) {
            node.put("steps", steps);
        }
        return node;
    }

    private List<Map<String, Object>> reconcilePlanStepStatuses(
            List<Map<String, Object>> steps,
            List<VerlaWorkforceTask> taskRows) {
        Map<String, String> statusByTaskId = new LinkedHashMap<>();
        for (VerlaWorkforceTask task : taskRows) {
            String taskId = task.getCamelTaskId();
            if (taskId == null || taskId.isBlank()) {
                taskId = taskIdFromNodeId(task.getNodeId());
            }
            String status = normalizeTaskStatus(task.getStatus());
            if (taskId != null && !taskId.isBlank() && !status.isBlank()) {
                statusByTaskId.put(taskId, status);
            }
        }
        List<Map<String, Object>> reconciled = new ArrayList<>();
        for (Map<String, Object> step : steps) {
            Map<String, Object> next = new LinkedHashMap<>(step);
            String taskId = taskIdFromPlanStepId(stringValue(step.get("id")));
            String status = taskId == null ? null : statusByTaskId.get(taskId);
            next.put("status", status == null ? "pending" : status);
            reconciled.add(next);
        }
        return reconciled;
    }

    private String taskIdFromNodeId(String nodeId) {
        if (nodeId == null) {
            return null;
        }
        Matcher matcher = TASK_NODE_ID_PATTERN.matcher(nodeId.trim());
        if (!matcher.matches()) {
            return null;
        }
        return matcher.group(2) == null
                ? matcher.group(1)
                : matcher.group(1) + "." + matcher.group(2);
    }

    private String taskIdFromPlanStepId(String stepId) {
        if (stepId == null) {
            return null;
        }
        Matcher matcher = PLAN_STEP_ID_PATTERN.matcher(stepId.trim());
        if (!matcher.matches()) {
            return null;
        }
        return matcher.group(2) == null
                ? matcher.group(1)
                : matcher.group(1) + "." + matcher.group(2);
    }

    private boolean isTaskNodeRow(VerlaWorkforceTask task) {
        if (task.getNodeKind() != null && "task".equalsIgnoreCase(task.getNodeKind())) {
            return true;
        }
        String nodeId = task.getNodeId();
        return nodeId != null && nodeId.startsWith("task-");
    }

    private int nodeOrderGroup(Map<String, Object> node) {
        String nodeId = stringValue(node.get("id"));
        if (PLAN_NODE_ID.equals(nodeId)) {
            return 0;
        }
        String nodeType = stringValue(node.get("nodeType"));
        if ((nodeType != null && "task".equalsIgnoreCase(nodeType))
                || (nodeId != null && nodeId.startsWith("task-"))) {
            return 1;
        }
        if ((nodeType != null && "compose".equalsIgnoreCase(nodeType))
                || (nodeId != null && nodeId.startsWith("compose"))) {
            return 2;
        }
        return 3;
    }

    private long nodeSortIndex(Map<String, Object> node) {
        String nodeId = stringValue(node.get("id"));
        if (nodeId == null) {
            return Long.MAX_VALUE;
        }
        if (PLAN_NODE_ID.equals(nodeId)) {
            return 0L;
        }
        Matcher matcher = TASK_NODE_ID_PATTERN.matcher(nodeId.trim());
        if (!matcher.matches()) {
            return Long.MAX_VALUE;
        }
        long major = Long.parseLong(matcher.group(1));
        long minor = matcher.group(2) == null ? 0L : Long.parseLong(matcher.group(2));
        return major * 1000L + minor;
    }

    private List<Map<String, Object>> parsePlanSteps(String planStepsJson) {
        return readJsonList(planStepsJson);
    }

    /**
     * Corrects task counts/percent using plan + workforce rows so reopening a run does
     * not reset progress to the recent-event window subset.
     */
    private Map<String, Object> applyAuthoritativeTaskProgress(
            Map<String, Object> progress,
            List<VerlaWorkforceTask> sessionTasks) {
        if (sessionTasks == null || sessionTasks.isEmpty()) {
            return progress;
        }
        VerlaWorkforceTask planTask = null;
        List<VerlaWorkforceTask> taskRows = new ArrayList<>();
        for (VerlaWorkforceTask task : sessionTasks) {
            String nodeId = task == null ? null : stringValue(task.getNodeId());
            if (nodeId == null) {
                continue;
            }
            if (PLAN_NODE_ID.equals(nodeId)) {
                planTask = task;
            } else if (isTaskNodeRow(task)) {
                taskRows.add(task);
            }
        }
        if (planTask == null || taskRows.isEmpty()) {
            return progress;
        }
        int plannedTotal = planTask.getPlanTaskCount() == null ? 0 : planTask.getPlanTaskCount();
        if (plannedTotal <= 0) {
            plannedTotal = parsePlanSteps(planTask.getPlanStepsJson()).size();
        }
        if (plannedTotal <= 0) {
            plannedTotal = taskRows.size();
        }
        int completed = 0;
        int running = 0;
        for (VerlaWorkforceTask task : taskRows) {
            String status = normalizeTaskStatus(task.getStatus());
            if ("completed".equals(status)) {
                completed++;
            } else if ("running".equals(status)) {
                running++;
            }
        }
        Map<String, Object> adjusted = progress == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(progress);
        adjusted.put("completedTaskCount", completed);
        adjusted.put("totalTaskCount", plannedTotal);
        if (completed < plannedTotal || running > 0) {
            double weighted = completed + (running > 0 ? 0.5 : 0.0);
            double percent = Math.min(50.0, (weighted / plannedTotal) * 50.0);
            adjusted.put("completePercent", Math.round(percent * 10.0) / 10.0);
        }
        return adjusted;
    }

    private String normalizeTaskStatus(String status) {
        if (status == null) {
            return "";
        }
        return status.trim().toLowerCase();
    }

    /**
     * Restores detail panel state into the corresponding folded node without changing
     * live SSE semantics. Card `content` remains the card snapshot; `detailed.content`
     * is the accumulated ASSIGNMENT_AGENT_NODE_DETAILED output, while
     * `detailed.durationMs` comes from the task row's completed processing time.
     */
    private List<Map<String, Object>> withPersistedNodeDetails(
            List<Map<String, Object>> agentNodes,
            Long sessionId) {
        if (agentNodes == null || agentNodes.isEmpty() || sessionId == null) {
            return agentNodes == null ? List.of() : agentNodes;
        }
        List<VerlaWorkforceTaskOutput> outputs = taskOutputRepository.listBySession(sessionId);
        List<VerlaWorkforceTask> tasks = taskRepository.listBySession(sessionId);
        if ((outputs == null || outputs.isEmpty()) && (tasks == null || tasks.isEmpty())) {
            return agentNodes;
        }

        Map<String, VerlaWorkforceTaskOutput> outputByNodeId = new LinkedHashMap<>();
        if (outputs != null) {
            for (VerlaWorkforceTaskOutput output : outputs) {
                if (output.getNodeId() != null && !output.getNodeId().isBlank()) {
                    outputByNodeId.put(output.getNodeId(), output);
                }
            }
        }
        Map<String, VerlaWorkforceTask> taskByNodeId = new LinkedHashMap<>();
        if (tasks != null) {
            for (VerlaWorkforceTask task : tasks) {
                if (task.getNodeId() != null && !task.getNodeId().isBlank()) {
                    taskByNodeId.put(task.getNodeId(), task);
                }
            }
        }
        if (outputByNodeId.isEmpty() && taskByNodeId.isEmpty()) {
            return agentNodes;
        }

        List<Map<String, Object>> enriched = new ArrayList<>();
        for (Map<String, Object> node : agentNodes) {
            String nodeId = node == null ? null : stringValue(node.get("id"));
            VerlaWorkforceTaskOutput output = nodeId == null ? null : outputByNodeId.get(nodeId);
            VerlaWorkforceTask task = nodeId == null ? null : taskByNodeId.get(nodeId);
            Integer durationMs = resolveDurationMs(task);
            if (!hasNodeDetail(output) && durationMs == null) {
                enriched.add(node);
                continue;
            }

            Map<String, Object> nextNode = new LinkedHashMap<>(node);
            Map<String, Object> detailed = new LinkedHashMap<>();
            if (output != null && output.getResultText() != null && !output.getResultText().isBlank()) {
                detailed.put("content", output.getResultText());
            }
            List<Map<String, Object>> detailItems = parseDetailItems(output == null ? null : output.getDetailItemsJson());
            if (!detailItems.isEmpty()) {
                detailed.put("detailItems", detailItems);
            }
            if (durationMs != null) {
                detailed.put("durationMs", durationMs);
            }
            nextNode.put("detailed", detailed);
            enriched.add(nextNode);
        }
        return enriched;
    }

    private Long resolveCurrentSessionId(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null || recentEvents.isEmpty()) {
            return null;
        }
        for (VerlaEventInbox event : recentEvents) {
            if (event.getSessionId() != null) {
                return event.getSessionId();
            }
        }
        return null;
    }

    private boolean hasNodeDetail(VerlaWorkforceTaskOutput output) {
        return output != null
                && ((output.getResultText() != null && !output.getResultText().isBlank())
                || (output.getDetailItemsJson() != null && !output.getDetailItemsJson().isBlank()));
    }

    private Integer resolveDurationMs(VerlaWorkforceTask task) {
        if (task == null || task.getProcessingTimeMs() == null || task.getProcessingTimeMs() < 0) {
            return null;
        }
        return task.getProcessingTimeMs();
    }

    private List<Map<String, Object>> parseDetailItems(String detailItemsJson) {
        if (detailItemsJson == null || detailItemsJson.isBlank()) {
            return List.of();
        }
        try {
            return objectMapper.readValue(
                    detailItemsJson,
                    new TypeReference<List<Map<String, Object>>>() {});
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private List<VerlaMessage> chronologicalMessages(List<VerlaMessage> rows) {
        if (rows == null || rows.isEmpty()) {
            return List.of();
        }
        List<VerlaMessage> messages = new ArrayList<>(rows);
        messages.sort((a, b) -> Long.compare(nullToZero(a.getId()), nullToZero(b.getId())));
        return messages;
    }

    private Map<String, Object> resolveSnapshotProgress(
            List<VerlaEventInbox> recentEvents,
            ResolvedStateEvent stateEvent,
            List<VerlaWorkforceTask> sessionTasks) {
        if (stateEvent != null
                && VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED.name().equals(stateEvent.stateEventType())
                && !hasTaskRows(sessionTasks)) {
            return dispatchedProgress(stateEvent.payload());
        }
        return progressEstimator.resolveProgress(recentEvents);
    }

    private boolean hasTaskRows(List<VerlaWorkforceTask> sessionTasks) {
        if (sessionTasks == null) {
            return false;
        }
        for (VerlaWorkforceTask task : sessionTasks) {
            if (isTaskNodeRow(task)) {
                return true;
            }
        }
        return false;
    }

    /** Resolve by priority tier, independent of event arrival order or the recent-event window. */
    private ResolvedStateEvent resolveStateEvent(
            Long conversationId,
            List<VerlaEventInbox> recentEvents) {
        ResolvedStateEvent terminal = resolveLatestStateEvent(conversationId, TERMINAL_STATE_EVENT_TYPES);
        if (terminal != null) {
            return terminal;
        }
        ResolvedStateEvent run = resolveLatestStateEvent(conversationId, RUN_STATE_EVENT_TYPES);
        if (run != null) {
            return run;
        }
        ResolvedStateEvent setup = resolveLatestStateEvent(conversationId, SETUP_STATE_EVENT_TYPES);
        if (setup != null) {
            return setup;
        }
        // Last-resort fallback for environments that have not populated the type query yet.
        return resolveStateEventFromEvents(recentEvents);
    }

    private ResolvedStateEvent resolveLatestStateEvent(Long conversationId, List<String> eventTypes) {
        if (eventTypes == null || eventTypes.isEmpty()) {
            return null;
        }
        VerlaEventInbox event = eventInboxRepository
                .findLatestProcessedByConversationAndEventTypes(conversationId, eventTypes);
        return event == null ? null : resolveStateEventFromEvent(event);
    }

    private ResolvedStateEvent resolveStateEventFromEvents(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null || recentEvents.isEmpty()) {
            return null;
        }
        for (VerlaEventInbox event : recentEvents) {
            ResolvedStateEvent resolvedEvent = resolveStateEventFromEvent(event);
            if (resolvedEvent != null) {
                return resolvedEvent;
            }
        }
        return null;
    }

    private ResolvedStateEvent resolveStateEventFromEvent(VerlaEventInbox event) {
        VerlaAgentEventType type = parseEventType(event.getEventType());
        if (type == null) {
            return null;
        }
        String resolved = mapStateEventType(type);
        if (resolved == null) {
            return null;
        }
        ResolvedStateEvent resolvedEvent =
                new ResolvedStateEvent(resolved, sanitizedPayload(event));
        if (VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCH_QUEUED.name().equals(resolved)) {
            return correctStaleDispatchQueuedForEvent(event, resolvedEvent);
        }
        return resolvedEvent;
    }

    private ResolvedStateEvent correctStaleDispatchQueuedForEvent(
            VerlaEventInbox event,
            ResolvedStateEvent stateEvent) {
        Long sessionId = event == null ? null : event.getSessionId();
        if (sessionId == null) {
            return stateEvent;
        }
        Integer outboxStatus = mqOutboxRepository.findLatestStatusBySessionIdAndActions(
                sessionId, GATED_ASSIGNMENT_RUN_ACTIONS);
        if (outboxStatus == null || outboxStatus == MqOutbox.STATUS_UNSENT) {
            return stateEvent;
        }
        return new ResolvedStateEvent(
                VerlaAgentEventType.ASSIGNMENT_RUN_DISPATCHED.name(),
                dispatchedProgress(stateEvent.payload()));
    }

    private static Map<String, Object> dispatchedProgress(Map<String, Object> source) {
        Map<String, Object> progress = new LinkedHashMap<>();
        progress.put("label", "Starting assignment workflow");
        progress.put("reason", "dispatch_gate_released");
        if (source != null) {
            Object maxConcurrency = source.get("maxConcurrency");
            if (maxConcurrency != null) {
                progress.put("maxConcurrency", maxConcurrency);
            }
            Object activeCount = source.get("activeCount");
            if (activeCount != null) {
                progress.put("activeCount", activeCount);
            }
        }
        return progress;
    }

    private static String mapStateEventType(VerlaAgentEventType type) {
        return switch (type) {
            case ASSIGNMENT_AGENT_FLOW_COMPLETED, ASSIGNMENT_AGENT_FLOW_FAILED,
                    ASSIGNMENT_AGENT_FLOW_CANCELLED -> type.name();
            case ASSIGNMENT_AGENT_FLOW_STARTED -> VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED.name();
            case ASSIGNMENT_RUN_DISPATCHED, ASSIGNMENT_RUN_DISPATCH_QUEUED -> type.name();
            case ASSIGNMENT_CLARIFY_STARTED, ASSIGNMENT_CLARIFY_STREAM_CHUNK ->
                    VerlaAgentEventType.ASSIGNMENT_CLARIFY_STARTED.name();
            case ASSIGNMENT_CLARIFY_COMPLETED -> type.name();
            case ASSIGNMENT_CLARIFY_FAILED, ASSIGNMENT_CLARIFY_CANCELLED -> type.name();
            case ASSIGNMENT_CLARIFY_FORM_READY -> VerlaAgentEventType.ASSIGNMENT_CLARIFY_FORM_READY.name();
            case ASSIGNMENT_DEEP_UNDERSTANDING_STARTED,
                    ASSIGNMENT_DEEP_UNDERSTANDING_STREAM_CHUNK ->
                    VerlaAgentEventType.ASSIGNMENT_DEEP_UNDERSTANDING_STARTED.name();
            case ASSIGNMENT_DEEP_UNDERSTANDING_COMPLETED,
                    ASSIGNMENT_DEEP_UNDERSTANDING_FAILED,
                    ASSIGNMENT_DEEP_UNDERSTANDING_CANCELLED -> type.name();
            case ASSIGNMENT_INIT_STARTED, ASSIGNMENT_INIT_STREAM_CHUNK ->
                    VerlaAgentEventType.ASSIGNMENT_INIT_STARTED.name();
            case ASSIGNMENT_INIT_COMPLETED, ASSIGNMENT_INIT_FAILED,
                    ASSIGNMENT_INIT_CANCELLED -> type.name();
            default -> null;
        };
    }

    private Map<String, Object> sanitizedPayload(VerlaEventInbox event) {
        Map<String, Object> payload = parsePayload(event.getPayloadJson());
        return VerlaFrontendPayloadSanitizer.sanitize(event.getEventType(), payload);
    }

    private Map<String, Object> parsePayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return Map.of();
        }
        try {
            VerlaEventEnvelope envelope = objectMapper.readValue(payloadJson, VerlaEventEnvelope.class);
            if (envelope.getPayload() != null) {
                return envelope.getPayload();
            }
        } catch (Exception ignored) {
            // Some older tests and tools store the payload object directly.
        }
        try {
            Map<String, Object> raw = objectMapper.readValue(
                    payloadJson, new TypeReference<Map<String, Object>>() {});
            Map<String, Object> payload = asMap(raw.get("payload"));
            return payload == null ? raw : payload;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    private String stringValue(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return null;
        }
        return (Map<String, Object>) raw;
    }

    private VerlaAgentEventType parseEventType(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return VerlaAgentEventType.valueOf(raw.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private long nullToZero(Long value) {
        return value == null ? 0L : value;
    }

    private record ResolvedStateEvent(String stateEventType, Map<String, Object> payload) {
    }
}
