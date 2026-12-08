package com.studyagent.service.application.verla;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.studyagent.common.verla.enums.VerlaAgentEventType;
import com.studyagent.common.verla.envelope.VerlaEventEnvelope;
import com.studyagent.service.application.verla.dto.AssignmentRuntimeProgressEstimate;
import com.studyagent.service.domain.verla.VerlaAttachment;
import com.studyagent.service.domain.verla.WorkforceTaskProgressSnapshot;
import com.studyagent.service.domain.verla.VerlaEventInbox;
import com.studyagent.service.domain.verla.VerlaWorkforceTask;
import com.studyagent.service.domain.verla.repo.VerlaAttachmentRepository;
import com.studyagent.service.domain.verla.repo.VerlaEventInboxRepository;
import com.studyagent.service.domain.verla.repo.VerlaWorkforceTaskRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import com.studyagent.common.datetime.DateTimeFormats;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Computes V2 Assignment generation ETA on the Java side when Python does not emit one.
 * <p>
 * Primary source: {@code verla_workforce_tasks} session aggregate (see
 * docs/V2/算法侧提供的耗时统计思路.md). Progress follows the V1 two-phase model:
 * workforce subtasks contribute the first 50%, compose rounds the second 50%.
 * Falls back to folded {@code ASSIGNMENT_AGENT_NODE_UPDATED} nodes when workforce
 * rows are not yet available.
 */
@Service
public class AssignmentRuntimeProgressEstimator {

    static final int TOTAL_ESTIMATED_SECONDS = 20 * 60;
    static final int SIMULATED_PROGRESS_WINDOW_SECONDS = 120;
    static final double SIMULATED_PROGRESS_MAX_PERCENT = 10.0;
    static final double RUNNING_NODE_PARTIAL_WEIGHT = 0.5;
    static final double WORKFORCE_PHASE_WEIGHT_PERCENT = 50.0;

    // Claude Opus 5.5 post-plan remaining time regression (LOOCV R²=0.419, n=109):
    // T_rem_after_plan (min) = clamp(-5.90 + 3.31*nTasks + 12.20*isPpt + 5.14*isPyviz + 0.23*min(parsedChars/10000, 15), 2.0, 44.0)
    static final double FIT_INTERCEPT_MINUTES = -5.90;
    static final double FIT_COEF_TASKS = 3.31;
    static final double FIT_COEF_PPT = 12.20;
    static final double FIT_COEF_PYVIZ = 5.14;
    static final double FIT_COEF_PARSED_10K = 0.23;
    static final double FIT_PARSED_10K_CAP = 15.0;
    static final double FIT_MIN_MINUTES = 2.0;
    static final double FIT_MAX_MINUTES = 44.0;
    static final int DEFAULT_TASK_COUNT = 4;
    private static final int ATTACHMENT_SCAN_LIMIT = 50;

    private static final java.util.regex.Pattern COMPOSE_PART_TITLE =
            java.util.regex.Pattern.compile("Composing part (\\d+)/(\\d+)", java.util.regex.Pattern.CASE_INSENSITIVE);

    private static final Set<String> ASSIGNMENT_RUN_EVENT_TYPES = Set.of(
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED.name(),
            VerlaAgentEventType.ASSIGNMENT_STARTED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED.name(),
            VerlaAgentEventType.ASSIGNMENT_WORKFLOW_NODE_UPDATED.name(),
            VerlaAgentEventType.ASSIGNMENT_PROGRESS.name(),
            VerlaAgentEventType.AGENT_PROGRESS.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_ARTIFACT_UPDATED.name());

    private static final Set<String> ASSIGNMENT_RUN_TERMINAL_EVENT_TYPES = Set.of(
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_COMPLETED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_FAILED.name(),
            VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_CANCELLED.name(),
            VerlaAgentEventType.ASSIGNMENT_COMPLETED.name(),
            VerlaAgentEventType.ASSIGNMENT_FAILED.name(),
            VerlaAgentEventType.ASSIGNMENT_CANCELLED.name(),
            VerlaAgentEventType.AGENT_COMPLETED.name(),
            VerlaAgentEventType.AGENT_FAILED.name(),
            VerlaAgentEventType.AGENT_CANCELLED.name());

    private final ObjectMapper objectMapper;
    private final VerlaEventInboxRepository eventInboxRepository;
    private final VerlaWorkforceTaskRepository workforceTaskRepository;
    private final VerlaAttachmentRepository attachmentRepository;

    @Autowired
    public AssignmentRuntimeProgressEstimator(
            ObjectMapper objectMapper,
            VerlaEventInboxRepository eventInboxRepository,
            VerlaWorkforceTaskRepository workforceTaskRepository,
            @Autowired(required = false) VerlaAttachmentRepository attachmentRepository) {
        this.objectMapper = objectMapper;
        this.eventInboxRepository = eventInboxRepository;
        this.workforceTaskRepository = workforceTaskRepository;
        this.attachmentRepository = attachmentRepository;
    }

    public AssignmentRuntimeProgressEstimator(
            ObjectMapper objectMapper,
            VerlaEventInboxRepository eventInboxRepository,
            VerlaWorkforceTaskRepository workforceTaskRepository) {
        this(objectMapper, eventInboxRepository, workforceTaskRepository, null);
    }

    /**
     * Resolves the latest backend-owned progress map for snapshot recovery.
     */
    public Map<String, Object> resolveProgress(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null || recentEvents.isEmpty()) {
            return null;
        }

        Map<String, Object> terminal = resolveTerminalProgress(recentEvents);
        if (terminal != null) {
            return terminal;
        }

        Map<String, Object> explicit = resolveExplicitProgress(recentEvents);
        if (explicit != null && hasExplicitEta(explicit) && !isPlanOnlyPhase(recentEvents)) {
            return explicit;
        }

        if (!isAssignmentGenerationActive(recentEvents)) {
            return explicit;
        }

        AssignmentRuntimeProgressEstimate computed = estimateFromEvents(recentEvents);
        if (computed == null) {
            return explicit;
        }

        Map<String, Object> merged = explicit == null ? new LinkedHashMap<>() : new LinkedHashMap<>(explicit);
        merged.putIfAbsent("label", computed.label());
        merged.put("estimatedRemainingSeconds", computed.estimatedRemainingSeconds());
        merged.put("completePercent", roundPercent(computed.completePercent()));
        applyWorkforceMetadata(merged, computed);
        return merged.isEmpty() ? null : merged;
    }

    /**
     * Enriches SSE payloads for assignment-run events when Python omitted ETA fields.
     */
    public Map<String, Object> enrichAssignmentRunPayload(
            String eventType,
            Map<String, Object> payload,
            Long conversationId,
            VerlaEventInbox currentEvent) {
        if (payload == null || conversationId == null || !shouldEnrichSse(eventType)) {
            return payload;
        }
        if (containsExplicitEta(payload) && !isPlanOnlyPhase(mergeRecentEvents(conversationId, currentEvent))) {
            return payload;
        }

        List<VerlaEventInbox> recentEvents = mergeRecentEvents(conversationId, currentEvent);
        if (!isAssignmentGenerationActive(recentEvents)) {
            return payload;
        }

        AssignmentRuntimeProgressEstimate computed = estimateFromEvents(recentEvents);
        if (computed == null) {
            return payload;
        }

        Map<String, Object> enriched = new LinkedHashMap<>(payload);
        Map<String, Object> progress = asMap(enriched.get("progress"));
        if (progress == null) {
            progress = new LinkedHashMap<>();
        } else {
            progress = new LinkedHashMap<>(progress);
        }
        progress.putIfAbsent("label", computed.label());
        progress.put("estimatedRemainingSeconds", computed.estimatedRemainingSeconds());
        progress.put("completePercent", roundPercent(computed.completePercent()));
        applyWorkforceMetadata(progress, computed);
        enriched.put("progress", progress);
        return enriched;
    }

    public List<Map<String, Object>> foldAgentNodes(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null || recentEvents.isEmpty()) {
            return List.of();
        }
        List<VerlaEventInbox> chronological = new ArrayList<>(recentEvents);
        Collections.reverse(chronological);

        Map<String, Map<String, Object>> nodesById = new LinkedHashMap<>();
        for (VerlaEventInbox event : chronological) {
            if (!isAgentNodeEvent(event.getEventType())) {
                continue;
            }
            Map<String, Object> payload = sanitizedPayload(event);
            Map<String, Object> node = asMap(payload.get("node"));
            if (node == null) {
                node = payload;
            }
            Map<String, Object> normalized = new LinkedHashMap<>(node);
            String id = resolveNodeId(normalized, event);
            if (id == null || id.isBlank()) {
                continue;
            }
            normalized.putIfAbsent("id", id);
            nodesById.merge(id, normalized, (previous, current) -> {
                Map<String, Object> merged = new LinkedHashMap<>(previous);
                merged.putAll(current);
                return merged;
            });
        }
        return List.copyOf(nodesById.values());
    }

    AssignmentRuntimeProgressEstimate estimateFromEvents(List<VerlaEventInbox> recentEvents) {
        LocalDateTime flowStartedAt = resolveFlowStartedAt(recentEvents);
        Long sessionId = resolveActiveSessionId(recentEvents);
        WorkforceTaskProgressSnapshot workforce = sessionId == null
                ? WorkforceTaskProgressSnapshot.empty()
                : workforceTaskRepository.aggregateProgressBySession(sessionId);

        if (hasCompletedPlanSteps(recentEvents)
                || countTaskNodesFromEvents(recentEvents).hasData()
                || workforce.hasTaskData()
                || hasComposeProgressData(workforce, recentEvents)) {
            AssignmentRuntimeProgressEstimate workforceEstimate = estimateFromWorkforceSnapshot(
                    workforce,
                    recentEvents,
                    flowStartedAt,
                    sessionId);
            if (workforceEstimate != null) {
                return workforceEstimate;
            }
        }

        if (isPlanOnlyPhase(recentEvents, workforce)) {
            return estimateFromPlanPhase(flowStartedAt, foldAgentNodes(recentEvents));
        }

        List<Map<String, Object>> agentNodes = foldAgentNodes(recentEvents);
        return estimateFromAgentNodes(agentNodes, flowStartedAt);
    }

    AssignmentRuntimeProgressEstimate estimateFromPlanPhase(
            LocalDateTime flowStartedAt,
            List<Map<String, Object>> agentNodes) {
        // Plan 阶段任务尚未拆解完成，不返回盲猜倒计时（estimatedRemainingSeconds = null），
        // 前端展示「Verla team is planning / Estimating remaining time…」；
        // 待 assignment-plan 完成并下发 steps 后，再由拟合公式给出精准剩余时间。
        double completePercent = computeSimulatedPercent(flowStartedAt);
        String label = resolvePlanPhaseLabel(agentNodes);
        return new AssignmentRuntimeProgressEstimate(
                label, null, completePercent, null, null, null, null);
    }

    private boolean isPlanOnlyPhase(List<VerlaEventInbox> recentEvents, WorkforceTaskProgressSnapshot workforce) {
        if (!isAssignmentGenerationActive(recentEvents)) {
            return false;
        }
        if (hasCompletedPlanSteps(recentEvents)) {
            return false;
        }
        // 事件优先：事件折叠后已出现 task 节点即视为已离开 plan-only 阶段
        if (countTaskNodesFromEvents(recentEvents).hasData()) {
            return false;
        }
        if (workforce != null && workforce.hasTaskData()) {
            return false;
        }
        return !hasComposeProgressData(workforce, recentEvents);
    }

    private boolean isPlanOnlyPhase(List<VerlaEventInbox> recentEvents) {
        Long sessionId = resolveActiveSessionId(recentEvents);
        WorkforceTaskProgressSnapshot workforce = sessionId == null
                ? WorkforceTaskProgressSnapshot.empty()
                : workforceTaskRepository.aggregateProgressBySession(sessionId);
        return isPlanOnlyPhase(recentEvents, workforce);
    }

    private boolean hasComposeProgressData(
            WorkforceTaskProgressSnapshot workforce,
            List<VerlaEventInbox> recentEvents) {
        if (workforce != null
                && workforce.composeTotalRounds() != null
                && workforce.composeTotalRounds() > 0) {
            return true;
        }
        return resolveComposeTotalRounds(recentEvents, null) > 0;
    }

    private String resolvePlanPhaseLabel(List<Map<String, Object>> agentNodes) {
        if (agentNodes != null) {
            for (Map<String, Object> node : agentNodes) {
                if (node == null) {
                    continue;
                }
                if (!isPlanNode(node)) {
                    continue;
                }
                Object label = firstPresent(node, "taskName", "title", "summary", "subtitle");
                if (label instanceof String text && !text.isBlank()) {
                    return text.trim();
                }
            }
        }
        return "Make plan";
    }

    /** 判断 foldAgentNodes 折叠后的节点是否为 plan 节点（优先 nodeType，兜底 id）。 */
    private boolean isPlanNode(Map<String, Object> node) {
        Object nodeType = node.get("nodeType");
        if (nodeType instanceof String t && !t.isBlank()) {
            return "plan".equalsIgnoreCase(t);
        }
        return "assignment-plan".equals(String.valueOf(node.get("id")));
    }

    /** 判断 foldAgentNodes 折叠后的节点是否为 compose 进度节点（优先 nodeType，兜底 id）。 */
    private boolean isComposeNode(Map<String, Object> node) {
        Object nodeType = node.get("nodeType");
        if (nodeType instanceof String t && !t.isBlank()) {
            return "compose".equalsIgnoreCase(t);
        }
        return "compose-progress".equals(String.valueOf(node.get("id")));
    }

    /** 判断 foldAgentNodes 折叠后的节点是否为子任务节点（优先 nodeType，兜底 id 前缀 task-）。 */
    private boolean isTaskNode(Map<String, Object> node) {
        Object nodeType = node.get("nodeType");
        if (nodeType instanceof String t && !t.isBlank()) {
            return "task".equalsIgnoreCase(t);
        }
        return String.valueOf(node.get("id")).startsWith("task-");
    }

    /**
     * 从折叠后的事件节点直接统计子任务进度（事件优先来源）。
     * total = task 节点数；completed/running 按归一化 status 计数。
     */
    private TaskNodeCounts countTaskNodesFromEvents(List<VerlaEventInbox> recentEvents) {
        int total = 0;
        int completed = 0;
        int running = 0;
        for (Map<String, Object> node : foldAgentNodes(recentEvents)) {
            if (node == null || !isTaskNode(node)) {
                continue;
            }
            total++;
            String status = normalizeNodeStatus(node.get("status"));
            if ("completed".equals(status)) {
                completed++;
            } else if ("running".equals(status)) {
                running++;
            }
        }
        return new TaskNodeCounts(total, completed, running);
    }

    private record TaskNodeCounts(int total, int completed, int running) {
        boolean hasData() {
            return total > 0;
        }
    }

    AssignmentRuntimeProgressEstimate estimateFromWorkforceSnapshot(
            WorkforceTaskProgressSnapshot workforce,
            List<VerlaEventInbox> recentEvents,
            LocalDateTime flowStartedAt,
            Long sessionId) {
        if (workforce == null) {
            return null;
        }

        // 子任务计数：优先取 assignment-plan 已下发的完整 steps 数量作为总任务数（避免流式计数分母偏小），
        // 否则按事件折叠 > DB 聚合兜底
        List<Map<String, Object>> foldedNodes = foldAgentNodes(recentEvents);
        List<Map<String, Object>> planSteps = extractPlanSteps(foldedNodes);
        TaskNodeCounts eventCounts = countTaskNodesFromEvents(recentEvents);
        int observedTotal = eventCounts.hasData() ? eventCounts.total() : workforce.totalTaskCount();
        int total = Math.max(planSteps.size(), observedTotal);
        int completed = eventCounts.hasData() ? eventCounts.completed() : workforce.completedTaskCount();
        int running = eventCounts.hasData() ? eventCounts.running() : workforce.activeTaskCount();

        // compose 轮次：事件优先（resolveComposeTotalRounds 内部已是事件>标题>DB 顺序），DB 兜底
        int composeTotal = resolveComposeTotalRounds(recentEvents, workforce.composeTotalRounds());
        int eventCurrentRound = resolveComposeCurrentRound(recentEvents, composeTotal);
        Integer composeCurrentRound;
        if (eventCurrentRound > 0) {
            composeCurrentRound = eventCurrentRound;
        } else {
            composeCurrentRound = workforce.composeCurrentRound();
        }
        Integer effectiveComposeTotalRounds = composeTotal > 0 ? composeTotal : null;
        double percent;

        if (total <= 0) {
            percent = computeSimulatedPercent(flowStartedAt);
        } else if (completed < total || running > 0) {
            double weighted = completed + (running > 0 ? RUNNING_NODE_PARTIAL_WEIGHT : 0.0);
            percent = Math.min(WORKFORCE_PHASE_WEIGHT_PERCENT, (weighted / total) * WORKFORCE_PHASE_WEIGHT_PERCENT);
        } else {
            if (composeTotal > 0) {
                int currentRound = composeCurrentRound == null
                        ? 0
                        : Math.min(composeCurrentRound, composeTotal);
                percent = WORKFORCE_PHASE_WEIGHT_PERCENT
                        + ((double) currentRound / composeTotal) * WORKFORCE_PHASE_WEIGHT_PERCENT;
            } else {
                percent = WORKFORCE_PHASE_WEIGHT_PERCENT;
            }
        }

        if (completed > 0 || running > 0 || composeTotal > 0) {
            percent = Math.max(computeSimulatedPercent(flowStartedAt), percent);
        }
        percent = Math.max(0.0, Math.min(100.0, percent));

        boolean isPpt = detectPpt(planSteps, foldedNodes, sessionId);
        boolean isPyviz = detectPyviz(planSteps, foldedNodes, sessionId);
        long fileParsedChars = resolveFileParsedChars(resolveConversationId(recentEvents));
        int dynamicTotalSeconds = computeFittedPostPlanSeconds(total, isPpt, isPyviz, fileParsedChars);
        int remainingSeconds = computeRemainingSeconds(percent, dynamicTotalSeconds);
        boolean inComposePhase = total > 0 && completed >= total && running == 0;
        String label = resolveWorkforceLabel(sessionId, recentEvents, running > 0, inComposePhase);
        return new AssignmentRuntimeProgressEstimate(
                label,
                remainingSeconds,
                percent,
                completed,
                total,
                composeCurrentRound,
                effectiveComposeTotalRounds);
    }

    AssignmentRuntimeProgressEstimate estimateFromAgentNodes(
            List<Map<String, Object>> agentNodes,
            LocalDateTime flowStartedAt) {
        double nodePercent = computeNodeProgressPercent(agentNodes);
        double simulatedPercent = computeSimulatedPercent(flowStartedAt);
        double effectivePercent = Math.max(nodePercent, simulatedPercent);
        effectivePercent = Math.max(0.0, Math.min(100.0, effectivePercent));

        int remainingSeconds = computeRemainingSeconds(effectivePercent);
        String label = resolveRunningLabel(agentNodes);
        return new AssignmentRuntimeProgressEstimate(
                label, remainingSeconds, effectivePercent, null, null, null, null);
    }

    private Long resolveActiveSessionId(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null) {
            return null;
        }
        for (VerlaEventInbox event : recentEvents) {
            if (event == null || event.getSessionId() == null) {
                continue;
            }
            String type = event.getEventType();
            if (type != null && ASSIGNMENT_RUN_EVENT_TYPES.contains(type)) {
                return event.getSessionId();
            }
        }
        return null;
    }

    private int resolveComposeTotalRounds(
            List<VerlaEventInbox> recentEvents,
            Integer workforceComposeTotalRounds) {
        // 优先：compose-progress 节点携带的显式 composeTotalRounds 字段
        int fromExplicitField = 0;
        int parsedFromTitle = 0;
        for (Map<String, Object> node : foldAgentNodes(recentEvents)) {
            if (isComposeNode(node) || isPlanNode(node)) {
                Object raw = node.get("composeTotalRounds");
                if (raw instanceof Number n && n.intValue() > 0) {
                    fromExplicitField = Math.max(fromExplicitField, n.intValue());
                }
            }
            // 兜底：从标题 regex 解析（旧版 Python 兼容）
            Integer parsed = parseComposePartTitle(node).map(ComposePartProgress::total).orElse(null);
            if (parsed != null && parsed > 0) {
                parsedFromTitle = Math.max(parsedFromTitle, parsed);
            }
        }
        if (fromExplicitField > 0) {
            return fromExplicitField;
        }
        if (parsedFromTitle > 0) {
            return parsedFromTitle;
        }
        if (workforceComposeTotalRounds != null && workforceComposeTotalRounds > 0) {
            return workforceComposeTotalRounds;
        }
        return 0;
    }

    private int resolveComposeCurrentRound(List<VerlaEventInbox> recentEvents, int composeTotalRounds) {
        if (composeTotalRounds <= 0) {
            return 0;
        }
        int maxCurrent = 0;
        for (Map<String, Object> node : foldAgentNodes(recentEvents)) {
            // 优先：显式 composeCurrentRound 字段。
            // 注意：compose 完成时 Python 会把同一 node id 的 nodeType 从 "compose" 翻成
            // "task"（completed 事件不再带 composeCurrentRound），但 foldAgentNodes 按 id 合并、
            // putAll 不会清掉旧 key，合并后的节点仍残留最后一轮的 composeCurrentRound。这里不再
            // 用 isComposeNode 作为读取闸门，只要字段在就读——否则完成瞬间当前轮丢成 0、进度回落
            // 到 50% 相位地板，剩余时间会从接近 0 跳回 10min。
            Object raw = node.get("composeCurrentRound");
            if (raw instanceof Number n && n.intValue() > 0) {
                maxCurrent = Math.max(maxCurrent, Math.min(n.intValue(), composeTotalRounds));
            }
            // 兜底：从标题 regex 解析（旧版 Python 兼容）
            java.util.Optional<ComposePartProgress> parsed = parseComposePartTitle(node);
            if (parsed.isPresent()) {
                maxCurrent = Math.max(maxCurrent, Math.min(parsed.get().current(), composeTotalRounds));
            }
        }
        return maxCurrent;
    }

    private java.util.Optional<ComposePartProgress> parseComposePartTitle(Map<String, Object> node) {
        if (node == null) {
            return java.util.Optional.empty();
        }
        Object raw = firstPresent(node, "title", "taskName", "summary", "subtitle");
        if (!(raw instanceof String text) || text.isBlank()) {
            return java.util.Optional.empty();
        }
        java.util.regex.Matcher matcher = COMPOSE_PART_TITLE.matcher(text.trim());
        if (!matcher.find()) {
            return java.util.Optional.empty();
        }
        try {
            int current = Integer.parseInt(matcher.group(1));
            int total = Integer.parseInt(matcher.group(2));
            if (current <= 0 || total <= 0) {
                return java.util.Optional.empty();
            }
            return java.util.Optional.of(new ComposePartProgress(current, total));
        } catch (NumberFormatException ignored) {
            return java.util.Optional.empty();
        }
    }

    private String resolveWorkforceLabel(
            Long sessionId,
            List<VerlaEventInbox> recentEvents,
            boolean hasRunningTask,
            boolean inComposePhase) {
        if (sessionId != null && hasRunningTask) {
            for (VerlaWorkforceTask task : workforceTaskRepository.listBySession(sessionId)) {
                if (task == null || !"task".equalsIgnoreCase(task.getNodeKind())) {
                    continue;
                }
                // nodeKind=="task" 已由 handler 保证，无需再做 id 前缀检查
                if ("running".equals(normalizeNodeStatus(task.getStatus()))
                        && task.getTaskName() != null
                        && !task.getTaskName().isBlank()) {
                    return task.getTaskName().trim();
                }
            }
        }
        if (inComposePhase) {
            for (Map<String, Object> node : foldAgentNodes(recentEvents)) {
                java.util.Optional<ComposePartProgress> parsed = parseComposePartTitle(node);
                if (parsed.isPresent()) {
                    return "Composing part " + parsed.get().current() + "/" + parsed.get().total();
                }
            }
            return "Composing assignment";
        }
        return resolveRunningLabel(foldAgentNodes(recentEvents));
    }

    private void applyWorkforceMetadata(Map<String, Object> progress, AssignmentRuntimeProgressEstimate computed) {
        if (progress == null || computed == null) {
            return;
        }
        if (computed.completedTaskCount() != null) {
            progress.put("completedTaskCount", computed.completedTaskCount());
        }
        if (computed.totalTaskCount() != null) {
            progress.put("totalTaskCount", computed.totalTaskCount());
        }
        if (computed.composeCurrentRound() != null) {
            progress.put("composeCurrentRound", computed.composeCurrentRound());
        }
        if (computed.composeTotalRounds() != null) {
            progress.put("composeTotalRounds", computed.composeTotalRounds());
        }
    }

    private double roundPercent(double percent) {
        return Math.round(percent * 10.0) / 10.0;
    }

    private record ComposePartProgress(int current, int total) {
    }

    private List<VerlaEventInbox> mergeRecentEvents(Long conversationId, VerlaEventInbox currentEvent) {
        List<VerlaEventInbox> recentEvents =
                eventInboxRepository.findRecentProcessedByConversation(conversationId, 300);
        if (currentEvent == null) {
            return recentEvents;
        }
        if (recentEvents.stream().anyMatch(event -> event.getId() != null && event.getId().equals(currentEvent.getId()))) {
            return recentEvents;
        }
        List<VerlaEventInbox> merged = new ArrayList<>(recentEvents);
        merged.add(currentEvent);
        merged.sort((a, b) -> Long.compare(nullToZero(b.getId()), nullToZero(a.getId())));
        return merged;
    }

    private Map<String, Object> resolveExplicitProgress(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null || recentEvents.isEmpty()) {
            return null;
        }
        // §2.2 priority 2: only the latest event may passthrough explicit ETA.
        return normalizeProgressPayload(sanitizedPayload(recentEvents.get(0)));
    }

    private Map<String, Object> resolveTerminalProgress(List<VerlaEventInbox> recentEvents) {
        for (VerlaEventInbox event : recentEvents) {
            VerlaAgentEventType type = parseEventType(event.getEventType());
            if (type == null) {
                continue;
            }
            Map<String, Object> terminal = terminalProgress(type);
            if (terminal != null) {
                return terminal;
            }
        }
        return null;
    }

    private boolean isAssignmentGenerationActive(List<VerlaEventInbox> recentEvents) {
        boolean sawRunMarker = false;
        for (VerlaEventInbox event : recentEvents) {
            String type = event.getEventType();
            if (type == null) {
                continue;
            }
            if (ASSIGNMENT_RUN_TERMINAL_EVENT_TYPES.contains(type)) {
                return false;
            }
            if (ASSIGNMENT_RUN_EVENT_TYPES.contains(type)) {
                sawRunMarker = true;
            }
        }
        return sawRunMarker;
    }

    private boolean shouldEnrichSse(String eventType) {
        if (eventType == null || eventType.isBlank()) {
            return false;
        }
        return ASSIGNMENT_RUN_EVENT_TYPES.contains(eventType);
    }

    private double computeNodeProgressPercent(List<Map<String, Object>> agentNodes) {
        if (agentNodes == null || agentNodes.isEmpty()) {
            return 0.0;
        }

        double weightedCompleted = 0.0;
        int countedNodes = 0;
        for (Map<String, Object> node : agentNodes) {
            if (node == null || node.isEmpty()) {
                continue;
            }
            countedNodes++;
            String status = normalizeNodeStatus(node.get("status"));
            if ("completed".equals(status)) {
                weightedCompleted += 1.0;
            } else if ("running".equals(status)) {
                weightedCompleted += RUNNING_NODE_PARTIAL_WEIGHT;
            }
        }
        if (countedNodes <= 0) {
            return 0.0;
        }
        return (weightedCompleted / countedNodes) * 100.0;
    }

    private double computeSimulatedPercent(LocalDateTime flowStartedAt) {
        if (flowStartedAt == null) {
            return 0.0;
        }
        long nowEpoch = System.currentTimeMillis() / 1000;
        long startEpoch = DateTimeFormats.toEpochSecond(flowStartedAt);
        long elapsedSeconds = Math.max(0, nowEpoch - startEpoch);
        long effectiveElapsed = Math.min(elapsedSeconds, SIMULATED_PROGRESS_WINDOW_SECONDS);
        double simulatedPercent =
                (effectiveElapsed * SIMULATED_PROGRESS_MAX_PERCENT) / SIMULATED_PROGRESS_WINDOW_SECONDS;
        return Math.min(simulatedPercent, SIMULATED_PROGRESS_MAX_PERCENT);
    }

    private int computeRemainingSeconds(double effectivePercent) {
        return computeRemainingSeconds(effectivePercent, TOTAL_ESTIMATED_SECONDS);
    }

    private int computeRemainingSeconds(double effectivePercent, int totalSeconds) {
        return Math.max(0, (int) Math.round(totalSeconds * (1.0 - effectivePercent / 100.0)));
    }

    /**
     * 基于 Claude Opus 5.5 线上数据拟合的 Plan 后剩余耗时公式（LOOCV R²=0.419, n=109）：
     * {@code T_rem_after_plan (min) = clamp(-5.90 + 3.31*nTasks + 12.20*isPpt + 5.14*isPyviz + 0.23*min(parsedChars/10000, 15), 2.0, 44.0)}
     */
    int computeFittedPostPlanSeconds(int taskCount, boolean isPpt, boolean isPyviz, long fileParsedChars) {
        int effectiveTasks = taskCount > 0 ? taskCount : DEFAULT_TASK_COUNT;
        double parsed10k = Math.min(Math.max(0L, fileParsedChars) / 10_000.0, FIT_PARSED_10K_CAP);
        double minutes = FIT_INTERCEPT_MINUTES
                + FIT_COEF_TASKS * effectiveTasks
                + (isPpt ? FIT_COEF_PPT : 0.0)
                + (isPyviz ? FIT_COEF_PYVIZ : 0.0)
                + FIT_COEF_PARSED_10K * parsed10k;
        double clampedMinutes = Math.max(FIT_MIN_MINUTES, Math.min(FIT_MAX_MINUTES, minutes));
        return (int) Math.round(clampedMinutes * 60.0);
    }

    private boolean hasCompletedPlanSteps(List<VerlaEventInbox> recentEvents) {
        for (Map<String, Object> node : foldAgentNodes(recentEvents)) {
            if (node == null || !isPlanNode(node)) {
                continue;
            }
            if ("completed".equals(normalizeNodeStatus(node.get("status")))
                    && !extractStepsFromPlanNode(node).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private List<Map<String, Object>> extractPlanSteps(List<Map<String, Object>> foldedNodes) {
        if (foldedNodes == null || foldedNodes.isEmpty()) {
            return List.of();
        }
        for (Map<String, Object> node : foldedNodes) {
            if (node == null || !isPlanNode(node)) {
                continue;
            }
            List<Map<String, Object>> steps = extractStepsFromPlanNode(node);
            if (!steps.isEmpty()) {
                return steps;
            }
        }
        return List.of();
    }

    private List<Map<String, Object>> extractStepsFromPlanNode(Map<String, Object> planNode) {
        Object rawSteps = planNode.get("steps");
        if (!(rawSteps instanceof List<?> list) || list.isEmpty()) {
            return List.of();
        }
        List<Map<String, Object>> steps = new ArrayList<>();
        for (Object item : list) {
            Map<String, Object> step = asMap(item);
            if (step != null && !step.isEmpty()) {
                steps.add(step);
            }
        }
        return steps;
    }

    private boolean detectPpt(
            List<Map<String, Object>> planSteps,
            List<Map<String, Object>> foldedNodes,
            Long sessionId) {
        if (matchesKeyword(planSteps, "ppt", "slide", "presentation", "deck", "幻灯片")
                || matchesKeyword(foldedNodes, "ppt", "slide", "presentation", "deck", "幻灯片")) {
            return true;
        }
        if (sessionId != null) {
            for (VerlaWorkforceTask task : workforceTaskRepository.listBySession(sessionId)) {
                if (task != null && containsAnyIgnoreCase(
                        (task.getTaskAgent() == null ? "" : task.getTaskAgent()) + " "
                                + (task.getTaskName() == null ? "" : task.getTaskName()),
                        "ppt", "slide", "presentation", "deck", "幻灯片")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean detectPyviz(
            List<Map<String, Object>> planSteps,
            List<Map<String, Object>> foldedNodes,
            Long sessionId) {
        if (matchesKeyword(planSteps, "python data visualization", "pyviz", "data visualization")
                || matchesKeyword(foldedNodes, "python data visualization", "pyviz", "data visualization")) {
            return true;
        }
        if (sessionId != null) {
            for (VerlaWorkforceTask task : workforceTaskRepository.listBySession(sessionId)) {
                if (task != null && containsAnyIgnoreCase(
                        task.getTaskAgent() == null ? "" : task.getTaskAgent(),
                        "python data visualization", "pyviz", "data visualization")) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean matchesKeyword(List<Map<String, Object>> items, String... keywords) {
        if (items == null || items.isEmpty()) {
            return false;
        }
        for (Map<String, Object> item : items) {
            if (item == null) {
                continue;
            }
            String combined = String.valueOf(item.getOrDefault("taskAgent", ""))
                    + " " + String.valueOf(item.getOrDefault("taskName", ""))
                    + " " + String.valueOf(item.getOrDefault("title", ""));
            if (containsAnyIgnoreCase(combined, keywords)) {
                return true;
            }
        }
        return false;
    }

    private boolean containsAnyIgnoreCase(String text, String... keywords) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lower = text.toLowerCase();
        for (String kw : keywords) {
            if (lower.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private Long resolveConversationId(List<VerlaEventInbox> recentEvents) {
        if (recentEvents == null) {
            return null;
        }
        for (VerlaEventInbox event : recentEvents) {
            if (event != null && event.getConversationId() != null) {
                return event.getConversationId();
            }
        }
        return null;
    }

    private long resolveFileParsedChars(Long conversationId) {
        if (attachmentRepository == null || conversationId == null) {
            return 0L;
        }
        try {
            List<VerlaAttachment> attachments = attachmentRepository.listByConversation(
                    conversationId, ATTACHMENT_SCAN_LIMIT);
            if (attachments == null || attachments.isEmpty()) {
                return 0L;
            }
            long totalChars = 0L;
            for (VerlaAttachment att : attachments) {
                if (att == null) {
                    continue;
                }
                String origin = att.getAttachmentOrigin();
                if (origin != null && (VerlaAttachment.ORIGIN_AGENT_OUTPUT.equalsIgnoreCase(origin)
                        || "ARTIFACT".equalsIgnoreCase(origin)
                        || "GENERATED".equalsIgnoreCase(origin))) {
                    continue;
                }
                if (att.getMarkdownContent() != null) {
                    totalChars += att.getMarkdownContent().length();
                }
            }
            return totalChars;
        } catch (Exception ignored) {
            return 0L;
        }
    }

    private String resolveRunningLabel(List<Map<String, Object>> agentNodes) {
        if (agentNodes != null) {
            for (Map<String, Object> node : agentNodes) {
                if (node == null) {
                    continue;
                }
                if (!"running".equals(normalizeNodeStatus(node.get("status")))) {
                    continue;
                }
                Object label = firstPresent(node, "title", "taskName", "summary", "subtitle");
                if (label instanceof String text && !text.isBlank()) {
                    return text.trim();
                }
            }
        }
        return "Generating assignment";
    }

    private LocalDateTime resolveFlowStartedAt(List<VerlaEventInbox> recentEvents) {
        List<VerlaEventInbox> chronological = new ArrayList<>(recentEvents);
        Collections.reverse(chronological);
        for (VerlaEventInbox event : chronological) {
            if (VerlaAgentEventType.ASSIGNMENT_AGENT_FLOW_STARTED.name().equals(event.getEventType())
                    || VerlaAgentEventType.ASSIGNMENT_STARTED.name().equals(event.getEventType())) {
                if (event.getReceivedAt() != null) {
                    return event.getReceivedAt();
                }
                if (event.getProcessedAt() != null) {
                    return event.getProcessedAt();
                }
            }
        }
        return null;
    }

    private Map<String, Object> terminalProgress(VerlaAgentEventType type) {
        return switch (type) {
            case ASSIGNMENT_AGENT_FLOW_COMPLETED, ASSIGNMENT_COMPLETED, AGENT_COMPLETED ->
                    Map.of("label", "Assignment ready", "estimatedRemainingSeconds", 0);
            case ASSIGNMENT_AGENT_FLOW_FAILED, ASSIGNMENT_AGENT_FLOW_CANCELLED,
                    ASSIGNMENT_FAILED, ASSIGNMENT_CANCELLED, AGENT_FAILED, AGENT_CANCELLED -> {
                Map<String, Object> progress = new LinkedHashMap<>();
                progress.put("estimatedRemainingSeconds", null);
                yield progress;
            }
            default -> null;
        };
    }

    private Map<String, Object> normalizeProgressPayload(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return null;
        }

        Map<String, Object> progressSource = asMap(payload.get("progress"));
        boolean hasProgressObject = progressSource != null;
        if (progressSource == null) {
            progressSource = payload;
        }

        boolean hasEtaKey = containsAny(progressSource,
                "estimatedRemainingSeconds",
                "estRemainingTimeSeconds",
                "estimated_remaining_seconds",
                "est_remaining_time",
                "estimatedTimeRemainingSeconds");
        if (!hasProgressObject && !hasEtaKey && !progressSource.containsKey("label")) {
            return null;
        }

        Map<String, Object> progress = new LinkedHashMap<>();
        Object label = firstPresent(progressSource, "label");
        if (label instanceof String text && !text.isBlank()) {
            progress.put("label", text);
        }

        Object eta = firstPresent(progressSource,
                "estimatedRemainingSeconds",
                "estRemainingTimeSeconds",
                "estimated_remaining_seconds",
                "est_remaining_time",
                "estimatedTimeRemainingSeconds");
        Integer seconds = normalizeSeconds(eta);
        if (seconds != null) {
            progress.put("estimatedRemainingSeconds", seconds);
        } else if (eta == null && hasEtaKey) {
            progress.put("estimatedRemainingSeconds", null);
        }

        return progress.isEmpty() ? null : progress;
    }

    private boolean hasExplicitEta(Map<String, Object> progress) {
        return progress != null && progress.containsKey("estimatedRemainingSeconds")
                && progress.get("estimatedRemainingSeconds") instanceof Number;
    }

    private boolean containsExplicitEta(Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return false;
        }
        Map<String, Object> progress = asMap(payload.get("progress"));
        if (progress != null && hasExplicitEta(progress)) {
            return true;
        }
        return hasExplicitEta(payload);
    }

    private boolean isAgentNodeEvent(String eventType) {
        return VerlaAgentEventType.ASSIGNMENT_AGENT_NODE_UPDATED.name().equals(eventType)
                || VerlaAgentEventType.ASSIGNMENT_WORKFLOW_NODE_UPDATED.name().equals(eventType);
    }

    private String resolveNodeId(Map<String, Object> node, VerlaEventInbox event) {
        Object raw = firstPresent(node, "id", "nodeId", "agentId", "key");
        if (raw != null && !String.valueOf(raw).isBlank()) {
            return String.valueOf(raw);
        }
        if (event.getStepId() != null && !event.getStepId().isBlank()) {
            return event.getStepId();
        }
        return event.getId() == null ? null : "node-" + event.getId();
    }

    private String normalizeNodeStatus(Object raw) {
        if (raw == null) {
            return "queued";
        }
        String status = String.valueOf(raw).trim().toLowerCase();
        return switch (status) {
            case "running", "in_progress", "progressing" -> "running";
            case "completed", "done", "succeeded", "success" -> "completed";
            case "failed", "error", "cancelled", "canceled" -> "failed";
            default -> "queued";
        };
    }

    private Object firstPresent(Map<String, Object> source, String... keys) {
        for (String key : keys) {
            if (source.containsKey(key)) {
                return source.get(key);
            }
        }
        return null;
    }

    private boolean containsAny(Map<String, Object> source, String... keys) {
        for (String key : keys) {
            if (source.containsKey(key)) {
                return true;
            }
        }
        return false;
    }

    private Integer normalizeSeconds(Object value) {
        if (value instanceof Number number) {
            double seconds = number.doubleValue();
            if (!Double.isFinite(seconds) || seconds < 0 || seconds > Integer.MAX_VALUE) {
                return null;
            }
            return (int) Math.round(seconds);
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                double seconds = Double.parseDouble(text.trim());
                if (!Double.isFinite(seconds) || seconds < 0 || seconds > Integer.MAX_VALUE) {
                    return null;
                }
                return (int) Math.round(seconds);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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
            // Some tests store payload objects directly.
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
}
